package com.example.touchpointer;

import android.content.Context;
import android.content.res.XModuleResources;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.drawable.Drawable;
import android.view.PointerIcon;

import de.robv.android.xposed.IXposedHookZygoteInit;
import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XSharedPreferences;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 触摸点替换模块 v3：
 *  - hook PointerIcon.getLoadedSystemIcon，把系统"显示触摸操作"的白点换成自定义图标
 *  - 设置 App 写 SharedPreferences，模块通过 XSharedPreferences 读取
 *  - 支持：启用开关 / 大小 / 透明度 / 触点位置校准 / 自定义图标
 *
 * 作用域：系统框架 (android)
 */
public class HookEntry implements IXposedHookZygoteInit, IXposedHookLoadPackage {

    private static final String TAG = "TouchPointer";
    private static final String PREFS_NAME = "touchpointer_prefs";
    private static String modulePath;
    private static Bitmap moduleBitmap; // 内置小手（懒加载）

    // 图标缓存：配置指纹变化时才重建，避免频繁解码
    private static PointerIcon cachedIcon;
    private static String cachedFingerprint = null;

    @Override
    public void initZygote(StartupParam startupParam) throws Throwable {
        modulePath = startupParam.modulePath;
        try {
            // 老系统兜底：替换系统 drawable 资源（新系统走 PointerIcon hook，用不到这里）
            XModuleResources modRes = XModuleResources.createInstance(modulePath, null);
            final Drawable hand = modRes.getDrawable(R.drawable.pointer);
            android.content.res.XResources.setSystemWideReplacement(
                    "android", "drawable", "pointer_spot_touch",
                    new android.content.res.XResources.DrawableLoader() {
                        @Override
                        public Drawable newDrawable(android.content.res.XResources res, int id) {
                            return hand.getConstantState().newDrawable();
                        }
                    }
            );
            XposedBridge.log(TAG + ": [v3] initZygote OK");
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": [v3] initZygote warn - " + t);
        }
    }

    private static XSharedPreferences openPrefs() {
        try {
            XSharedPreferences prefs = new XSharedPreferences("com.example.touchpointer", PREFS_NAME);
            prefs.makeWorldReadable();
            prefs.reload();
            return prefs;
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": [v3] prefs open failed - " + t);
            return null;
        }
    }

    private static boolean prefsEnabled(XSharedPreferences prefs) {
        return prefs == null || prefs.getBoolean("enabled", true); // 读不到配置时默认启用
    }

    @Override
    public void handleLoadPackage(final XC_LoadPackage.LoadPackageParam lpparam) throws Throwable {
        if (!"android".equals(lpparam.packageName)) return;
        try {
            final int typeSpotTouch = XposedHelpers.getStaticIntField(PointerIcon.class, "TYPE_SPOT_TOUCH");

            XC_MethodHook hook = new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        if (param.args.length < 2 || (int) param.args[1] != typeSpotTouch) return;
                        XSharedPreferences prefs = openPrefs();
                        if (!prefsEnabled(prefs)) return; // 关闭时保留系统白点
                        PointerIcon icon = buildIcon(prefs);
                        if (icon != null) param.setResult(icon);
                    } catch (Throwable ignored) {}
                }
            };

            // 主路径：Android 14+ 的图标缓存在 InputManagerService 的 PointerIconCache 里，
            // 缓存命中后不再调用 PointerIcon.getLoadedSystemIcon。hook 它的 native 回调
            // getLoadedPointerIcon(displayId, type)，每次系统请求图标都按最新设置返回 → 免重启生效
            try {
                Class<?> ims = XposedHelpers.findClass(
                        "com.android.server.input.InputManagerService", lpparam.classLoader);
                XposedHelpers.findAndHookMethod(ims, "getLoadedPointerIcon",
                        int.class, int.class, new XC_MethodHook() {
                            @Override
                            protected void afterHookedMethod(MethodHookParam param) {
                                try {
                                    if (param.args.length < 2 || (int) param.args[1] != typeSpotTouch) return;
                                    XSharedPreferences prefs = openPrefs();
                                    if (!prefsEnabled(prefs)) return; // 关闭时保留系统白点
                                    PointerIcon icon = buildIcon(prefs);
                                    if (icon != null) param.setResult(icon);
                                } catch (Throwable ignored) {}
                            }
                        });
                XposedBridge.log(TAG + ": [v3] InputManagerService.getLoadedPointerIcon hooked");
            } catch (Throwable t) {
                XposedBridge.log(TAG + ": [v3] IMS hook failed - " + t);
            }

            // 兜底路径：老系统没有 PointerIconCache，直接 hook PointerIcon 加载
            try {
                XposedHelpers.findAndHookMethod(PointerIcon.class, "getLoadedSystemIcon",
                        Context.class, int.class, boolean.class, float.class, hook);
            } catch (Throwable e) {
                XposedHelpers.findAndHookMethod(PointerIcon.class, "getLoadedSystemIcon",
                        Context.class, int.class, boolean.class, hook);
            }
            XposedBridge.log(TAG + ": [v3] PointerIcon hooked");
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": [v3] hook failed - " + t);
        }
    }

    /** 按当前配置构建图标（带缓存，配置变了才重建） */
    private static PointerIcon buildIcon(XSharedPreferences prefs) {
        int scalePct = prefs != null ? prefs.getInt("scale_pct", 100) : 100;
        int alphaPct = prefs != null ? prefs.getInt("alpha_pct", 100) : 100;
        int offX = prefs != null ? prefs.getInt("offset_x", 0) : 0;
        int offY = prefs != null ? prefs.getInt("offset_y", 0) : 0;
        String iconB64 = prefs != null ? prefs.getString("icon_b64", "") : "";

        String fingerprint = String.valueOf(iconB64.hashCode()) + "|" + scalePct + "|" + alphaPct + "|" + offX + "|" + offY;
        if (cachedIcon != null && fingerprint.equals(cachedFingerprint)) return cachedIcon;

        try {
            Bitmap src = null;
            if (!iconB64.isEmpty()) {
                byte[] bytes = android.util.Base64.decode(iconB64, android.util.Base64.NO_WRAP);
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

            // 缩放（50%..300%）
            float scale = scalePct / 100f;
            int w = Math.max(8, Math.min(512, Math.round(src.getWidth() * scale)));
            int h = Math.max(8, Math.min(512, Math.round(src.getHeight() * scale)));
            Bitmap out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(out);
            Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
            paint.setAlpha(Math.round(255 * Math.max(20, Math.min(100, alphaPct)) / 100f));
            c.drawBitmap(src, null, new android.graphics.RectF(0, 0, w, h), paint);

            // 触点位置 = 中心 + 校准偏移（偏移单位为图标半宽/半高的百分比）
            float fx = w / 2f + (offX / 100f) * (w / 2f);
            float fy = h / 2f + (offY / 100f) * (h / 2f);
            fx = Math.max(0, Math.min(w, fx));
            fy = Math.max(0, Math.min(h, fy));

            cachedIcon = PointerIcon.create(out, fx, fy);
            cachedFingerprint = fingerprint;
            XposedBridge.log(TAG + ": [v3] icon rebuilt " + w + "x" + h + " hot=" + fx + "," + fy);
            return cachedIcon;
        } catch (Throwable t) {
            XposedBridge.log(TAG + ": [v3] icon build failed - " + t);
            return null;
        }
    }
}
