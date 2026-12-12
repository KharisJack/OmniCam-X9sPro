package com.x9s.x10port;

import android.content.Context;
import android.os.Bundle;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

import io.github.libxposed.api.XposedInterface;

/**
 * Pure-Java OmniCam-Opus Gallery features ported to OppoGallery2 (ColorOS 17):
 *  1. WatermarkSeriesUnlock: unlock Hasselblad, LUMO, Master, and Ricoh GR series for all photos.
 *  2. OliveExportLimit: extend Live Photo / video export duration limit to 60s.
 *  3. SortSize: support sorting albums by file size.
 *  4. ColorPaletteMode: enable Color Palette editing in Gallery photo editor.
 */
final class OpusGalleryHooks {

    private static final String TAG = "OpusGal: ";
    private static final Set<String> UNLOCK_WM_FEATURES = new HashSet<String>(Arrays.asList(
            "feature_is_support_hasselblad_watermark",
            "feature_is_support_hasselblad_style_default",
            "feature_is_support_lumo_watermark",
            "feature_is_support_realme_gr_watermark",
            "feature_is_support_gr_watermark",
            "feature_is_support_master_watermark",
            "feature_is_support_camera_watermark",
            "feature_is_support_personalized_watermark",
            "feature_is_support_film_watermark"
    ));

    private static volatile Bundle sCfg;
    private static volatile long sCfgLoadedAt;

    private OpusGalleryHooks() { }

    static void install(final MainEntry m, final ClassLoader cl, final String moduleApkPath) {
        final SymbolTable sym = SymbolTable.load(moduleApkPath, "gallery", cl);
        refreshCfg();

        safe("WatermarkSeriesUnlock", new Runnable() {
            @Override public void run() { installWatermarkSeriesUnlock(m, sym); }
        });
        safe("OliveExportLimit", new Runnable() {
            @Override public void run() { installOliveExportLimit(m, sym); }
        });
        safe("SortSize", new Runnable() {
            @Override public void run() { installSortSize(m, sym); }
        });
        safe("ColorPaletteMode", new Runnable() {
            @Override public void run() { installColorPaletteMode(m, sym); }
        });
        log("OpusGalleryHooks installed");
    }

    private static void safe(String name, Runnable r) {
        try {
            r.run();
        } catch (Throwable t) {
            log(name + " failed: " + t);
        }
    }

    private static void log(String s) {
        GalleryHooks.log(TAG + s);
    }

    private static Bundle refreshCfg() {
        long now = System.currentTimeMillis();
        Bundle cached = sCfg;
        if (cached != null && now - sCfgLoadedAt < 800L) {
            return cached;
        }
        try {
            Context app = currentApp();
            if (app != null) {
                Bundle b = app.getContentResolver().call(
                        ConfigProvider.URI, ConfigProvider.METHOD_GET_ALL, null, null);
                if (b != null) {
                    sCfg = b;
                    sCfgLoadedAt = now;
                    return b;
                }
            }
        } catch (Throwable ignored) { }
        return cached;
    }

    private static boolean cfgBool(String key, boolean def) {
        Bundle b = refreshCfg();
        return b == null ? def : b.getBoolean(key, def);
    }

    private static Context currentApp() {
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Method m = at.getDeclaredMethod("currentApplication");
            m.setAccessible(true);
            return (Context) m.invoke(null);
        } catch (Throwable t) {
            return null;
        }
    }

    // ---- 1. Watermark Series Unlock (Hasselblad / LUMO / Master / Ricoh GR) ----

    private static void installWatermarkSeriesUnlock(final MainEntry m, final SymbolTable sym) {
        int hooked = 0;
        if (sym.has("Config.getBoolean")) {
            m.hookMethod(sym.method("Config.getBoolean"), new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object a0 = chain.getArg(0);
                    if (a0 instanceof String
                            && UNLOCK_WM_FEATURES.contains((String) a0)
                            && cfgBool("opus_gal_wm_unlock", true)) {
                        return Boolean.TRUE;
                    }
                    return chain.proceed();
                }
            });
            hooked++;
        }
        if (sym.has("Brand.isRealme")) {
            m.hookMethod(sym.method("Brand.isRealme"), new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    if (cfgBool("opus_gal_wm_unlock", true)) {
                        return Boolean.TRUE;
                    }
                    return chain.proceed();
                }
            });
            hooked++;
        }
        if (sym.has("CameraInfo.doubleSelect")) {
            m.hookMethod(sym.method("CameraInfo.doubleSelect"), new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    if (cfgBool("opus_gal_wm_unlock", true)) {
                        return Boolean.TRUE;
                    }
                    return chain.proceed();
                }
            });
            hooked++;
        }
        log("WatermarkSeriesUnlock installed hooks=" + hooked);
    }

    // ---- 2. Live Photo / Video Export Duration Unlock (60s) ----

    private static void installOliveExportLimit(final MainEntry m, final SymbolTable sym) {
        if (!sym.has("OliveExportLimit.maxMs")) {
            log("OliveExportLimit: symbol missing");
            return;
        }
        m.hookMethod(sym.method("OliveExportLimit.maxMs"), new XposedInterface.Hooker() {
            @Override
            public Object intercept(XposedInterface.Chain chain) throws Throwable {
                if (cfgBool("opus_gal_olive_limit", true)) {
                    return Long.valueOf(60000L);
                }
                return chain.proceed();
            }
        });
        log("OliveExportLimit installed (60000ms)");
    }

    // ---- 3. Sort by File Size ----

    private static void installSortSize(final MainEntry m, final SymbolTable sym) {
        if (!sym.has("SortSize.clause")) {
            log("SortSize: symbol missing");
            return;
        }
        m.hookMethod(sym.method("SortSize.clause"), new XposedInterface.Hooker() {
            @Override
            public Object intercept(XposedInterface.Chain chain) throws Throwable {
                if (cfgBool("opus_gal_sort_size", true)) {
                    Object res = chain.proceed();
                    if (res instanceof String && !((String) res).isEmpty()) {
                        return res;
                    }
                    boolean asc = false;
                    Object a1 = chain.getArg(1);
                    if (a1 instanceof Boolean) asc = ((Boolean) a1).booleanValue();
                    return asc ? "_size ASC" : "_size DESC";
                }
                return chain.proceed();
            }
        });
        log("SortSize installed");
    }

    // ---- 4. Gallery Color Palette Mode ----

    private static void installColorPaletteMode(final MainEntry m, final SymbolTable sym) {
        if (!sym.has("ColorPaletteMode")) {
            log("ColorPaletteMode: symbol missing");
            return;
        }
        m.hookMethod(sym.method("ColorPaletteMode"), new XposedInterface.Hooker() {
            @Override
            public Object intercept(XposedInterface.Chain chain) throws Throwable {
                if (cfgBool("opus_gal_palette", true)) {
                    return Boolean.TRUE;
                }
                return chain.proceed();
            }
        });
        log("ColorPaletteMode installed");
    }
}
