package com.x9s.x10port;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.media.SoundPool;
import android.os.Bundle;
import android.text.TextUtils;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import io.github.libxposed.api.XposedInterface;

/**
 * Pure-Java OmniCam-Opus features ported to OplusCamera 7.006.420 (Find X9s Pro).
 * Every feature is individually toggleable via ConfigProvider (zero-root IPC) and
 * wrapped in try/catch so a single hook failure cannot impact other features.
 */
final class OpusCameraHooks {

    private static final String TAG = "OpusCam: ";
    private static final String PEAKING_MODE = "focusPeaking";
    private static final String PRO_AUTO_KEY = "key_master_mode_auto_option";
    private static final String RETRO_CAMERA = "retroCamera";
    private static final String CAMERA_CLS = "com.oplus.camera.Camera";
    private static final String CAMERA_IMAGE_CLS = "com.oplus.camera.component.CameraImageActivity";
    private static final String WATERMARK_PARAM_CLS =
            "com.oplus.ocs.camera.ipuapi.process.watermark.entity.WatermarkProcessParameter";
    private static final String EXIF_CLS = "com.oplus.exif.OplusExifInterface";
    private static final String DATA_MANAGER_CLS = "com.oplus.camera.data.DataManager";
    private static final int QUICK_LAUNCH_MAGIC = 9000;
    private static final Set<String> COMMON_SHUTTERS = new HashSet<String>(Arrays.asList(
            "camera_shutter", "camera_shutter_v1", "camera_moon_shutter", "camera_moon_shutter_low_loudness"));

    private static volatile Object sProAutoKey;
    private static volatile Object sModeKey;
    private static volatile String sCurrentMode;
    private static volatile String sSessionLaunchMode;
    private static volatile Object sRememberedMode;
    private static volatile Object sDataManagerInstance;
    private static volatile Method sDmGetOr;
    private static volatile Method sDmPut;

    // Cached config values (refreshed on demand)
    private static volatile Bundle sCfg;
    private static volatile long sCfgLoadedAt;

    private OpusCameraHooks() { }

    static void installCamera(final MainEntry m, final ClassLoader cl, final String moduleApkPath) {
        final SymbolTable sym = SymbolTable.load(moduleApkPath, "camera", cl);
        refreshCfg();

        safe("ProFocusPeaking", new Runnable() {
            @Override public void run() { installProFocusPeaking(m, cl, sym); }
        });
        safe("SeamlessBlurGuard", new Runnable() {
            @Override public void run() { installSeamlessBlurGuard(m, sym); }
        });
        safe("ModeStateSplit", new Runnable() {
            @Override public void run() { installModeStateSplit(m, cl, sym); }
        });
        safe("KeyLaunchMode", new Runnable() {
            @Override public void run() {
                try { installKeyLaunchMode(m, cl, sym); } catch (Throwable t) { log("KeyLaunchMode failed: " + t); }
            }
        });
        safe("ModelSpoof", new Runnable() {
            @Override public void run() { installModelSpoof(m, cl, sym); }
        });
        safe("VideoWatermarkGuard", new Runnable() {
            @Override public void run() { installVideoWatermarkGuard(m, sym); }
        });
        safe("ShutterSoundChoice", new Runnable() {
            @Override public void run() { installShutterSoundChoice(m, moduleApkPath); }
        });
        safe("VideoFilterHighSpec", new Runnable() {
            @Override public void run() { installVideoFilterHighSpec(m, sym); }
        });
        safe("HighPixelEffects", new Runnable() {
            @Override public void run() { installHighPixelEffects(m, sym); }
        });
        safe("XpanLivePhoto", new Runnable() {
            @Override public void run() { installXpanLivePhoto(m, sym); }
        });
        safe("ProParamsSplit", new Runnable() {
            @Override public void run() { installProParamsSplit(m, cl, sym); }
        });
        safe("ShutterCount", new Runnable() {
            @Override public void run() { installShutterCount(m, cl); }
        });
        log("OpusCameraHooks installed");
    }

    private static void safe(String name, Runnable r) {
        try {
            r.run();
        } catch (Throwable t) {
            log(name + " failed: " + t);
        }
    }

    private static void log(String s) {
        HookLog.log(TAG + s);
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

    private static String cfgStr(String key, String def) {
        Bundle b = refreshCfg();
        if (b == null) return def;
        String v = b.getString(key, def);
        return v == null ? def : v;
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

    // ---- DataManager reflection helpers ----

    private static Object dataManager(ClassLoader cl, SymbolTable sym) throws Throwable {
        Object inst = sDataManagerInstance;
        if (inst != null) return inst;
        Class<?> dmCls = Class.forName(DATA_MANAGER_CLS, false, cl);
        Method getInst = dmCls.getDeclaredMethod("getInstance");
        getInst.setAccessible(true);
        inst = getInst.invoke(null);
        sDataManagerInstance = inst;
        sDmGetOr = sym.method("DataManager.getOr");
        sDmPut = sym.method("DataManager.put");
        return inst;
    }

    private static Object dmGet(SymbolTable sym, ClassLoader cl, Object key, Object def) throws Throwable {
        Object dm = dataManager(cl, sym);
        return sDmGetOr.invoke(dm, key, def);
    }

    private static void dmPut(SymbolTable sym, ClassLoader cl, Object key, Object val) throws Throwable {
        Object dm = dataManager(cl, sym);
        sDmPut.invoke(dm, key, val);
    }

    private static Object findKeyInHolder(SymbolTable sym, String holderSym, String prefName) throws Throwable {
        for (Object obj : sym.all(holderSym)) {
            if (!(obj instanceof Class<?>)) continue;
            Class<?> c = (Class<?>) obj;
            for (Field f : c.getDeclaredFields()) {
                f.setAccessible(true);
                Object v;
                try { v = f.get(null); } catch (Throwable ignored) { continue; }
                if (v != null && hasStringField(v, prefName)) return v;
            }
        }
        throw new IllegalStateException("DataKey not found: " + prefName);
    }

    private static boolean hasStringField(Object obj, String target) {
        Class<?> c = obj.getClass();
        while (c != null && c != Object.class) {
            for (Field f : c.getDeclaredFields()) {
                if (f.getType() != String.class) continue;
                f.setAccessible(true);
                try {
                    if (target.equals(f.get(obj))) return true;
                } catch (Throwable ignored) { }
            }
            c = c.getSuperclass();
        }
        return false;
    }

    // ---- 1. Pro Focus Peaking with AF ----

    private static void installProFocusPeaking(final MainEntry m, final ClassLoader cl, final SymbolTable sym) {
        if (!sym.has("ProMode.peakingDrawn") || !sym.has("PhotoMode.peakingMode")) {
            log("ProFocusPeaking: symbols missing");
            return;
        }
        final Method peakingMode = sym.method("PhotoMode.peakingMode");
        m.hook(sym.method("ProMode.peakingDrawn")).intercept(new XposedInterface.Hooker() {
            @Override
            public Object intercept(XposedInterface.Chain chain) throws Throwable {
                Object res = chain.proceed();
                if (Boolean.TRUE.equals(res) || !cfgBool("opus_pro_peaking_af", true)) return res;
                try {
                    Object mode = peakingMode.invoke(chain.getThisObject());
                    if (!PEAKING_MODE.equals(mode)) return res;
                    if (sProAutoKey == null) sProAutoKey = findKeyInHolder(sym, "Keys.proAuto", PRO_AUTO_KEY);
                    if (!Boolean.FALSE.equals(dmGet(sym, cl, sProAutoKey, Boolean.TRUE))) return res;
                    return Boolean.TRUE;
                } catch (Throwable t) {
                    return res;
                }
            }
        });
        log("ProFocusPeaking installed");
    }

    // ---- 2. Seamless Blur Guard (front POP thumbnail crash fix) ----

    private static void installSeamlessBlurGuard(final MainEntry m, final SymbolTable sym) {
        if (!sym.has("BitmapUtil.cropCenterByScale")) {
            log("SeamlessBlurGuard: symbol missing");
            return;
        }
        m.hook(sym.method("BitmapUtil.cropCenterByScale")).intercept(new XposedInterface.Hooker() {
            @Override
            public Object intercept(XposedInterface.Chain chain) throws Throwable {
                Object res = chain.proceed();
                if (res != null || !cfgBool("opus_seamless_guard", true)) return res;
                Object a0 = chain.getArg(0);
                if (a0 instanceof Bitmap) {
                    log("SeamlessBlurGuard: crop returned null, keeping uncropped bitmap");
                    return a0;
                }
                return null;
            }
        });
        log("SeamlessBlurGuard installed");
    }

    // ---- 3. Mode State Split (per-mode Flash / Live Photo / Pro Gear) ----

    private static final class ModeStateEntry {
        final String name;
        final String setting;
        final String pref;
        final String factory;
        final String prefix;
        final boolean skipRetro;
        final boolean isBool;
        Object sharedKey;
        final Map<String, Object> modeKeys = new HashMap<String, Object>();

        ModeStateEntry(String name, String setting, String pref, String factory, String prefix,
                       boolean skipRetro, boolean isBool) {
            this.name = name;
            this.setting = setting;
            this.pref = pref;
            this.factory = factory;
            this.prefix = prefix;
            this.skipRetro = skipRetro;
            this.isBool = isBool;
        }
    }

    private static void installModeStateSplit(final MainEntry m, final ClassLoader cl, final SymbolTable sym) {
        if (!sym.has("ModeSwitch.switch") || !sym.has("DataKeys.cameraPrefs") || !sym.has("DataKeys.prefs")) {
            log("ModeStateSplit: symbols missing");
            return;
        }
        final ModeStateEntry[] entries = new ModeStateEntry[] {
                new ModeStateEntry("flash", "opus_mode_state_split", "pref_camera_flashmode_key",
                        "DataKeys.cameraPrefs", "pref_camera_flashmode_key_x9s_", false, false),
                new ModeStateEntry("live", "opus_mode_state_split", "pref_live_photo_key",
                        "DataKeys.prefs", "pref_live_photo_key_x9s_", true, false),
                new ModeStateEntry("proGear", null, PRO_AUTO_KEY,
                        "DataKeys.cameraPrefs", "key_master_mode_auto_option_x9s_", false, true)
        };

        m.hook(sym.method("ModeSwitch.switch")).intercept(new XposedInterface.Hooker() {
            @Override
            public Object intercept(XposedInterface.Chain chain) throws Throwable {
                String from = (String) chain.getArg(0);
                String to = (String) chain.getArg(1);
                if (!TextUtils.isEmpty(from) && !TextUtils.isEmpty(to) && !from.equals(to)) {
                    sCurrentMode = to;
                    for (ModeStateEntry e : entries) {
                        if (e.setting != null && !cfgBool(e.setting, true)) continue;
                        if (e.skipRetro && (RETRO_CAMERA.equals(from) || RETRO_CAMERA.equals(to))) continue;
                        try {
                            if (e.sharedKey == null) e.sharedKey = resolveModeStateKey(sym, e);
                            Object cur = dmGet(sym, cl, e.sharedKey, e.isBool ? (Object) Boolean.TRUE : "");
                            if (!"".equals(cur)) {
                                dmPut(sym, cl, modeKey(sym, e, from), e.isBool ? cur.toString() : cur);
                            }
                            Object saved = dmGet(sym, cl, modeKey(sym, e, to), "");
                            if (!"".equals(saved)) {
                                dmPut(sym, cl, e.sharedKey,
                                        e.isBool ? (Object) Boolean.valueOf((String) saved) : saved);
                            }
                        } catch (Throwable t) {
                            log("ModeStateSplit swap failed " + e.name + ": " + t);
                        }
                    }
                }
                return chain.proceed();
            }
        });

        if (sym.has("LivePhoto.autoOn")) {
            final ModeStateEntry liveEntry = entries[1];
            m.hook(sym.method("LivePhoto.autoOn")).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    String mode = sCurrentMode;
                    if (mode != null && !RETRO_CAMERA.equals(mode) && cfgBool("opus_mode_state_split", true)) {
                        try {
                            if (liveEntry.sharedKey == null) liveEntry.sharedKey = resolveModeStateKey(sym, liveEntry);
                            Object now = dmGet(sym, cl, liveEntry.sharedKey, "");
                            Object saved = dmGet(sym, cl, modeKey(sym, liveEntry, mode), "");
                            if ("off".equals(now) && "off".equals(saved)) {
                                return Boolean.FALSE;
                            }
                        } catch (Throwable ignored) { }
                    }
                    return chain.proceed();
                }
            });
        }
        log("ModeStateSplit installed");
    }

    private static Object resolveModeStateKey(SymbolTable sym, ModeStateEntry e) throws Throwable {
        if ("proGear".equals(e.name)) return findKeyInHolder(sym, "Keys.proAuto", e.pref);
        if ("flash".equals(e.name)) return findKeyInHolder(sym, "Keys.flash", e.pref);
        for (Field f : sym.<Field>all("ModeSwitch.keys")) {
            Object k = f.get(null);
            if (k != null && hasStringField(k, e.pref)) return k;
        }
        throw new IllegalStateException("ModeState key not found: " + e.pref);
    }

    private static Object modeKey(SymbolTable sym, ModeStateEntry e, String mode) throws Throwable {
        synchronized (e.modeKeys) {
            Object k = e.modeKeys.get(mode);
            if (k == null) {
                k = sym.call(e.factory, null, String.class, e.prefix + mode);
                e.modeKeys.put(mode, k);
            }
            return k;
        }
    }

    // ---- 4. Quick Launch Key Mode ----

    private static void installKeyLaunchMode(final MainEntry m, final ClassLoader cl, final SymbolTable sym) throws Throwable {
        if (!sym.has("CameraEntry.parseIntentExtraInfo") || !sym.has("CameraInfoCursor.modeName")) {
            log("KeyLaunchMode: symbols missing");
            return;
        }
        final Class<?> camCls = Class.forName(CAMERA_CLS, false, cl);
        final Class<?> imgCls;
        Class<?> tmp = null;
        try { tmp = Class.forName(CAMERA_IMAGE_CLS, false, cl); } catch (Throwable ignored) { }
        imgCls = tmp;

        XposedInterface.Hooker markActivity = new XposedInterface.Hooker() {
            @Override
            public Object intercept(XposedInterface.Chain chain) throws Throwable {
                Object target = chain.getThisObject();
                if (camCls.isInstance(target) || (imgCls != null && imgCls.isInstance(target))) {
                    Object a0 = chain.getArg(0);
                    Intent intent = a0 instanceof Intent ? (Intent) a0 : ((Activity) target).getIntent();
                    markQuickLaunch(sym, cl, intent);
                }
                return chain.proceed();
            }
        };
        m.hook(Activity.class.getDeclaredMethod("onCreate", Bundle.class)).intercept(markActivity);
        m.hook(Activity.class.getDeclaredMethod("onNewIntent", Intent.class)).intercept(markActivity);

        m.hook(sym.method("CameraEntry.parseIntentExtraInfo")).intercept(new XposedInterface.Hooker() {
            @Override
            public Object intercept(XposedInterface.Chain chain) throws Throwable {
                Object a0 = chain.getArg(0);
                if (a0 instanceof Intent) markQuickLaunch(sym, cl, (Intent) a0);
                return chain.proceed();
            }
        });

        m.hook(Activity.class.getDeclaredMethod("onStop")).intercept(new XposedInterface.Hooker() {
            @Override
            public Object intercept(XposedInterface.Chain chain) throws Throwable {
                Object res = chain.proceed();
                if (sSessionLaunchMode != null && camCls.isInstance(chain.getThisObject())) {
                    try {
                        if (sModeKey == null) sModeKey = findKeyInHolder(sym, "Keys.cameraMode", "pref_camera_mode_key");
                        if (sSessionLaunchMode.equals(dmGet(sym, cl, sModeKey, ""))) {
                            dmPut(sym, cl, sModeKey, sRememberedMode);
                        }
                    } catch (Throwable ignored) { }
                    sSessionLaunchMode = null;
                    sRememberedMode = null;
                }
                return res;
            }
        });

        m.hook(sym.method("CameraInfoCursor.modeName")).intercept(new XposedInterface.Hooker() {
            @Override
            public Object intercept(XposedInterface.Chain chain) throws Throwable {
                Object a0 = chain.getArg(0);
                if (a0 instanceof Integer && ((Integer) a0).intValue() == QUICK_LAUNCH_MAGIC) {
                    String mode = cfgStr("opus_quick_launch_mode", "stock");
                    if (!"stock".equals(mode) && !mode.isEmpty()) {
                        log("KeyLaunchMode opens " + mode);
                        return mode;
                    }
                }
                return chain.proceed();
            }
        });
        log("KeyLaunchMode installed");
    }

    private static void markQuickLaunch(SymbolTable sym, ClassLoader cl, Intent intent) {
        if (intent == null) return;
        String mode = cfgStr("opus_quick_launch_mode", "stock");
        if ("stock".equals(mode) || mode.isEmpty()) return;
        boolean fromKey = intent.getBooleanExtra("android_spruce_key_launch_type", false);
        if (!fromKey) {
            String lt = intent.getStringExtra("android_camera_launch_type");
            fromKey = "spruce_double_tap_launch_from_framework".equals(lt)
                    || "android_spruce_key_launch_type".equals(lt);
        }
        if (!fromKey) return;
        intent.putExtra("mode", QUICK_LAUNCH_MAGIC);
        if (sSessionLaunchMode == null) {
            try {
                if (sModeKey == null) sModeKey = findKeyInHolder(sym, "Keys.cameraMode", "pref_camera_mode_key");
                sRememberedMode = dmGet(sym, cl, sModeKey, "common");
                sSessionLaunchMode = mode;
            } catch (Throwable ignored) { }
        }
    }

    // ---- 5. Custom Watermark Model Spoof ----

    private static void installModelSpoof(final MainEntry m, final ClassLoader cl, final SymbolTable sym) {
        try {
            Class<?> paramCls = Class.forName(WATERMARK_PARAM_CLS, false, cl);
            Method covert = paramCls.getDeclaredMethod("covertToWatermarkYuvInfo", Context.class, boolean.class);
            final Field fMarket = paramCls.getDeclaredField("mMarketName");
            final Field fEnMarket = paramCls.getDeclaredField("mEnMarketName");
            fMarket.setAccessible(true);
            fEnMarket.setAccessible(true);
            m.hook(covert).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    String name = cfgStr("opus_model_spoof", "").trim();
                    if (!name.isEmpty()) {
                        Object self = chain.getThisObject();
                        fMarket.set(self, name);
                        fEnMarket.set(self, name);
                    }
                    return chain.proceed();
                }
            });
        } catch (Throwable t) {
            log("ModelSpoof watermark param skip: " + t);
        }

        XposedInterface.Hooker marketHook = new XposedInterface.Hooker() {
            @Override
            public Object intercept(XposedInterface.Chain chain) throws Throwable {
                String name = cfgStr("opus_model_spoof", "").trim();
                if (!name.isEmpty()) return name;
                return chain.proceed();
            }
        };
        if (sym.has("MarketName.name")) m.hook(sym.method("MarketName.name")).intercept(marketHook);
        if (sym.has("MarketName.enName")) m.hook(sym.method("MarketName.enName")).intercept(marketHook);

        try {
            Class<?> exifCls = Class.forName(EXIF_CLS, false, cl);
            Field tagModelField = exifCls.getDeclaredField("TAG_MODEL");
            tagModelField.setAccessible(true);
            final int tagModel = tagModelField.getInt(null);
            Method buildTag = exifCls.getDeclaredMethod("buildTag", int.class, Object.class);
            m.hook(buildTag).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object a0 = chain.getArg(0);
                    if (a0 instanceof Integer && ((Integer) a0).intValue() == tagModel) {
                        String name = cfgStr("opus_model_spoof", "").trim();
                        if (!name.isEmpty()) {
                            return chain.proceed(new Object[] { a0, name });
                        }
                    }
                    return chain.proceed();
                }
            });
        } catch (Throwable t) {
            log("ModelSpoof exif skip: " + t);
        }
        log("ModelSpoof installed");
    }

    // ---- 6. Video Watermark Guard ----

    private static void installVideoWatermarkGuard(final MainEntry m, final SymbolTable sym) {
        if (!sym.has("WatermarkYuv.bundle")) {
            log("VideoWatermarkGuard: symbol missing");
            return;
        }
        m.hook(sym.method("WatermarkYuv.bundle")).intercept(new XposedInterface.Hooker() {
            @Override
            public Object intercept(XposedInterface.Chain chain) throws Throwable {
                Object res = chain.proceed();
                if (cfgBool("opus_video_wm_guard", true)
                        && res instanceof Bundle
                        && ((Bundle) res).getByteArray("buffer") == null) {
                    log("VideoWatermarkGuard: dropped null-buffer orientation bundle");
                    return null;
                }
                return res;
            }
        });
        log("VideoWatermarkGuard installed");
    }

    // ---- 7. Custom Shutter Sound Choice (stock / gr / xpan / silent) ----

    private static void installShutterSoundChoice(final MainEntry m, final String moduleApkPath) {
        try {
            Method load = SoundPool.class.getDeclaredMethod("load", Context.class, int.class, int.class);
            m.hook(load).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    String style = cfgStr("opus_shutter_sound", "stock");
                    if ("stock".equals(style)) return chain.proceed();
                    Context ctx = (Context) chain.getArg(0);
                    int resId = ((Integer) chain.getArg(1)).intValue();
                    int priority = ((Integer) chain.getArg(2)).intValue();
                    String name = resourceEntryName(ctx, resId);
                    if (!COMMON_SHUTTERS.contains(name)) return chain.proceed();
                    SoundPool pool = (SoundPool) chain.getThisObject();
                    if ("silent".equals(style)) {
                        return Integer.valueOf(0);
                    } else if ("xpan".equals(style)) {
                        int xpan = ctx.getResources().getIdentifier("camera_xpan_shutter_sound", "raw", ctx.getPackageName());
                        if (xpan != 0) return Integer.valueOf(pool.load(ctx, xpan, priority));
                    } else if ("gr".equals(style)) {
                        File f = extractModuleSound(ctx, moduleApkPath, "assets/gr_sounds/camera_gr_shutter.ogg", "x9s_gr_shutter.ogg");
                        if (f != null && f.exists()) {
                            return Integer.valueOf(pool.load(f.getPath(), priority));
                        }
                    }
                    return chain.proceed();
                }
            });
            log("ShutterSoundChoice installed");
        } catch (Throwable t) {
            log("ShutterSoundChoice failed: " + t);
        }
    }

    private static String resourceEntryName(Context ctx, int resId) {
        try {
            return ctx.getResources().getResourceEntryName(resId);
        } catch (Throwable t) {
            return "";
        }
    }

    private static File extractModuleSound(Context ctx, String apkPath, String entryName, String outName) {
        if (apkPath == null || apkPath.isEmpty()) return null;
        File out = new File(ctx.getCacheDir(), outName);
        if (out.exists() && out.length() > 0) return out;
        ZipFile zf = null;
        InputStream in = null;
        FileOutputStream fos = null;
        try {
            zf = new ZipFile(new File(apkPath));
            ZipEntry ze = zf.getEntry(entryName);
            if (ze == null) return null;
            in = zf.getInputStream(ze);
            fos = new FileOutputStream(out);
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) >= 0) {
                fos.write(buf, 0, n);
            }
            fos.flush();
            return out;
        } catch (Throwable t) {
            return null;
        } finally {
            try { if (fos != null) fos.close(); } catch (Throwable ignored) { }
            try { if (in != null) in.close(); } catch (Throwable ignored) { }
            try { if (zf != null) zf.close(); } catch (Throwable ignored) { }
        }
    }

    // ---- 8. Video Filter High Spec (4K / 60fps filters & beauty) ----

    private static void installVideoFilterHighSpec(final MainEntry m, final SymbolTable sym) {
        int hooked = 0;
        if (sym.has("VideoMode.beautyBlocked")) {
            m.hook(sym.method("VideoMode.beautyBlocked")).intercept(new XposedInterface.Hooker() {
                @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    if (cfgBool("opus_video_filter_4k60", true)) return Boolean.FALSE;
                    return chain.proceed();
                }
            });
            hooked++;
        }
        if (sym.has("VideoMode.beautyMenuAllowed")) {
            m.hook(sym.method("VideoMode.beautyMenuAllowed")).intercept(new XposedInterface.Hooker() {
                @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    if (cfgBool("opus_video_filter_4k60", true)) return Boolean.TRUE;
                    return chain.proceed();
                }
            });
            hooked++;
        }
        if (sym.has("VideoMode.isSupport60Fps")) {
            m.hook(sym.method("VideoMode.isSupport60Fps")).intercept(new XposedInterface.Hooker() {
                @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object res = chain.proceed();
                    if (!Boolean.TRUE.equals(res) && cfgBool("opus_video_filter_4k60", true)) {
                        return Boolean.TRUE;
                    }
                    return res;
                }
            });
            hooked++;
        }
        log("VideoFilterHighSpec installed hooks=" + hooked);
    }

    // ---- 9. High Pixel (哈苏超清) Filters ----

    private static void installHighPixelEffects(final MainEntry m, final SymbolTable sym) {
        if (!sym.has("HighPixelMode")) {
            log("HighPixelEffects: symbol missing");
            return;
        }
        Class<?> hpCls = sym.cls("HighPixelMode");
        int hooked = 0;
        for (Method mm : hpCls.getDeclaredMethods()) {
            if (!"getSupportFunction".equals(mm.getName())) continue;
            Class<?>[] pt = mm.getParameterTypes();
            if (pt.length == 1 && pt[0] == String.class) {
                mm.setAccessible(true);
                m.hook(mm).intercept(new XposedInterface.Hooker() {
                    @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        Object a0 = chain.getArg(0);
                        if (a0 instanceof String && cfgBool("opus_high_pixel_filters", true)) {
                            String k = (String) a0;
                            if ("pref_filter_menu".equals(k)
                                    || "pref_camera_filter_mode_key".equals(k)
                                    || "key_support_filter_menu".equals(k)
                                    || "pref_camera_color_palette_key".equals(k)) {
                                return Boolean.TRUE;
                            }
                        }
                        return chain.proceed();
                    }
                });
                hooked++;
            }
        }
        log("HighPixelEffects installed hooks=" + hooked);
    }

    // ---- 10. XPAN Live Photo ----

    private static void installXpanLivePhoto(final MainEntry m, final SymbolTable sym) {
        if (!sym.has("XpanMode")) {
            log("XpanLivePhoto: symbol missing");
            return;
        }
        Class<?> xpanCls = sym.cls("XpanMode");
        int hooked = 0;
        for (Method mm : xpanCls.getDeclaredMethods()) {
            if (!"getSupportFunction".equals(mm.getName())) continue;
            Class<?>[] pt = mm.getParameterTypes();
            if (pt.length == 1 && pt[0] == String.class) {
                mm.setAccessible(true);
                m.hook(mm).intercept(new XposedInterface.Hooker() {
                    @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        Object a0 = chain.getArg(0);
                        if (a0 instanceof String && cfgBool("opus_xpan_live_photo", true)) {
                            String k = (String) a0;
                            if ("pref_live_photo_key".equals(k) || "key_support_live_photo".equals(k)) {
                                return Boolean.TRUE;
                            }
                        }
                        return chain.proceed();
                    }
                });
                hooked++;
            }
        }
        log("XpanLivePhoto installed hooks=" + hooked);
    }

    // ---- 11. Pro Params Split (independent Master vs GR Pro-gear values) ----

    private static final String[] PRO_PARAM_KEYS = new String[] {
            "pref_professional_whitebalance_key",
            "pref_professional_iso_key",
            "pref_professional_exposure_time_key",
            "pref_professional_exposure_compensation_key",
            "pref_professional_focus_mode_key",
            "pref_professional_tone_key"
    };

    private static void installProParamsSplit(final MainEntry m, final ClassLoader cl, final SymbolTable sym) {
        if (!sym.has("ModeSwitch.switch") || !sym.has("DataKeys.prefs")) {
            log("ProParamsSplit: symbols missing");
            return;
        }
        final Map<String, Object> sharedKeys = new HashMap<String, Object>();
        m.hook(sym.method("ModeSwitch.switch")).intercept(new XposedInterface.Hooker() {
            @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                String from = (String) chain.getArg(0);
                String to = (String) chain.getArg(1);
                if (cfgBool("opus_pro_params_split", true)
                        && from != null && to != null && !from.equals(to)
                        && (isProMode(from) || isProMode(to))) {
                    try {
                        for (String k : PRO_PARAM_KEYS) {
                            Object sk = sharedKeys.get(k);
                            if (sk == null) {
                                sk = sym.call("DataKeys.prefs", null, String.class, k);
                                sharedKeys.put(k, sk);
                            }
                            if (isProMode(from)) {
                                Object cur = dmGet(sym, cl, sk, "");
                                if (!"".equals(cur)) {
                                    Object mk = sym.call("DataKeys.prefs", null, String.class, k + "_x9s_" + from);
                                    dmPut(sym, cl, mk, cur);
                                }
                            }
                            if (isProMode(to)) {
                                Object mk = sym.call("DataKeys.prefs", null, String.class, k + "_x9s_" + to);
                                Object saved = dmGet(sym, cl, mk, "");
                                if (!"".equals(saved)) {
                                    dmPut(sym, cl, sk, saved);
                                }
                            }
                        }
                    } catch (Throwable t) {
                        log("ProParamsSplit swap err: " + t);
                    }
                }
                return chain.proceed();
            }
        });
        log("ProParamsSplit installed");
    }

    private static boolean isProMode(String mode) {
        return "professional".equals(mode) || "gr".equals(mode);
    }

    // ---- 12. Persistent Shutter Count ----

    private static final String SHUTTER_COUNT_PATH =
            "/sdcard/Android/data/com.oplus.camera/files/x10port_shutter_count";
    private static volatile long sLastShotAt;

    private static void installShutterCount(final MainEntry m, final ClassLoader cl) {
        try {
            Class<?> proc = Class.forName("com.oplus.ocs.camera.consumer.ApsProcessor", false, cl);
            Class<?> tagCls = Class.forName("com.oplus.ocs.camera.common.util.CameraRequestTag", false, cl);
            Method cmi = proc.getDeclaredMethod("createMetaItemInfo", tagCls);
            cmi.setAccessible(true);
            m.hook(cmi).intercept(new XposedInterface.Hooker() {
                @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object res = chain.proceed();
                    long now = System.currentTimeMillis();
                    if (now - sLastShotAt > 400L) {
                        sLastShotAt = now;
                        incrementShutterCount();
                    }
                    return res;
                }
            });
            log("ShutterCount installed");
        } catch (Throwable t) {
            log("ShutterCount skip: " + t);
        }
    }

    private static synchronized void incrementShutterCount() {
        try {
            File f = new File(SHUTTER_COUNT_PATH);
            File p = f.getParentFile();
            if (p != null && !p.exists()) p.mkdirs();
            long count = 0;
            if (f.exists()) {
                java.io.BufferedReader br = new java.io.BufferedReader(new java.io.FileReader(f));
                String line = br.readLine();
                br.close();
                if (line != null && !line.trim().isEmpty()) {
                    count = Long.parseLong(line.trim());
                }
            }
            java.io.FileWriter fw = new java.io.FileWriter(f, false);
            fw.write(String.valueOf(count + 1));
            fw.close();
        } catch (Throwable ignored) { }
    }
}
