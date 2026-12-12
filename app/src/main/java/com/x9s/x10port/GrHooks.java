package com.x9s.x10port;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.res.AssetFileDescriptor;
import android.content.res.Resources;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.hardware.camera2.CaptureRequest;
import android.media.SoundPool;
import android.os.Bundle;
import android.util.TypedValue;
import android.view.View;
import android.widget.TextView;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.WeakHashMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import io.github.libxposed.api.XposedInterface;

/**
 * 移植自 OmniCam-Opus-Oss (local.jiege.hook.gr + local.jiege.hook.watermark.GrGalleryWatermark)，
 * 适配 libxposed API 102 与 SymbolTable (OplusCamera 7.006.420 / OppoGallery2)。
 */
final class GrHooks {

    private static final String TAG = "RicohGrPort: ";
    private static final String MODULE_PACKAGE = "com.x9s.x10port";
    private static final String CAMERA_PKG = "com.oplus.camera";
    private static final String GR_LMT_DIR = "/data/user/0/com.oplus.camera/files/ricoh_gr/lmt";
    private static final String STYLE_FEATURE = "com.oplus.feature.effect.style.support";
    private static final String SOFT_LIGHT_MENU = "pref_soft_light_menu_switch";
    private static final String SOFT_LIGHT_FUNCTION = "pref_soft_light_process_key";
    private static final String SEEK_BAR_KEY = "pref_soft_light_seek_bar";
    private static final String SNAP_KEY = "pref_snap_switch_key";
    private static final String RATIO_KEY = "pref_camera_photo_ratio_key";
    private static final String RATIO_3_2 = "3_2";
    private static final String CONTAINER = "com.oplus.camera.common.view.BottomEffectContainer";
    private static final int GR_MODE_ID = 39;
    private static final int CONTROLS_ANIMATION = 150;
    private static final String[] GR_SOUNDS = {
        "camera_gr_shutter", "camera_gr_shutter_start", "camera_gr_shutter_stop"
    };
    private static final String GALLERY_STYLE_DIR = "/data/user/0/com.coloros.gallery3d/files/ricoh_gr_styles";
    private static final String STYLE_ASSET_PREFIX = "watermark_master_styles/";

    private static volatile Method sGrModeCheck;
    private static final ThreadLocal<Boolean> sCheckingGr = new ThreadLocal<Boolean>();
    private static volatile boolean sLastGrMode;
    private static volatile Object sCurrentMode;
    private static volatile String sSnapSetting = "off";
    private static final TreeMap<Float, Float> sFocalStops = new TreeMap<Float, Float>();
    private static final ThreadLocal<Boolean> sLoadingModuleDrawable = new ThreadLocal<Boolean>();
    private static volatile Context sModuleContext;
    private static volatile boolean sDataManagerHooked;
    private static final Set<String> sSoftLightAnswered = Collections.synchronizedSet(new HashSet<String>());

    // ExpandedFilterMenu state (shared for GR soft light bar)
    private static final Map<Object, WeakReference<Object>> sEffectPanels =
            Collections.synchronizedMap(new WeakHashMap<Object, WeakReference<Object>>());
    private static final Map<Object, WeakReference<Object>> sControlUis =
            Collections.synchronizedMap(new WeakHashMap<Object, WeakReference<Object>>());
    private static boolean sExpandedMenuInstalled;
    private static HiddenControls sHiddenControls;
    private static WeakReference<Object> sExpandedPanel = new WeakReference<Object>(null);
    private static String sExpandedKey;
    private static Runnable sHideMenu;
    private static boolean sSoftLightIconExpanded;

    private GrHooks() { }

    private static void log(String s) {
        HookLog.log(TAG + s);
    }

    private static Object[] argsArray(XposedInterface.Chain chain) {
        List<Object> list = chain.getArgs();
        return list == null ? new Object[0] : list.toArray();
    }

    // --- SuperCall via libxposed API 102 Invoker.invokeSpecial ---

    public static class ProbeParent {
        public String value() { return "parent"; }
    }

    public static final class ProbeChild extends ProbeParent {
        @Override public String value() { return "child"; }
    }

    private static void verifySuperCall(MainEntry m) throws Throwable {
        Method parent = ProbeParent.class.getDeclaredMethod("value");
        XposedInterface.Invoker inv = m.getInvoker(parent);
        inv.setType(XposedInterface.Invoker.Type.ORIGIN);
        Object res = inv.invokeSpecial(new ProbeChild());
        if (!"parent".equals(res)) {
            throw new IllegalStateException("Non-virtual invokeSpecial failed: got " + res);
        }
        log("SuperCall verify OK");
    }

    private static XposedInterface.Invoker pin(MainEntry m, Method donor) {
        donor.setAccessible(true);
        XposedInterface.Invoker inv = m.getInvoker(donor);
        inv.setType(XposedInterface.Invoker.Type.ORIGIN);
        return inv;
    }

    private static XposedInterface.Invoker pin(MainEntry m, Class<?> owner, String name, Class<?>... params)
            throws NoSuchMethodException {
        return pin(m, owner.getDeclaredMethod(name, params));
    }

    private static void inherit(MainEntry m, Method child, Method donor) {
        final XposedInterface.Invoker inv = pin(m, donor);
        child.setAccessible(true);
        m.hookMethod(child, new XposedInterface.Hooker() {
            @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                return inv.invokeSpecial(chain.getThisObject(), argsArray(chain));
            }
        });
    }

    private static void inherit(MainEntry m, Class<?> childCls, Class<?> donorCls, String name, Class<?>... params) {
        try {
            Method child = childCls.getDeclaredMethod(name, params);
            Method donor = donorCls.getDeclaredMethod(name, params);
            inherit(m, child, donor);
        } catch (NoSuchMethodException e) {
            log("skip inherit (not declared): " + childCls.getName() + "." + name);
        }
    }

    static boolean isGrMode() {
        Method method = sGrModeCheck;
        if (method == null) return false;
        if (Boolean.TRUE.equals(sCheckingGr.get())) return sLastGrMode;
        sCheckingGr.set(Boolean.TRUE);
        try {
            boolean gr = Boolean.TRUE.equals(method.invoke(null));
            sLastGrMode = gr;
            return gr;
        } catch (Throwable t) {
            return false;
        } finally {
            sCheckingGr.remove();
        }
    }

    private static boolean snapActive() {
        return sSnapSetting != null && !"off".equalsIgnoreCase(sSnapSetting);
    }

    // ==================== CAMERA INSTALLATION ====================

    static void installCamera(MainEntry m, ClassLoader cl, String moduleApkPath) {
        SymbolTable sym = SymbolTable.load(moduleApkPath, "camera", cl);
        if (sym.count() == 0) {
            log("camera symbol table empty, GR disabled");
            return;
        }
        try {
            verifySuperCall(m);
            installCoreMode(m, cl, sym);
        } catch (Throwable t) {
            log("GR core unavailable, GR port disabled: " + t);
            return;
        }
        guard("effect transport", new Runnable() {
            @Override public void run() { installEffectTransport(m, cl, sym); }
        });
        guard("focal length", new GuardTask() {
            @Override public void run() throws Throwable { installFocalLength(m, cl, sym); }
        });
        guard("snap focus", new Runnable() {
            @Override public void run() { installSnapFocus(m, cl, sym); }
        });
        guard("ratio guard", new Runnable() {
            @Override public void run() { installRatioGuard(m, cl, sym); }
        });
        guard("shutter sounds", new Runnable() {
            @Override public void run() { installShutterSound(m, cl, moduleApkPath); }
        });
        guard("preview size", new Runnable() {
            @Override public void run() { hookGrPreviewSize(m, cl); }
        });
        guard("gr watermark renderer", new Runnable() {
            @Override public void run() { installGrWatermarkRenderer(m, cl); }
        });
        guard("gr exif badge fix", new Runnable() {
            @Override public void run() { installGrExifBadgeFix(m, cl); }
        });
    }

    private static volatile boolean sPreviewSizeUpgradedLogged = false;

    private static void hookGrPreviewSize(MainEntry m, ClassLoader cl) {
        int hooked = 0;
        for (String clsName : new String[] { "com.oplus.camera.module.BaseMode", "im.m" }) {
            try {
                Class<?> cls = Class.forName(clsName, false, cl);
                for (Method method : cls.getDeclaredMethods()) {
                    if (!"ca".equals(method.getName()) && !"getPreviewSize".equals(method.getName())) continue;
                    if (!android.util.Size.class.equals(method.getReturnType())) continue;
                    method.setAccessible(true);
                    m.hookMethod(method, new XposedInterface.Hooker() {
                        @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                            Object r = chain.proceed();
                            if (isGrMode() && r instanceof android.util.Size) {
                                android.util.Size sz = (android.util.Size) r;
                                if (sz.getWidth() == 1440 && sz.getHeight() == 1080) {
                                    if (!sPreviewSizeUpgradedLogged) {
                                        sPreviewSizeUpgradedLogged = true;
                                        log("GR previewSize upgraded 1440x1080 -> 1920x1440");
                                    }
                                    return new android.util.Size(1920, 1440);
                                }
                            }
                            return r;
                        }
                    });
                    hooked++;
                }
            } catch (Throwable ignored) {
            }
        }
        log("GR previewSize hooked count=" + hooked);
    }

    private static final String GR_MODE_LIMIT_DIR = "/data/user/0/com.oplus.camera/files/mode_limit_watermark";
    private static final String[] GR_FONT_DIRS = {
        "/data/user/0/com.oplus.camera/files/video_watermark",
        "/data/user/0/com.oplus.camera/files/jiege/fonts",
    };
    private static volatile String sGrWatermarkStyle = "gr_style_1";

    private static void installGrWatermarkRenderer(MainEntry m, ClassLoader cl) {
        // 1) Open Gallery watermark editor with GR mode extras
        try {
            for (Method startM : Activity.class.getDeclaredMethods()) {
                if (!"startActivityForResult".equals(startM.getName())) continue;
                Class<?>[] pt = startM.getParameterTypes();
                if (pt.length >= 1 && pt[0] == Intent.class) {
                    startM.setAccessible(true);
                    m.hookMethod(startM, new XposedInterface.Hooker() {
                        @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                            if (isGrMode()) {
                                Object a0 = chain.getArg(0);
                                if (a0 instanceof Intent) {
                                    Intent intent = (Intent) a0;
                                    if (intent.getComponent() != null
                                            && "com.oplus.gallery.pictureeditorpage.PhotoEditorActivity"
                                                    .equals(intent.getComponent().getClassName())) {
                                        intent.putExtra("ai_master_watermark_mode_name", "gr");
                                        intent.putExtra("is_camera_gr_supported", true);
                                    }
                                }
                            }
                            return chain.proceed();
                        }
                    });
                }
            }
        } catch (Throwable t) {
            log("GR editor launch hook err: " + t);
        }

        // 2) MasterWatermarkJsonReader.getTargetDir -> /mode_limit_watermark for gr styles
        try {
            Class<?> reader = Class.forName(
                    "com.oplus.ocs.ipu.watermark.masterwatermark.MasterWatermarkJsonReader", false, cl);
            Class<?> customParams = Class.forName(
                    "com.oplus.ocs.ipu.watermark.masterwatermark.MasterWatermarkCustomParams", false, cl);
            Method getTargetDir = reader.getDeclaredMethod("getTargetDir", customParams);
            getTargetDir.setAccessible(true);
            m.hookMethod(getTargetDir, new XposedInterface.Hooker() {
                @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object params = chain.getArg(0);
                    if (params != null) {
                        Object style = params.getClass().getMethod("getStyleId").invoke(params);
                        if (style instanceof String && ((String) style).contains("gr")) {
                            return "/mode_limit_watermark";
                        }
                    }
                    return chain.proceed();
                }
            });
            log("GR getTargetDir hooked");
        } catch (Throwable t) {
            log("GR getTargetDir hook err: " + t);
        }

        // 3) MasterWatermarkElementProcessor: draw GR elements & load GR logos from mode_limit_watermark
        try {
            Class<?> proc = Class.forName(
                    "com.oplus.ocs.ipu.watermark.masterwatermark.MasterWatermarkElementProcessor", false, cl);
            Class<?> customParams = Class.forName(
                    "com.oplus.ocs.ipu.watermark.masterwatermark.MasterWatermarkCustomParams", false, cl);
            try {
                Method isNotNeed = proc.getDeclaredMethod("isNotNeedDrawGrElement", customParams);
                isNotNeed.setAccessible(true);
                m.hookMethod(isNotNeed, new XposedInterface.Hooker() {
                    @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        return Boolean.FALSE;
                    }
                });
            } catch (Throwable ignored) {
            }
            for (Method pm : proc.getDeclaredMethods()) {
                if ("processImage".equals(pm.getName())) {
                    pm.setAccessible(true);
                    m.hookMethod(pm, new XposedInterface.Hooker() {
                        @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                            Object ret = chain.proceed();
                            try {
                                List<Object> args = chain.getArgs();
                                if (args.size() >= 4
                                        && args.get(1) instanceof org.json.JSONObject
                                        && args.get(3) instanceof android.view.ViewGroup) {
                                    org.json.JSONObject content = ((org.json.JSONObject) args.get(1)).optJSONObject("content");
                                    String bmpName = content == null ? null : content.optString("bitmap");
                                    if (bmpName != null && (bmpName.startsWith("realme_gr") || bmpName.startsWith("sketch"))) {
                                        android.view.ViewGroup vg = (android.view.ViewGroup) args.get(3);
                                        for (int i = 0; i < vg.getChildCount(); i++) {
                                            View ch = vg.getChildAt(i);
                                            if (ch instanceof android.widget.ImageView
                                                    && ((android.widget.ImageView) ch).getDrawable() == null) {
                                                Bitmap logo = decodeGrLogo(bmpName);
                                                if (logo != null) ((android.widget.ImageView) ch).setImageBitmap(logo);
                                            }
                                        }
                                    }
                                }
                            } catch (Throwable ignored) {
                            }
                            return ret;
                        }
                    });
                } else if ("readImageFromProvider".equals(pm.getName())) {
                    pm.setAccessible(true);
                    m.hookMethod(pm, new XposedInterface.Hooker() {
                        @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                            List<Object> args = chain.getArgs();
                            if (args.size() >= 2 && args.get(1) instanceof String) {
                                String name = (String) args.get(1);
                                if (name.contains("realme_gr") || name.contains("sketch")) {
                                    if (name.contains("/")) name = name.substring(name.lastIndexOf('/') + 1);
                                    Bitmap logo = decodeGrLogo(name);
                                    if (logo != null) return logo;
                                }
                            }
                            return chain.proceed();
                        }
                    });
                }
            }
            log("GR watermark element processor hooked");
        } catch (Throwable t) {
            log("GR element processor hook err: " + t);
        }

        // 4) fl.j.H: return staged gr_style_N.json with localized fonts when in GR mode
        try {
            Class<?> bwm = Class.forName("fl.j", false, cl);
            Method mH = bwm.getDeclaredMethod("H", String.class, String.class, long.class, boolean.class);
            mH.setAccessible(true);
            m.hookMethod(mH, new XposedInterface.Hooker() {
                @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object modeArg = chain.getArg(0);
                    boolean isGr = "gr".equals(modeArg) || ((modeArg == null || "".equals(modeArg)) && isGrMode());
                    if (!isGr) return chain.proceed();
                    Object stock = chain.proceed();
                    try {
                        String style = sGrWatermarkStyle;
                        if (stock instanceof org.json.JSONObject) {
                            String sid = ((org.json.JSONObject) stock).optString("styleId");
                            if (sid != null && sid.startsWith("gr_")) style = sid;
                        }
                        File jf = new File(GR_MODE_LIMIT_DIR + "/" + style + "/" + style + ".json");
                        if (!jf.isFile()) jf = new File(GR_MODE_LIMIT_DIR + "/" + style + ".json");
                        if (jf.isFile()) {
                            byte[] buf = new byte[(int) jf.length()];
                            FileInputStream fis = new FileInputStream(jf);
                            int off = 0;
                            while (off < buf.length) {
                                int n = fis.read(buf, off, buf.length - off);
                                if (n < 0) break;
                                off += n;
                            }
                            fis.close();
                            org.json.JSONObject parsed = new org.json.JSONObject(new String(buf, 0, off, "UTF-8"));
                            localizeGrFonts(parsed);
                            return parsed;
                        }
                    } catch (Throwable t) {
                        log("GR style json load err: " + t);
                    }
                    return stock;
                }
            });
            log("GR fl.j.H style loader hooked");
        } catch (Throwable t) {
            log("GR fl.j.H hook err: " + t);
        }
    }

    private static Bitmap decodeGrLogo(String name) {
        String file = name.endsWith(".webp") ? name : name + ".webp";
        for (String dir : new String[] { GR_MODE_LIMIT_DIR, GR_MODE_LIMIT_DIR + "/gr_style_1", GALLERY_STYLE_DIR }) {
            File f = new File(dir, file);
            if (f.isFile()) return BitmapFactory.decodeFile(f.getAbsolutePath());
        }
        return null;
    }

    private static void localizeGrFonts(Object node) throws Exception {
        if (node instanceof org.json.JSONObject) {
            org.json.JSONObject obj = (org.json.JSONObject) node;
            if (obj.optInt("fontType", -1) == 2 && obj.has("fontName")) {
                String fn = obj.optString("fontName");
                String base = fn.endsWith(".zip") ? fn.substring(0, fn.length() - 4) : fn;
                for (String dir : GR_FONT_DIRS) {
                    for (String ext : new String[] { ".TTF", ".ttf", ".OTF", ".otf" }) {
                        File cand = new File(dir, base + ext);
                        if (cand.isFile()) {
                            obj.put("font", cand.getAbsolutePath());
                            obj.put("fontType", 0);
                            break;
                        }
                    }
                }
            }
            java.util.Iterator<String> it = obj.keys();
            while (it.hasNext()) localizeGrFonts(obj.opt(it.next()));
        } else if (node instanceof org.json.JSONArray) {
            org.json.JSONArray arr = (org.json.JSONArray) node;
            for (int i = 0; i < arr.length(); i++) localizeGrFonts(arr.opt(i));
        }
    }

    /** Prevent GR photos from being tagged as Master ("大师") in Gallery. */
    private static void installGrExifBadgeFix(MainEntry m, ClassLoader cl) {
        try {
            Class<?> capHelper = Class.forName("nm.a", false, cl);
            Class<?> v6Cls = Class.forName("com.oplus.camera.v6", false, cl);
            Method calcFlags = capHelper.getDeclaredMethod("a", v6Cls, int.class);
            calcFlags.setAccessible(true);
            m.hookMethod(calcFlags, new XposedInterface.Hooker() {
                @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object res = chain.proceed();
                    if (isGrMode() && res instanceof Long) {
                        long v = ((Long) res).longValue();
                        long cleared = v & ~0x100000000L;
                        if (cleared != v) {
                            log("GR nm.a.a cleared Master bit 32: " + Long.toHexString(v) + " -> " + Long.toHexString(cleared));
                            return Long.valueOf(cleared);
                        }
                    }
                    return res;
                }
            });
            log("GR tagflags hook installed on nm.a.a");
        } catch (Throwable t) {
            log("GR nm.a.a hook failed: " + t);
        }
        // 3) Intercept ExifInterface.setAttribute("UserComment", "oplus_<flags>") as final safety net
        //    so APS/ImageSaver cannot re-apply Master bit 32 (0x100000000L) on GR captures!
        try {
            Method setAttr = android.media.ExifInterface.class.getDeclaredMethod("setAttribute", String.class, String.class);
            m.hookMethod(setAttr, new XposedInterface.Hooker() {
                @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    if (isGrMode()) {
                        Object k = chain.getArg(0);
                        Object v = chain.getArg(1);
                        if ("UserComment".equals(k) && v instanceof String && ((String) v).startsWith("oplus_")) {
                            try {
                                long flags = Long.parseLong(((String) v).substring(6).trim());
                                long cleared = flags & ~0x100000000L;
                                if (cleared != flags) {
                                    String nv = "oplus_" + cleared;
                                    log("GR ExifInterface UserComment cleared Master bit 32: " + v + " -> " + nv);
                                    return chain.proceedWith(chain.getThisObject(), k, nv);
                                }
                            } catch (Throwable ignored) { }
                        }
                    }
                    return chain.proceed();
                }
            });
            log("GR ExifInterface.setAttribute UserComment guard installed");
        } catch (Throwable t) {
            log("GR ExifInterface guard err: " + t);
        }
        try {
            Class<?> apsClientCls = Class.forName("com.oplus.ocs.camera.consumer.apsAdapter.APSClient", false, cl);
            int hooked = 0;
            for (Method method : apsClientCls.getDeclaredMethods()) {
                if (!"addFrameBuff".equals(method.getName())) continue;
                Class<?>[] pt = method.getParameterTypes();
                int sIdx = -1;
                for (int i = 0; i < pt.length; i++) {
                    if (pt[i] == String[].class) { sIdx = i; break; }
                }
                if (sIdx < 0) continue;
                final int strIdx = sIdx;
                method.setAccessible(true);
                m.hookMethod(method, new XposedInterface.Hooker() {
                    @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        if (isGrMode()) {
                            Object arrObj = chain.getArg(strIdx);
                            if (arrObj instanceof String[]) {
                                String[] arr = (String[]) arrObj;
                                for (int i = 0; i + 1 < arr.length; i += 2) {
                                    if ("ui_name_is_master".equals(arr[i])) {
                                        arr[i + 1] = "0";
                                    } else if ("picture_exif_flag".equals(arr[i]) && arr[i + 1] != null) {
                                        try {
                                            long v = Long.parseLong(arr[i + 1]);
                                            long cleared = v & ~0x100000000L; // clear Master badge bit 32
                                            if (cleared != v) arr[i + 1] = String.valueOf(cleared);
                                        } catch (Throwable ignored) {
                                        }
                                    }
                                }
                            }
                        }
                        return chain.proceed();
                    }
                });
                hooked++;
            }
            log("GR exif badge fix hooked on APSClient.addFrameBuff (n=" + hooked + ")");
        } catch (Throwable t) {
            log("GR exif badge fix failed: " + t);
        }
    }

    private interface GuardTask {
        void run() throws Throwable;
    }

    private static void guard(String part, Runnable r) {
        try {
            r.run();
        } catch (Throwable t) {
            log("GR " + part + " failed: " + t);
        }
    }

    private static void guard(String part, GuardTask r) {
        try {
            r.run();
        } catch (Throwable t) {
            log("GR " + part + " failed: " + t);
        }
    }

    // ==================== 1. GrModeHooks ====================

    private static void installCoreMode(MainEntry m, ClassLoader cl, SymbolTable sym) throws Throwable {
        hookModeEntry(m, sym);
        hookAppModeInheritance(m, sym);
        hookSdkModeInheritance(m, cl);
        sGrModeCheck = sym.method("GrSupport.isGrMode");

        guard("entrance buttons", new Runnable() {
            @Override public void run() { hookEntranceButtons(m, cl, sym); }
        });
        guard("effect branch", new Runnable() {
            @Override public void run() { hookMasterEffectBranch(m, sym); }
        });
        guard("effect panel lifecycle", new Runnable() {
            @Override public void run() { hookEffectPanelLifecycle(m, sym); }
        });
        guard("pro bar switch", new Runnable() {
            @Override public void run() { hookProBarSwitch(m, sym); }
        });
        guard("master effect entry", new Runnable() {
            @Override public void run() { hookMasterEffectEntry(m, sym); }
        });
        guard("style feature", new GuardTask() {
            @Override public void run() throws Throwable { hookStyleFeature(m, cl); }
        });
        guard("mode arrangement", new Runnable() {
            @Override public void run() { hookModeArrange(m, sym); }
        });
        guard("soft light lists", new Runnable() {
            @Override public void run() { installSoftLightLists(m, sym, "gr", "professional"); }
        });
        guard("soft light capture", new Runnable() {
            @Override public void run() {
                try {
                    installSoftLightCapture(m, cl, sym, "gr");
                } catch (Throwable t) {
                    throw new RuntimeException(t);
                }
            }
        });
        guard("soft light panel", new Runnable() {
            @Override public void run() { installSoftLightPanel(m, cl, sym, "gr", "common"); }
        });
        guard("soft light icon", new Runnable() {
            @Override public void run() { installSoftLightEntry(m, cl, sym); }
        });
        guard("mode bar in more", new Runnable() {
            @Override public void run() { hookModeBarInMore(m, sym); }
        });
        guard("mode title text", new Runnable() {
            @Override public void run() { hookModeTitleText(m, sym); }
        });
        log("GR core mode hooks installed");
    }

    private static void hookModeEntry(MainEntry m, SymbolTable sym) {
        m.hookMethod(sym.method("CameraEntry.enter"), new XposedInterface.Hooker() {
            @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                Object[] args = argsArray(chain);
                if (args.length > 0 && "gr".equals(args[0])) {
                    args[0] = "professional";
                    return chain.proceed(args);
                }
                return chain.proceed();
            }
        });
    }

    private static void hookAppModeInheritance(final MainEntry m, final SymbolTable sym) throws Throwable {
        Class<?> grMode = sym.cls("GrMode");
        Class<?> baseMode = sym.cls("BaseMode");
        Class<?> proMode = sym.cls("ProMode");
        Class<?> photoMode = sym.cls("PhotoMode");

        inherit(m, grMode, baseMode, "onStart");
        inherit(m, sym.method("GrMode.zoomConfig"), sym.method("ProMode.zoomConfig"));
        inherit(m, sym.method("GrMode.modeId"), sym.method("PhotoMode.modeId"));
        inherit(m, sym.method("GrMode.zoomDefault"), sym.method("Mode.zoomDefault"));
        inherit(m, sym.method("GrMode.rawMenu"), sym.method("ProMode.rawMenu"));
        inherit(m, sym.method("GrMode.baseRawMenu"), sym.method("Mode.rawMenu"));

        final XposedInterface.Invoker proSwitch = pin(m, sym.method("ProMode.menuSwitch"));
        m.hookMethod(sym.method("GrMode.menuSwitch"), new XposedInterface.Hooker() {
            @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                String key = (String) chain.getArg(0);
                if ("pref_watermark_capture_switch_key".equals(key)
                        || "pref_watermark_gr_capture_switch_key".equals(key)) {
                    return proSwitch.invokeSpecial(chain.getThisObject(), "pref_watermark_capture_switch_key");
                }
                if (SOFT_LIGHT_MENU.equals(key)) {
                    Method getSup = chain.getThisObject().getClass().getMethod("getSupportFunction", String.class);
                    return getSup.invoke(chain.getThisObject(), SOFT_LIGHT_FUNCTION);
                }
                if ("pref_live_photo_key".equals(key)) {
                    return Boolean.TRUE;
                }
                return chain.proceed();
            }
        });

        final XposedInterface.Invoker proSupport = pin(m, proMode, "getSupportFunction", String.class);
        Method grGetSupport = grMode.getDeclaredMethod("getSupportFunction", String.class);
        grGetSupport.setAccessible(true);
        m.hookMethod(grGetSupport, new XposedInterface.Hooker() {
            @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                if (sCurrentMode != chain.getThisObject()) {
                    sCurrentMode = chain.getThisObject();
                    if (snapActive()) applySnapToMode(chain.getThisObject(), sSnapSetting, sym);
                }
                String key = (String) chain.getArg(0);
                if ("pref_none_sat_tele_angle_key".equals(key) || "pref_support_switch_camera".equals(key)) {
                    return proSupport.invokeSpecial(chain.getThisObject(), key);
                }
                if ("pref_filter_process_key".equals(key)
                        || "pref_support_switch_camera_button".equals(key)
                        || "pref_live_photo_key".equals(key)
                        || "key_support_live_photo".equals(key)) {
                    return Boolean.TRUE;
                }
                return chain.proceed();
            }
        });
    }

    private static void hookSdkModeInheritance(MainEntry m, ClassLoader cl) throws Throwable {
        Class<?> grCapMode = Class.forName("com.oplus.ocs.camera.producer.mode.GRCapMode", false, cl);
        Class<?> professional = Class.forName("com.oplus.ocs.camera.producer.mode.ProfessionalMode", false, cl);
        inherit(m, grCapMode, professional, "getModeName");
        inherit(m, grCapMode, professional, "onConfigure",
                Class.forName("com.oplus.ocs.camera.producer.device.CameraSessionEntity", false, cl),
                Class.forName("com.oplus.ocs.camera.common.parameter.SdkCameraDeviceConfig", false, cl),
                String.class,
                Class.forName("com.oplus.ocs.camera.common.util.ApsRequestTag", false, cl));
        inherit(m, grCapMode, professional, "getSurfaceUseCase", String.class, boolean.class, Float.class);

        try {
            Class<?> helperCls = Class.forName("com.oplus.ocs.camera.producer.info.CameraConfigHelper", false, cl);
            m.hookMethod(helperCls.getDeclaredMethod("getModeOperationModeMap"), new XposedInterface.Hooker() {
                @Override @SuppressWarnings("unchecked")
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object res = chain.proceed();
                    if (!(res instanceof Map)) return res;
                    Map<Object, Object> map = (Map<Object, Object>) res;
                    if (!map.containsKey("gr_mode") && map.containsKey("professional_mode")) {
                        Object opMode = map.get("professional_mode");
                        try {
                            map.put("gr_mode", opMode);
                        } catch (UnsupportedOperationException e) {
                            Map<Object, Object> copy = new HashMap<Object, Object>(map);
                            copy.put("gr_mode", opMode);
                            return copy;
                        }
                    }
                    return map;
                }
            });
        } catch (Throwable t) {
            log("CameraConfigHelper.getModeOperationModeMap hook err: " + t);
        }

        try {
            Class<?> decCls = Class.forName("com.oplus.ocs.camera.producer.decision.OperationModeDecision", false, cl);
            Class<?> cfgCls = Class.forName("com.oplus.ocs.camera.common.parameter.SdkCameraDeviceConfig", false, cl);
            Class<?> entCls = Class.forName("com.oplus.ocs.camera.producer.device.CameraSessionEntity", false, cl);
            final Method getModeName = cfgCls.getDeclaredMethod("getModeName");
            final Method getOpMode = entCls.getDeclaredMethod("getOperationMode");
            getModeName.setAccessible(true);
            getOpMode.setAccessible(true);
            m.hookMethod(decCls.getDeclaredMethod("updateOperationMode", cfgCls, entCls, Map.class),
                    new XposedInterface.Hooker() {
                        @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                            Object res = chain.proceed();
                            Object cfg = chain.getArg(0);
                            Object ent = chain.getArg(1);
                            if (cfg != null && ent != null && "gr_mode".equals(getModeName.invoke(cfg))) {
                                int op = ((Integer) getOpMode.invoke(ent)).intValue();
                                log("OperationModeDecision[gr_mode] -> 0x" + Integer.toHexString(op));
                            }
                            return res;
                        }
                    });
        } catch (Throwable t) {
            log("OperationModeDecision hook err: " + t);
        }

        try {
            Class<?> cftCls = Class.forName(
                    "com.oplus.ocs.camera.configure.ProtobufFeatureConfig$CameraFeatureTable", false, cl);
            m.hookMethod(cftCls.getDeclaredMethod("getModeFeatureTablesMap"), new XposedInterface.Hooker() {
                @Override @SuppressWarnings("unchecked")
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object res = chain.proceed();
                    if (!(res instanceof Map)) return res;
                    Map<Object, Object> map = (Map<Object, Object>) res;
                    if (!map.containsKey("gr_mode") && map.containsKey("professional_mode")) {
                        Object proTable = map.get("professional_mode");
                        try {
                            map.put("gr_mode", proTable);
                        } catch (UnsupportedOperationException e) {
                            Map<Object, Object> copy = new HashMap<Object, Object>(map);
                            copy.put("gr_mode", proTable);
                            map = copy;
                        }
                        log("ProtobufFeatureConfig: mapped gr_mode -> professional_mode");
                    }
                    return map;
                }
            });
        } catch (Throwable t) {
            log("ProtobufFeatureConfig hook err: " + t);
        }

        try {
            Class<?> apiCls = Class.forName("com.oplus.ocs.camera.config.FeatureApi", false, cl);
            Class<?> adapterCls = Class.forName("com.oplus.ocs.camera.config.FeatureConfigureAdapter", false, cl);
            final Method getCfg = apiCls.getDeclaredMethod("getFeatureConfigure", String.class, String.class);
            getCfg.setAccessible(true);
            final Method getInfoList = adapterCls.getDeclaredMethod("getFeatureInfoList", int.class);
            final Method hasCfgFeat = adapterCls.getDeclaredMethod("hasConfigFeature", String.class);
            final Method getFeatInfo = adapterCls.getDeclaredMethod("getFeatureInfo", String.class);
            final Map<Object, Object> grToProAdapter =
                    Collections.synchronizedMap(new WeakHashMap<Object, Object>());

            m.hookMethod(getCfg, new XposedInterface.Hooker() {
                @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object adapter = chain.proceed();
                    if (adapter != null && "gr_mode".equals(chain.getArg(0))
                            && !grToProAdapter.containsKey(adapter)) {
                        String camType = (String) chain.getArg(1);
                        Object pro = getCfg.invoke(null, "professional_mode", camType);
                        if (pro != null && pro != adapter) {
                            grToProAdapter.put(adapter, pro);
                            log("FeatureApi: paired gr_mode[" + camType + "] -> professional_mode");
                        }
                    }
                    return adapter;
                }
            });

            m.hookMethod(getInfoList, new XposedInterface.Hooker() {
                @Override @SuppressWarnings("unchecked")
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object res = chain.proceed();
                    Object pro = grToProAdapter.get(chain.getThisObject());
                    if (pro == null) return res;
                    Set<String> out = (res instanceof Set) ? new HashSet<String>((Set<String>) res) : new HashSet<String>();
                    Object proRes = getInfoList.invoke(pro, chain.getArg(0));
                    if (proRes instanceof Set) out.addAll((Set<String>) proRes);
                    out.add("com.oplus.camera.feature.gr_photo");
                    out.add("com.oplus.camera.feature.filter");
                    return out;
                }
            });

            m.hookMethod(hasCfgFeat, new XposedInterface.Hooker() {
                @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object res = chain.proceed();
                    Object pro = grToProAdapter.get(chain.getThisObject());
                    if (pro == null || Boolean.TRUE.equals(res)) return res;
                    String feat = (String) chain.getArg(0);
                    if ("com.oplus.camera.feature.gr_photo".equals(feat)
                            || "com.oplus.camera.feature.filter".equals(feat)) {
                        return Boolean.TRUE;
                    }
                    return hasCfgFeat.invoke(pro, feat);
                }
            });

            m.hookMethod(getFeatInfo, new XposedInterface.Hooker() {
                @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object res = chain.proceed();
                    Object pro = grToProAdapter.get(chain.getThisObject());
                    if (pro == null || res != null) return res;
                    String feat = (String) chain.getArg(0);
                    Object p = getFeatInfo.invoke(pro, feat);
                    if (p == null && "com.oplus.camera.feature.gr_photo".equals(feat)) {
                        p = getFeatInfo.invoke(pro, "com.oplus.camera.feature.capture_params");
                    }
                    return p;
                }
            });
        } catch (Throwable t) {
            log("FeatureApi/FeatureConfigureAdapter hook err: " + t);
        }
    }

    private static void hookEntranceButtons(MainEntry m, ClassLoader cl, final SymbolTable sym) {
        try {
            Class<?> sb = Class.forName("com.oplus.camera.control.ShutterButton", false, cl);
            m.hookMethod(sb.getDeclaredMethod("setVisibility", int.class), new XposedInterface.Hooker() {
                @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    View view = (View) chain.getThisObject();
                    if (view.getId() > 0 && "switch_camera_button".equals(view.getResources().getResourceEntryName(view.getId()))) {
                        int vis = (Integer) chain.getArg(0);
                        if ((vis == View.INVISIBLE || vis == View.GONE) && isGrMode() && !styleChipsOpen(sym)) {
                            Object[] args = argsArray(chain);
                            args[0] = Integer.valueOf(View.VISIBLE);
                            return chain.proceed(args);
                        }
                    }
                    return chain.proceed();
                }
            });
        } catch (Throwable t) {
            log("switch_camera_button hook err: " + t);
        }
        m.hookMethod(sym.method("ControlUi.switchVisibility"), new XposedInterface.Hooker() {
            @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                int vis = (Integer) chain.getArg(0);
                if ((vis == View.INVISIBLE || vis == View.GONE) && isGrMode() && !styleChipsOpen(sym)) {
                    Object[] args = argsArray(chain);
                    args[0] = Integer.valueOf(View.VISIBLE);
                    return chain.proceed(args);
                }
                return chain.proceed();
            }
        });
        try {
            Class<?> mrb = Class.forName("com.oplus.camera.ui.effectcontainer.MenuRightButton", false, cl);
            m.hookMethod(mrb.getDeclaredMethod("setVisibility", int.class), new XposedInterface.Hooker() {
                @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    View view = (View) chain.getThisObject();
                    if ((Integer) chain.getArg(0) == View.VISIBLE && isGrMode() && view.getId() > 0) {
                        String name = view.getResources().getResourceEntryName(view.getId());
                        if ("camera_menu_right_enter_button".equals(name)
                                || "camera_menu_right_enter_button_filter".equals(name)) {
                            Object[] args = argsArray(chain);
                            args[0] = Integer.valueOf(View.GONE);
                            return chain.proceed(args);
                        }
                    }
                    return chain.proceed();
                }
            });
        } catch (Throwable t) {
            log("MenuRightButton hook err: " + t);
        }
        m.hookMethod(sym.method("GrViewManager.immersiveButton"), new XposedInterface.Hooker() {
            @Override public Object intercept(XposedInterface.Chain chain) {
                return null;
            }
        });
    }

    private static Object modeActivity(Object mode) throws Throwable {
        return mode == null ? null : SymbolTable.findFieldByType(mode, "android.app.Activity");
    }

    private static Object captureParams(SymbolTable sym) throws Throwable {
        Object activity = modeActivity(sCurrentMode);
        if (activity == null) return null;
        Object features = sym.call("FeatureManager.of", null, activity);
        return features == null ? null : sym.call("FeatureManager.captureParams", features);
    }

    private static boolean styleChipsOpen(SymbolTable sym) {
        try {
            Object presenter = captureParams(sym);
            Object chips = SymbolTable.findFieldByType(presenter, sym.cls("GrStylePanel").getName());
            if (chips == null || !sym.cls("GrChips").isInstance(chips)) return false;
            View view = (View) sym.get("GrStylePanel.view", chips);
            return view != null && view.isShown()
                    && Boolean.TRUE.equals(chips.getClass().getMethod("isExpanded").invoke(chips));
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void hookMasterEffectBranch(MainEntry m, final SymbolTable sym) {
        final ThreadLocal<Boolean> restoringOutsideGr = new ThreadLocal<Boolean>();
        m.hookMethod(sym.method("GrSupport.supported"), new XposedInterface.Hooker() {
            @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                if (Boolean.TRUE.equals(restoringOutsideGr.get())) return Boolean.FALSE;
                return chain.proceed();
            }
        });
        m.hookMethod(sym.method("CaptureParams.restoreEffects"), new XposedInterface.Hooker() {
            @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                if (!"gr".equals(sym.get("FeaturePresenter.modeName", chain.getThisObject()))) {
                    restoringOutsideGr.set(Boolean.TRUE);
                }
                try {
                    return chain.proceed();
                } finally {
                    restoringOutsideGr.remove();
                }
            }
        });
    }

    private static void hookMasterEffectEntry(MainEntry m, final SymbolTable sym) {
        final ThreadLocal<Boolean> refreshing = new ThreadLocal<Boolean>();
        m.hookMethod(sym.method("GrSupport.supported"), new XposedInterface.Hooker() {
            @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                if (Boolean.TRUE.equals(refreshing.get())) return Boolean.FALSE;
                return chain.proceed();
            }
        });
        m.hookMethod(sym.method("CaptureParams.refreshEffectEntry"), new XposedInterface.Hooker() {
            @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                if (!"gr".equals(sym.get("FeaturePresenter.modeName", chain.getThisObject()))) {
                    refreshing.set(Boolean.TRUE);
                }
                try {
                    return chain.proceed();
                } finally {
                    refreshing.remove();
                }
            }
        });
    }

    private static void hookProBarSwitch(MainEntry m, final SymbolTable sym) {
        m.hookMethod(sym.method("CaptureParams.onModeSwitch"), new XposedInterface.Hooker() {
            @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                try {
                    Object stage = chain.getArg(0);
                    if (stage != null && (Integer) sym.get("ModeSwitchStage.stage", stage) == 0) {
                        Object from = sym.get("FeaturePresenter.modeName", chain.getThisObject());
                        Object to = sym.get("ModeSwitchStage.toMode", stage);
                        if (("gr".equals(from) || "professional".equals(from))
                                && ("gr".equals(to) || "professional".equals(to))
                                && !from.equals(to)) {
                            return null;
                        }
                    }
                } catch (Throwable t) {
                    log("pro bar switch err: " + t);
                }
                return chain.proceed();
            }
        });
    }

    private static void hookEffectPanelLifecycle(MainEntry m, final SymbolTable sym) {
        m.hookMethod(sym.method("CaptureParams.onModeSwitch"), new XposedInterface.Hooker() {
            @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                try {
                    Object stage = chain.getArg(0);
                    if (stage != null && (Integer) sym.get("ModeSwitchStage.stage", stage) == 2) {
                        Object target = sym.get("ModeSwitchStage.toMode", stage);
                        if (("gr".equals(target) || "professional".equals(target))
                                && sym.get("CaptureParams.panel", chain.getThisObject()) != null) {
                            sym.call("CaptureParams.releasePanel", chain.getThisObject());
                        }
                    }
                } catch (Throwable t) {
                    log("effect panel lifecycle err: " + t);
                }
                return chain.proceed();
            }
        });
    }

    private static void hookStyleFeature(MainEntry m, ClassLoader cl) throws Throwable {
        Class<?> cfg = Class.forName("com.oplus.camera.configure.CameraConfig", false, cl);
        m.hookMethod(cfg.getDeclaredMethod("getConfigBooleanValue", String.class), new XposedInterface.Hooker() {
            @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                if (STYLE_FEATURE.equals(chain.getArg(0)) && isGrMode()) return Boolean.FALSE;
                return chain.proceed();
            }
        });
    }

    private static void hookModeArrange(MainEntry m, final SymbolTable sym) {
        final Class<?> item = sym.cls("ModeItem");
        for (Constructor<?> ctor : item.getDeclaredConstructors()) {
            ctor.setAccessible(true);
            m.hookMethod(ctor, new XposedInterface.Hooker() {
                @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object r = chain.proceed();
                    Object[] args = argsArray(chain);
                    if (args.length < 2 || !(args[0] instanceof Context)
                            || !Integer.valueOf(GR_MODE_ID).equals(args[1])) {
                        return r;
                    }
                    Context ctx = (Context) args[0];
                    int dim = resColor(ctx, "color_white_with_10_percent_transparency");
                    int full = resColor(ctx, "color_white_with_full_percent_transparency");
                    for (Field f : item.getDeclaredFields()) {
                        if (Modifier.isStatic(f.getModifiers())) continue;
                        f.setAccessible(true);
                        if (f.getType() == boolean.class && Modifier.isFinal(f.getModifiers())
                                && !f.getBoolean(chain.getThisObject())) {
                            f.setBoolean(chain.getThisObject(), true);
                        } else if (f.getType() == int.class && !Modifier.isFinal(f.getModifiers())
                                && dim != full && f.getInt(chain.getThisObject()) == dim) {
                            f.setInt(chain.getThisObject(), full);
                        }
                    }
                    return r;
                }
            });
        }
    }

    private static int resColor(Context ctx, String name) {
        int id = ctx.getResources().getIdentifier(name, "color", ctx.getPackageName());
        return id == 0 ? 0 : ctx.getColor(id);
    }

    private static Activity activityOf(Object owner) {
        if (owner == null) return null;
        for (Field f : owner.getClass().getDeclaredFields()) {
            if (f.getType() != Activity.class) continue;
            f.setAccessible(true);
            try { return (Activity) f.get(owner); } catch (Throwable ignored) { return null; }
        }
        return null;
    }

    private static void hookModeBarInMore(MainEntry m, SymbolTable sym) {
        m.hookMethod(sym.method("GrHeadline.show"), new XposedInterface.Hooker() {
            @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                Object r = chain.proceed();
                if (!Boolean.TRUE.equals(chain.getArg(0))) return r;
                Activity activity = activityOf(chain.getThisObject());
                if (activity == null) return r;
                View title = activity.findViewById(
                        activity.getResources().getIdentifier("mode_title_layout", "id", activity.getPackageName()));
                View bar = activity.findViewById(
                        activity.getResources().getIdentifier("headline_view", "id", activity.getPackageName()));
                if (title != null && bar != null && title.getVisibility() == View.VISIBLE) {
                    bar.setVisibility(View.INVISIBLE);
                }
                return r;
            }
        });
    }

    private static void hookModeTitleText(MainEntry m, final SymbolTable sym) {
        final Method setTitle = sym.method("ModeTitleUi.setTitle");
        m.hookMethod(sym.method("ModeTitleUi.showAction"), new XposedInterface.Hooker() {
            @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                Object r = chain.proceed();
                Object ui = null;
                int visibility = -1;
                for (Field f : chain.getThisObject().getClass().getDeclaredFields()) {
                    f.setAccessible(true);
                    if (f.getType() == setTitle.getDeclaringClass()) ui = f.get(chain.getThisObject());
                    else if (f.getType() == int.class) visibility = f.getInt(chain.getThisObject());
                }
                if (ui == null || visibility != View.VISIBLE || !isGrMode()) return r;
                Activity activity = activityOf(chain.getArg(0));
                if (activity == null) return r;
                String pkg = activity.getPackageName();
                View name = activity.findViewById(activity.getResources().getIdentifier("mode_name", "id", pkg));
                int title = activity.getResources().getIdentifier("camera_mode_gr_mode", "string", pkg);
                if (name instanceof TextView && ((TextView) name).length() == 0 && title != 0) {
                    setTitle.invoke(ui, activity.getString(title));
                }
                return r;
            }
        });
    }

    // ==================== 2. GrEffectTransport ====================

    private static void installEffectTransport(final MainEntry m, final ClassLoader cl, final SymbolTable sym) {
        guard("GR preview LUT", new Runnable() {
            @Override public void run() { hookPreviewLut(m, cl, sym); }
        });
        guard("GR capture stage", new Runnable() {
            @Override public void run() { hookEffectCaptureStage(m, cl, sym); }
        });
        guard("GR SDK request", new Runnable() {
            @Override public void run() { hookEffectSdkRequest(m, cl, sym); }
        });
    }

    private static void hookPreviewLut(MainEntry m, ClassLoader cl, final SymbolTable sym) {
        final ThreadLocal<Boolean> loadingGrLut = new ThreadLocal<Boolean>();
        m.hookMethod(sym.method("Lut3d.load"), new XposedInterface.Hooker() {
            @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                Object[] args = argsArray(chain);
                boolean gr = args.length > 2 && "gr".equals(args[2]);
                if (gr != "gr".equals(sym.get("Lut3d.mode", chain.getThisObject()))) {
                    boolean loads = args.length > 0 && args[0] instanceof Integer && (Integer) args[0] != -1;
                    if (loads && sym.has("Lut3d.release")) {
                        sym.call("Lut3d.release", chain.getThisObject(), false);
                    }
                    for (Field key : sym.<Field>all("Lut3d.cacheKey")) {
                        key.set(chain.getThisObject(), -1);
                    }
                }
                loadingGrLut.set(gr);
                try {
                    return chain.proceed();
                } finally {
                    loadingGrLut.remove();
                }
            }
        });
        try {
            Class<?> helper = Class.forName("com.oplus.ocs.camera.CombineLutHelper", false, cl);
            for (Method init : helper.getDeclaredMethods()) {
                if (!"init".equals(init.getName())) continue;
                init.setAccessible(true);
                m.hookMethod(init, new XposedInterface.Hooker() {
                    @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        if (Boolean.TRUE.equals(loadingGrLut.get()) && chain.getArgs().size() > 0) {
                            Object[] args = argsArray(chain);
                            args[0] = GR_LMT_DIR;
                            return chain.proceed(args);
                        }
                        return chain.proceed();
                    }
                });
            }
        } catch (Throwable t) {
            log("CombineLutHelper.init hook err: " + t);
        }
    }

    private static void hookEffectCaptureStage(MainEntry m, final ClassLoader cl, final SymbolTable sym) {
        final Method putBundle = sym.method("StageRequest.putBundle");
        m.hookMethod(sym.method("GrMode.captureStage"), new XposedInterface.Hooker() {
            @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                Object r = chain.proceed();
                sCurrentMode = chain.getThisObject();
                if (!isGrMode()) return r;
                try {
                    byte[] effect = loadEffectBytes(sym);
                    if (effect == null || effect.length == 0) return r;
                    Class<?> cp = Class.forName("com.oplus.ocs.camera.CameraParameter", false, cl);
                    Object key = cp.getField("GR_MODE_PARAM").get(null);
                    Object request = sym.get("Stage.request", chain.getArg(0));
                    if (request != null) {
                        putBundle.invoke(request, key, effectBundle(effect));
                    }
                } catch (Throwable t) {
                    log("GR effect stage attach failed: " + t);
                }
                return r;
            }
        });
    }

    private static void hookEffectSdkRequest(MainEntry m, final ClassLoader cl, final SymbolTable sym) {
        try {
            Class<?> grCapMode = Class.forName("com.oplus.ocs.camera.producer.mode.GRCapMode", false, cl);
            for (Method upd : grCapMode.getDeclaredMethods()) {
                if (!"updateCaptureRequestTag".equals(upd.getName()) || upd.getParameterTypes().length != 3) continue;
                upd.setAccessible(true);
                m.hookMethod(upd, new XposedInterface.Hooker() {
                    @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        if (isGrMode()) {
                            try {
                                Object builder = chain.getArg(0);
                                Class<?> pk = Class.forName("com.oplus.ocs.camera.metadata.UPreviewKeys", false, cl);
                                Class<?> rk = Class.forName("com.oplus.ocs.camera.metadata.RequestKey", false, cl);
                                Object key = pk.getField("KEY_GR_MODE_PARAM").get(null);
                                Method contain = builder.getClass().getMethod("containCustomKey", rk);
                                if (!Boolean.TRUE.equals(contain.invoke(builder, key))) {
                                    byte[] effect = loadEffectBytes(sym);
                                    if (effect != null && effect.length != 0) {
                                        Method set = builder.getClass().getMethod("set", rk, Object.class);
                                        set.invoke(builder, key, effectBundle(effect));
                                    }
                                }
                            } catch (Throwable t) {
                                log("GR effect request inject err: " + t);
                            }
                        }
                        Object r = chain.proceed();
                        if (isGrMode()) {
                            try {
                                Object tag = chain.getArg(1);
                                Field fParam = tag.getClass().getField("mGrEffectParam");
                                Object cur = fParam.get(tag);
                                if (cur != null && cur.getClass().getMethod("getGrEffectParams").invoke(cur) != null) {
                                    return r;
                                }
                                byte[] effect = loadEffectBytes(sym);
                                if (effect == null || effect.length == 0) return r;
                                Class<?> paramCls = Class.forName(
                                        "com.oplus.ocs.camera.consumer.apsAdapter.adapter.GrEffectParam", false, cl);
                                Object holder = paramCls.getDeclaredConstructor().newInstance();
                                paramCls.getMethod("setGrEffectParams", byte[].class).invoke(holder, (Object) effect);
                                fParam.set(tag, holder);
                            } catch (Throwable t) {
                                log("GR effect tag attach err: " + t);
                            }
                        }
                        return r;
                    }
                });
            }
        } catch (Throwable t) {
            log("GRCapMode updateCaptureRequestTag hook err: " + t);
        }
    }

    private static Bundle effectBundle(byte[] effect) {
        Bundle b = new Bundle();
        b.putByteArray("gr.effect.params", effect);
        return b;
    }

    private static byte[] loadEffectBytes(SymbolTable sym) throws Throwable {
        Object presenter = captureParams(sym);
        if (presenter == null) return null;
        Object panel = SymbolTable.findFieldByType(presenter, sym.cls("GrStylePanel").getName());
        if (panel != null) {
            Object eff = sym.call("GrStylePanel.effect", panel);
            if (eff != null) return structBytes(sym, eff);
        }
        Class<?> tableType = sym.cls("GrEffectTable");
        Object table = SymbolTable.findFieldByType(presenter, tableType.getName());
        if (table == null) table = tableType.getDeclaredConstructor().newInstance();
        Object effect = sym.cls("GrEffect").getDeclaredConstructor(tableType).newInstance(table);
        return structBytes(sym, effect);
    }

    private static byte[] structBytes(SymbolTable sym, Object effect) throws Throwable {
        Object table = sym.call("GrEffect.table", effect);
        ByteBuffer buffer = ((ByteBuffer) sym.call("GrEffectTable.buffer", table)).duplicate();
        buffer.clear();
        byte[] bytes = new byte[buffer.remaining()];
        buffer.get(bytes);
        return bytes;
    }

    // ==================== 3. GrFocalLength ====================

    private static float focalMillimetres(SymbolTable sym, float zoom) throws Throwable {
        synchronized (sFocalStops) {
            if (sFocalStops.isEmpty()) {
                @SuppressWarnings("unchecked") List<String> values = (List<String>) sym.call(
                        "CameraConfig.list", null, "com.oplus.available.sat.all.zoomvalues");
                if (values != null) {
                    for (String val : values) {
                        int open = val.indexOf('(');
                        int close = val.lastIndexOf(')');
                        if (open > 0 && close > open) {
                            sFocalStops.put(
                                    Float.parseFloat(val.substring(0, open).trim()),
                                    Float.parseFloat(val.substring(open + 1, close).trim()));
                        }
                    }
                }
            }
            if (sFocalStops.isEmpty()) return zoom * 23.0f;
            Map.Entry<Float, Float> below = sFocalStops.floorEntry(zoom);
            Map.Entry<Float, Float> above = sFocalStops.ceilingEntry(zoom);
            if (below == null) return above.getValue() * zoom / above.getKey();
            if (above == null) return below.getValue() * zoom / below.getKey();
            if (below.getKey().equals(above.getKey())) return below.getValue();
            return below.getValue() + (above.getValue() - below.getValue())
                    * (zoom - below.getKey()) / (above.getKey() - below.getKey());
        }
    }

    private static void installFocalLength(final MainEntry m, final ClassLoader cl, final SymbolTable sym) throws Throwable {
        final Class<?> bar = Class.forName("com.oplus.camera.feature.zoom.view.ZoomSeekBar", false, cl);

        guard("GR zoom stops", new Runnable() {
            @Override public void run() {
                m.hookMethod(sym.method("ZoomValues.forMode"), new XposedInterface.Hooker() {
                    @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        if ("gr".equals(chain.getArg(0))) {
                            return sym.call("ZoomValues.parseWide", null,
                                    sym.call("CameraConfig.list", null, "com.oplus.available.wide.zoomvalues"));
                        }
                        return chain.proceed();
                    }
                });
            }
        });

        for (Constructor<?> c : bar.getDeclaredConstructors()) {
            c.setAccessible(true);
            m.hookMethod(c, new XposedInterface.Hooker() {
                @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object r = chain.proceed();
                    if (isGrMode()) {
                        try {
                            labelInMillimetres(sym, chain.getThisObject());
                            sym.call("Zoom.relabel", chain.getThisObject());
                        } catch (Throwable ignored) { }
                    }
                    return r;
                }
            });
        }

        final XposedInterface.Hooker relabel = new XposedInterface.Hooker() {
            @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                if (isMillimetreBar(sym, chain.getThisObject())) labelInMillimetres(sym, chain.getThisObject());
                return chain.proceed();
            }
        };
        guard("zoom relabel", new Runnable() {
            @Override public void run() {
                try {
                    m.hookMethod(bar.getDeclaredMethod("setCurrentDisplayText", float.class), relabel);
                } catch (Throwable t) {
                    log("setCurrentDisplayText err: " + t);
                }
                m.hookMethod(sym.method("Zoom.setZoom"), relabel);
                m.hookMethod(sym.method("Zoom.relabel"), relabel);
            }
        });
        guard("zoom format", new Runnable() {
            @Override public void run() { m.hookMethod(sym.method("Zoom.formatZoom"), relabel); }
        });
        guard("zoom hide labels", new Runnable() {
            @Override public void run() { m.hookMethod(sym.method("Zoom.hideLabels"), relabel); }
        });

        guard("zoom chip index", new Runnable() {
            @Override public void run() {
                m.hookMethod(sym.method("Zoom.chipIndex"), new XposedInterface.Hooker() {
                    @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        if (isMillimetreBar(sym, chain.getThisObject())) {
                            return chipIndex(sym, chain.getThisObject(), (Float) chain.getArg(0));
                        }
                        return chain.proceed();
                    }
                });
            }
        });

        guard("zoom label text", new Runnable() {
            @Override public void run() {
                m.hookMethod(sym.method("Zoom.labelText"), new XposedInterface.Hooker() {
                    @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        if (isMillimetreBar(sym, chain.getThisObject())) return chain.getArg(0);
                        return chain.proceed();
                    }
                });
                m.hookMethod(sym.method("Zoom.unitText"), new XposedInterface.Hooker() {
                    @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        String text = (String) chain.getArg(0);
                        if (isGrMode() && text != null && Boolean.TRUE.equals(chain.getArg(1))) {
                            return bareNumber(text);
                        }
                        return chain.proceed();
                    }
                });
            }
        });

        guard("zoom label drawing", new Runnable() {
            @Override public void run() {
                final Method drawUnitText = sym.method("Zoom.drawUnitText");
                XposedInterface.Hooker drawBare = new XposedInterface.Hooker() {
                    @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        if (!isMillimetreBar(sym, chain.getThisObject())) return chain.proceed();
                        try {
                            String text = (String) chain.getArg(4);
                            if (text != null) {
                                drawUnitText.invoke(chain.getThisObject(),
                                        chain.getArg(0), chain.getArg(1), chain.getArg(2), chain.getArg(3),
                                        bareNumber(text));
                            }
                        } catch (Throwable ignored) { }
                        return null;
                    }
                };
                m.hookMethod(sym.method("Zoom.drawLabel"), drawBare);
                m.hookMethod(sym.method("Zoom.drawLabelChecked"), drawBare);
            }
        });

        guard("zoom label cache", new Runnable() {
            @Override public void run() {
                XposedInterface.Hooker dropCache = new XposedInterface.Hooker() {
                    @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        if (isMillimetreBar(sym, chain.getThisObject())) {
                            try {
                                sym.set("Zoom.iconBitmap", chain.getThisObject(), null);
                                sym.set("Zoom.labelBitmap", chain.getThisObject(), null);
                            } catch (Throwable ignored) { }
                        }
                        return chain.proceed();
                    }
                };
                m.hookMethod(sym.method("Zoom.drawText"), dropCache);
                m.hookMethod(sym.method("Zoom.drawIcon"), dropCache);
            }
        });

        guard("zoom label fade", new Runnable() {
            @Override public void run() {
                if (sym.has("ZoomBase.fadeLabels")) {
                    m.hookMethod(sym.method("Zoom.fadeLabels"), new XposedInterface.Hooker() {
                        @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                            if (isMillimetreBar(sym, chain.getThisObject())) return null;
                            return chain.proceed();
                        }
                    });
                }
            }
        });

        guard("zoom label alpha", new Runnable() {
            @Override public void run() {
                m.hookMethod(sym.method("Zoom.drawChip"), new XposedInterface.Hooker() {
                    @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        if (isMillimetreBar(sym, chain.getThisObject())) {
                            try {
                                for (Field alpha : sym.<Field>all("ZoomBase.labelAlpha")) {
                                    alpha.setInt(chain.getThisObject(), 255);
                                }
                                sym.field("ZoomBase.labelVisible").setBoolean(chain.getThisObject(), true);
                            } catch (Throwable ignored) { }
                        }
                        return chain.proceed();
                    }
                });
            }
        });

        guard("zoom unit", new Runnable() {
            @Override public void run() {
                m.hookMethod(sym.method("ZoomUi.setUnit"), new XposedInterface.Hooker() {
                    @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        boolean mm = isGrMode() || "mm".equals(chain.getArg(0));
                        Object r;
                        if (mm) {
                            Object[] args = argsArray(chain);
                            args[0] = "mm";
                            args[1] = Boolean.FALSE;
                            r = chain.proceed(args);
                        } else {
                            r = chain.proceed();
                        }
                        if (mm) {
                            try {
                                Object zb = sym.get("ZoomUi.bar", chain.getThisObject());
                                if (zb != null && bar.isInstance(zb)) labelInMillimetres(sym, zb);
                            } catch (Throwable ignored) { }
                        }
                        return r;
                    }
                });
            }
        });

        guard("GR focal length", new Runnable() {
            @Override public void run() {
                m.hookMethod(sym.method("FocalLength.millimetres"), new XposedInterface.Hooker() {
                    @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        if (isGrMode()) {
                            return Float.valueOf((float) Math.round(
                                    focalMillimetres(sym, (Float) chain.getArg(0))));
                        }
                        return chain.proceed();
                    }
                });
            }
        });
    }

    private static boolean isMillimetreBar(SymbolTable sym, Object bar) {
        if (isGrMode()) {
            labelInMillimetres(sym, bar);
            return true;
        }
        try {
            return "mm".equals(sym.get("Zoom.unit", bar));
        } catch (Throwable t) {
            return false;
        }
    }

    private static void labelInMillimetres(SymbolTable sym, Object bar) {
        try { sym.set("Zoom.unit", bar, "mm"); } catch (Throwable ignored) { }
    }

    private static String bareNumber(String label) {
        return label.replace("\u00d7", "").replace("x", "").replace("X", "").replace("mm", "").trim();
    }

    private static int chipIndex(SymbolTable sym, Object bar, float zoom) {
        List<?> stops = null;
        try {
            Object v = sym.get("Zoom.stops", bar);
            if (v instanceof List) stops = (List<?>) v;
        } catch (Throwable ignored) { }
        int chipCount = 10;
        try {
            Object chips = sym.get("Zoom.chips", bar);
            if (chips instanceof Map) chipCount = ((Map<?, ?>) chips).size();
            else if (chips instanceof List) chipCount = ((List<?>) chips).size();
        } catch (Throwable ignored) { }
        if (stops == null) return 0;
        float ultraWideStop = 0.6f;
        int index = 0;
        for (int i = 0; i < stops.size() && i < chipCount; i++) {
            Object val = stops.get(i);
            if (!(val instanceof Float)) continue;
            float stop = (Float) val;
            boolean passUw = Float.compare(stop, ultraWideStop) == 0 && zoom >= 1.0f && zoom < stop;
            if (!passUw && Float.compare(stop, zoom) > 0) break;
            index = i;
        }
        return index;
    }

    // ==================== 4. GrSnapFocus ====================

    private static float snapDiopters(String snap) {
        if (snap == null || "off".equalsIgnoreCase(snap)) return -1.0f;
        if ("1m".equalsIgnoreCase(snap)) return 1.0f;
        if ("2.5m".equalsIgnoreCase(snap)) return 0.4f;
        if ("5m".equalsIgnoreCase(snap)) return 0.2f;
        if ("\u221e".equals(snap) || "inf".equalsIgnoreCase(snap) || "100".equals(snap)) return 0.0f;
        return -1.0f;
    }

    private static void applySnapToMode(Object mode, String snap, SymbolTable sym) {
        if (mode == null) return;
        try {
            ClassLoader cl = mode.getClass().getClassLoader();
            Class<?> cp = Class.forName("com.oplus.ocs.camera.CameraParameter", false, cl);
            Object focusKey = cp.getField("FOCUS_MODE").get(null);
            float d = snapDiopters(snap);
            if (d < 0.0f) {
                sym.call("Mode.setPreviewParameter", mode, focusKey, Integer.valueOf(4));
                sym.call("Mode.setRequestKey", mode, CaptureRequest.CONTROL_AF_MODE,
                        Integer.valueOf(CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE));
                sym.call("Mode.setRequestKey", mode, CaptureRequest.CONTROL_AF_TRIGGER,
                        Integer.valueOf(CaptureRequest.CONTROL_AF_TRIGGER_CANCEL));
            } else {
                sym.call("Mode.setPreviewParameter", mode, focusKey, Integer.valueOf(0));
                sym.call("Mode.setRequestKey", mode, CaptureRequest.LENS_FOCUS_DISTANCE, Float.valueOf(d));
            }
        } catch (Throwable t) {
            log("snap focus apply failed: " + t);
        }
    }

    private static void installSnapFocus(final MainEntry m, final ClassLoader cl, final SymbolTable sym) {
        guard("snap capture stage", new Runnable() {
            @Override public void run() {
                m.hookMethod(sym.method("GrMode.captureStage"), new XposedInterface.Hooker() {
                    @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        Object r = chain.proceed();
                        if (isGrMode() && snapActive()) applySnapToMode(chain.getThisObject(), sSnapSetting, sym);
                        return r;
                    }
                });
            }
        });
        guard("snap AF mode", new Runnable() {
            @Override public void run() {
                m.hookMethod(sym.method("Mode.afMode"), new XposedInterface.Hooker() {
                    @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        if (isGrMode() && snapActive()) return Integer.valueOf(CaptureRequest.CONTROL_AF_MODE_OFF);
                        return chain.proceed();
                    }
                });
            }
        });
        guard("snap menu click", new Runnable() {
            @Override public void run() {
                m.hookMethod(sym.method("CaptureParams.menuClick"), new XposedInterface.Hooker() {
                    @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        if (SNAP_KEY.equals(chain.getArg(0))) {
                            String val = (String) chain.getArg(1);
                            sSnapSetting = val;
                            try {
                                sym.dataPut(SymbolTable.findDataKey(sym, "Keys.snap", SNAP_KEY), val);
                            } catch (Throwable t) {
                                log("snap setting store failed: " + t);
                            }
                            applySnapToMode(sCurrentMode, val, sym);
                        }
                        return chain.proceed();
                    }
                });
            }
        });
        hookSnapStoredAndMenu(m, cl, sym);
        hookSnapIcons(m, cl);
    }

    private static void hookSnapStoredAndMenu(final MainEntry m, ClassLoader cl, final SymbolTable sym) {
        try {
            m.hookMethod(Application.class.getDeclaredMethod("onCreate"), new XposedInterface.Hooker() {
                @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object r = chain.proceed();
                    ensureDataManagerHooks(m, sym);
                    return r;
                }
            });
        } catch (Throwable t) {
            log("Application.onCreate snap hook err: " + t);
        }
        try {
            Class<?> sc = Class.forName("com.oplus.camera.common.config.CameraSettingsConfig", false, cl);
            final Field mMenuTopList = sc.getDeclaredField("mMenuTopList");
            mMenuTopList.setAccessible(true);
            m.hookMethod(sc.getDeclaredMethod("parseMenuTopSetting"), new XposedInterface.Hooker() {
                @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object r = chain.proceed();
                    @SuppressWarnings("unchecked") List<String> menu = (List<String>) mMenuTopList.get(chain.getThisObject());
                    addSnapBeforeHdr(menu);
                    return r;
                }
            });
            m.hookMethod(sc.getDeclaredMethod("getMenuTopOptionList"), new XposedInterface.Hooker() {
                @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object r = chain.proceed();
                    @SuppressWarnings("unchecked") List<String> menu = (List<String>) r;
                    addSnapBeforeHdr(menu);
                    return r;
                }
            });
            Field parsedField = sc.getDeclaredField("sCameraSettingConfig");
            parsedField.setAccessible(true);
            Object parsed = parsedField.get(null);
            if (parsed != null) {
                @SuppressWarnings("unchecked") List<String> menu = (List<String>) mMenuTopList.get(parsed);
                addSnapBeforeHdr(menu);
            }
        } catch (Throwable t) {
            log("snap top menu hook failed: " + t);
        }
    }

    private static void addSnapBeforeHdr(List<String> menu) {
        if (menu == null) return;
        if (!menu.contains(SNAP_KEY)) {
            int hdr = menu.indexOf("pref_camera_hdr_mode_key");
            if (hdr >= 0) menu.add(hdr, SNAP_KEY);
            else menu.add(SNAP_KEY);
        }
        if (!menu.contains("pref_live_photo_key")) {
            int snapIdx = menu.indexOf(SNAP_KEY);
            if (snapIdx >= 0) menu.add(snapIdx + 1, "pref_live_photo_key");
            else menu.add("pref_live_photo_key");
        }
    }

    private static void ensureDataManagerHooks(MainEntry m, final SymbolTable sym) {
        if (sDataManagerHooked) return;
        sDataManagerHooked = true;
        XposedInterface.Hooker writeHook = new XposedInterface.Hooker() {
            @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                Object key = chain.getArg(0);
                if (key != null) {
                    if (SymbolTable.hasStringField(key, SNAP_KEY)) {
                        sSnapSetting = String.valueOf(chain.getArg(1));
                        applySnapToMode(sCurrentMode, sSnapSetting, sym);
                    } else if (SymbolTable.hasStringField(key, SEEK_BAR_KEY)
                            && "off".equals(chain.getArg(1)) && isGrMode()) {
                        openSoftLightBar(sym);
                    } else if (SymbolTable.hasStringField(key, RATIO_KEY)
                            && RATIO_3_2.equals(chain.getArg(1))) {
                        Object[] args = argsArray(chain);
                        args[1] = "standard";
                        return chain.proceed(args);
                    }
                }
                return chain.proceed();
            }
        };
        try {
            m.hookMethod(sym.method("DataManager.putSync"), writeHook);
            m.hookMethod(sym.method("DataManager.put"), writeHook);
        } catch (Throwable t) {
            log("DataManager write hooks skipped: " + t);
        }
    }

    private static void hookSnapIcons(MainEntry m, ClassLoader cl) {
        XposedInterface.Hooker replace = new XposedInterface.Hooker() {
            @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                Drawable icon = snapModuleIcon((Resources) chain.getThisObject(), (Integer) chain.getArg(0));
                if (icon != null) return icon;
                return chain.proceed();
            }
        };
        try {
            m.hookMethod(Resources.class.getDeclaredMethod("getDrawable", int.class), replace);
            m.hookMethod(Resources.class.getDeclaredMethod("getDrawable", int.class, Resources.Theme.class), replace);
            m.hookMethod(Resources.class.getDeclaredMethod("getDrawableForDensity", int.class, int.class), replace);
            m.hookMethod(Resources.class.getDeclaredMethod(
                    "getDrawableForDensity", int.class, int.class, Resources.Theme.class), replace);
            Class<?> ri = Class.forName("android.content.res.ResourcesImpl", false, cl);
            for (Method lm : ri.getDeclaredMethods()) {
                if (!"loadDrawable".equals(lm.getName())) continue;
                lm.setAccessible(true);
                m.hookMethod(lm, new XposedInterface.Hooker() {
                    @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        int id = 0;
                        Resources res = null;
                        for (Object a : chain.getArgs()) {
                            if (a instanceof Integer && (Integer) a > 0x7f000000) id = (Integer) a;
                            else if (a instanceof Resources) res = (Resources) a;
                        }
                        Drawable icon = snapModuleIcon(res, id);
                        if (icon != null) return icon;
                        return chain.proceed();
                    }
                });
            }
        } catch (Throwable t) {
            log("snap icon hooks failed: " + t);
        }
    }

    private static Drawable snapModuleIcon(Resources hostRes, int id) {
        if (hostRes == null || id == 0 || Boolean.TRUE.equals(sLoadingModuleDrawable.get())) return null;
        try {
            String name = hostRes.getResourceEntryName(id);
            if (name == null || !name.startsWith("snap_switch_")) return null;
            Context mod = moduleContext();
            if (mod == null || hostRes == mod.getResources()) return null;
            int modId = mod.getResources().getIdentifier(name, "drawable", MODULE_PACKAGE);
            if (modId == 0) return null;
            sLoadingModuleDrawable.set(Boolean.TRUE);
            try {
                Drawable icon = mod.getDrawable(modId);
                return icon == null ? null : icon.mutate();
            } finally {
                sLoadingModuleDrawable.remove();
            }
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Context moduleContext() {
        if (sModuleContext == null) {
            synchronized (GrHooks.class) {
                if (sModuleContext == null) {
                    try {
                        Class<?> at = Class.forName("android.app.ActivityThread");
                        Application app = (Application) at.getMethod("currentApplication").invoke(null);
                        if (app != null) {
                            sModuleContext = app.createPackageContext(MODULE_PACKAGE, Context.CONTEXT_IGNORE_SECURITY);
                        }
                    } catch (Throwable t) {
                        log("moduleContext err: " + t);
                    }
                }
            }
        }
        return sModuleContext;
    }

    // ==================== 5. GrRatioGuard ====================

    private static void installRatioGuard(final MainEntry m, ClassLoader cl, final SymbolTable sym) {
        guard("GR photo ratio", new Runnable() {
            @Override public void run() {
                m.hookMethod(sym.method("GrMode.photoRatio"), new XposedInterface.Hooker() {
                    @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        Object r = chain.proceed();
                        return RATIO_3_2.equals(r) ? "standard" : r;
                    }
                });
            }
        });
        guard("ratio menu", new Runnable() {
            @Override public void run() {
                XposedInterface.Hooker dropMenu = new XposedInterface.Hooker() {
                    @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        if (RATIO_KEY.equals(chain.getArg(0)) && chain.getArg(1) instanceof String[]) {
                            String[] vals = (String[]) chain.getArg(1);
                            List<String> kept = new ArrayList<String>();
                            for (String v : vals) if (!RATIO_3_2.equals(v)) kept.add(v);
                            if (kept.size() != vals.length) {
                                if (kept.isEmpty()) return null;
                                Object[] args = argsArray(chain);
                                args[1] = kept.toArray(new String[0]);
                                return chain.proceed(args);
                            }
                        }
                        return chain.proceed();
                    }
                };
                for (Method method : sym.<Method>all("SettingsUi.setOptionsImpl")) {
                    m.hookMethod(method, dropMenu);
                }
            }
        });
        guard("stored ratio read", new Runnable() {
            @Override public void run() {
                XposedInterface.Hooker readHook = new XposedInterface.Hooker() {
                    @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        Object r = chain.proceed();
                        Object key = chain.getArg(0);
                        if (key != null && SymbolTable.hasStringField(key, RATIO_KEY) && RATIO_3_2.equals(r)) {
                            return "standard";
                        }
                        return r;
                    }
                };
                m.hookMethod(sym.method("DataManager.get"), readHook);
                m.hookMethod(sym.method("DataManager.getOr"), readHook);
            }
        });
    }

    // ==================== 6. GrShutterSound ====================

    private static void installShutterSound(MainEntry m, ClassLoader cl, final String moduleApkPath) {
        try {
            Method load = SoundPool.class.getDeclaredMethod("load", Context.class, int.class, int.class);
            m.hookMethod(load, new XposedInterface.Hooker() {
                @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Context ctx = (Context) chain.getArg(0);
                    int resId = (Integer) chain.getArg(1);
                    String name = emptyGrSoundName(ctx, resId);
                    if (name != null) {
                        try {
                            File file = extractGrSound(ctx, moduleApkPath, name);
                            if (file != null) {
                                return ((SoundPool) chain.getThisObject()).load(
                                        file.getPath(), (Integer) chain.getArg(2));
                            }
                        } catch (Throwable t) {
                            log("GR sound " + name + " unavailable: " + t);
                        }
                    }
                    return chain.proceed();
                }
            });
        } catch (Throwable t) {
            log("GrShutterSound hook err: " + t);
        }
    }

    private static String emptyGrSoundName(Context ctx, int resId) {
        if (ctx == null || resId == 0) return null;
        for (String name : GR_SOUNDS) {
            int expected = ctx.getResources().getIdentifier(name, "raw", ctx.getPackageName());
            if (resId != expected) continue;
            try {
                AssetFileDescriptor afd = ctx.getResources().openRawResourceFd(resId);
                try {
                    return afd.getLength() > 0 ? null : name;
                } finally {
                    afd.close();
                }
            } catch (Throwable t) {
                return name;
            }
        }
        return null;
    }

    private static File extractGrSound(Context ctx, String apkPath, String name) throws Exception {
        if (apkPath == null) return null;
        File out = new File(ctx.getCacheDir(), "jiege_" + name + ".ogg");
        if (out.isFile() && out.length() > 0) return out;
        ZipFile zf = new ZipFile(new File(apkPath));
        try {
            ZipEntry e = zf.getEntry("assets/gr_sounds/" + name + ".ogg");
            if (e == null) return null;
            InputStream in = zf.getInputStream(e);
            File tmp = new File(ctx.getCacheDir(), "jiege_" + name + ".ogg.tmp");
            FileOutputStream fos = new FileOutputStream(tmp);
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) >= 0) fos.write(buf, 0, n);
            fos.close();
            in.close();
            if (!tmp.renameTo(out)) return tmp;
            return out;
        } finally {
            zf.close();
        }
    }

    // ==================== 7. StockSoftLight + ExpandedFilterMenu + GrSoftLightEntry ====================

    private static void installSoftLightLists(MainEntry m, SymbolTable sym, final String mode, final String listsOf) {
        List<Method> lists = sym.all("SoftLight.typesForMode");
        for (Method method : lists) {
            m.hookMethod(method, new XposedInterface.Hooker() {
                @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    if (mode.equals(chain.getArg(1))) {
                        Object[] args = argsArray(chain);
                        args[1] = listsOf;
                        return chain.proceed(args);
                    }
                    return chain.proceed();
                }
            });
        }
        log("soft light lists installed for " + mode + ": " + lists.size());
    }

    private static void installSoftLightCapture(MainEntry m, ClassLoader cl, SymbolTable sym, final String mode)
            throws Throwable {
        final Method capture = sym.method("FilterPresenter.captureRequest");
        final Method softLightIndex = sym.method("FilterPresenter.softLightIndex");
        final Field modeName = sym.field("FeaturePresenter.modeName");
        final Field stageBuilder = sym.field("Stage.builder");
        final Method putReq = sym.method("StageRequest.put");
        Class<?> util = Class.forName("com.oplus.camera.filter.FilterUtil", false, cl);
        final int noneIndex = util.getField("sSoftLightNoneIndex").getInt(null);
        Class<?> cp = Class.forName("com.oplus.ocs.camera.CameraParameter", false, cl);
        final Object openKey = cp.getField("SOFT_LIGHT_OPEN").get(null);

        m.hookMethod(capture, new XposedInterface.Hooker() {
            @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                Object r = chain.proceed();
                if (mode.equals(modeName.get(chain.getThisObject()))) {
                    int idx = (Integer) softLightIndex.invoke(chain.getThisObject());
                    if (idx != noneIndex) {
                        putReq.invoke(stageBuilder.get(chain.getArg(0)), openKey, Boolean.TRUE);
                        if (sSoftLightAnswered.add("capture " + mode)) {
                            log("soft light opened for " + mode + " capture, idx=" + idx);
                        }
                    }
                }
                return r;
            }
        });
    }

    @SuppressWarnings("unchecked")
    private static void installSoftLightPanel(
            MainEntry m, ClassLoader cl, final SymbolTable sym, final String mode, final String panelAs) {
        final boolean[] softLight = new boolean[1];
        final boolean[] opening = new boolean[1];
        final WeakReference<Object>[] openPresenter = new WeakReference[1];

        m.hookMethod(sym.method("FilterPresenter.openSoftLight"), new XposedInterface.Hooker() {
            @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                boolean mine = mode.equals(sym.get("FeaturePresenter.modeName", chain.getThisObject()));
                if (mine) {
                    opening[0] = true;
                    openPresenter[0] = new WeakReference<Object>(chain.getThisObject());
                }
                try {
                    return chain.proceed();
                } finally {
                    if (mine) opening[0] = false;
                }
            }
        });
        m.hookMethod(sym.method("FilterMenu.setSoftLight"), new XposedInterface.Hooker() {
            @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                softLight[0] = Boolean.TRUE.equals(chain.getArg(0));
                if (!softLight[0]) openPresenter[0] = null;
                return chain.proceed();
            }
        });
        m.hookMethod(sym.method("FilterMenu.show"), new XposedInterface.Hooker() {
            @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                if (softLight[0] && mode.equals(chain.getArg(0))) {
                    Object[] args = argsArray(chain);
                    args[0] = panelAs;
                    return chain.proceed(args);
                }
                return chain.proceed();
            }
        });
        try {
            Class<?> cCls = Class.forName(CONTAINER, false, cl);
            Class<?> vsCls = Class.forName(CONTAINER + "$VisibilityState", false, cl);
            m.hookMethod(cCls.getDeclaredMethod("setVisibilityState", vsCls), new XposedInterface.Hooker() {
                @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object r = chain.proceed();
                    if (opening[0] || openPresenter[0] == null) return r;
                    String state = String.valueOf(chain.getArg(0));
                    if (!"FADING_OUT".equals(state) && !"HIDDEN".equals(state)) return r;
                    Object presenter = openPresenter[0].get();
                    if (presenter == null) {
                        openPresenter[0] = null;
                        return r;
                    }
                    try {
                        if (SymbolTable.findFieldByType(menuOf(sym, presenter), CONTAINER) != chain.getThisObject()) {
                            return r;
                        }
                        openPresenter[0] = null;
                        Object menu = menuOf(sym, presenter);
                        if (menu != null) sym.call("FilterMenu.setSoftLight", menu, Boolean.FALSE);
                        sym.set("FilterPresenter.softLightMenu", presenter, Boolean.FALSE);
                    } catch (Throwable t) {
                        log("soft light hide cleanup err: " + t);
                    }
                    return r;
                }
            });
        } catch (Throwable t) {
            log("soft light container hook err: " + t);
        }
        m.hookMethod(sym.method("CaptureParams.onModeSwitch"), new XposedInterface.Hooker() {
            @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                if (openPresenter[0] != null) {
                    Object presenter = openPresenter[0].get();
                    if (presenter == null) {
                        openPresenter[0] = null;
                    } else {
                        try {
                            Object stage = chain.getArg(0);
                            if (stage != null && (Integer) sym.get("ModeSwitchStage.stage", stage) == 2
                                    && !mode.equals(sym.get("ModeSwitchStage.toMode", stage))) {
                                openPresenter[0] = null;
                                Object menu = menuOf(sym, presenter);
                                if (menu != null) sym.call("FilterMenu.setSoftLight", menu, Boolean.FALSE);
                                sym.set("FilterPresenter.softLightMenu", presenter, Boolean.FALSE);
                            }
                        } catch (Throwable ignored) { }
                    }
                }
                return chain.proceed();
            }
        });
    }

    private static void installSoftLightEntry(MainEntry m, ClassLoader cl, final SymbolTable sym) {
        installExpandedFilterMenu(m, sym);
        try {
            Class<?> cCls = Class.forName(CONTAINER, false, cl);
            Class<?> vsCls = Class.forName(CONTAINER + "$VisibilityState", false, cl);
            m.hookMethod(cCls.getDeclaredMethod("setVisibilityState", vsCls), new XposedInterface.Hooker() {
                @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object r = chain.proceed();
                    if (!sSoftLightIconExpanded) return r;
                    String state = String.valueOf(chain.getArg(0));
                    if (!"FADING_OUT".equals(state) && !"HIDDEN".equals(state)) return r;
                    try {
                        Activity activity = (Activity) modeActivity(sCurrentMode);
                        Object features = activity == null ? null : sym.call("FeatureManager.of", null, activity);
                        Object presenter = features == null ? null : sym.call("FeatureManager.filter", features);
                        if (presenter == null
                                || SymbolTable.findFieldByType(menuOf(sym, presenter), CONTAINER) != chain.getThisObject()) {
                            return r;
                        }
                        sSoftLightIconExpanded = false;
                        collapseFilterMenu(sym);
                    } catch (Throwable t) {
                        log("GR soft light bar close err: " + t);
                    }
                    return r;
                }
            });
        } catch (Throwable t) {
            log("installSoftLightEntry hookHide err: " + t);
        }
    }

    private static void openSoftLightBar(final SymbolTable sym) {
        try {
            Activity activity = (Activity) modeActivity(sCurrentMode);
            if (activity == null) return;
            Object features = sym.call("FeatureManager.of", null, activity);
            final Object presenter = features == null ? null : sym.call("FeatureManager.filter", features);
            if (presenter == null) return;
            sym.call("FilterPresenter.openSoftLight", presenter, Boolean.TRUE);
            expandFilterMenu(sym, activity, SOFT_LIGHT_MENU, new Runnable() {
                @Override public void run() {
                    try {
                        sym.call("FilterMenu.hideAnimated", menuOf(sym, presenter), Boolean.TRUE);
                    } catch (Throwable t) {
                        log("GR soft light bar hide err: " + t);
                    }
                }
            });
            sSoftLightIconExpanded = (sHideMenu != null);
        } catch (Throwable t) {
            log("openSoftLightBar err: " + t);
        }
    }

    private static Object menuOf(SymbolTable sym, Object presenter) throws Throwable {
        return sym.call("FilterMenuHolder.menu", sym.get("FilterPresenter.menus", presenter));
    }

    private static synchronized void installExpandedFilterMenu(MainEntry m, final SymbolTable sym) {
        if (sExpandedMenuInstalled) return;
        sExpandedMenuInstalled = true;
        trackByActivity(m, sym.cls("EffectPanelUi"), sEffectPanels);
        trackByActivity(m, sym.cls("ControlUi"), sControlUis);
        try {
            m.hookMethod(sym.cls("EffectPanelBase").getDeclaredMethod("isExpanded"), new XposedInterface.Hooker() {
                @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object r = chain.proceed();
                    if (sHideMenu != null && chain.getThisObject() == sExpandedPanel.get()) return Boolean.TRUE;
                    return r;
                }
            });
        } catch (Throwable t) {
            log("EffectPanelBase.isExpanded err: " + t);
        }
        m.hookMethod(sym.method("EffectPanelBase.revoke"), new XposedInterface.Hooker() {
            @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                Runnable hide = sHideMenu;
                if (hide != null && chain.getThisObject() == sExpandedPanel.get()) {
                    try { hide.run(); } catch (Throwable t) { log("menu revoke failed: " + t); }
                }
                return chain.proceed();
            }
        });
    }

    private static void trackByActivity(MainEntry m, Class<?> type, final Map<Object, WeakReference<Object>> map) {
        for (Constructor<?> c : type.getDeclaredConstructors()) {
            c.setAccessible(true);
            m.hookMethod(c, new XposedInterface.Hooker() {
                @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object r = chain.proceed();
                    for (Object arg : chain.getArgs()) {
                        Activity a = arg instanceof Context ? unwrapActivity((Context) arg) : null;
                        if (a == null && arg != null && !(arg instanceof Context)) {
                            try { a = (Activity) SymbolTable.findFieldByType(arg, "android.app.Activity"); }
                            catch (Throwable ignored) { }
                        }
                        if (a != null) {
                            map.put(a, new WeakReference<Object>(chain.getThisObject()));
                            return r;
                        }
                    }
                    return r;
                }
            });
        }
    }

    private static Activity unwrapActivity(Context ctx) {
        while (ctx instanceof ContextWrapper) {
            if (ctx instanceof Activity) return (Activity) ctx;
            ctx = ((ContextWrapper) ctx).getBaseContext();
        }
        return null;
    }

    private static void expandFilterMenu(SymbolTable sym, Activity activity, String key, Runnable hide) throws Throwable {
        WeakReference<Object> ref = sEffectPanels.get(activity);
        Object panel = ref == null ? null : ref.get();
        if (panel == null) return;
        if (sHideMenu != null) collapseFilterMenu(sym);
        sym.call("EffectPanelUi.expand", panel, key);
        sExpandedPanel = new WeakReference<Object>(panel);
        sExpandedKey = key;
        sHideMenu = hide;
        WeakReference<Object> cref = sControlUis.get(activity);
        Object control = cref == null ? null : cref.get();
        if (control != null) {
            sHiddenControls = new HiddenControls(control, activity,
                    (View) sym.get("ControlUi.sideShutterView", control));
            sym.call("ControlUi.hideControls", control, Boolean.TRUE);
        }
    }

    private static void collapseFilterMenu(SymbolTable sym) {
        Object panel = sExpandedPanel.get();
        String key = sExpandedKey;
        sExpandedPanel = new WeakReference<Object>(null);
        sExpandedKey = null;
        sHideMenu = null;
        if (panel == null) return;
        try {
            HiddenControls h = sHiddenControls;
            sHiddenControls = null;
            Object control = h == null ? null : h.control.get();
            if (control != null) {
                if (h.mainShutter) sym.call("ControlUi.mainShutter", control, View.VISIBLE, CONTROLS_ANIMATION);
                if (h.thumbnail) sym.call("ControlUi.thumbnail", control, View.VISIBLE, CONTROLS_ANIMATION);
                if (h.switchCamera) sym.call("ControlUi.switchCamera", control, View.VISIBLE, CONTROLS_ANIMATION);
                if (h.sideShutter) sym.call("ControlUi.sideShutter", control, View.VISIBLE);
                sym.call("ControlUi.sideShutterEnabled", control, Boolean.valueOf(h.sideShutterEnabled));
            }
            sym.call("EffectPanelUi.collapse", panel, key, Boolean.TRUE, Boolean.TRUE);
        } catch (Throwable t) {
            log("effect panel collapse err: " + t);
        }
    }

    private static final class HiddenControls {
        final WeakReference<Object> control;
        final boolean mainShutter, thumbnail, switchCamera, sideShutter, sideShutterEnabled;

        HiddenControls(Object control, Activity activity, View side) {
            this.control = new WeakReference<Object>(control);
            this.mainShutter = isVis(activity, "shutter_button");
            this.thumbnail = isVis(activity, "thumbnail");
            this.switchCamera = isVis(activity, "switch_camera_button");
            this.sideShutter = side != null && side.getVisibility() == View.VISIBLE;
            this.sideShutterEnabled = side == null || side.isEnabled();
        }

        private static boolean isVis(Activity a, String idName) {
            int id = a.getResources().getIdentifier(idName, "id", CAMERA_PKG);
            View v = id == 0 ? null : a.findViewById(id);
            return v != null && v.getVisibility() == View.VISIBLE;
        }
    }

    private static Method findMethodNamed(Class<?> cls, String name, int nParams) {
        for (Class<?> c = cls; c != null; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                if (name.equals(m.getName()) && m.getParameterTypes().length == nParams) {
                    m.setAccessible(true);
                    return m;
                }
            }
        }
        return null;
    }

    // ==================== GALLERY GR WATERMARK ====================

    static void installGallery(final MainEntry m, final ClassLoader cl, String moduleApkPath) {
        final SymbolTable sym = SymbolTable.load(moduleApkPath, "gallery", cl);
        if (sym.count() == 0) {
            GalleryHooks.log("GR gallery symbol table empty");
            return;
        }
        try {
            Method cfgB = sym.method("Config.getBoolean");
            Class<?> cfgCls = cfgB.getDeclaringClass();
            XposedInterface.Hooker cfgHook = new XposedInterface.Hooker() {
                @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    String key = null;
                    for (Object a : chain.getArgs()) {
                        if (a instanceof String) { key = (String) a; break; }
                    }
                    if ("feature_is_camera_gr_supported".equals(key)
                            || "feature_is_support_hassel_watermark".equals(key)) {
                        return Boolean.TRUE;
                    }
                    if ("feature_is_support_uhdr_transform".equals(key)
                            && !new File("/data/data/com.coloros.gallery3d/files/x10port_editor_jump_fix_off").exists()) {
                        return Boolean.FALSE;
                    }
                    return chain.proceed();
                }
            };
            int hooked = 0;
            for (Method mm : cfgCls.getDeclaredMethods()) {
                if (mm.getReturnType() == boolean.class
                        && ("a".equals(mm.getName()) || "b".equals(mm.getName()) || "c".equals(mm.getName()))) {
                    mm.setAccessible(true);
                    m.hookMethod(mm, cfgHook);
                    hooked++;
                }
            }
            GalleryHooks.log("gallery Config.getBoolean hooked=" + hooked + " on " + cfgCls.getName());
        } catch (Throwable t) {
            GalleryHooks.log("gallery GR feature gate err: " + t);
        }
        try {
            m.hookMethod(sym.method("CameraInfo.doubleSelect"), new XposedInterface.Hooker() {
                @Override public Object intercept(XposedInterface.Chain chain) {
                    return Boolean.TRUE;
                }
            });
            GalleryHooks.log("gallery CameraInfo.doubleSelect hooked");
        } catch (Throwable t) {
            GalleryHooks.log("gallery GR doubleSelect err: " + t);
        }
        try {
            Class<?> sp = Class.forName("android.app.SharedPreferencesImpl");
            m.hookMethod(sp.getDeclaredMethod("getBoolean", String.class, boolean.class), new XposedInterface.Hooker() {
                @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object k = chain.getArg(0);
                    if (k instanceof String && ((String) k).contains("is_camera_gr_supported")) {
                        return Boolean.TRUE;
                    }
                    return chain.proceed();
                }
            });
        } catch (Throwable t) {
            GalleryHooks.log("gallery SP hook err: " + t);
        }
        try {
            m.hookMethod(sym.method("AssetStyleSource.open"), new XposedInterface.Hooker() {
                @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    String asset = (String) sym.get("AssetStyleSource.name", chain.getThisObject());
                    String fn = grStyleFileName(asset);
                    if (fn != null) {
                        File style = new File(GALLERY_STYLE_DIR, fn);
                        if (style.isFile()) return new FileInputStream(style);
                    }
                    return chain.proceed();
                }
            });
            GalleryHooks.log("gallery AssetStyleSource.open hooked");
        } catch (Throwable t) {
            GalleryHooks.log("gallery GR AssetStyleSource err: " + t);
        }
        // Hook WatermarkCameraSection (cameraStyles + onCreate + refreshStyles) matching OmniCam GrGalleryWatermark
        try {
            m.hookMethod(sym.method("Section.cameraStyles"), new XposedInterface.Hooker() {
                @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    if (openedFromGr(sym, chain.getThisObject())) return Boolean.TRUE;
                    return chain.proceed();
                }
            });
            m.hookMethod(sym.method("Section.onCreate"), new XposedInterface.Hooker() {
                @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object r = chain.proceed();
                    try {
                        Object self = chain.getThisObject();
                        if (openedFromGr(sym, self)) {
                            sym.call("Section.refreshStyles", self);
                            Object rootObj = sym.get("Editing.container", self);
                            if (rootObj instanceof android.view.View) {
                                android.view.View root = (android.view.View) rootObj;
                                android.view.View grChip = childViewByName(root, "watermark_camera_rm_gr_chip");
                                if (grChip != null) {
                                    try { grChip.getClass().getMethod("setChecked", boolean.class).invoke(grChip, Boolean.TRUE); } catch (Throwable ignored) {}
                                }
                                android.view.View picChip = childViewByName(root, "watermark_camera_rm_pic_chip");
                                if (picChip != null) {
                                    try { picChip.getClass().getMethod("setChecked", boolean.class).invoke(picChip, Boolean.FALSE); } catch (Throwable ignored) {}
                                }
                                setChildVis(root, "camera_rm_chip_group", android.view.View.VISIBLE);
                                setChildVis(root, "camera_realme_gr_style_layout", android.view.View.VISIBLE);
                            }
                        }
                    } catch (Throwable ignored) { }
                    return r;
                }
            });
            m.hookMethod(sym.method("Section.refreshStyles"), new XposedInterface.Hooker() {
                @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object r = chain.proceed();
                    try {
                        Object rootObj = sym.get("Editing.container", chain.getThisObject());
                        if (rootObj instanceof android.view.View) {
                            android.view.View root = (android.view.View) rootObj;
                            setChildVis(root, "camera_lumo_style_layout", android.view.View.GONE);
                            setChildVis(root, "camera_rm_chip_group", android.view.View.VISIBLE);
                            setChildVis(root, "camera_realme_gr_style_layout", android.view.View.VISIBLE);
                        }
                    } catch (Throwable ignored) { }
                    return r;
                }
            });
            GalleryHooks.log("gallery WatermarkCameraSection (cameraStyles/onCreate/refreshStyles) hooked");
        } catch (Throwable t) {
            GalleryHooks.log("gallery WatermarkCameraSection err: " + t);
        }
        hookGalleryArtwork(m, cl);
        hookGallerySectionAndBrand(m, sym);
        GalleryHooks.log("gallery GR watermark hooks installed");
    }

    private static boolean openedFromGr(SymbolTable sym, Object section) {
        if (section == null) return false;
        try {
            Context ctx = (Context) sym.get("Editing.context", section);
            while (ctx instanceof android.content.ContextWrapper && !(ctx instanceof Activity)) {
                ctx = ((android.content.ContextWrapper) ctx).getBaseContext();
            }
            return ctx instanceof Activity && ((Activity) ctx).getIntent() != null
                    && "gr".equals(((Activity) ctx).getIntent().getStringExtra("ai_master_watermark_mode_name"));
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static android.view.View childViewByName(android.view.View root, String idName) {
        if (root == null) return null;
        int id = root.getResources().getIdentifier(idName, "id", root.getContext().getPackageName());
        return id > 0 ? root.findViewById(id) : null;
    }

    private static void setChildVis(android.view.View root, String idName, int vis) {
        android.view.View v = childViewByName(root, idName);
        if (v != null) v.setVisibility(vis);
    }

    private static String grStyleFileName(String asset) {
        if (asset == null || !asset.startsWith(STYLE_ASSET_PREFIX)) return null;
        String name = asset.substring(STYLE_ASSET_PREFIX.length());
        if (!name.startsWith("gr_style_") || !name.endsWith(".json")
                || name.indexOf('/') >= 0 || name.indexOf('\\') >= 0) {
            return null;
        }
        return name;
    }

    private static File grArtworkFile(Resources res, int id) {
        if (res == null || id == 0) return null;
        try {
            String name = res.getResourceEntryName(id);
            if (name == null || !(name.startsWith("realme_gr") || name.startsWith("sketch_realme_gr")
                    || name.startsWith("sketch_camera_realme_gr") || name.startsWith("watermark_camera_realme_gr"))) {
                return null;
            }
            File f = new File(GALLERY_STYLE_DIR, name + ".webp");
            return f.isFile() ? f : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void hookGalleryArtwork(MainEntry m, ClassLoader cl) {
        try {
            XposedInterface.Hooker rawHook = new XposedInterface.Hooker() {
                @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    File f = grArtworkFile((Resources) chain.getThisObject(), (Integer) chain.getArg(0));
                    if (f != null) return new FileInputStream(f);
                    return chain.proceed();
                }
            };
            m.hookMethod(Resources.class.getDeclaredMethod("openRawResource", int.class), rawHook);
            m.hookMethod(Resources.class.getDeclaredMethod("openRawResource", int.class, TypedValue.class), rawHook);

            XposedInterface.Hooker drawHook = new XposedInterface.Hooker() {
                @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Resources res = (Resources) chain.getThisObject();
                    File f = grArtworkFile(res, (Integer) chain.getArg(0));
                    if (f != null) {
                        Bitmap bm = BitmapFactory.decodeFile(f.getAbsolutePath());
                        if (bm != null) return new BitmapDrawable(res, bm);
                    }
                    return chain.proceed();
                }
            };
            m.hookMethod(Resources.class.getDeclaredMethod("getDrawable", int.class, Resources.Theme.class), drawHook);
            m.hookMethod(Resources.class.getDeclaredMethod(
                    "getDrawableForDensity", int.class, int.class, Resources.Theme.class), drawHook);
            try {
                Class<?> rc = Class.forName("androidx.core.content.res.ResourcesCompat", false, cl);
                m.hookMethod(rc.getDeclaredMethod("getDrawable", Resources.class, int.class, Resources.Theme.class),
                        new XposedInterface.Hooker() {
                            @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                                Resources res = (Resources) chain.getArg(0);
                                File f = grArtworkFile(res, (Integer) chain.getArg(1));
                                if (f != null) {
                                    Bitmap bm = BitmapFactory.decodeFile(f.getAbsolutePath());
                                    if (bm != null) return new BitmapDrawable(res, bm);
                                }
                                return chain.proceed();
                            }
                        });
            } catch (Throwable ignored) { }
            try {
                Class<?> ri = Class.forName("android.content.res.ResourcesImpl", false, null);
                for (Method lm : ri.getDeclaredMethods()) {
                    if (!"loadDrawable".equals(lm.getName())) continue;
                    lm.setAccessible(true);
                    m.hookMethod(lm, new XposedInterface.Hooker() {
                        @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                            Resources res = null;
                            Integer id = null;
                            for (Object arg : chain.getArgs()) {
                                if (arg instanceof Resources) res = (Resources) arg;
                                else if (arg instanceof Integer && ((Integer) arg).intValue() > 0x7f000000) id = (Integer) arg;
                            }
                            if (res != null && id != null) {
                                File f = grArtworkFile(res, id.intValue());
                                if (f != null) {
                                    Bitmap bm = BitmapFactory.decodeFile(f.getAbsolutePath());
                                    if (bm != null) return new BitmapDrawable(res, bm);
                                }
                            }
                            return chain.proceed();
                        }
                    });
                }
            } catch (Throwable ignored) { }

            XposedInterface.Hooker decodeHook = new XposedInterface.Hooker() {
                @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    File f = grArtworkFile((Resources) chain.getArg(0), (Integer) chain.getArg(1));
                    if (f != null) {
                        BitmapFactory.Options opts = chain.getArgs().size() > 2
                                ? (BitmapFactory.Options) chain.getArg(2) : null;
                        Bitmap bm = BitmapFactory.decodeFile(f.getAbsolutePath(), opts);
                        if (bm != null) return bm;
                    }
                    return chain.proceed();
                }
            };
            m.hookMethod(BitmapFactory.class.getDeclaredMethod("decodeResource", Resources.class, int.class), decodeHook);
            m.hookMethod(BitmapFactory.class.getDeclaredMethod(
                    "decodeResource", Resources.class, int.class, BitmapFactory.Options.class), decodeHook);
        } catch (Throwable t) {
            GalleryHooks.log("gallery GR artwork hook err: " + t);
        }
    }

    private static void hookGallerySectionAndBrand(MainEntry m, final SymbolTable sym) {
        final ThreadLocal<Boolean> parsingGr = new ThreadLocal<Boolean>();
        try {
            m.hookMethod(sym.method("Extend.parse"), new XposedInterface.Hooker() {
                @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object ext = chain.getArg(0);
                    boolean isGr = ext instanceof Map && ((Map<?, ?>) ext).get("gr.effect.info") != null;
                    if (isGr) parsingGr.set(Boolean.TRUE);
                    try {
                        return chain.proceed();
                    } finally {
                        if (isGr) parsingGr.remove();
                    }
                }
            });
            m.hookMethod(sym.method("Brand.isRealme"), new XposedInterface.Hooker() {
                @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    if (Boolean.TRUE.equals(parsingGr.get())) return Boolean.TRUE;
                    return chain.proceed();
                }
            });
        } catch (Throwable t) {
            GalleryHooks.log("gallery GR brand bypass err: " + t);
        }
        try {
            m.hookMethod(sym.method("Personalized.setup"), new XposedInterface.Hooker() {
                @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object r = chain.proceed();
                    try {
                        String style = (String) sym.get("Personalized.style", chain.getThisObject());
                        if (style != null && style.startsWith("gr_style_")) {
                            @SuppressWarnings("unchecked") List<Integer> labels =
                                    (List<Integer>) sym.get("Personalized.labels", chain.getThisObject());
                            Context ctx = (Context) sym.get("Editing.context", chain.getThisObject());
                            if (labels != null && ctx != null) {
                                int modelId = ctx.getResources().getIdentifier(
                                        "picture_editor_text_watermark_model", "string", ctx.getPackageName());
                                if (modelId != 0 && !labels.contains(modelId)) {
                                    labels.add(0, Integer.valueOf(modelId));
                                }
                            }
                        }
                    } catch (Throwable ignored) { }
                    return r;
                }
            });
        } catch (Throwable t) {
            GalleryHooks.log("gallery GR model label err: " + t);
        }
    }
}
