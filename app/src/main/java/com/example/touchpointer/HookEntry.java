package com.example.touchpointer;

import android.content.Context;
import android.content.res.XModuleResources;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.drawable.Drawable;
import android.net.Uri;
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
 * 触摸点替换模块 v2.2：
 *  - hook InputManagerService.getLoadedPointerIcon（Android 14+ 缓存层的取图入口）
 *  - 配置读取双通道：XSharedPreferences → 失败则走 ContentProvider（跨进程，不受 SELinux 限制）
 *  - 支持：启用开关 / 大小 / 透明度 / 触点位置校准 / 自定义图标
 *
 * 作用域：系统框架 (android)
 */
public class HookEntry implements IXposedHookZygoteInit, IXposedHookLoadPackage {

    private static final String TAG = "TouchPointer";
    private static final String PREFS_NAME = "touchpointer_prefs";
    private static final Uri CONFIG_URI =
            Uri.parse("content://com.example.touchpointer.config/config");
    private static String modulePath;
    private static Bitmap moduleBitmap; // 内置小手（懒加载）

    // ===== 配置缓存 =====
    private static XSharedPreferences sPrefs;
    private static boolean sPrefsAvailable = false;
    private static String sProviderJson = null;
    private static long sLastProviderQueryAt = 0;

    // ===== 图标缓存 =====
    private static PointerIcon cachedIcon;
    private static String cachedFingerprint = null;

    private static void log(String msg) {
        Log.i(TAG, msg);           // 进 logcat，方便 adb 远程诊断
        XposedBridge.log(TAG + ": " + msg); // 进 LSPosed 模块日志
    }

    @Override
    public void initZygote(StartupParam startupParam) throws Throwable {
        modulePath = startupParam.modulePath;
        log("[v2.2] initZygote, path=" + modulePath);
        try {
            // 老系统兜底：替换系统 drawable 资源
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

    /** 配置快照 */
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
        long now = android.os.SystemClock.uptimeMillis();
        if (sProviderJson != null && now - sLastProviderQueryAt < 300) {
            return sProviderJson; // 节流：300ms 内复用上次结果
        }
        try {
            android.database.Cursor c = ctx.getContentResolver().query(CONFIG_URI, null, null, null, null);
            if (c != null) {
                if (c.moveToFirst()) {
                    sProviderJson = c.getString(0);
                }
                c.close();
            }
        } catch (Throwable t) {
            log("provider query failed: " + t);
        }
        sLastProviderQueryAt = now;
        return sProviderJson;
    }

    /** 读配置：优先 XSharedPreferences，读不到走 Provider */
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
        // 两路都失败：用默认值（启用 + 内置小手）
        return cfg;
    }

    // ==================== Hook ====================

    @Override
    public void handleLoadPackage(final XC_LoadPackage.LoadPackageParam lpparam) throws Throwable {
        if (!"android".equals(lpparam.packageName)) return;
        try {
            final int typeSpotTouch = XposedHelpers.getStaticIntField(PointerIcon.class, "TYPE_SPOT_TOUCH");
            log("[v2.2] in system_server, TYPE_SPOT_TOUCH=" + typeSpotTouch);

            XC_MethodHook spotHook = new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        if (param.args.length < 2 || (int) param.args[1] != typeSpotTouch) return;
                        Context ctx = getContext(param);
                        Config cfg = loadConfig(ctx);
                        if (!cfg.enabled) return; // 关闭时保留系统白点
                        PointerIcon icon = buildIcon(cfg);
                        if (icon != null) param.setResult(icon);
                    } catch (Throwable ignored) {}
                }
            };

            // 主路径：Android 14+ 的图标缓存在 InputManagerService 的 PointerIconCache，
            // hook 它的 native 回调 getLoadedPointerIcon(displayId, type)，每次取图都按最新配置返回
            try {
                Class<?> ims = XposedHelpers.findClass(
                        "com.android.server.input.InputManagerService", lpparam.classLoader);
                XposedHelpers.findAndHookMethod(ims, "getLoadedPointerIcon",
                        int.class, int.class, spotHook);
                log("IMS.getLoadedPointerIcon hooked OK");
            } catch (Throwable t) {
                log("IMS hook failed - " + t);
            }

            // 兜底路径：hook PointerIcon 加载（老系统生效，新系统缓存命中后不经过这里）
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

    /** 从被 hook 的对象/参数里拿 Context */
    private static Context getContext(XC_MethodHook.MethodHookParam param) {
        try {
            if (param.thisObject instanceof Context) return (Context) param.thisObject;
            Object c = XposedHelpers.callMethod(param.thisObject, "getContext"); // IMS extends SystemService
            if (c instanceof Context) return (Context) c;
        } catch (Throwable ignored) {}
        try {
            if (param.args.length > 0 && param.args[0] instanceof Context) return (Context) param.args[0];
        } catch (Throwable ignored) {}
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
