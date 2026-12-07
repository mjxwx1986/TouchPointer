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
import android.provider.Settings;
import android.util.Log;
import android.view.MotionEvent;
import android.view.PointerIcon;
import android.view.View;

import org.json.JSONObject;

import java.lang.reflect.Method;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.IXposedHookZygoteInit;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XSharedPreferences;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 录制屏幕手势图标 v3.0
 *
 * 方案变更（v3.0）：不再依赖系统的「显示触摸操作」白点（Android 17 上那颗点由 native 层绘制，
 * Java hook 无法替换）。改为在系统进程里「自己画」：
 *   1. hook com.android.server.wm.PointerEventDispatcher / PointerLocationView 拿到每一次触摸坐标
 *   2. hook PointerLocationView.onDraw，把系统原始的十字准线丢掉，只画我们的手势图标
 *   3. 启动后自动打开「指针位置」(pointer_location=1)、关闭「显示触摸操作」(show_touches=0)，
 *      这样画面上只有我们的小手，没有白点、也没有红线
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

    // 配置对象（每次触摸时按需刷新）
    private static volatile Config sCfg = new Config();
    private static long sLastCfgLoadAt = 0;

    // 绘制资源
    private static Bitmap sDrawBitmap;
    private static String sBmpFingerprint = null;
    private static final Paint sPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);

    // 触摸点状态
    private static final Map<Integer, Spot> sSpots = new ConcurrentHashMap<>();
    private static volatile Object sViewObj;
    private static volatile boolean sTicking = false;
    private static long sEventCount = 0;

    // 系统设置守护
    private static Context sCtx;
    private static boolean sGuardInstalled = false;
    private static boolean sSelfSetting = false;

    // pointer icon hook 缓存（保留兼容路径）
    private static PointerIcon cachedIcon;
    private static String cachedFingerprint = null;
    private static Object sIconCacheObj = null;

    static final Handler sH = new Handler(Looper.getMainLooper());

    private static void log(String msg) {
        Log.i(TAG, msg);
        try {
            XposedBridge.log(TAG + ": " + msg);
        } catch (Throwable ignored) {}
    }

    @Override
    public void initZygote(StartupParam startupParam) throws Throwable {
        modulePath = startupParam.modulePath;
        log("[v3.0] initZygote path=" + modulePath);
    }

    // ==================== 配置 ====================

    static class Config {
        boolean enabled = true;
        int scale = 100, alpha = 100, offx = 0, offy = 0;
        String iconB64 = "";

        String fingerprint() {
            return (iconB64 == null ? 0 : iconB64.hashCode()) + "|" + scale + "|" + alpha + "|" + offx + "|" + offy;
        }
    }

    private static void ensurePrefs() {
        try {
            if (sPrefs == null) sPrefs = new XSharedPreferences("com.example.touchpointer", PREFS_NAME);
            sPrefs.reload();
            sPrefsAvailable = sPrefs.getFile() != null && sPrefs.getFile().canRead();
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

    private static Config currentConfig() {
        long now = SystemClock.uptimeMillis();
        if (now - sLastCfgLoadAt > 250) {
            sLastCfgLoadAt = now;
            try {
                sCfg = loadConfig(sCtx);
            } catch (Throwable ignored) {}
        }
        return sCfg;
    }

    // ==================== 入口 ====================

    @Override
    public void handleLoadPackage(final XC_LoadPackage.LoadPackageParam lpparam) throws Throwable {
        if (!"android".equals(lpparam.packageName)) return;
        log("[v3.0] 已注入系统进程，开始挂接");

        try {
            sCfg = loadConfig(null);
        } catch (Throwable ignored) {}

        hookPointerIcon(lpparam);
        hookOverlay(lpparam);
        hookBoot(lpparam);
    }

    /** 保留：万一系统走 Java PointerIcon 路径，也一起换掉 */
    private void hookPointerIcon(XC_LoadPackage.LoadPackageParam lpparam) {
        try {
            final int typeSpotTouch = XposedHelpers.getStaticIntField(PointerIcon.class, "TYPE_SPOT_TOUCH");
            XC_MethodHook spotHook = new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        if (param.args.length < 2 || (int) param.args[1] != typeSpotTouch) return;
                        Config cfg = currentConfig();
                        if (!cfg.enabled) return;
                        PointerIcon icon = buildIcon(cfg);
                        if (icon != null) param.setResult(icon);
                    } catch (Throwable ignored) {}
                }
            };
            Class<?> imsCls = XposedHelpers.findClassIfExists(
                    "com.android.server.input.InputManagerService", lpparam.classLoader);
            if (imsCls != null) {
                try {
                    XposedHelpers.findAndHookMethod(imsCls, "getLoadedPointerIcon", int.class, int.class, spotHook);
                    log("hook: IMS.getLoadedPointerIcon OK");
                } catch (Throwable t) {
                    log("hook: IMS.getLoadedPointerIcon 失败 " + t);
                }
                XposedBridge.hookAllConstructors(imsCls, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        try {
                            sIconCacheObj = XposedHelpers.getObjectField(param.thisObject, "mPointerIconCache");
                        } catch (Throwable ignored) {}
                    }
                });
            }
            Class<?> cacheCls = XposedHelpers.findClassIfExists(
                    "com.android.server.input.PointerIconCache", lpparam.classLoader);
            if (cacheCls != null) {
                try {
                    XposedHelpers.findAndHookMethod(cacheCls, "getLoadedPointerIcon", int.class, int.class, spotHook);
                    log("hook: PointerIconCache.getLoadedPointerIcon OK");
                } catch (Throwable t) {
                    log("hook: PointerIconCache 失败 " + t);
                }
            }
        } catch (Throwable t) {
            log("pointerIcon hook 异常 " + t);
        }
    }

    /** 核心：接管系统的指针覆盖层，自己画手势图标 */
    private void hookOverlay(XC_LoadPackage.LoadPackageParam lpparam) {
        // 1) 输入分发器：拿到全局触摸坐标
        Class<?> ped = XposedHelpers.findClassIfExists(
                "com.android.server.wm.PointerEventDispatcher", lpparam.classLoader);
        if (ped != null) {
            int n = 0;
            for (Method m : ped.getDeclaredMethods()) {
                Class<?>[] ps = m.getParameterTypes();
                for (int i = 0; i < ps.length; i++) {
                    if (ps[i] == MotionEvent.class) {
                        final int idx = i;
                        try {
                            XposedBridge.hookMethod(m, new XC_MethodHook() {
                                @Override
                                protected void beforeHookedMethod(MethodHookParam param) {
                                    try {
                                        feed((MotionEvent) param.args[idx]);
                                    } catch (Throwable ignored) {}
                                }
                            });
                            n++;
                        } catch (Throwable ignored) {}
                        break;
                    }
                }
            }
            log("hook: PointerEventDispatcher 方法 " + n + " 个");
        } else {
            log("hook: 未找到 PointerEventDispatcher");
        }

        // 2) 覆盖层视图：接管绘制
        Class<?> plc = XposedHelpers.findClassIfExists(
                "com.android.internal.widget.PointerLocationView", lpparam.classLoader);
        if (plc == null) {
            log("hook: 未找到 PointerLocationView —— 无法自绘");
            return;
        }
        XposedBridge.hookAllConstructors(plc, new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                sViewObj = param.thisObject;
                log("hook: 捕获 PointerLocationView");
            }
        });
        try {
            XposedBridge.hookAllMethods(plc, "onDraw", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        Canvas c = (Canvas) param.args[0];
                        drawOverlay(c);
                        // 丢掉系统原本的十字准线/文字
                        param.setResult(null);
                    } catch (Throwable t) {
                        log("draw error " + t);
                    }
                }
            });
            log("hook: PointerLocationView.onDraw OK");
        } catch (Throwable t) {
            log("hook: onDraw 失败 " + t);
        }

        // 3) 视图自身的触摸回调也喂一份（双保险）
        int n = 0;
        for (Method m : plc.getDeclaredMethods()) {
            Class<?>[] ps = m.getParameterTypes();
            if (ps.length > 0 && ps[0] == MotionEvent.class) {
                try {
                    XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                feed((MotionEvent) param.args[0]);
                            } catch (Throwable ignored) {}
                        }
                    });
                    n++;
                    log("hook: view." + m.getName());
                } catch (Throwable ignored) {}
            }
        }
        log("hook: 视图触摸入口 " + n + " 个");
    }

    /** 开机后：打开指针位置（承载我们的画布），关闭系统白点 */
    private void hookBoot(XC_LoadPackage.LoadPackageParam lpparam) {
        Class<?> imsCls = XposedHelpers.findClassIfExists(
                "com.android.server.input.InputManagerService", lpparam.classLoader);
        if (imsCls == null) return;
        try {
            XposedHelpers.findAndHookMethod(imsCls, "systemRunning", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        sCtx = (Context) XposedHelpers.callMethod(param.thisObject, "getContext");
                    } catch (Throwable t) {
                        log("getContext 失败 " + t);
                    }
                    final Runnable r = new Runnable() {
                        @Override
                        public void run() {
                            applySystemSettings();
                        }
                    };
                    sH.postDelayed(r, 4000);
                    sH.postDelayed(r, 12000);
                    sH.postDelayed(r, 30000);
                }
            });
            log("hook: IMS.systemRunning OK");
        } catch (Throwable t) {
            log("hook: systemRunning 失败 " + t);
        }
    }

    private static void applySystemSettings() {
        if (sCtx == null) return;
        try {
            Config cfg = currentConfig();
            sSelfSetting = true;
            if (cfg.enabled) {
                Settings.System.putInt(sCtx.getContentResolver(), "pointer_location", 1);
                Settings.System.putInt(sCtx.getContentResolver(), "show_touches", 0);
            } else {
                Settings.System.putInt(sCtx.getContentResolver(), "pointer_location", 0);
            }
            sSelfSetting = false;
            log("系统设置已应用: enabled=" + cfg.enabled
                    + " pointer_location=" + Settings.System.getInt(sCtx.getContentResolver(), "pointer_location", -1)
                    + " show_touches=" + Settings.System.getInt(sCtx.getContentResolver(), "show_touches", -1));
        } catch (Throwable t) {
            sSelfSetting = false;
            log("applySystemSettings 失败 " + t);
        }
        if (!sGuardInstalled) installShowTouchesGuard();
    }

    /** 录屏 App 会在录制时偷偷打开 show_touches，这里压住它，避免白点和小手重叠 */
    private static void installShowTouchesGuard() {
        try {
            sCtx.getContentResolver().registerContentObserver(
                    Settings.System.getUriFor("show_touches"), false,
                    new ContentObserver(sH) {
                        @Override
                        public void onChange(boolean selfChange) {
                            if (sSelfSetting) return;
                            try {
                                if (!currentConfig().enabled) return;
                                int v = Settings.System.getInt(sCtx.getContentResolver(), "show_touches", 0);
                                if (v != 0) {
                                    sSelfSetting = true;
                                    Settings.System.putInt(sCtx.getContentResolver(), "show_touches", 0);
                                    sSelfSetting = false;
                                    log("已压掉系统白点(show_touches)");
                                }
                            } catch (Throwable ignored) {
                                sSelfSetting = false;
                            }
                        }
                    });
            sGuardInstalled = true;
            log("show_touches 守护已安装");
        } catch (Throwable t) {
            log("守护安装失败 " + t);
        }
    }

    // ==================== 触摸状态 ====================

    static class Spot {
        float x, y;
        float alpha = 1f;
        boolean fading = false;
    }

    private static void feed(MotionEvent ev) {
        if (ev == null) return;
        try {
            Config cfg = currentConfig();
            if (!cfg.enabled) return;
            int action = ev.getActionMasked();
            switch (action) {
                case MotionEvent.ACTION_DOWN:
                case MotionEvent.ACTION_POINTER_DOWN:
                case MotionEvent.ACTION_MOVE: {
                    for (int i = 0; i < ev.getPointerCount(); i++) {
                        int id = ev.getPointerId(i);
                        Spot s = sSpots.get(id);
                        if (s == null) {
                            s = new Spot();
                            sSpots.put(id, s);
                        }
                        s.x = ev.getX(i);
                        s.y = ev.getY(i);
                        s.alpha = 1f;
                        s.fading = false;
                    }
                    sEventCount++;
                    if (sEventCount == 1 || sEventCount % 200 == 0) {
                        log("触摸事件 #" + sEventCount + " 点数=" + sSpots.size());
                    }
                    break;
                }
                case MotionEvent.ACTION_POINTER_UP: {
                    int id = ev.getPointerId(ev.getActionIndex());
                    Spot s = sSpots.get(id);
                    if (s != null) s.fading = true;
                    break;
                }
                case MotionEvent.ACTION_UP: {
                    for (Spot s : sSpots.values()) s.fading = true;
                    break;
                }
                case MotionEvent.ACTION_CANCEL: {
                    sSpots.clear();
                    break;
                }
                default:
                    break;
            }
            startTicker();
        } catch (Throwable t) {
            log("feed error " + t);
        }
    }

    private static void startTicker() {
        if (sTicking) return;
        sTicking = true;
        sH.post(TICK);
    }

    private static final Runnable TICK = new Runnable() {
        @Override
        public void run() {
            try {
                boolean alive = false;
                long now = SystemClock.uptimeMillis();
                Iterator<Map.Entry<Integer, Spot>> it = sSpots.entrySet().iterator();
                while (it.hasNext()) {
                    Spot s = it.next().getValue();
                    if (s.fading) {
                        s.alpha -= 0.16f;
                        if (s.alpha <= 0f) {
                            it.remove();
                            continue;
                        }
                    }
                    alive = true;
                }
                invalidate();
                if (alive) {
                    sH.postDelayed(this, 16);
                } else {
                    sTicking = false;
                }
            } catch (Throwable t) {
                sTicking = false;
            }
        }
    };

    private static void invalidate() {
        Object v = sViewObj;
        if (v instanceof View) {
            try {
                ((View) v).postInvalidate();
            } catch (Throwable ignored) {}
        }
    }

    // ==================== 绘制 ====================

    private static void drawOverlay(Canvas canvas) {
        if (canvas == null) return;
        Config cfg = currentConfig();
        if (!cfg.enabled) return;
        Bitmap bmp = getDrawBitmap(cfg);
        if (bmp == null) return;

        float w = bmp.getWidth();
        float h = bmp.getHeight();
        float dx = (cfg.offx / 100f) * (w / 2f);
        float dy = (cfg.offy / 100f) * (h / 2f);

        for (Spot s : sSpots.values()) {
            sPaint.setAlpha((int) (255f * Math.max(0f, Math.min(1f, s.alpha))));
            canvas.drawBitmap(bmp, s.x - w / 2f + dx, s.y - h / 2f + dy, sPaint);
        }
    }

    private static Bitmap getDrawBitmap(Config cfg) {
        String fp = cfg.fingerprint();
        if (sDrawBitmap != null && fp.equals(sBmpFingerprint)) return sDrawBitmap;
        try {
            Bitmap src = null;
            if (cfg.iconB64 != null && !cfg.iconB64.isEmpty()) {
                byte[] bytes = android.util.Base64.decode(cfg.iconB64, android.util.Base64.NO_WRAP);
                src = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
            }
            if (src == null) {
                if (moduleBitmap == null && modulePath != null) {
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
            int w = Math.max(8, Math.min(1024, Math.round(src.getWidth() * scale)));
            int h = Math.max(8, Math.min(1024, Math.round(src.getHeight() * scale)));
            Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(out);
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
            p.setAlpha(Math.round(255 * Math.max(20, Math.min(100, cfg.alpha)) / 100f));
            c.drawBitmap(src, null, new android.graphics.RectF(0, 0, w, h), p);

            sDrawBitmap = out;
            sBmpFingerprint = fp;
            log("绘制图标 " + w + "x" + h + " scale=" + cfg.scale + " alpha=" + cfg.alpha
                    + (cfg.iconB64.isEmpty() ? " 内置" : " 自定义"));
            return out;
        } catch (Throwable t) {
            log("构建绘制图标失败 " + t);
            return null;
        }
    }

    /** 兼容：如果系统仍走 PointerIcon 路径，给它一个同样的小手 */
    private static PointerIcon buildIcon(Config cfg) {
        String fp = cfg.fingerprint();
        if (cachedIcon != null && fp.equals(cachedFingerprint)) return cachedIcon;
        try {
            Bitmap bmp = getDrawBitmap(cfg);
            if (bmp == null) return null;
            float fx = bmp.getWidth() / 2f + (cfg.offx / 100f) * (bmp.getWidth() / 2f);
            float fy = bmp.getHeight() / 2f + (cfg.offy / 100f) * (bmp.getHeight() / 2f);
            cachedIcon = PointerIcon.create(bmp, fx, fy);
            cachedFingerprint = fp;
            return cachedIcon;
        } catch (Throwable t) {
            return null;
        }
    }
}
