package com.example.touchpointer;

import android.content.Context;
import android.content.res.XModuleResources;
import android.database.ContentObserver;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.PointerIcon;

import org.json.JSONObject;

import de.robv.android.xposed.IXposedHookZygoteInit;
import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XSharedPreferences;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 触摸点替换模块 v2.3：
 *  - hook InputManagerService.getLoadedPointerIcon（缓存层取图入口），返回自定义图标
 *  - 主动刷新：清空 PointerIconCache 缓存 + mNative.reloadPointerIcons()，让 native 重新取图
 *      · 开机 systemRunning 之后刷新（此时系统已完成图标预加载）
 *      · 设置变更时 App 发 notifyChange，系统内 ContentObserver 触发刷新 → 免重启生效
 *  - 配置双通道：XSharedPreferences → ContentProvider 兜底
 *
 * 作用域：系统框架 (android)
 */
public class HookEntry implements IXposedHookZygoteInit, IXposedHookLoadPackage {

    private static final String TAG = "TouchPointer";
    private static final String PREFS_NAME = "touchpointer_prefs";
    private static final Uri CONFIG_URI =
            Uri.parse("content://com.example.touchpointer.config/config");
    private static String modulePath;
    private static Bitmap moduleBitmap;

    // 配置缓存
    private static XSharedPreferences sPrefs;
    private static boolean sPrefsAvailable = false;
    private static String sProviderJson = null;
    private static long sLastProviderQueryAt = 0;

    // 图标缓存
    private static PointerIcon cachedIcon;
    private static String cachedFingerprint = null;

    // IMS / 图标缓存对象
    private static Object sIms = null;
    private static Object sIconCache = null;
    private static boolean sObserverRegistered = false;
    private static long sLastRefreshAt = 0;

    private static void log(String msg) {
        Log.i(TAG, msg);
        XposedBridge.log(TAG + ": " + msg);
    }

    @Override
    public void initZygote(StartupParam startupParam) throws Throwable {
        modulePath = startupParam.modulePath;
        log("[v2.3] initZygote, path=" + modulePath);
        try {
            XModuleResources modRes = XModuleResources.createInstance(modulePath, null);
            final Drawable hand = modRes.getDrawable(R.drawable.pointer);
            android.content.res.XResources.setSystemWideReplacement(
                    "android", "drawable", "pointer_spot_touch",
                    new android.content.res.XResources.DrawableLoader() {
                        @Override
                        public Drawable newDrawable(android.content.res.XResources res, int id) {
                            return hand.getConstantState().newDrawable();
                        }
                    });
        } catch (Throwable t) {
            log("initZygote resource replace warn - " + t);
        }
    }

    // ==================== 配置读取 ====================

    static class Config {
        boolean enabled = true;
        int scale = 100, alpha = 100, offx = 0, offy = 0;
        String iconB64 = "";
        String fingerprint() {
            return (iconB64 == null ? 0 : iconB64.hashCode()) + "|" + scale + "|" + alpha + "|" + offx + "|" + offy;
        }
    }

    private static void ensurePrefs() {
        if (sPrefs != null) {
            try {
                sPrefs.reload();
            } catch (Throwable t) {
                sPrefsAvailable = false;
            }
        } else {
            try {
                sPrefs = new XSharedPreferences("com.example.touchpointer", PREFS_NAME);
                sPrefs.makeWorldReadable();
            } catch (Throwable t) {
                sPrefs = null;
                sPrefsAvailable = false;
            }
        }
        try {
            sPrefsAvailable = sPrefs != null && sPrefs.getFile() != null && sPrefs.getFile().canRead();
        } catch (Throwable t) {
            sPrefsAvailable = false;
        }
    }

    private static String queryProvider(Context ctx) {
        long now = SystemClock.uptimeMillis();
        if (sProviderJson != null && now - sLastProviderQueryAt < 300) return sProviderJson;
        try {
            android.database.Cursor c = ctx.getContentResolver().query(CONFIG_URI, null, null, null, null);
            if (c != null) {
                if (c.moveToFirst()) sProviderJson = c.getString(0);
                c.close();
            }
        } catch (Throwable t) {
            log("provider query failed: " + t);
        }
        sLastProviderQueryAt = now;
        return sProviderJson;
    }

    private static Config loadConfig(Context ctx) {
        Config cfg = new Config();
        ensurePrefs();
        if (sPrefsAvailable) {
            try {
                cfg.enabled = sPrefs.getBoolean("enabled", true);
                cfg.scale = sPrefs.getInt("scale_pct", 100);
                cfg.alpha = sPrefs.getInt("alpha_pct", 100);
                cfg.offx = sPrefs.getInt("offset_x", 0);
                cfg.offy = sPrefs.getInt("offset_y", 0);
                cfg.iconB64 = sPrefs.getString("icon_b64", "");
                return cfg;
            } catch (Throwable ignored) {}
        }
        if (ctx != null) {
            String json = queryProvider(ctx);
            if (json != null) {
                try {
                    JSONObject o = new JSONObject(json);
                    cfg.enabled = o.optBoolean("enabled", true);
                    cfg.scale = o.optInt("scale", 100);
                    cfg.alpha = o.optInt("alpha", 100);
                    cfg.offx = o.optInt("offx", 0);
                    cfg.offy = o.optInt("offy", 0);
                    cfg.iconB64 = o.optString("icon", "");
                    return cfg;
                } catch (Throwable t) {
                    log("config json parse failed: " + t);
                }
            }
        }
        return cfg;
    }

    // ==================== Hook ====================

    @Override
    public void handleLoadPackage(final XC_LoadPackage.LoadPackageParam lpparam) throws Throwable {
        if (!"android".equals(lpparam.packageName)) return;
        try {
            final int typeSpotTouch = XposedHelpers.getStaticIntField(PointerIcon.class, "TYPE_SPOT_TOUCH");
            log("[v2.3] in system_server, TYPE_SPOT_TOUCH=" + typeSpotTouch);

            XC_MethodHook spotHook = new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        if (param.args.length < 2 || (int) param.args[1] != typeSpotTouch) return;
                        Context ctx = getContext(param);
                        Config cfg = loadConfig(ctx);
                        if (!cfg.enabled) return;
                        PointerIcon icon = buildIcon(cfg);
                        if (icon != null) param.setResult(icon);
                    } catch (Throwable t) {
                        log("spotHook error: " + t);
                    }
                }
            };

            Class<?> imsCls = null;
            try {
                imsCls = XposedHelpers.findClass(
                        "com.android.server.input.InputManagerService", lpparam.classLoader);
            } catch (Throwable t) {
                log("IMS class not found - " + t);
            }

            if (imsCls != null) {
                // 主路径：缓存层取图入口
                try {
                    XposedHelpers.findAndHookMethod(imsCls, "getLoadedPointerIcon",
                            int.class, int.class, spotHook);
                    log("IMS.getLoadedPointerIcon hooked OK");
                } catch (Throwable t) {
                    log("IMS.getLoadedPointerIcon hook failed - " + t);
                }
                // 捕获 IMS 实例
                try {
                    XposedBridge.hookAllConstructors(imsCls, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            captureIms(param.thisObject);
                        }
                    });
                    log("IMS constructor hooked OK");
                } catch (Throwable t) {
                    log("IMS ctor hook failed - " + t);
                }
                // systemRunning 之后：系统刚完成图标预加载，主动刷新
                try {
                    XposedHelpers.findAndHookMethod(imsCls, "systemRunning", new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            captureIms(param.thisObject);
                            refreshPointerIcons("after systemRunning");
                            final Handler h = new Handler(Looper.getMainLooper());
                            h.postDelayed(() -> refreshPointerIcons("delayed 3s"), 3000);
                            h.postDelayed(() -> refreshPointerIcons("delayed 10s"), 10000);
                        }
                    });
                    log("IMS.systemRunning hooked OK");
                } catch (Throwable t) {
                    log("systemRunning hook failed - " + t);
                }
            }

            // 兜底路径：老系统 PointerIcon 加载
            try {
                XposedHelpers.findAndHookMethod(PointerIcon.class, "getLoadedSystemIcon",
                        Context.class, int.class, boolean.class, float.class, spotHook);
                log("PointerIcon.getLoadedSystemIcon(4-arg) hooked OK");
            } catch (Throwable t) {
                try {
                    XposedHelpers.findAndHookMethod(PointerIcon.class, "getLoadedSystemIcon",
                            Context.class, int.class, boolean.class, spotHook);
                    log("PointerIcon.getLoadedSystemIcon(3-arg) hooked OK");
                } catch (Throwable t2) {
                    log("PointerIcon hook failed - " + t2);
                }
            }
        } catch (Throwable t) {
            log("handleLoadPackage failed - " + t);
        }
    }

    // ==================== 实例捕获 / 刷新 / 监听 ====================

    private static void captureIms(Object ims) {
        if (ims == null || ims == sIms) return;
        sIms = ims;
        try {
            sIconCache = XposedHelpers.getObjectField(ims, "mPointerIconCache");
            log("IMS captured, cache=" + (sIconCache != null));
        } catch (Throwable t) {
            log("get mPointerIconCache failed - " + t);
        }
        registerConfigObserver(ims);
    }

    /** 清空图标缓存并让 native 重新取图 → 新配置立即生效 */
    private static void refreshPointerIcons(final String why) {
        if (sIconCache == null) return;
        long now = SystemClock.uptimeMillis();
        if (now - sLastRefreshAt < 200) return;
        sLastRefreshAt = now;
        try {
            Handler h = (Handler) XposedHelpers.getObjectField(sIconCache, "mUiThreadHandler");
            final Object cache = sIconCache;
            Runnable task = () -> {
                try {
                    Object icons = XposedHelpers.getObjectField(cache, "mLoadedPointerIconsByDisplayAndType");
                    XposedHelpers.callMethod(icons, "clear");
                    Object nat = XposedHelpers.getObjectField(cache, "mNative");
                    XposedHelpers.callMethod(nat, "reloadPointerIcons");
                    log("pointer icons reloaded (" + why + ")");
                } catch (Throwable t) {
                    log("reload failed - " + t);
                }
            };
            if (h != null) h.post(task);
            else task.run();
        } catch (Throwable t) {
            log("refresh failed - " + t);
        }
    }

    /** 监听设置变更：App 保存后 notifyChange，这里立即刷新 → 免重启 */
    private static void registerConfigObserver(Object ims) {
        if (sObserverRegistered) return;
        try {
            Context ctx = (Context) XposedHelpers.callMethod(ims, "getContext");
            if (ctx == null) {
                log("observer: no context");
                return;
            }
            ctx.getContentResolver().registerContentObserver(CONFIG_URI, false,
                    new ContentObserver(new Handler(Looper.getMainLooper())) {
                        @Override
                        public void onChange(boolean selfChange) {
                            log("config changed → refresh");
                            refreshPointerIcons("config change");
                        }
                    });
            sObserverRegistered = true;
            log("config observer registered");
        } catch (Throwable t) {
            log("observer register failed - " + t);
        }
    }

    private static Context getContext(XC_MethodHook.MethodHookParam param) {
        try {
            if (param.thisObject instanceof Context) return (Context) param.thisObject;
            Object c = XposedHelpers.callMethod(param.thisObject, "getContext");
            if (c instanceof Context) return (Context) c;
        } catch (Throwable ignored) {}
        try {
            if (param.args.length > 0 && param.args[0] instanceof Context) return (Context) param.args[0];
        } catch (Throwable ignored) {}
        if (sIms != null) {
            try {
                return (Context) XposedHelpers.callMethod(sIms, "getContext");
            } catch (Throwable ignored) {}
        }
        return null;
    }

    // ==================== 图标构建 ====================

    private static PointerIcon buildIcon(Config cfg) {
        String fp = cfg.fingerprint();
        if (cachedIcon != null && fp.equals(cachedFingerprint)) return cachedIcon;
        try {
            Bitmap src = null;
            if (cfg.iconB64 != null && !cfg.iconB64.isEmpty()) {
                byte[] bytes = android.util.Base64.decode(cfg.iconB64, android.util.Base64.NO_WRAP);
                src = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
            }
            if (src == null) {
                if (moduleBitmap == null) {
                    XModuleResources modRes = XModuleResources.createInstance(modulePath, null);
                    Drawable d = modRes.getDrawable(R.drawable.pointer);
                    int w = Math.max(1, d.getIntrinsicWidth());
                    int h = Math.max(1, d.getIntrinsicHeight());
                    Bitmap b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                    Canvas c = new Canvas(b);
                    d.setBounds(0, 0, w, h);
                    d.draw(c);
                    moduleBitmap = b;
                }
                src = moduleBitmap;
            }
            if (src == null) return null;

            float scale = cfg.scale / 100f;
            int w = Math.max(8, Math.min(512, Math.round(src.getWidth() * scale)));
            int h = Math.max(8, Math.min(512, Math.round(src.getHeight() * scale)));
            Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(out);
            Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
            paint.setAlpha(Math.round(255 * Math.max(20, Math.min(100, cfg.alpha)) / 100f));
            c.drawBitmap(src, null, new android.graphics.RectF(0, 0, w, h), paint);

            float fx = w / 2f + (cfg.offx / 100f) * (w / 2f);
            float fy = h / 2f + (cfg.offy / 100f) * (h / 2f);
            fx = Math.max(0, Math.min(w, fx));
            fy = Math.max(0, Math.min(h, fy));

            cachedIcon = PointerIcon.create(out, fx, fy);
            cachedFingerprint = fp;
            log("icon rebuilt " + w + "x" + h + " scale=" + cfg.scale + " alpha=" + cfg.alpha
                    + " src=" + (cfg.iconB64.isEmpty() ? "builtin" : "custom")
                    + " prefsAvailable=" + sPrefsAvailable);
            return cachedIcon;
        } catch (Throwable t) {
            log("icon build failed - " + t);
            return null;
        }
    }
}
