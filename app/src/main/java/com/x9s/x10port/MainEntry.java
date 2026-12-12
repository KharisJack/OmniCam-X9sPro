package com.x9s.x10port;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import android.net.Uri;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;

/**
 * X9s Pro (PME110 / COS17) 上把 X10 的「清透 / 琥珀」滤镜塞进滤镜列表的最小实验模块。
 *
 * 原理（静态分析结论，见 COS17_X10移植_进展记录.md 第 10 节）：
 *   滤镜列表由 com.oplus.camera.filter.FilterGroupManager.initFromIpu() 从 IPU/SDK
 *   回传的 HashMap<模式, List<HashMap>> 构建，条目字段是
 *   "drawing_item_filter_type"(String) 与 "drawing_item_filter_name"(Integer 资源 id)。
 *   设备上加载的是 X9s 版 unit SDK jar，其中没有 qing_tou/hu_po 的代码，
 *   所以这里在 APK 侧直接把条目补进要构建的 list。
 */
public class MainEntry extends XposedModule {

    private static final String TAG = "X10Port";
    private static final String TARGET_PKG = "com.oplus.camera";

    private static final String KEY_QINGTOU_HUPO = "com.oplus.feature.qingtou.hupo.filter.support";

    /** 功能注册表里给 X9s 补上的 X10 独占功能名 */
    private static final String EXTRA_FEATURE = "com.oplus.camera.feature.ai_composition";

    /** 调色盘相关开关：清透/琥珀走的就是调色盘(CombineLut)管线，模块里没开，这里直接打开 */
    private static final String[] PALETTE_KEYS = new String[] {
            "com.oplus.feature.color.palette.support",
            "com.oplus.ipu.color.palette.texture.support",
            "com.oplus.palette.capture.enable",
    };

    /** 已装相机 APK(7.006.420) 的滤镜 R.string fallback IDs（运行时优先用 getIdentifier 动态解析） */
    private static final int ID_QING_TOU = 0x7f1102e7;
    private static final int ID_HU_PO = 0x7f1102ce;
    private static final int ID_HAI_DAO = 0x7f1102c9;
    private static final int ID_SHAN_YE = 0x7f1102ec;
    private static final int ID_CHENG_SHI = 0x7f1102ba;
    /** Muse Master Color Science synthetic string IDs (answered by Resources.getString hook) */
    private static final int ID_MUSE_HNCS = 0x7f700001;
    private static final int ID_MUSE_LEICA_M9 = 0x7f700002;
    private static final int ID_MUSE_LUMIX_NEO = 0x7f700003;
    private static final int ID_MUSE_CANON_R5 = 0x7f700004;
    private static final int ID_MUSE_AGX_FILM = 0x7f700005;
    private static final int ID_MUSE_PORTRA = 0x7f700006;
    private static final int ID_MUSE_50D = 0x7f700007;
    private static volatile boolean sMuseLabelsHooked;
    /** 对照组：一条 SDK 本来就认识、本来就有效果的滤镜（800t.bin，标签用相机里现成的"霓虹"） */
    private static final int ID_NEON = 0x7f1102da;

    private static int resolveCameraStringId(Object ctxObj, String name, int fallback) {
        try {
            if (ctxObj instanceof android.content.Context) {
                android.content.Context c = (android.content.Context) ctxObj;
                int id = c.getResources().getIdentifier(name, "string", c.getPackageName());
                if (id != 0) return id;
            }
        } catch (Throwable ignored) { }
        return fallback;
    }

    private static final String[] DEFAULT_FILTER_ORDER = new String[] {
            "default",
            "island.cube.rgb.bin",
            "mountains.cube.rgb.bin",
            "city.cube.rgb.bin",
            "qing_tou.bin",
            "hu_po.bin",
            "portra400_normal.bin",
            "positive_normal.bin",
            "fuji-nc.bin",
            "fuji_cc.bin",
            "fuji-proNegHi.bin",
            "800t.bin",
            "ccd_base_cold.bin",
            "ccd_base_warm.bin",
            "blackandwhite_HC_normal.bin",
            "fuji-eterna-v2.cube.rgb.bin",
            "meicam.child.bin",
            "Serenity.cube.rgb.bin",
            "natural.cube.rgb.bin",
            "gourmet.cube.rgb.bin",
            "vivid-cool.cube.rgb.bin"
    };

    private static String extractFilterType(Object item) {
        if (item == null) return "";
        if (item instanceof java.util.Map) {
            Object v = ((java.util.Map<?, ?>) item).get("drawing_item_filter_type");
            if (v instanceof String) return (String) v;
        }
        try {
            java.lang.reflect.Field f = item.getClass().getDeclaredField("mType");
            f.setAccessible(true);
            Object v = f.get(item);
            if (v instanceof String) return (String) v;
        } catch (Throwable ignored) { }
        try {
            java.lang.reflect.Method m = item.getClass().getMethod("getType");
            Object v = m.invoke(item);
            if (v instanceof String) return (String) v;
        } catch (Throwable ignored) { }
        return String.valueOf(item);
    }

    private static void reorderFilterList(Object ctxObj, List<Object> list) {
        if (list == null || list.size() <= 2) return;
        final java.util.HashMap<String, Integer> rank = new java.util.HashMap<String, Integer>();
        rank.put("default", Integer.valueOf(0));
        String orderText = null;
        if (ctxObj instanceof android.content.Context) {
            try {
                android.os.Bundle b = ((android.content.Context) ctxObj).getContentResolver().call(
                        ConfigProvider.URI, ConfigProvider.METHOD_GET_ALL, null, null);
                if (b != null) {
                    String s = b.getString("filter_order", "");
                    if (s != null && !s.trim().isEmpty()) {
                        orderText = s;
                    }
                }
            } catch (Throwable ignored) { }
        }
        if (orderText != null) {
            int idx = 1;
            for (String line : orderText.split("\n")) {
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#")) continue;
                int bar = line.indexOf('|');
                String key = (bar >= 0 ? line.substring(0, bar) : line).trim();
                if (!key.isEmpty() && !rank.containsKey(key)) {
                    rank.put(key, Integer.valueOf(idx++));
                }
            }
        } else {
            java.io.File cfg = new java.io.File("/data/data/com.oplus.camera/files/x10port_filter_order.txt");
            if (cfg.isFile()) {
                java.io.BufferedReader br = null;
                try {
                    br = new java.io.BufferedReader(new java.io.FileReader(cfg));
                    String line;
                    int idx = 1;
                    while ((line = br.readLine()) != null) {
                        line = line.trim();
                        if (line.isEmpty() || line.startsWith("#")) continue;
                        int bar = line.indexOf('|');
                        String key = (bar >= 0 ? line.substring(0, bar) : line).trim();
                        if (!key.isEmpty() && !rank.containsKey(key)) {
                            rank.put(key, Integer.valueOf(idx++));
                        }
                    }
                } catch (Throwable ignored) {
                } finally {
                    if (br != null) { try { br.close(); } catch (Throwable ignored) {} }
                }
            } else {
                for (int i = 0; i < DEFAULT_FILTER_ORDER.length; i++) {
                    rank.put(DEFAULT_FILTER_ORDER[i], Integer.valueOf(i));
                }
            }
        }
        final java.util.IdentityHashMap<Object, Integer> origPos = new java.util.IdentityHashMap<Object, Integer>();
        for (int i = 0; i < list.size(); i++) {
            origPos.put(list.get(i), Integer.valueOf(i));
        }
        java.util.Collections.sort(list, new java.util.Comparator<Object>() {
            @Override public int compare(Object a, Object b) {
                Integer ra = rank.get(extractFilterType(a));
                Integer rb = rank.get(extractFilterType(b));
                int ia = ra != null ? ra.intValue() : 10000;
                int ib = rb != null ? rb.intValue() : 10000;
                if (ia != ib) return ia - ib;
                Integer pa = origPos.get(a);
                Integer pb = origPos.get(b);
                return (pa != null ? pa.intValue() : 0) - (pb != null ? pb.intValue() : 0);
            }
        });
    }

    /**
     * 对照开关（判定"柔光页面空白"是否由调色盘代码路径引起）：
     * 存在 /data/data/com.oplus.camera/files/x10port_palette_off 时，
     * app 侧与 SDK 侧的调色盘开关一律按 0 回答 —— 柔光入口会自然回来、调色盘入口消失。
     */
    private static final boolean PALETTE_OFF =
            new java.io.File("/data/data/com.oplus.camera/files/x10port_palette_off").exists()
            || new java.io.File("/data/user/0/com.oplus.camera/files/x10port_palette_off").exists();

    /** 只读探针总开关（默认关）。建 /data/data/com.oplus.camera/files/x10port_probe 打开。 */
    private static final boolean PROBE =
            new java.io.File("/data/data/com.oplus.camera/files/x10port_probe").exists()
            || new java.io.File("/data/user/0/com.oplus.camera/files/x10port_probe").exists();

    /** 强制把 mbPaletteEnable 视为 true（仅用于定位静态调色盘是否卡在“开关没亮”）。 */
    private static final boolean PALETTE_FORCE =
            new java.io.File("/data/data/com.oplus.camera/files/x10port_palette_force").exists()
            || new java.io.File("/data/user/0/com.oplus.camera/files/x10port_palette_force").exists()
            || new java.io.File("/sdcard/x10port_palette_force").exists();

    /** 只保留滤镜注入 + POP 资源，去掉会引发 UI 异常的 feature/探针 hook。 */
    private static final boolean FILTER_ONLY =
            new java.io.File("/sdcard/x10port_filter_only").exists()
            || new java.io.File("/data/user/0/com.oplus.camera/files/x10port_filter_only").exists();

    private volatile String mModuleApkPath;

    /** 给 GalleryHooks 等辅助类用的 hook 入口。 */
    XposedInterface.HookHandle hookMethod(java.lang.reflect.Executable e, XposedInterface.Hooker h) {
        return hook(e).intercept(h);
    }

    String getModuleApkPath() {
        if (mModuleApkPath != null) return mModuleApkPath;
        try {
            android.content.pm.ApplicationInfo ai = getModuleApplicationInfo();
            if (ai != null && ai.sourceDir != null) {
                mModuleApkPath = ai.sourceDir;
                return mModuleApkPath;
            }
        } catch (Throwable ignored) { }
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            android.app.Application app = (android.app.Application) at.getMethod("currentApplication").invoke(null);
            if (app != null) {
                android.content.pm.ApplicationInfo ai = app.getPackageManager().getApplicationInfo("com.x9s.x10port", 0);
                if (ai != null) mModuleApkPath = ai.sourceDir;
            }
        } catch (Throwable ignored) { }
        return mModuleApkPath;
    }

    @Override
    public void onModuleLoaded(XposedModuleInterface.ModuleLoadedParam param) {
        try {
            android.content.pm.ApplicationInfo ai = getModuleApplicationInfo();
            if (ai != null) mModuleApkPath = ai.sourceDir;
        } catch (Throwable ignored) { }
        log("module loaded, process=" + safe(param == null ? null : param.getProcessName())
                + " apk=" + mModuleApkPath);
    }

    @Override
    public void onPackageLoaded(XposedModuleInterface.PackageLoadedParam param) {
        if (param == null) {
            return;
        }
        if (GalleryHooks.PKG.equals(param.getPackageName())) {
            GalleryHooks.install(this, param.getDefaultClassLoader());
            return;
        }
        if (!TARGET_PKG.equals(param.getPackageName())) {
            return;
        }
        ClassLoader cl = param.getDefaultClassLoader();
        // 最小模式：/sdcard/x10port_minimal 存在时，只保留「调色盘/APS」与「抓 LUT」两个
        // 行为性 hook，去掉 ai_composition 强制、滤镜注入、探针等。
        // 用途：定位"点按对焦 / 上滑悬浮菜单 / 返回手势 / 二级菜单关闭后底栏消失"这些 UI 问题
        // 是否由模块的功能强制引起。
        boolean minimal = isMinimal();
        log("package loaded: " + TARGET_PKG + " minimal=" + minimal);

        if (!minimal) {
            try {
                hookFilterGroupManager(cl);
            } catch (Throwable t) {
                log("hook FilterGroupManager failed: " + t);
            }
            try {
                hookPopResources(cl);
            } catch (Throwable t) {
                log("hook POP resources failed: " + t);
            }
            try {
                hookPopCaptureCheck(cl);
            } catch (Throwable t) {
                log("hook PopCaptureCheck failed: " + t);
            }
            try {
                hookAlgoCfgMiss(cl);
            } catch (Throwable t) {
                log("hook AlgoCfgMiss failed: " + t);
            }
            try {
                hookTiltShiftCapture(cl);
            } catch (Throwable t) {
                log("hook TiltShiftCapture failed: " + t);
            }
            if (!new java.io.File(
                    "/data/data/com.oplus.camera/files/x10port_front_zoom_off").exists()) {
                // NOTE: Do NOT hook getSupportFunction("pref_front_zoom_key") unconditionally!
                // Stock gm.a3.getSupportFunction ALREADY checks isFrontCamera() && CameraConfig
                // ("front.camera.auto.zoom.support" / "front.camera.wide.zoom.support").
                // Forcing pref_front_zoom_key=true on rear camera corrupts rear ZoomSeekBar$i.i & animation!
                try {
                    hookFrontZoomMax(cl);
                } catch (Throwable t) {
                    log("hook FrontZoomMax failed: " + t);
                }
            }
            try {
                hookPreviewHdrRatio(cl);
            } catch (Throwable t) {
                log("hook PreviewHdrRatio failed: " + t);
            }
            try {
                hookVideoFrameRate(cl);
            } catch (Throwable t) {
                log("hook VideoFrameRate failed: " + t);
            }
            try {
                hookPopHdrCapture(cl);
            } catch (Throwable t) {
                log("hook PopHdrCapture failed: " + t);
            }
            try {
                hookPopUltraHdr(cl);
            } catch (Throwable t) {
                log("hook PopUltraHdr failed: " + t);
            }
            if (!new java.io.File("/data/data/com.oplus.camera/files/x10port_gr_off").exists()) {
                try {
                    GrHooks.installCamera(this, cl, getModuleApkPath());
                } catch (Throwable t) {
                    log("hook GrHooks failed: " + t);
                }
            }
            try {
                hookDirectModeLaunch(cl);
            } catch (Throwable t) {
                log("hook DirectModeLaunch failed: " + t);
            }
            if (!new java.io.File("/data/data/com.oplus.camera/files/x10port_pop_pld_off").exists()) {
                try {
                    PopHooks.installCamera(this, cl, getModuleApkPath());
                } catch (Throwable t) {
                    log("hook PopHooks failed: " + t);
                }
            }
            try {
                OpusCameraHooks.installCamera(this, cl, getModuleApkPath());
            } catch (Throwable t) {
                log("hook OpusCameraHooks failed: " + t);
            }
            try {
                VibeHooks.installCamera(this, cl);
            } catch (Throwable t) {
                log("hook VibeHooks failed: " + t);
            }
            try {
                hookPopProModeName(cl);
            } catch (Throwable t) {
                log("hook PopProModeName failed: " + t);
            }
        }
        if (!minimal && !FILTER_ONLY) {
            try {
                hookCameraConfig(cl);
            } catch (Throwable t) {
                log("hook CameraConfig failed: " + t);
            }
            try {
                hookSdkTagType(cl);
            } catch (Throwable t) {
                log("hook SDK getTagType failed: " + t);
            }
            try {
                hookSpies(cl);
            } catch (Throwable t) {
                log("hook spies failed: " + t);
            }
            try {
                hookCaptureDump(cl);
            } catch (Throwable t) {
                log("hook capture dump failed: " + t);
            }
            try {
                hookParamSet(cl);
            } catch (Throwable t) {
                log("hook param set failed: " + t);
            }
            try {
                hookFeatureQuery(cl);
            } catch (Throwable t) {
                log("hook feature query failed: " + t);
            }
            try {
                hookFeatureConfigAdapter(cl);
            } catch (Throwable t) {
                log("hook FeatureConfigureAdapter failed: " + t);
            }
        }
        try {
            hookSdkConfig(cl);
        } catch (Throwable t) {
            log("hook SDK CameraConfigHelper failed: " + t);
        }
        try {
            hookApsAlgoList(cl);
        } catch (Throwable t) {
            log("hook APS algo list failed: " + t);
        }
        try {
            hookCombineLut(cl);
        } catch (Throwable t) {
            log("hook CombineLut failed: " + t);
        }
        try {
            hookSoftLightMenu(cl);
        } catch (Throwable t) {
            log("hook soft light menu failed: " + t);
        }
        try {
            hookFeatureSwitches(cl);
        } catch (Throwable t) {
            log("hook feature switches failed: " + t);
        }
        try {
            hookFlashProbe(cl);
        } catch (Throwable t) {
            log("hook flash probe failed: " + t);
        }
        try {
            hookReno17FlashPipeline(cl);
        } catch (Throwable t) {
            log("hook Reno17FlashPipeline failed: " + t);
        }
        // 探针默认关闭（会把 logcat/日志文件刷爆），需要时建这个文件再重启相机：
        //   /data/data/com.oplus.camera/files/x10port_probe
        if (PROBE) {
            try {
                hookSoftLightProbe(cl, minimal);
            } catch (Throwable t) {
                log("hook soft light probe failed: " + t);
            }
        }
    }

    /** 只读：记录 App 往 CaptureRequest 里写的 flash 相关 key（值变化才记），判断亮度值到底有没有发出去。 */
    private void hookFlashProbe(ClassLoader cl) throws Throwable {
        Class<?> b = Class.forName("android.hardware.camera2.CaptureRequest$Builder", false, null);
        Method set = b.getDeclaredMethod("set", android.hardware.camera2.CaptureRequest.Key.class, Object.class);
        final HashMap<String, String> last = new HashMap<String, String>();
        hook(set).intercept(new XposedInterface.Hooker() {
            @Override
            public Object intercept(XposedInterface.Chain chain) throws Throwable {
                try {
                    Object k = chain.getArg(0);
                    String name = ((android.hardware.camera2.CaptureRequest.Key<?>) k).getName();
                    if (name.contains("flash") || name.contains("Flash")
                            || name.contains("aeMode") || name.contains("aePrecapture")
                            || name.contains("enableZsl") || name.contains("aeLock")
                            || name.contains("precollect") || name.contains("pre_collect")
                            || name.contains("camera.mode") || name.contains("dol")
                            || name.contains("shdr") || name.contains("hdr.mode")) {
                        Object v = chain.getArg(1);
                        String s = (v instanceof int[]) ? java.util.Arrays.toString((int[]) v)
                                : (v instanceof long[]) ? java.util.Arrays.toString((long[]) v)
                                : (v instanceof byte[]) ? java.util.Arrays.toString((byte[]) v) : String.valueOf(v);
                        boolean alwaysLog = name.contains("aePrecapture")
                                || name.contains("enableZsl")
                                || name.contains("flash.snapshot");
                        if (alwaysLog || !s.equals(last.get(name))) {
                            last.put(name, s);
                            log("FLASHREQ " + name + " = " + s);
                            if ("com.oplus.flash.IntensityControl".equals(name)) {
                                publishFlashLevel(v);
                            }
                            if ("com.oplus.camera.mode".equals(name) && "retro_camera_mode".equals(v)
                                    && !new java.io.File("/data/data/com.oplus.camera/files/x10port_no_r17_flash").exists()) {
                                log("R17FLASH CaptureRequest com.oplus.camera.mode: retro_camera_mode -> photo_mode");
                            }
                        }
                        if ("com.oplus.camera.mode".equals(name) && "retro_camera_mode".equals(v)
                                && !new java.io.File("/data/data/com.oplus.camera/files/x10port_no_r17_flash").exists()) {
                            return chain.proceedWith(chain.getThisObject(), k, "photo_mode");
                        }
                    }
                } catch (Throwable ignored) {
                }
                return chain.proceed();
            }
        });
        log("flash probe hooked " + set);
    }

    /**
     * 闪光灯亮度滑条（1~3）→ 写到私有文件，由 root 守护进程 flashd.sh（inotifyd 监听）换算成
     * vendor.flash_mf_duty。X9s 的 HAL 没有 X10 的 custom flash flow，只能走 MTK 手动主闪属性。
     * 覆盖写同一 inode（不能先删后建，否则 inotify 监听失效）。
     */
    private static void publishFlashLevel(Object v) {
        int lv = -1;
        if (v instanceof Integer) lv = (Integer) v;
        else if (v instanceof int[] && ((int[]) v).length > 0) lv = ((int[]) v)[0];
        else if (v instanceof Byte) lv = (Byte) v;
        else if (v instanceof byte[] && ((byte[]) v).length > 0) lv = ((byte[]) v)[0];
        if (lv < 1 || lv > 3) return;
        java.io.FileOutputStream out = null;
        try {
            out = new java.io.FileOutputStream("/data/data/com.oplus.camera/files/x10_flash_level", false);
            out.write(("" + lv + "\n").getBytes());
        } catch (Throwable t) {
            log("flash level publish failed: " + t);
        } finally {
            try { if (out != null) out.close(); } catch (Throwable ignored) { }
        }
    }

    private static boolean isMinimal() {
        // onPackageLoaded 触发得很早，那时 app 往往还看不到 /sdcard；
        // 私有目录（root 可写、app 一定能读）作为主判据，/sdcard 作为备用。
        if (new java.io.File("/data/data/com.oplus.camera/files/x10port_minimal").exists()) {
            return true;
        }
        if (new java.io.File("/data/user/0/com.oplus.camera/files/x10port_minimal").exists()) {
            return true;
        }
        return new java.io.File("/sdcard/x10port_minimal").exists();
    }

    /**
     * 把 aps_algo_color_palette 补进「送给 APS 的算法链」。
     *
     * 依据（2026-10-03 实机取证，见 COS17_X10移植_进展记录.md 第 15 节）：
     *   ① APSClient.addFrameBuff 的参数里 `palette_capture_enable = true` —— 键确实到了 APS；
     *   ② 请求 tag 上 `mbPaletteEnable = true` —— SDK 自己也知道调色盘是开着的；
     *   ③ 但 `mApsAlgoFlags`（就是 APS 参数 KEY_CAPTURE_ALGO_LIST）里从来没有
     *      aps_algo_color_palette，12MP 和 25MP 超清优先两种模式都一样；
     *   ④ SDK 里 ParameterKeys.ALGO_NAME_COLOR_PALETTE 只声明、零引用 ——
     *      App 侧永远不会加它，按设计本该由 APS 内部那句
     *      "refFrame inject aps_algo_color_palette from palette_capture_enable" 注入。
     *
     * 而 X9s 的 libAlgoProcess.so 里这条算法的实现是完整的
     * （aps_algo_color_palette / aps_subalgo_color_palette / [palette][disk] palette capture ok|degrade），
     * 所以这里只要把名字补进数组即可，不需要动任何二进制。
     *
     * 两个字段都是 public：
     *   com.oplus.ocs.camera.common.util.CameraRequestTag.mbPaletteEnable : boolean
     *   com.oplus.ocs.camera.common.util.CameraRequestTag.mApsAlgoFlags   : String[]
     */
    private static final String ALGO_COLOR_PALETTE = "aps_algo_color_palette";
    private static final String ALGO_BASIC_TONE = "aps_algo_basic_tone";
    static volatile boolean sInRetroMode = false;
    static volatile Object sActiveBaseMode = null;
    private static volatile boolean sRetroFisheyeOpen = false;

    private void hookApsAlgoList(ClassLoader cl) {
        try {
            final Class<?> tagCls = Class.forName(
                    "com.oplus.ocs.camera.common.util.CameraRequestTag", false, cl);
            final Field fPalette = tagCls.getField("mbPaletteEnable");
            final Field fUltraHdr = tagCls.getField("mbUltraHdrEnable");
            final Field fApsTag = tagCls.getField("mApsRequestTag");
            final Field fCamId = tagCls.getField("mRearFrontCameraId");
            final Field fAlgos = tagCls.getField("mApsAlgoFlags");
            Field tmpCapMode = null;
            try {
                tmpCapMode = tagCls.getField("mCaptureMode");
            } catch (Throwable ignored) {
            }
            final Field fCaptureMode = tmpCapMode;
            final Field fFishEye = findField(tagCls, "mbFishEyeEnable");
            final Field fRetroFishEye = findField(tagCls, "mRetroFilterFishEyeEnable");
            if (fFishEye != null) fFishEye.setAccessible(true);
            if (fRetroFishEye != null) fRetroFishEye.setAccessible(true);
            hookRetroFisheyeTracker(cl);
            log("APSALGO fields ok: " + fPalette + " / " + fApsTag + " / " + fCamId);

            final Object algoKey = Class.forName(
                    "com.oplus.ocs.camera.common.util.ParameterKeys", false, cl)
                    .getField("KEY_CAPTURE_ALGO_LIST").get(null);
            final Method getMode = Class.forName(
                    "com.oplus.ocs.camera.consumer.ApsDataConvert", false, cl)
                    .getMethod("getApsModeName", String.class, int.class);

            // 参照 OmniCam-Aura：注入前先问 SDK 的算法开关配置，这个 mode/camera 支不支持调色盘
            Method getSupport = null;
            for (String cn : new String[] {
                    "com.oplus.ocs.camera.consumer.apsAdapter.config.AlgoSwitchConfig",
                    "com.oplus.ocs.camera.appinterface.adapter.CameraAlgoSwitchConfig" }) {
                try {
                    getSupport = Class.forName(cn, false, cl)
                            .getMethod("getSupportCaptureAlgo", String.class, int.class, String.class);
                    log("APSALGO AlgoSwitchConfig = " + cn);
                    break;
                } catch (Throwable ignored) {
                }
            }
            final Method fSupport = getSupport;

            Class<?> proc = Class.forName(
                    "com.oplus.ocs.camera.consumer.ApsProcessor", false, cl);
            Method target = null;
            for (Method m : proc.getDeclaredMethods()) {
                if ("createMetaItemInfo".equals(m.getName()) && m.getParameterTypes().length == 1) {
                    target = m;
                    break;
                }
            }
            if (target == null) {
                log("APSALGO createMetaItemInfo not found");
                return;
            }
            target.setAccessible(true);
            log("hooking " + target);
            hook(target).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object tag = chain.getArg(0);
                    boolean palette = false;
                    boolean isRetro = false;
                    boolean isFisheye = false;
                    String mode = null;
                    int camId = -1;
                    boolean supported = false;
                    if (tag != null && tagCls.isInstance(tag)) {
                        try {
                            palette = fPalette.getBoolean(tag);
                        } catch (Throwable ignored) {
                        }
                        try {
                            Object cm = fCaptureMode == null ? null : fCaptureMode.get(tag);
                            isRetro = sInRetroMode || "retro_camera_mode".equals(cm);
                            if (isRetro) {
                                boolean b1 = fFishEye != null && fFishEye.getBoolean(tag);
                                boolean b2 = fRetroFishEye != null && fRetroFishEye.getBoolean(tag);
                                isFisheye = sRetroFisheyeOpen || b1 || b2;
                            }
                        } catch (Throwable ignored) {
                        }
                        if (PALETTE_FORCE) {
                            palette = true;
                            try {
                                fUltraHdr.setBoolean(tag, false);
                                log("APSALGO ultraHdr forced false for palette");
                            } catch (Throwable e) {
                                log("APSALGO ultraHdr force failed " + e);
                            }
                        }
                        try {
                            Object apsTag = fApsTag.get(tag);
                            Object modeName = call(apsTag, "mModeName");
                            camId = fCamId.getInt(tag);
                            mode = (String) getMode.invoke(null, modeName, Integer.valueOf(camId));
                            if (fSupport != null) {
                                supported = ((Boolean) fSupport.invoke(null, mode,
                                        Integer.valueOf(camId), ALGO_COLOR_PALETTE)).booleanValue();
                            }
                        } catch (Throwable e) {
                            log("APSALGO query err " + e);
                        }
                        if (!palette) {
                            log("APSALGO SKIP palette=false supported=" + supported
                                    + " mode=" + mode + " cam=" + camId
                                    + " force=" + PALETTE_FORCE);
                        } else {
                            // 路线①：改「输入字段」。这台设备的 SDK 上，只有走这条路
                            // APS 的 found algo 里才会出现 aps_algo_color_palette。
                            try {
                                String[] cur = (String[]) fAlgos.get(tag);
                                String[] upd = insertPalette(cur);
                                if (cur != null && upd != cur) {
                                    fAlgos.set(tag, upd);
                                    log("APSALGO FIELD supported=" + supported + " mode=" + mode
                                            + " n=" + cur.length + "->" + upd.length);
                                }
                            } catch (Throwable e) {
                                log("APSALGO field err " + e);
                            }
                        }
                        if (isRetro && !isFisheye) {
                            try {
                                String[] cur = (String[]) fAlgos.get(tag);
                                String[] upd = insertBasicTone(cur);
                                if (cur != null && upd != cur) {
                                    fAlgos.set(tag, upd);
                                    log("POP BASICTONE FIELD mode=" + mode
                                            + " n=" + cur.length + "->" + upd.length);
                                }
                            } catch (Throwable e) {
                                log("POP BASICTONE field err " + e);
                            }
                        } else if (isRetro && isFisheye) {
                            try {
                                if (fUltraHdr.getBoolean(tag)) {
                                    fUltraHdr.setBoolean(tag, false);
                                }
                                log("POP FISHEYE -> mbUltraHdrEnable=false mode=" + mode);
                            } catch (Throwable e) {
                                log("POP FISHEYE ultraHdr clear err " + e);
                            }
                        }
                    }
                    Object ret = chain.proceed();
                    if (!palette && !isRetro) {
                        return ret;
                    }
                    try {
                        // 路线②：改「结果 meta item」（参考实现的做法，双保险）
                        Object cur = call(ret, "get", algoKey);
                        if (!(cur instanceof String[])) {
                            if (palette) {
                                log("APSALGO meta.get=" + (cur == null ? "null" : cur.getClass().getName())
                                        + " supported=" + supported + " mode=" + mode);
                            }
                            return ret;
                        }
                        String[] original = (String[]) cur;
                        String[] updated = original;
                        if (palette) {
                            updated = insertPalette(updated);
                        }
                        if (isRetro && !isFisheye) {
                            updated = insertBasicTone(updated);
                        }
                        if (updated == original) {
                            if (palette) {
                                log("APSALGO meta already present supported=" + supported + " mode=" + mode);
                            }
                            return ret;
                        }
                        call(ret, "setParameter", algoKey, updated);
                        log((palette ? "APSALGO META" : "POP BASICTONE META")
                                + " supported=" + supported + " mode=" + mode + " cam=" + camId
                                + " n=" + original.length + "->" + updated.length
                                + " " + java.util.Arrays.toString(updated));
                    } catch (Throwable e) {
                        log("APSALGO err " + e);
                    }
                    return ret;
                }
            });
        } catch (Throwable e) {
            log("hook APSALGO failed: " + e);
        }
    }

    private static String[] insertAlgoBefore(String[] algorithms, String algoName,
            String firstAnchor, String secondAnchor) {
        if (algorithms == null) {
            return null;
        }
        int insertion = algorithms.length;
        for (int i = 0; i < algorithms.length; i++) {
            if (algoName.equals(algorithms[i])) {
                return algorithms;
            }
            if (insertion == algorithms.length
                    && (firstAnchor.equals(algorithms[i]) || secondAnchor.equals(algorithms[i]))) {
                insertion = i;
            }
        }
        String[] result = new String[algorithms.length + 1];
        System.arraycopy(algorithms, 0, result, 0, insertion);
        result[insertion] = algoName;
        System.arraycopy(algorithms, insertion, result, insertion + 1,
                algorithms.length - insertion);
        return result;
    }

    /**
     * 参照 OmniCam-Aura 的 PaletteCaptureAlgorithms：插在第一个 face_info / post_proc 之前，
     * 与 APS 自己 APSRefFrameProcessor 的做法一致（顺序敏感）。
     */
    private static String[] insertPalette(String[] algorithms) {
        return insertAlgoBefore(algorithms, ALGO_COLOR_PALETTE, "aps_algo_face_info", "aps_algo_post_proc");
    }

    private static String[] insertBasicTone(String[] algorithms) {
        return insertAlgoBefore(algorithms, ALGO_BASIC_TONE, "aps_algo_filter", "aps_algo_rotate_mirror");
    }

    private static String[] moveAlgoBefore(String[] algorithms, String target, String anchor) {
        if (algorithms == null) {
            return null;
        }
        int tIdx = -1;
        int aIdx = -1;
        for (int i = 0; i < algorithms.length; i++) {
            if (target.equals(algorithms[i])) tIdx = i;
            if (anchor.equals(algorithms[i])) aIdx = i;
        }
        if (tIdx < 0 || aIdx < 0 || tIdx < aIdx) {
            return algorithms;
        }
        String[] res = new String[algorithms.length];
        int w = 0;
        for (int i = 0; i < algorithms.length; i++) {
            if (i == aIdx) {
                res[w++] = target;
            }
            if (i == tIdx) {
                continue;
            }
            res[w++] = algorithms[i];
        }
        return res;
    }

    private void hookRetroFisheyeTracker(ClassLoader cl) {
        try {
            Class<?> cls = Class.forName("com.oplus.ocs.camera.ipusdk.processunit.BaseProcessUnitSDK", false, cl);
            Field tmpKeyName = null;
            for (Method m : cls.getDeclaredMethods()) {
                if ("setProcessParameter".equals(m.getName()) && m.getParameterTypes().length == 2) {
                    m.setAccessible(true);
                    final Field[] keyNameField = new Field[1];
                    hook(m).intercept(new XposedInterface.Hooker() {
                        @Override
                        public Object intercept(XposedInterface.Chain chain) throws Throwable {
                            try {
                                Object key = chain.getArg(0);
                                if (key != null) {
                                    if (keyNameField[0] == null) {
                                        Field f = findField(key.getClass(), "mKeyName");
                                        if (f != null) {
                                            f.setAccessible(true);
                                            keyNameField[0] = f;
                                        }
                                    }
                                    Object name = keyNameField[0] != null ? keyNameField[0].get(key) : null;
                                    if ("retro_ccd_fisheye_open".equals(name)) {
                                        boolean on = Boolean.TRUE.equals(chain.getArg(1));
                                        if (sRetroFisheyeOpen != on) {
                                            sRetroFisheyeOpen = on;
                                            log("POP FISHEYE state -> " + on);
                                        }
                                    }
                                }
                            } catch (Throwable ignored) {
                            }
                            return chain.proceed();
                        }
                    });
                    log("hooked BaseProcessUnitSDK.setProcessParameter for fisheye tracker");
                    break;
                }
            }
        } catch (Throwable t) {
            log("hookRetroFisheyeTracker err " + t);
        }
    }

    /** 反射调方法：先 public，再沿继承链找 declared。 */
    private static Object call(Object o, String name, Object... args) throws Throwable {
        Throwable last = null;
        for (Method m : o.getClass().getMethods()) {
            if (!m.getName().equals(name) || m.getParameterTypes().length != args.length) {
                continue;
            }
            try {
                return m.invoke(o, args);
            } catch (Throwable t) {
                last = t;
            }
        }
        Class<?> c = o.getClass();
        while (c != null) {
            for (Method m : c.getDeclaredMethods()) {
                if (!m.getName().equals(name) || m.getParameterTypes().length != args.length) {
                    continue;
                }
                m.setAccessible(true);
                try {
                    return m.invoke(o, args);
                } catch (Throwable t) {
                    last = t;
                }
            }
            c = c.getSuperclass();
        }
        throw last != null ? last : new NoSuchMethodException(name);
    }

    /** 读一个字段（先 public 再 declared）。 */
    private static Object call(Object o, String fieldName) throws Throwable {
        Class<?> c = o.getClass();
        while (c != null) {
            try {
                Field f = c.getDeclaredField(fieldName);
                f.setAccessible(true);
                return f.get(o);
            } catch (NoSuchFieldException ignored) {
            }
            c = c.getSuperclass();
        }
        throw new NoSuchFieldException(fieldName);
    }

    private static boolean containsStr(String[] arr, String v) {
        if (arr == null) {
            return false;
        }
        for (String s : arr) {
            if (v.equals(s)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 保底方案 B：把「调色盘合成出来的 3D LUT」抓下来，准备做成普通滤镜。
     *
     * 依据：普通滤镜（qing_tou/hu_po/portra400）在静态成片里是有效的，而 APS 的
     * 调色盘 sub-algo 在 X9s 的 libAlgoProcess.so 里没被调度（见进展记录第 16 节）。
     * 调色盘 LUT 由 App 侧 CombineLutJNI.processV3(...) 计算，返回 float[]；
     * 这里只 hook 它的返回值，把整个 float[] 原样 dump 到文件，等实机再转成
     * filters_lut 下的 .bin 并注册成滤镜。
     */
    private static final String LUT_DUMP =
            "/sdcard/Android/data/com.oplus.camera/files/palette_lut.f32";

    private void hookCombineLut(ClassLoader cl) {
        try {
            Class<?> jni = Class.forName(
                    "com.oplus.camera.combinelut.CombineLutJNI", false, cl);
            Method target = null;
            for (Method m : jni.getDeclaredMethods()) {
                if ("processV3".equals(m.getName()) && m.getParameterTypes().length == 9) {
                    target = m;
                    break;
                }
            }
            if (target == null) {
                log("CombineLutJNI.processV3 not found");
                return;
            }
            target.setAccessible(true);
            log("hooking " + target);
            hook(target).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object ret = chain.proceed();
                    try {
                        if (ret instanceof float[]) {
                            float[] f = (float[]) ret;
                            log("COMBINELUT n=" + f.length + " i0="
                                    + fmt(chain.getArg(0)) + "," + fmt(chain.getArg(1))
                                    + "," + fmt(chain.getArg(2)) + "," + fmt(chain.getArg(3))
                                    + " f0=" + fmt(chain.getArg(4)) + "," + fmt(chain.getArg(5))
                                    + "," + fmt(chain.getArg(6)));
                            saveLut(f);
                        } else {
                            log("COMBINELUT ret=" + (ret == null ? "null" : ret.getClass().getName()));
                        }
                    } catch (Throwable e) {
                        log("COMBINELUT dump err " + e);
                    }
                    return ret;
                }
            });
        } catch (Throwable e) {
            log("hook COMBINELUT failed: " + e);
        }
    }

    private static void saveLut(float[] f) {
        try {
            java.nio.ByteBuffer bb = java.nio.ByteBuffer.allocate(f.length * 4);
            bb.order(java.nio.ByteOrder.LITTLE_ENDIAN);
            for (float v : f) {
                bb.putFloat(v);
            }
            java.io.FileOutputStream fos = new java.io.FileOutputStream(LUT_DUMP);
            try {
                fos.write(bb.array());
            } finally {
                fos.close();
            }
            log("COMBINELUT saved " + f.length + " floats -> " + LUT_DUMP);
        } catch (Throwable ignored) {
            log("COMBINELUT save failed");
        }
    }

    /** 把清透/琥珀补进 IPU 回传的滤镜 list（photo 组）。 */
    private void hookFilterGroupManager(ClassLoader cl) throws Throwable {
        Class<?> cls = Class.forName("com.oplus.camera.filter.FilterGroupManager", false, cl);
        Method target = null;
        for (Method m : cls.getDeclaredMethods()) {
            if (!"initFilterGroupFromIpu".equals(m.getName())) {
                continue;
            }
            Class<?>[] pt = m.getParameterTypes();
            if (pt.length == 3
                    && "java.lang.String".equals(pt[1].getName())
                    && "java.util.List".equals(pt[2].getName())) {
                target = m;
                break;
            }
        }
        if (target == null) {
            log("initFilterGroupFromIpu not found");
            return;
        }
        target.setAccessible(true);
        log("hooking " + target);
        hook(target).intercept(new XposedInterface.Hooker() {
            @Override
            public Object intercept(XposedInterface.Chain chain) throws Throwable {
                String key = null;
                Object rawList = null;
                try {
                    key = (String) chain.getArg(1);
                    rawList = chain.getArg(2);
                } catch (Throwable ignored) {
                }
                if (key == null) {
                    return chain.proceed();
                }

                @SuppressWarnings("unchecked")
                List<Object> src = (rawList instanceof List) ? (List<Object>) rawList : null;
                log("ipu key=" + key + " size=" + (src == null ? -1 : src.size())
                        + " types=" + dumpTypes(src));

                if (src == null || !shouldInject(key)) {
                    return chain.proceed();
                }
                Object ctxObj = chain.getArg(0);
                boolean x10Off = new java.io.File("/data/data/com.oplus.camera/files/x10port_x10_filters_off").exists();
                boolean realmeOff = new java.io.File("/data/data/com.oplus.camera/files/x10port_realme_filters_off").exists();
                List<Object> toAdd = new ArrayList<Object>();
                if (!x10Off && !containsType(src, "qing_tou.bin")) {
                    toAdd.add(item("qing_tou.bin", resolveCameraStringId(ctxObj, "camera_filter_oplus_qing_tou", ID_QING_TOU)));
                    toAdd.add(item("hu_po.bin", resolveCameraStringId(ctxObj, "camera_filter_oplus_hu_po", ID_HU_PO)));
                    toAdd.add(item("800t.bin", resolveCameraStringId(ctxObj, "camera_filter_oplus_neon", ID_NEON)));
                }
                if (!realmeOff && !containsType(src, "island.cube.rgb.bin")) {
                    toAdd.add(item("island.cube.rgb.bin", resolveCameraStringId(ctxObj, "camera_filter_oplus_hai_dao", ID_HAI_DAO)));
                    toAdd.add(item("mountains.cube.rgb.bin", resolveCameraStringId(ctxObj, "camera_filter_oplus_shan_ye", ID_SHAN_YE)));
                    toAdd.add(item("city.cube.rgb.bin", resolveCameraStringId(ctxObj, "camera_filter_oplus_cheng_shi", ID_CHENG_SHI)));
                }
                if (!containsType(src, "muse_hncs.cube.rgb.bin")) {
                    ensureMuseLabelHook();
                    toAdd.add(item("muse_hncs.cube.rgb.bin", ID_MUSE_HNCS));
                    toAdd.add(item("muse_leica_m9.cube.rgb.bin", ID_MUSE_LEICA_M9));
                    toAdd.add(item("muse_lumix_neo.cube.rgb.bin", ID_MUSE_LUMIX_NEO));
                    toAdd.add(item("muse_canon_r5.cube.rgb.bin", ID_MUSE_CANON_R5));
                    toAdd.add(item("muse_agx_film.cube.rgb.bin", ID_MUSE_AGX_FILM));
                    toAdd.add(item("muse_kodak_portra.cube.rgb.bin", ID_MUSE_PORTRA));
                    toAdd.add(item("muse_cinestill_50d.cube.rgb.bin", ID_MUSE_50D));
                }
                if (toAdd.isEmpty()) {
                    reorderFilterList(ctxObj, src);
                    return chain.proceed();
                }
                try {
                    src.addAll(toAdd);
                    reorderFilterList(ctxObj, src);
                    log("injected(in-place) filters count=" + toAdd.size() + " -> key=" + key + " newSize=" + src.size());
                    return chain.proceed();
                } catch (Throwable t) {
                    log("in-place inject failed on key=" + key + " : " + t);
                }
                try {
                    List<Object> out = new ArrayList<Object>(src);
                    out.addAll(toAdd);
                    reorderFilterList(ctxObj, out);
                    log("injected(replace) filters count=" + toAdd.size() + " -> key=" + key + " newSize=" + out.size());
                    return chain.proceedWith(chain.getThisObject(), chain.getArg(0), key, out);
                } catch (Throwable t2) {
                    log("replace inject failed on key=" + key + " : " + t2);
                    return chain.proceed();
                }
            }
        });
    }

    /** 只观察：把配置门 com.oplus.feature.qingtou.hupo.filter.support 的真实取值打出来。 */
    private void hookCameraConfig(ClassLoader cl) throws Throwable {
        Class<?> cls = Class.forName("com.oplus.camera.configure.CameraConfig", false, cl);
        Method target = null;
        for (Method m : cls.getDeclaredMethods()) {
            if (!"getConfigBooleanValue".equals(m.getName())) {
                continue;
            }
            Class<?>[] pt = m.getParameterTypes();
            if (pt.length == 1 && "java.lang.String".equals(pt[0].getName())) {
                target = m;
                break;
            }
        }
        if (target == null) {
            log("getConfigBooleanValue not found");
            return;
        }
        target.setAccessible(true);
        log("hooking " + target);
        hook(target).intercept(new XposedInterface.Hooker() {
            @Override
            public Object intercept(XposedInterface.Chain chain) throws Throwable {
                Object result = chain.proceed();
                Object key = chain.getArg(0);
                String k = String.valueOf(key);
                if (KEY_QINGTOU_HUPO.equals(k) || isPaletteKey(k)) {
                    log("CONFIG " + k + " = " + result + " (forced true)");
                    return Boolean.TRUE;
                }
                return result;
            }
        });
    }

    /** SDK 侧直接读 ApsUtils（不走 CameraConfig），所以这里也要一起放行。 */
    private void hookSdkConfig(ClassLoader cl) throws Throwable {
        Class<?> cls = Class.forName(
                "com.oplus.ocs.camera.producer.info.CameraConfigHelper", false, cl);
        Method target = null;
        for (Method m : cls.getDeclaredMethods()) {
            if (!"getConfigValue".equals(m.getName())) {
                continue;
            }
            Class<?>[] pt = m.getParameterTypes();
            if (pt.length == 1 && "java.lang.String".equals(pt[0].getName())
                    && "java.lang.String".equals(m.getReturnType().getName())) {
                target = m;
                break;
            }
        }
        if (target == null) {
            log("SDK getConfigValue(String) not found");
            return;
        }
        target.setAccessible(true);
        log("hooking " + target);
        hook(target).intercept(new XposedInterface.Hooker() {
            @Override
            public Object intercept(XposedInterface.Chain chain) throws Throwable {
                Object key = chain.getArg(0);
                String k = String.valueOf(key);
                if (KEY_QINGTOU_HUPO.equals(k) || isPaletteKey(k)) {
                    if (PALETTE_OFF) {
                        return "0";
                    }
                    log("SDKCONFIG " + k + " -> forced 1");
                    return "1";
                }
                return chain.proceed();
            }
        });
    }

    private static boolean isPaletteKey(String key) {
        for (String k : PALETTE_KEYS) {
            if (k.equals(key)) {
                return true;
            }
        }
        return false;
    }

    private static HashMap<String, Object> item(String type, int nameId) {
        HashMap<String, Object> map = new HashMap<String, Object>();
        map.put("drawing_item_filter_type", type);
        map.put("drawing_item_filter_name", Integer.valueOf(nameId));
        return map;
    }

    /**
     * 探针：把「接收滤镜名」的调用全部记录下来，用来对比
     *   点「霓虹(800t.bin，本来有效果)」和点「清透(qing_tou.bin，无效果)」两条调用链差在哪。
     */
    private void hookSpies(ClassLoader cl) {
        spyClass(cl, "com.oplus.ocs.camera.ipusdk.processunit.filter.FilterProcessUnitSDK");
        spyClass(cl, "com.meicam.effect.oppo.MeisheRender");
        spyClass(cl, "com.oplus.camera.filter.ipu.IpuFilterSdk");
        spyClass(cl, "com.oplus.camera.filter.FilterHelper");
        spyAnyString(cl, "com.oplus.camera.common.utils.Lut3dDataManager");
        spyAnyString(cl, "com.oplus.camera.filter.GLProducerRender");
        spyAnyString(cl, "com.oplus.camera.filter.ipuadapter.FilterIpuAdapter");
    }

    /**
     * 静态照片 vs 实况：对比"送给 APS 的拍照参数"里到底有没有调色盘/滤镜那几项。
     * 打点 ApsUtils.getCaptureRequestMetaDatas(CaptureRequest$Builder)，它返回
     * ArrayMap&lt;String（vendor tag 名）, Long（值）&gt; —— 正是 APS 能看到的全部参数。
     */
    private void hookCaptureDump(ClassLoader cl) {
        // 1) APS 侧：整个 capture metadata
        try {
            Class<?> cls = Class.forName(
                    "com.oplus.ocs.camera.consumer.apsAdapter.adapter.ApsUtils", false, cl);
            Method target = null;
            for (Method m : cls.getDeclaredMethods()) {
                if ("getCaptureRequestMetaDatas".equals(m.getName())) {
                    target = m;
                    break;
                }
            }
            if (target != null) {
                target.setAccessible(true);
                log("hooking " + target);
                final Method t = target;
                hook(t).intercept(new XposedInterface.Hooker() {
                    @Override
                    public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        Object ret = chain.proceed();
                        try {
                            dumpMeta("CAPMETA", ret);
                        } catch (Throwable e) {
                            log("CAPMETA dump err " + e);
                        }
                        return ret;
                    }
                });
            } else {
                log("getCaptureRequestMetaDatas not found");
            }
        } catch (Throwable e) {
            log("hook CAPMETA failed: " + e);
        }

        // 2) app 侧：谁在写 palette 这类 PreviewKey
        String[] setters = new String[] {
                "com.oplus.camera.gm.k3$e",
                "com.oplus.camera.qm.i0",
                "com.oplus.camera.qm.j0",
                "com.oplus.camera.cb.v$f",
                "com.oplus.camera.cb.v$h",
                "com.oplus.camera.cb.v$i",
        };
        for (String n : setters) {
            try {
                Class<?> cls = Class.forName(n, false, cl);
                for (Method m : cls.getDeclaredMethods()) {
                    if (!"e".equals(m.getName()) || m.getParameterTypes().length != 2) {
                        continue;
                    }
                    m.setAccessible(true);
                    hook(m).intercept(new XposedInterface.Hooker() {
                        @Override
                        public Object intercept(XposedInterface.Chain chain) throws Throwable {
                            Object k = chain.getArg(0);
                            Object v = chain.getArg(1);
                            String ks = k == null ? "null" : k.toString();
                            if (ks.contains("PALETTE") || ks.contains("palette")
                                    || ks.contains("FILTER") || ks.contains("filter")
                                    || ks.contains("QING") || ks.contains("COLOR")) {
                                log("PREVIEWKEY " + ks + " = " + v);
                            }
                            return chain.proceed();
                        }
                    });
                    log("hooking setter " + cls.getSimpleName() + ".e");
                }
            } catch (Throwable e) {
                log("setter hook skip " + n + " : " + e);
            }
        }
    }

    private void dumpMeta(String tag, Object ret) {
        if (!(ret instanceof java.util.Map)) {
            log(tag + " not a map: " + ret);
            return;
        }
        java.util.Map<?, ?> map = (java.util.Map<?, ?>) ret;
        StringBuilder hits = new StringBuilder();
        StringBuilder brief = new StringBuilder();
        int interesting = 0;
        int shown = 0;
        for (java.util.Map.Entry<?, ?> e : map.entrySet()) {
            String k = String.valueOf(e.getKey());
            if (shown < 60) {
                if (shown > 0) {
                    brief.append(", ");
                }
                brief.append(k);
                shown++;
            }
            String lk = k.toLowerCase();
            if (lk.contains("palette") || lk.contains("filter") || lk.contains("color")
                    || lk.contains("qing") || lk.contains("hu_po") || lk.contains("style")) {
                if (interesting > 0) {
                    hits.append(" | ");
                }
                hits.append(k).append("=").append(e.getValue());
                interesting++;
            }
        }
        log(tag + " size=" + map.size() + " 命中 " + interesting + " 项");
        if (interesting > 0) {
            log(tag + " HITS: " + hits);
        }
        log(tag + " keys(sample): " + brief);
    }

    /**
     * 拍照参数下发点：SDK 的 Parameter.set(RequestKey/CaptureRequest$Key, value)
     * 把每次写入的 key/value 都记下来，用来对比"普通滤镜"和"调色盘"两次拍照。
     */
    private void hookParamSet(ClassLoader cl) {
        // 1) CaptureRequestBuilderProxy.setTag(Object)：OPPO 把拍照信息塞在这个 tag 对象里
        try {
            Class<?> proxy = Class.forName(
                    "com.oplus.ocs.camera.metadata.parameter.CaptureRequestBuilderProxy", false, cl);
            for (Method m : proxy.getDeclaredMethods()) {
                if (!"setTag".equals(m.getName()) || m.getParameterTypes().length != 1) {
                    continue;
                }
                m.setAccessible(true);
                hook(m).intercept(new XposedInterface.Hooker() {
                    @Override
                    public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        dumpObject("TAG", chain.getArg(0));
                        return chain.proceed();
                    }
                });
                log("hooking CaptureRequestBuilderProxy.setTag");
            }
        } catch (Throwable e) {
            log("hook setTag failed: " + e);
        }

        try {
            Class<?> cls = Class.forName("com.oplus.ocs.camera.metadata.parameter.Parameter", false, cl);
            for (Method m : cls.getDeclaredMethods()) {
                if (!"set".equals(m.getName()) || m.getParameterTypes().length != 2) {
                    continue;
                }
                m.setAccessible(true);
                final boolean custom = "com.oplus.ocs.camera.metadata.RequestKey"
                        .equals(m.getParameterTypes()[0].getName());
                hook(m).intercept(new XposedInterface.Hooker() {
                    @Override
                    public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        try {
                            Object k = chain.getArg(0);
                            Object v = chain.getArg(1);
                            String kn = keyName(k);
                            log("PARAM " + kn + " = " + fmt(v));
                        } catch (Throwable ignored) {
                        }
                        return chain.proceed();
                    }
                });
                log("hooking Parameter.set(" + (custom ? "RequestKey" : "Camera2Key") + ", Object)");
            }
        } catch (Throwable e) {
            log("hook Parameter.set failed: " + e);
        }
    }

    /** 把一个对象的字段逐个打出来（用来对比两次拍照传下去的信息）。 */
    private static void dumpObject(String tag, Object o) {
        if (o == null) {
            log(tag + " null");
            return;
        }
        // 预览请求每帧都来，只记拍照请求，避免刷屏
        try {
            java.lang.reflect.Field f = o.getClass().getDeclaredField("mRequestMode");
            f.setAccessible(true);
            Object mode = f.get(o);
            if (mode != null && "PREVIEW".equals(String.valueOf(mode))) {
                return;
            }
        } catch (Throwable ignored) {
        }
        Class<?> c = o.getClass();
        StringBuilder sb = new StringBuilder();
        int n = 0;
        while (c != null && c != Object.class) {
            for (java.lang.reflect.Field f : c.getDeclaredFields()) {
                try {
                    f.setAccessible(true);
                    Object v = f.get(o);
                    String s = fmt(v);
                    // 对 SDK 里的参数对象再展开一层（调色盘/APS 配方多半在里面）
                    if (v != null && !isSimple(v) && n < 200
                            && v.getClass().getName().startsWith("com.oplus.ocs.camera")) {
                        String inner = dumpFields(v, 12);
                        if (inner.length() > 0) {
                            s = v.getClass().getSimpleName() + "{" + inner + "}";
                        }
                    }
                    if ("null".equals(s) || "0".equals(s) || "false".equals(s) || "[]".equals(s)) {
                        continue;
                    }
                    if (n++ > 0) {
                        sb.append(" | ");
                    }
                    sb.append(c.getSimpleName()).append('.').append(f.getName()).append('=').append(s);
                } catch (Throwable ignored) {
                }
            }
            c = c.getSuperclass();
        }
        log(tag + " " + o.getClass().getSimpleName() + "{" + sb + "}");
    }

    private static boolean isSimple(Object v) {
        return v instanceof String || v instanceof Number || v instanceof Boolean
                || v.getClass().isArray();
    }

    /**
     * 功能表判定：com.oplus.ocs.camera.config.FeatureConfigureAdapter.hasConfigFeature(name)
     * —— 它读 camera_unit_feature_config.protobuf 里的功能表；X9s 表里没有 AI 构图。
     */
    private void hookFeatureConfigAdapter(ClassLoader cl) {
        try {
            Class<?> cls = Class.forName("com.oplus.ocs.camera.config.FeatureConfigureAdapter", false, cl);
            for (Method m : cls.getDeclaredMethods()) {
                if ("getFeatureInfoList".equals(m.getName()) && m.getParameterTypes().length == 1) {
                    m.setAccessible(true);
                    hook(m).intercept(new XposedInterface.Hooker() {
                        @Override
                        public Object intercept(XposedInterface.Chain chain) throws Throwable {
                            Object ret = chain.proceed();
                            if (!(ret instanceof java.util.Set)) {
                                return ret;
                            }
                            java.util.Set<?> src = (java.util.Set<?>) ret;
                            if (src.contains(EXTRA_FEATURE)) {
                                return ret;
                            }
                            java.util.LinkedHashSet<Object> out = new java.util.LinkedHashSet<Object>(src);
                            out.add(EXTRA_FEATURE);
                            log("FEATLIST(" + chain.getArg(0) + ") +" + EXTRA_FEATURE
                                    + " (" + src.size() + "->" + out.size() + ")");
                            return out;
                        }
                    });
                    log("hooking FeatureConfigureAdapter.getFeatureInfoList");
                    continue;
                }
                if (!"hasConfigFeature".equals(m.getName()) || m.getParameterTypes().length != 1
                        || !"java.lang.String".equals(m.getParameterTypes()[0].getName())) {
                    continue;
                }
                m.setAccessible(true);
                hook(m).intercept(new XposedInterface.Hooker() {
                    @Override
                    public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        Object k = chain.getArg(0);
                        String ks = String.valueOf(k);
                        log("HASCFG? " + ks);
                        if (ks.contains("composition")) {
                            Object r = chain.proceed();
                            log("HASCFG " + ks + " raw=" + r + " -> forced TRUE");
                            return Boolean.TRUE;
                        }
                        return chain.proceed();
                    }
                });
                log("hooking FeatureConfigureAdapter.hasConfigFeature");
            }
        } catch (Throwable e) {
            log("hook hasConfigFeature failed: " + e);
        }
    }

    /**
     * 功能注册表判定：com.oplus.camera.hb.v0.q(String feature, bg$b type, Object def)
     * 相机决定"某个功能要不要挂载/显示"都走这里。X9s 的功能表里没有 AI 构图，
     * 这里对 AI 构图相关功能名放行。
     */
    private void hookFeatureQuery(ClassLoader cl) {
        final String[] allow = new String[] {
                "com.oplus.camera.feature.ai_composition",
        };
        try {
            Class<?> cls = Class.forName("hb.v0", false, cl);
            int n = 0;
            for (Method m : cls.getDeclaredMethods()) {
                if (!"q".equals(m.getName()) || m.getParameterTypes().length != 3) {
                    continue;
                }
                Class<?>[] pt = m.getParameterTypes();
                if (!"java.lang.String".equals(pt[0].getName())) {
                    continue;
                }
                m.setAccessible(true);
                hook(m).intercept(new XposedInterface.Hooker() {
                    @Override
                    public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        Object k = chain.getArg(0);
                        String ks = String.valueOf(k);
                        for (String a : allow) {
                            if (a.equals(ks)) {
                                Object r = chain.proceed();
                                log("FEATURE " + ks + " raw=" + r + " -> forced TRUE");
                                return Boolean.TRUE;
                            }
                        }
                        return chain.proceed();
                    }
                });
                n++;
            }
            log("hooking hb.v0.q x" + n);
        } catch (Throwable e) {
            log("hook hb.v0.q failed: " + e);
        }
    }

    /** 展开一个对象里"非平凡"的字段（限 deep 个），用于看参数对象内部。 */
    private static String dumpFields(Object o, int max) {
        StringBuilder sb = new StringBuilder();
        int n = 0;
        Class<?> c = o.getClass();
        while (c != null && c != Object.class && n < max) {
            for (java.lang.reflect.Field f : c.getDeclaredFields()) {
                if (n >= max) {
                    break;
                }
                try {
                    f.setAccessible(true);
                    Object v = f.get(o);
                    String s = fmt(v);
                    if ("null".equals(s) || "0".equals(s) || "false".equals(s) || "[]".equals(s)
                            || "[0]".equals(s) || s.startsWith("com.oplus") && s.contains("@")) {
                        continue;
                    }
                    if (sb.length() > 0) {
                        sb.append(", ");
                    }
                    sb.append(f.getName()).append('=').append(s);
                    n++;
                } catch (Throwable ignored) {
                }
            }
            c = c.getSuperclass();
        }
        return sb.toString();
    }

    private static String keyName(Object key) {
        if (key == null) {
            return "null";
        }
        try {
            Object n = key.getClass().getMethod("getKeyName").invoke(key);
            if (n != null) {
                return String.valueOf(n);
            }
        } catch (Throwable ignored) {
        }
        try {
            Object n = key.getClass().getMethod("getName").invoke(key);
            if (n != null) {
                return String.valueOf(n);
            }
        } catch (Throwable ignored) {
        }
        return String.valueOf(key);
    }

    /** 数组要打印内容，否则只有 [I@xxxx 这种无意义的身份哈希。 */
    private static String fmt(Object v) {
        if (v == null) {
            return "null";
        }
        try {
            if (v instanceof int[]) {
                return java.util.Arrays.toString((int[]) v);
            }
            if (v instanceof long[]) {
                return java.util.Arrays.toString((long[]) v);
            }
            if (v instanceof float[]) {
                return java.util.Arrays.toString((float[]) v);
            }
            if (v instanceof boolean[]) {
                return java.util.Arrays.toString((boolean[]) v);
            }
            if (v instanceof byte[]) {
                byte[] b = (byte[]) v;
                StringBuilder sb = new StringBuilder("[");
                int n = Math.min(b.length, 48);
                for (int i = 0; i < n; i++) {
                    if (i > 0) {
                        sb.append(' ');
                    }
                    sb.append(String.format("%02x", b[i]));
                }
                if (b.length > n) {
                    sb.append(" …(").append(b.length).append("B)");
                }
                return sb.append("]").toString();
            }
            if (v instanceof Object[]) {
                return java.util.Arrays.toString((Object[]) v);
            }
        } catch (Throwable ignored) {
        }
        return String.valueOf(v);
    }

    /** 记录「参数里带 String」的方法调用（用来抓 LUT 文件名/路径）。 */
    private void spyAnyString(ClassLoader cl, String className) {
        Class<?> cls;
        try {
            cls = Class.forName(className, false, cl);
        } catch (Throwable t) {
            log("spy2: no class " + className);
            return;
        }
        int n = 0;
        for (Method m : cls.getDeclaredMethods()) {
            Class<?>[] pt = m.getParameterTypes();
            if (pt.length == 0 || pt.length > 4) {
                continue;
            }
            boolean hasStr = false;
            for (Class<?> c : pt) {
                if ("java.lang.String".equals(c.getName())) {
                    hasStr = true;
                }
            }
            if (!hasStr) {
                continue;
            }
            try {
                m.setAccessible(true);
                final String tag = cls.getSimpleName() + "." + m.getName();
                hook(m).intercept(new XposedInterface.Hooker() {
                    @Override
                    public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        Object ret = chain.proceed();
                        StringBuilder sb = new StringBuilder();
                        int argc = 0;
                        try {
                            while (true) {
                                Object a = chain.getArg(argc);
                                if (argc > 0) {
                                    sb.append(", ");
                                }
                                sb.append(a);
                                argc++;
                            }
                        } catch (Throwable ignored) {
                        }
                        String all = sb.toString();
                        if (all.contains(".bin") || all.contains("Lut") || all.contains("lut")
                                || all.contains("qing") || all.contains("hu_po")) {
                            log("LUT " + tag + "(" + all + ") -> " + ret);
                        }
                        return ret;
                    }
                });
                n++;
            } catch (Throwable ignored) {
            }
        }
        log("spy2: " + className + " hooked " + n + " method(s)");
    }

    private void spyClass(ClassLoader cl, String className) {
        Class<?> cls;
        try {
            cls = Class.forName(className, false, cl);
        } catch (Throwable t) {
            log("spy: no class " + className);
            return;
        }
        int n = 0;
        for (Method m : cls.getDeclaredMethods()) {
            Class<?>[] pt = m.getParameterTypes();
            if (pt.length != 1 || !"java.lang.String".equals(pt[0].getName())) {
                continue;
            }
            try {
                m.setAccessible(true);
                final String tag = cls.getSimpleName() + "." + m.getName();
                hook(m).intercept(new XposedInterface.Hooker() {
                    @Override
                    public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        Object arg = chain.getArg(0);
                        Object ret;
                        try {
                            ret = chain.proceed();
                        } catch (Throwable t) {
                            log("CALL " + tag + "(" + arg + ") -> THROW " + t);
                            throw t;
                        }
                        String s = String.valueOf(arg);
                        if (s.endsWith(".bin") || s.contains("qing") || s.contains("hu_po")
                                || s.contains("800t") || s.contains("neon")) {
                            log("CALL " + tag + "(" + s + ") -> " + ret);
                        }
                        return ret;
                    }
                });
                n++;
            } catch (Throwable ignored) {
            }
        }
        log("spy: " + className + " hooked " + n + " method(s)");
    }

    /**
     * X9s 版 SDK 的 FilterProcessUnitSDK.getTagType() 不认识清透/琥珀，
     * 落到默认值 0（= 不套 LUT），所以只出入口不变色。
     * X10 版对这两条返回 15（整张表里只有它俩是 15），这里补上。
     */
    private void hookSdkTagType(ClassLoader cl) throws Throwable {
        Class<?> cls = Class.forName(
                "com.oplus.ocs.camera.ipusdk.processunit.filter.FilterProcessUnitSDK", false, cl);
        Method target = null;
        for (Method m : cls.getDeclaredMethods()) {
            if (!"getTagType".equals(m.getName())) {
                continue;
            }
            Class<?>[] pt = m.getParameterTypes();
            if (pt.length == 1 && "java.lang.String".equals(pt[0].getName())
                    && "int".equals(m.getReturnType().getName())) {
                target = m;
                break;
            }
        }
        if (target == null) {
            log("SDK getTagType not found");
            return;
        }
        target.setAccessible(true);
        log("hooking " + target);
        hook(target).intercept(new XposedInterface.Hooker() {
            @Override
            public Object intercept(XposedInterface.Chain chain) throws Throwable {
                Object arg = chain.getArg(0);
                if ("qing_tou.bin".equals(arg) || "hu_po.bin".equals(arg)) {
                    log("SDK getTagType(" + arg + ") -> forced 15");
                    return Integer.valueOf(15);
                }
                return chain.proceed();
            }
        });
    }

    /** 只对「滤镜条会出现的那几组」动手：拍照 / 人像 / 大师风格。 */
    private static boolean shouldInject(String key) {
        return key.startsWith("photo") || key.startsWith("portrait") || key.startsWith("master");
    }

    private static boolean containsType(List<Object> list, String type) {
        if (list == null) {
            return false;
        }
        for (Object o : list) {
            if (o instanceof HashMap) {
                Object t = ((HashMap<?, ?>) o).get("drawing_item_filter_type");
                if (type.equals(t)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static String dumpTypes(List<?> list) {
        if (list == null) {
            return "null";
        }
        StringBuilder sb = new StringBuilder("[");
        int n = 0;
        for (Object o : list) {
            if (o instanceof HashMap) {
                Object t = ((HashMap<?, ?>) o).get("drawing_item_filter_type");
                if (n++ > 0) {
                    sb.append(", ");
                }
                sb.append(t);
            }
            if (n >= 40) {
                sb.append(", ...");
                break;
            }
        }
        return sb.append("]").toString();
    }

    // ==================================================================================
    // 柔光入口恢复（2026-10-03，静态分析 + 代码级定论）
    //
    // 现象：打开调色盘以后，二级悬浮菜单里的「柔光」入口消失。
    //
    // 根因（不是我们改坏了，是 App 的设计互斥）：
    //   APK 7.013.30 = com.oplus.camera.ui.newsetting.container.CameraMenuContainerBottom
    //       .L0(List<String> options) 逐条建菜单，遇到
    //         "pref_soft_light_menu_switch".equals(option)
    //         && this.d != null
    //         && this.d.getSupportFunction("key_support_palette")
    //       就 continue（丢弃），并打日志
    //         "loadMenuOptions, hide soft light entry for palette project"
    //   顶部菜单同一套逻辑在 CameraSettingUITop（dq.h）v() 里，判的是 CameraSettingUI(mq.e).e。
    //   而 PhotoMode（im.q0）getSupportFunction("key_support_palette") =
    //         !前置 && CameraConfig.d("com.oplus.feature.color.palette.support", false, false)
    //   —— 我们为了调色盘把这个 tag 打开了，于是「柔光」被按设计摘掉。
    //   X9s 原版（7.006.105）与 X10 版这段代码**逐条一致**，所以不是版本差异。
    //
    // 修法（最小、精确、可回退）：
    //   只在这两个建菜单的方法执行期间，把那个 jp/b 接口字段换成一个
    //   java.lang.reflect.Proxy：除 getSupportFunction("key_support_palette")
    //   返回 false 之外，其余调用原样转发。调色盘入口/开关不读这个字段，不受影响。
    //   方法返回前 (finally) 恢复原对象。
    //
    // 关掉：/data/data/com.oplus.camera/files/x10port_no_softlight
    // ==================================================================================

    private static final String FN_SUPPORT_PALETTE = "key_support_palette";

    private void hookSoftLightMenu(ClassLoader cl) {
        if (new java.io.File("/data/data/com.oplus.camera/files/x10port_no_softlight").exists()
                || new java.io.File("/data/user/0/com.oplus.camera/files/x10port_no_softlight").exists()) {
            log("softlight hook disabled by marker file");
            return;
        }

        // ① 二级（底部网格）菜单容器
        try {
            Class<?> container = Class.forName(
                    "com.oplus.camera.ui.newsetting.container.CameraMenuContainerBottom", false, cl);
            Method build = findMethod(container, "L0", "java.util.List");
            if (build == null) {
                log("softlight: CameraMenuContainerBottom.L0(List) not found");
            } else {
                installModeSwap(container, build, "d", "bottom.L0", true);
            }
        } catch (Throwable t) {
            log("softlight: bottom container hook failed: " + t);
        }

        // 顶部菜单的 v() 不再无条件伪装 key_support_palette，避免把 retro 滤镜条一起隐藏。
    }

    private static Method findMethod(Class<?> cls, String name, String paramType) {
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                if (!name.equals(m.getName())) {
                    continue;
                }
                Class<?>[] pt = m.getParameterTypes();
                if (paramType == null) {
                    if (pt.length == 0) {
                        return m;
                    }
                } else if (pt.length == 1 && paramType.equals(pt[0].getName())) {
                    return m;
                }
            }
        }
        return null;
    }

    private static Field findField(Class<?> cls, String name) {
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                return c.getDeclaredField(name);
            } catch (NoSuchFieldException ignored) {
            }
        }
        return null;
    }

    private void installModeSwap(Class<?> owner, Method build, String fieldName, String tag,
                                 final boolean onlyForSoftLight) {
        final Field fMode = findField(owner, fieldName);
        if (fMode == null) {
            log("softlight: field " + fieldName + " not found on " + owner.getName());
            return;
        }
        final Class<?> iface = fMode.getType();
        if (!iface.isInterface()) {
            log("softlight: field " + fieldName + " type " + iface.getName() + " is not an interface");
            return;
        }
        fMode.setAccessible(true);
        build.setAccessible(true);
        final ClassLoader cl = owner.getClassLoader();
        log("softlight: hooking " + tag + " (" + owner.getName() + "." + build.getName()
                + ", field " + fieldName + " : " + iface.getName() + ")");

        hook(build).intercept(new XposedInterface.Hooker() {
            @Override
            public Object intercept(XposedInterface.Chain chain) throws Throwable {
                if (onlyForSoftLight) {
                    Object options = chain.getArg(0);
                    boolean softLightMenu = options instanceof List
                            && ((List<?>) options).contains("pref_soft_light_menu_switch");
                    if (!softLightMenu) {
                        return chain.proceed();
                    }
                }
                Object self = chain.getThisObject();
                Object orig = null;
                boolean swapped = false;
                try {
                    orig = fMode.get(self);
                    if (orig != null && iface.isInstance(orig)) {
                        final Object real = orig;
                        Object proxy = java.lang.reflect.Proxy.newProxyInstance(cl,
                                new Class<?>[] { iface }, new java.lang.reflect.InvocationHandler() {
                                    @Override
                                    public Object invoke(Object p, Method method, Object[] args)
                                            throws Throwable {
                                        if ("getSupportFunction".equals(method.getName())
                                                && args != null && args.length == 1
                                                && FN_SUPPORT_PALETTE.equals(args[0])) {
                                            Object real0;
                                            try {
                                                real0 = method.invoke(real, args);
                                            } catch (java.lang.reflect.InvocationTargetException e) {
                                                throw e.getCause();
                                            }
                                            log("softlight: key_support_palette was " + real0
                                                    + " -> forced false for menu build");
                                            return Boolean.FALSE;
                                        }
                                        try {
                                            return method.invoke(real, args);
                                        } catch (java.lang.reflect.InvocationTargetException e) {
                                            throw e.getCause();
                                        }
                                    }
                                });
                        fMode.set(self, proxy);
                        swapped = true;
                    } else if (orig == null) {
                        log("softlight: " + tag + " mode object is null, skip");
                    }
                } catch (Throwable t) {
                    log("softlight: " + tag + " swap failed: " + t);
                }
                try {
                    Object r = chain.proceed();
                    log("softlight: " + tag + " built, swapped=" + swapped);
                    return r;
                } finally {
                    if (swapped) {
                        try {
                            fMode.set(self, orig);
                        } catch (Throwable t) {
                            log("softlight: " + tag + " restore failed: " + t);
                        }
                    }
                }
            }
        });
    }

    /**
     * 只读探针（不改任何行为），用来定位"柔光入口有了、点进去是空的"：
     *  ① SDK → APK 的滤镜分组回传（com.oplus.camera.filter.FilterGroupManager.initFilterGroupFromIpu）
     *     看 "softLight" 这一组到底有没有送过来、几条。
     *  ② 柔光子菜单取数点 ag.d.s(int cameraId, String modeName)
     *     —— 它只对 common/portrait/professional/night/retroCamera 返回列表，其它模式直接 return null。
     */
    private void hookSoftLightProbe(ClassLoader cl, boolean minimal) {
        // 对照开关：/data/data/com.oplus.camera/files/x10port_palette_off 存在时，
        // 把 app 侧的调色盘开关当成 0（柔光入口会自然回来、调色盘入口会消失）。
        // 用途：判定"柔光页面空白"是不是"调色盘项目"这条代码路径造成的。
        // ColorOS 17 OTA 原生开启 com.oplus.feature.color.palette.support，不再强制覆盖调色盘开关。
        final boolean paletteOff = false;
        if (paletteOff) {
            log("palette_off marker present -> force app-side palette false");
            try {
                Class<?> cfg = Class.forName("com.oplus.camera.configure.CameraConfig", false, cl);
                Method d3 = null;
                Method gb = null;
                for (Method m : cfg.getDeclaredMethods()) {
                    if ("d".equals(m.getName()) && m.getParameterTypes().length == 3) {
                        d3 = m;
                    } else if ("getConfigBooleanValue".equals(m.getName())
                            && m.getParameterTypes().length == 1) {
                        gb = m;
                    }
                }
                if (d3 != null) {
                    d3.setAccessible(true);
                    hook(d3).intercept(new XposedInterface.Hooker() {
                        @Override
                        public Object intercept(XposedInterface.Chain chain) throws Throwable {
                            if (isPaletteKey(String.valueOf(chain.getArg(0)))) {
                                return Boolean.FALSE;
                            }
                            return chain.proceed();
                        }
                    });
                }
                if (gb != null) {
                    gb.setAccessible(true);
                    hook(gb).intercept(new XposedInterface.Hooker() {
                        @Override
                        public Object intercept(XposedInterface.Chain chain) throws Throwable {
                            if (isPaletteKey(String.valueOf(chain.getArg(0)))) {
                                return Boolean.FALSE;
                            }
                            return chain.proceed();
                        }
                    });
                }
                log("palette_off hooks ok: d3=" + (d3 != null) + " gb=" + (gb != null));
            } catch (Throwable t) {
                log("palette_off hook failed: " + t);
            }
        }
        if (minimal) {
            try {
                Class<?> cls = Class.forName(
                        "com.oplus.camera.filter.FilterGroupManager", false, cl);
                Method target = null;
                for (Method m : cls.getDeclaredMethods()) {
                    if ("initFilterGroupFromIpu".equals(m.getName())
                            && m.getParameterTypes().length == 3) {
                        target = m;
                        break;
                    }
                }
                if (target != null) {
                    target.setAccessible(true);
                    hook(target).intercept(new XposedInterface.Hooker() {
                        @Override
                        public Object intercept(XposedInterface.Chain chain) throws Throwable {
                            Object key = chain.getArg(1);
                            Object lst = chain.getArg(2);
                            int n = (lst instanceof List) ? ((List<?>) lst).size() : -1;
                            log("IPU key=" + key + " size=" + n
                                    + (("softLight".equals(String.valueOf(key)) || n > 0)
                                            ? " types=" + dumpTypes((List<?>) lst) : ""));
                            return chain.proceed();
                        }
                    });
                }
            } catch (Throwable t) {
                log("probe ipu failed: " + t);
            }
        }
        try {
            Class<?> agd = Class.forName("ag.d", false, cl);
            probeListMethod(agd, "s", new Class<?>[] { int.class, String.class }, "s");
            probeListMethod(agd, "u", new Class<?>[] { int.class, String.class }, "u");
            probeListMethod(agd, "r", new Class<?>[] { int.class, android.content.Context.class,
                    String.class, boolean.class }, "r");
            try {
                probeListMethod(agd, "k", new Class<?>[] { int.class, android.content.Context.class,
                        Class.forName("ah.a", false, cl), String.class, boolean.class }, "k");
            } catch (Throwable t) {
                log("probe k failed: " + t);
            }
        } catch (Throwable t) {
            log("probe softlight ag.d failed: " + t);
        }
        // FilterPresenter.U2()：真正把柔光/滤镜列表送去 UI 的地方。
        // 看它走的是 r()（普通）还是 k()（另一分支），以及三个标志位 N0/O0/P0。
        try {
            Class<?> presenter = Class.forName("bg.t", false, cl);
            Method u2 = presenter.getMethod("U2");
            final Field fN0 = findField(presenter, "N0");
            final Field fO0 = findField(presenter, "O0");
            final Field fP0 = findField(presenter, "P0");
            final Field fMode = findField(presenter, "q");
            for (Field f : new Field[] { fN0, fO0, fP0, fMode }) {
                if (f != null) {
                    f.setAccessible(true);
                }
            }
            hook(u2).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object self = chain.getThisObject();
                    String info;
                    try {
                        info = "mode=" + (fMode == null ? "?" : fMode.get(self))
                                + " N0=" + (fN0 == null ? "?" : fN0.get(self))
                                + " O0=" + (fO0 == null ? "?" : fO0.get(self))
                                + " P0=" + (fP0 == null ? "?" : fP0.get(self));
                    } catch (Throwable t) {
                        info = "fields failed: " + t;
                    }
                    log("FILTERPRESENTER U2 enter " + info);
                    Object r = chain.proceed();
                    log("FILTERPRESENTER U2 exit");
                    return r;
                }
            });
            log("probe U2 ok");
        } catch (Throwable t) {
            log("probe U2 failed: " + t);
        }
    }

    private void probeListMethod(Class<?> cls, String name, Class<?>[] sig, final String tag) {
        final int argc = sig.length;
        try {
            Method m = cls.getMethod(name, sig);
            hook(m).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object r;
                    try {
                        r = chain.proceed();
                    } catch (Throwable t) {
                        log("SOFTLIGHT " + tag + " threw: " + t);
                        throw t;
                    }
                    StringBuilder sb = new StringBuilder("SOFTLIGHT " + tag + "(");
                    for (int i = 0; i < argc; i++) {
                        if (i > 0) {
                            sb.append(", ");
                        }
                        Object a = chain.getArg(i);
                        sb.append(a instanceof android.content.Context ? "ctx" : String.valueOf(a));
                    }
                    sb.append(") -> ");
                    if (r instanceof List) {
                        sb.append("size=").append(((List<?>) r).size());
                    } else {
                        sb.append(String.valueOf(r));
                    }
                    log(sb.toString());
                    return r;
                }
            });
            log("probe " + tag + " ok");
        } catch (Throwable t) {
            log("probe " + tag + " failed: " + t);
        }
    }

    // ==================================================================================
    // 低风险功能开关：闪光灯亮度 / 复古相机(POP) / 理光 GR
    //
    // 依据（2026-10-03 读参考项目 OmniCam-Aura 的 module/service.sh）：
    //   它把这三个开关写进了相机 App 私有的 shared_prefs/override_config_data.xml：
    //     com.oplus.flashlevel.configurable.support = 1
    //     com.oplus.feature.retro.camera.support   = 1
    //     com.oplus.gr.mode.support                = 1
    //   而 com.oplus.camera.configure.CameraConfig.B() 里确实
    //   getSharedPreferences("override_config_data", 0) 并把 getAll() 应用进配置表。
    //
    // 我们不改任何文件，直接在两个读取口把这几条键按 true / "1" 回答：
    //   app 侧：CameraConfig.getConfigBooleanValue(String[, boolean])、CameraConfig.d(String,ZZ)
    //   SDK 侧：com.oplus.ocs.camera.producer.info.CameraConfigHelper.getConfigValue(String)
    //
    // 关掉：删掉下面 FORCE_TRUE 里的条目重编译（或禁用模块）。
    // ==================================================================================

    private static final java.util.HashSet<String> FORCE_TRUE =
            new java.util.HashSet<String>(java.util.Arrays.asList(
                    "com.oplus.flashlevel.configurable.support",
                    "com.oplus.gr.mode.support",
                    // POP：override_config_data 在 7.013.30 上未生效；camera_unit_config/feature protobuf 已补齐（§35）
                    "com.oplus.feature.retro.camera.support",
                    // 移轴（OmniCam-Muse「移轴模式」）：需配合 camera_unit_config / feature protobuf 的 tilt_shift_mode
                    "com.oplus.feature.tilt.shift.photo.support"));

    /**
     * X10 新配置把 multi.video.v2 打开了，但 X9s 的相机单元/流能力没有对应实现。
     * 保留入口会让“双景同录”点击后卡死，因此在搬运完成前直接隐藏该功能。
     */
    private static final java.util.HashSet<String> FORCE_FALSE =
            new java.util.HashSet<String>(java.util.Arrays.asList(
                    "com.oplus.camera.feature.multi_video"));

    private void hookFeatureSwitches(ClassLoader cl) {
        try {
            Class<?> cfg = Class.forName("com.oplus.camera.configure.CameraConfig", false, cl);
            int n = 0;
            for (Method m : cfg.getDeclaredMethods()) {
                Class<?>[] pt = m.getParameterTypes();
                boolean isBoolGetter = "getConfigBooleanValue".equals(m.getName())
                        && pt.length >= 1 && "java.lang.String".equals(pt[0].getName());
                boolean isD3 = "d".equals(m.getName()) && pt.length == 3
                        && "java.lang.String".equals(pt[0].getName());
                if (!isBoolGetter && !isD3) {
                    continue;
                }
                m.setAccessible(true);
                hook(m).intercept(new XposedInterface.Hooker() {
                    @Override
                    public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        String k = String.valueOf(chain.getArg(0));
                        if (FORCE_TRUE.contains(k)) {
                            log("FEATURE " + k + " -> true (app)");
                            return Boolean.TRUE;
                        }
                        if (FORCE_FALSE.contains(k)) {
                            log("FEATURE " + k + " -> false (app)");
                            return Boolean.FALSE;
                        }
                        return chain.proceed();
                    }
                });
                n++;
            }
            log("feature switches: app-side hooks=" + n);
        } catch (Throwable t) {
            log("feature switches app-side failed: " + t);
        }
        try {
            Class<?> helper = Class.forName(
                    "com.oplus.ocs.camera.producer.info.CameraConfigHelper", false, cl);
            for (Method m : helper.getDeclaredMethods()) {
                if (!"getConfigValue".equals(m.getName())) {
                    continue;
                }
                Class<?>[] pt = m.getParameterTypes();
                if (pt.length != 1 || !"java.lang.String".equals(pt[0].getName())) {
                    continue;
                }
                m.setAccessible(true);
                hook(m).intercept(new XposedInterface.Hooker() {
                    @Override
                    public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        String k = String.valueOf(chain.getArg(0));
                        if (FORCE_TRUE.contains(k)) {
                            log("FEATURE " + k + " -> 1 (sdk)");
                            return "1";
                        }
                        if (FORCE_FALSE.contains(k)) {
                            log("FEATURE " + k + " -> 0 (sdk)");
                            return "0";
                        }
                        return chain.proceed();
                    }
                });
                log("feature switches: sdk-side hooked " + m);
            }
        } catch (Throwable t) {
            log("feature switches sdk-side failed: " + t);
        }
    }

    /**
     * 前置自由变焦上限：cb.b.d() = CameraConfig.i(2.0f, "com.oplus.feature.front.zoom.max")；
     * X9s 配置写死 1（X10 无此项=默认 2）。前置变焦在 app 内缩放（front.zoom.scale.in.app=1），改上限即可。
     * 倍数可用 /data/data/com.oplus.camera/files/x10port_front_zoom_max 覆盖（默认 4）。
     */
    private static volatile boolean FRONT_ZOOM_SUPPORT_LOGGED = false;
    private static volatile boolean FRONT_WHEEL_INIT = false;
    private static volatile boolean FRONT_WHEEL_ACTIVE = false;

    /**
     * X10 的 ZoomConfigure 会同时查询 pref_front_zoom_key 和
     * pref_front_wide_zoom_key。X9s 的配置回包把这两项都报成 false，后面的 UI
     * 日志即使已经拿到 0.6..4.0 也不会绘制 SeekBar。这里只覆盖这两个精确键，
     * 不修改其它相机功能开关。
     */
    private void hookFrontZoomSupportKeys(ClassLoader cl) {
        final String[] keys = new String[] {
                "pref_front_zoom_key",
                "pref_front_wide_zoom_key"
        };
        String[] owners = new String[] {
                "ll.j0",
                "com.oplus.camera.module.BaseMode",
                "gm.a3",
                "sm.y0",
                "com.oplus.camera.module.a"
        };
        int hooked = 0;
        for (String owner : owners) {
            try {
                Class<?> cls = Class.forName(owner, false, cl);
                for (Method m : cls.getDeclaredMethods()) {
                    Class<?>[] p = m.getParameterTypes();
                    if (!"getSupportFunction".equals(m.getName()) || p.length != 1
                            || p[0] != String.class || m.getReturnType() != boolean.class) {
                        continue;
                    }
                    final String className = owner;
                    m.setAccessible(true);
                    hook(m).intercept(new XposedInterface.Hooker() {
                        @Override
                        public Object intercept(XposedInterface.Chain chain) throws Throwable {
                            String key = String.valueOf(chain.getArg(0));
                            for (String forced : keys) {
                                if (forced.equals(key)) {
                                    if (!FRONT_ZOOM_SUPPORT_LOGGED) {
                                        FRONT_ZOOM_SUPPORT_LOGGED = true;
                                        log("front zoom support forced: " + key + " via " + className);
                                    }
                                    return Boolean.TRUE;
                                }
                            }
                            return chain.proceed();
                        }
                    });
                    hooked++;
                }
            } catch (Throwable t) {
                log("front zoom support hook " + owner + " failed: " + t);
            }
        }
        log("front zoom support hooks installed=" + hooked);
    }

    private void hookFrontZoomMax(ClassLoader cl) {
        try {
            // Pure Reno17 Pro stock config path for OplusCamera 7.006.420:
            //   1) gb.c.d() reads "com.oplus.feature.front.zoom.max" (front-only!) -> 4.0f
            //      Exception: inside gb.c.i() (which checks hardcoded 2.0f == gb.c.d() to enable
            //      the front zoom wheel), return 2.0f so all stock guards stay intact!
            //   2) CameraConfig: front.camera.wide.zoom.support=1,
            //      front.camera.zoom.scale.value.enable=1, front.camera.auto.zoom.support=1
            // Zero custom zoom animation; zero changes to rear zoom!
            float v = 4.0f;
            try {
                java.io.File f = new java.io.File("/data/data/com.oplus.camera/files/x10port_front_zoom_max");
                if (f.exists()) {
                    java.io.BufferedReader r = new java.io.BufferedReader(new java.io.FileReader(f));
                    v = Float.parseFloat(r.readLine().trim());
                    r.close();
                }
            } catch (Throwable ignored) { }
            final Float max = Float.valueOf(v);
            final Float two = Float.valueOf(2.0f);
            final ThreadLocal<Boolean> inGbcI = new ThreadLocal<Boolean>();

            Class<?> gbcCls = Class.forName("gb.c", false, cl);
            final java.lang.reflect.Field gbcIsFront = gbcCls.getDeclaredField("C");
            gbcIsFront.setAccessible(true);

            Method d = gbcCls.getDeclaredMethod("d");
            d.setAccessible(true);
            hook(d).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    if (Boolean.TRUE.equals(inGbcI.get())) {
                        return two;
                    }
                    return max;
                }
            });

            Method gbcI = gbcCls.getDeclaredMethod("i");
            gbcI.setAccessible(true);
            hook(gbcI).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    inGbcI.set(Boolean.TRUE);
                    try {
                        return chain.proceed();
                    } finally {
                        inGbcI.set(Boolean.FALSE);
                    }
                }
            });
            log("front zoom max (gb.c.d) -> " + max + " (gb.c.i guarded)");

            Class<?> cfg = Class.forName("com.oplus.camera.configure.CameraConfig", false, cl);
            int cfgHooked = 0;
            for (Method m : cfg.getDeclaredMethods()) {
                Class<?>[] p = m.getParameterTypes();
                boolean getter = "getConfigBooleanValue".equals(m.getName())
                        && p.length >= 1 && p[0] == String.class;
                boolean d3 = "d".equals(m.getName()) && p.length == 3
                        && p[0] == String.class;
                boolean strGetter = m.getReturnType() == String.class
                        && p.length >= 1 && p[0] == String.class;
                if (!getter && !d3 && !strGetter) continue;
                m.setAccessible(true);
                if (strGetter) {
                    hook(m).intercept(new XposedInterface.Hooker() {
                        @Override
                        public Object intercept(XposedInterface.Chain chain) throws Throwable {
                            String key = String.valueOf(chain.getArg(0));
                            if ("com.oplus.feature.aicomposition.inspiration.default.oaid".equals(key)) {
                                return "0358B7AE646DFC91AC63CDF245B6FDCDFE08391BFF10F779D788203DB1272C60";
                            }
                            if ("com.oplus.feature.aicomposition.inspiration.aes.key".equals(key)) {
                                return "5ZAQ0+UKt/L/0FTmN516mGa4JlKyhWIs2YIRiRoB/c8=";
                            }
                            return chain.proceed();
                        }
                    });
                } else {
                    hook(m).intercept(new XposedInterface.Hooker() {
                        @Override
                        public Object intercept(XposedInterface.Chain chain) throws Throwable {
                            String key = String.valueOf(chain.getArg(0));
                            if ("com.oplus.feature.front.camera.wide.zoom.support".equals(key)
                                    || "com.oplus.feature.front.camera.zoom.scale.value.enable".equals(key)
                                    || "com.oplus.feature.front.camera.auto.zoom.support".equals(key)) {
                                return Boolean.TRUE;
                            }
                            if (("com.oplus.feature.aicomposition.realscene.support".equals(key)
                                    || "com.oplus.feature.aicomposition.inspiration.support".equals(key))
                                    && !new java.io.File("/data/data/com.oplus.camera/files/x10port_aicomp_off").exists()) {
                                return Boolean.TRUE;
                            }
                            return chain.proceed();
                        }
                    });
                }
                cfgHooked++;
            }
            log("front zoom Reno17 stock config hooks installed=" + cfgHooked);

            // Hook h2.G & h2.E ONLY when gbc.C == true (front camera).
            // Rear camera is NEVER touched! Zero custom zoom animation!
            Class<?> zoomUi = Class.forName("com.oplus.camera.feature.zoom.ui.h2", false, cl);
            final java.lang.reflect.Field h2MaxField = zoomUi.getDeclaredField("l");
            h2MaxField.setAccessible(true);
            final Method h2AddClick = zoomUi.getDeclaredMethod("i", float.class);
            final Method h2AddSlider = zoomUi.getDeclaredMethod("j", float.class);
            h2AddClick.setAccessible(true);
            h2AddSlider.setAccessible(true);

            Method setupG = zoomUi.getDeclaredMethod("G",
                    float.class, float.class, float.class, android.graphics.Rect.class, gbcCls, boolean.class);
            setupG.setAccessible(true);
            hook(setupG).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object gbc = chain.getArg(4);
                    boolean isFront = false;
                    try {
                        isFront = gbc != null && gbcIsFront.getBoolean(gbc);
                    } catch (Throwable ignored) { }
                    if (!isFront) {
                        return chain.proceed();
                    }
                    float min = ((Float) chain.getArg(0)).floatValue();
                    float origMax = ((Float) chain.getArg(1)).floatValue();
                    float cur = ((Float) chain.getArg(2)).floatValue();
                    log("front zoom h2.G front min=" + min + " max=" + origMax + " cur=" + cur);
                    if (Math.abs(origMax - max.floatValue()) > 0.01f) {
                        return chain.proceedWith(chain.getThisObject(),
                                chain.getArg(0), max, chain.getArg(2),
                                chain.getArg(3), chain.getArg(4), chain.getArg(5));
                    }
                    return chain.proceed();
                }
            });

            // Inside h2.G, stock code checks hardcoded (2.0f == gb.c.d()) and overwrites h2.l = 1.0f
            // when gb.c.d() != 2.0f. Fix h2.l and slider/click stops right before h2.E(gb.c, boolean)
            // builds ZoomSeekBar$i — ONLY when gbc.C == true (front camera)!
            Method initSeekbarE = zoomUi.getDeclaredMethod("E", gbcCls, boolean.class);
            initSeekbarE.setAccessible(true);
            hook(initSeekbarE).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object gbc = chain.getArg(0);
                    boolean isFront = false;
                    try {
                        isFront = gbc != null && gbcIsFront.getBoolean(gbc);
                    } catch (Throwable ignored) { }
                    if (isFront) {
                        Object self = chain.getThisObject();
                        float curMax = h2MaxField.getFloat(self);
                        if (Math.abs(curMax - max.floatValue()) > 0.01f) {
                            h2MaxField.setFloat(self, max.floatValue());
                            if (max.floatValue() >= 2.0f) {
                                h2AddClick.invoke(self, Float.valueOf(2.0f));
                                h2AddSlider.invoke(self, Float.valueOf(2.0f));
                            }
                            if (max.floatValue() > 2.01f) {
                                h2AddSlider.invoke(self, max);
                            }
                            log("front zoom h2.E updated max: " + curMax + " -> " + max);
                        }
                    }
                    return chain.proceed();
                }
            });
            log("front zoom h2.G + h2.E hooked (front-only 0.8x.." + max + "x)");
        } catch (Throwable t) {
            log("front zoom max hook failed: " + t);
        }
    }

    private void hookFrontZoomMaxLegacyUnused(ClassLoader cl) {
        if (true) return;
        try {
            Method d = Class.forName("db.c", false, cl).getDeclaredMethod("d");
            final Float max = Float.valueOf(4.0f);
              hook(d).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    if (FRONT_WHEEL_ACTIVE) return max;
                    return chain.proceed();
                }
              });
              log("front zoom max -> " + max);

              // X10's zoom UI has 0.6/1/2 click points. With max overridden to 4,
              // the original "add 2x only when max==2" branch does not run.
              final Class<?> zoomUi = Class.forName(
                      "com.oplus.camera.feature.zoom.ui.m2", false, cl);
              // Only make the inertial-support key true while initializing the
              // front wheel. Native rear calls see the original config value.
              try {
                  Class<?> cfg = Class.forName(
                          "com.oplus.camera.configure.CameraConfig", false, cl);
                  for (Method m : cfg.getDeclaredMethods()) {
                      Class<?>[] p = m.getParameterTypes();
                      boolean getter = "getConfigBooleanValue".equals(m.getName())
                              && p.length >= 1 && p[0] == String.class;
                      boolean d3 = "d".equals(m.getName()) && p.length == 3
                              && p[0] == String.class;
                      if (!getter && !d3) continue;
                      m.setAccessible(true);
                      hook(m).intercept(new XposedInterface.Hooker() {
                          @Override
                          public Object intercept(XposedInterface.Chain chain) throws Throwable {
                              String key = String.valueOf(chain.getArg(0));
                              if (FRONT_WHEEL_INIT
                                      && "com.oplus.inertial.zoom.active.support".equals(key)) {
                                  return Boolean.TRUE;
                              }
                              return chain.proceed();
                          }
                      });
                  }
              } catch (Throwable t) {
                  log("front wheel config hook failed: " + t);
              }
              Method setup = null;
              for (Method candidate : zoomUi.getDeclaredMethods()) {
                  Class<?>[] p = candidate.getParameterTypes();
                  if ("I".equals(candidate.getName()) && p.length == 6
                          && p[0] == float.class && p[1] == float.class
                          && p[2] == float.class
                          && p[3] == android.graphics.Rect.class
                          && p[4].getName().equals("db.c")
                          && p[5] == boolean.class) {
                      setup = candidate;
                      break;
                  }
              }
              if (setup != null) {
                  final Method addPoint = zoomUi.getDeclaredMethod("i", float.class);
                  final Method addSliderPoint = zoomUi.getDeclaredMethod("j", float.class);
                  final Method applyZoomUi =
                          zoomUi.getDeclaredMethod("G", setup.getParameterTypes()[4], boolean.class);
                  hook(setup).intercept(new XposedInterface.Hooker() {
                      @Override
                      public Object intercept(XposedInterface.Chain chain) throws Throwable {
                          Object result = chain.proceed();
                          Object cfg = chain.getArg(4);
                          if (cfg == null) return result;
                          Field front = cfg.getClass().getDeclaredField("C");
                          Field frontSupport = cfg.getClass().getDeclaredField("D");
                          front.setAccessible(true);
                          frontSupport.setAccessible(true);
                          Method showWheel = zoomUi.getDeclaredMethod("w0", boolean.class);
                          showWheel.setAccessible(true);
                          if (!front.getBoolean(cfg)) {
                              // X10 的惯性轮盘是同一个 m2 实例。切到后摄后只隐藏轮盘，
                              // 后摄 ZoomSeekBar/动画完全保留 X10 原生路径。
                              setInertialWheelVisible(chain.getThisObject(), false);
                              setFrontSeekBarVisible(chain.getThisObject(), true);
                              FRONT_WHEEL_ACTIVE = false;
                              return result;
                          }
                          FRONT_WHEEL_ACTIVE = true;
                          // BaseMode 通常会在更早的 ZoomConfigure 初始化阶段缓存该值；
                          // 当前配置对象也必须同步，否则本次 SeekBar 仍会按 false 隐藏。
                          frontSupport.setBoolean(cfg, true);
                          log("front zoom range " + chain.getArg(0) + ".." + chain.getArg(1));
                          Field min = zoomUi.getDeclaredField("m");
                          Field rangeMax = zoomUi.getDeclaredField("n");
                          Field wheelMin = zoomUi.getDeclaredField("B");
                          Field wheelMax = zoomUi.getDeclaredField("C");
                          Field clickPoints = zoomUi.getDeclaredField("b");
                          Field sliderPoints = zoomUi.getDeclaredField("c");
                          min.setAccessible(true);
                          rangeMax.setAccessible(true);
                          wheelMin.setAccessible(true);
                          wheelMax.setAccessible(true);
                          clickPoints.setAccessible(true);
                          sliderPoints.setAccessible(true);
                          min.setFloat(chain.getThisObject(), 0.6f);
                          rangeMax.setFloat(chain.getThisObject(), max.floatValue());
                          wheelMin.setFloat(chain.getThisObject(), 0.6f);
                          wheelMax.setFloat(chain.getThisObject(), max.floatValue());
                          ((java.util.List<?>) clickPoints.get(chain.getThisObject())).clear();
                          ((java.util.List<?>) sliderPoints.get(chain.getThisObject())).clear();
                          for (float point : new float[] {
                                  0.6f, 1.0f, 2.0f, max.floatValue()}) {
                               addPoint.invoke(chain.getThisObject(), Float.valueOf(point));
                               addSliderPoint.invoke(chain.getThisObject(), Float.valueOf(point));
                          }
                          log("front zoom ui cfg.C=" + front.getBoolean(cfg)
                                  + " cfg.D=" + frontSupport.getBoolean(cfg)
                                  + " click=" + clickPoints.get(chain.getThisObject())
                                  + " slider=" + sliderPoints.get(chain.getThisObject()));
                          applyZoomUi.invoke(chain.getThisObject(), cfg, Boolean.TRUE);
                          final Object ui = chain.getThisObject();
                          try {
                              FRONT_WHEEL_INIT = true;
                              try {
                                  showWheel.invoke(ui, Boolean.TRUE);
                              } finally {
                                  FRONT_WHEEL_INIT = false;
                              }
                              setFrontSeekBarVisible(ui, false);
                              log("front zoom X10 inertial wheel requested");
                          } catch (Throwable t) {
                              log("front zoom X10 inertial wheel failed: " + t);
                          }
                          return result;
                      }
                  });
                  log("hooked front zoom click points 2x/4x");
              }
              final Class<?> zoomPresenter = Class.forName("jl.h0", false, cl);
              try {
                  final Method cameraSwitch = zoomPresenter.getDeclaredMethod(
                          "R3",
                          Class.forName(
                                  "com.oplus.camera.protocal.event.message.modeProtocol.EventMessageCameraSwitcherStage",
                                  false, cl));
                  hook(cameraSwitch).intercept(new XposedInterface.Hooker() {
                      @Override
                      public Object intercept(XposedInterface.Chain chain) throws Throwable {
                          Object result = chain.proceed();
                          Object event = chain.getArg(0);
                          if (event == null) return result;
                          Field type = findField(event.getClass(), "c");
                          if (type == null) return result;
                          type.setAccessible(true);
                          if (type.getInt(event) != 1) {
                              FRONT_WHEEL_ACTIVE = false;
                              Field uiField = findField(chain.getThisObject().getClass(), "A0");
                              if (uiField != null) {
                                  uiField.setAccessible(true);
                                  Object ui = uiField.get(chain.getThisObject());
                                  setInertialWheelVisible(ui, false);
                              }
                          }
                          return result;
                      }
                  });
              } catch (Throwable t) {
                  log("front wheel rear cleanup hook failed: " + t);
              }
          } catch (Throwable t) {
              log("front zoom max hook failed " + t);
          }
    }

    /** 诊断用：建 files/x10port_zoom_probe 后记录 ZoomSeekBar 收到的真实触点。 */
    private void hookZoomTouchProbe(ClassLoader cl) throws Throwable {
        final boolean probe = new java.io.File(
                "/data/data/com.oplus.camera/files/x10port_zoom_probe").exists();
        if (!probe) {
            return;
        }
        Class<?> seek = Class.forName(
                "com.oplus.camera.feature.zoom.view.ZoomSeekBar", false, cl);
        Method touch = seek.getDeclaredMethod("onTouchEvent", android.view.MotionEvent.class);
        touch.setAccessible(true);
        final Class<?> seekClass = seek;
        hook(touch).intercept(new XposedInterface.Hooker() {
            @Override
            public Object intercept(XposedInterface.Chain chain) throws Throwable {
                Object view = chain.getThisObject();
                android.view.MotionEvent ev =
                        (android.view.MotionEvent) chain.getArg(0);
                boolean front = isFrontZoomView(view);
                if (probe) {
                    log("zoom touch action=" + ev.getActionMasked()
                            + " xy=" + ev.getX() + "," + ev.getY()
                            + " front=" + front
                            + " bar=" + invokeFloatOrInt(view, "getZoomBarType")
                            + " current=" + invokeFloatOrInt(view, "getCurrentZoom")
                            + " view=" + view);
                }
                Object result = chain.proceed();
                if (probe && ev.getActionMasked() == android.view.MotionEvent.ACTION_DOWN) {
                    try {
                        android.view.View v = (android.view.View) view;
                        Class<?> seekClass = view.getClass();
                        Field callbackField = requireField(seekClass, "o5");
                        Field stateField = requireField(seekClass, "T6");
                        Field targetField = requireField(seekClass, "W6");
                        callbackField.setAccessible(true);
                        stateField.setAccessible(true);
                        targetField.setAccessible(true);
                        Object callback = callbackField.get(view);
                        Object state = stateField.get(view);
                        Field frontEnabled = state.getClass().getDeclaredField("i");
                        frontEnabled.setAccessible(true);
                        Field m2Field = requireField(callback.getClass(), "a");
                        m2Field.setAccessible(true);
                        Object ui = m2Field.get(callback);
                        Field presenterField = requireField(ui.getClass(), "F0");
                        Field configField = requireField(ui.getClass(), "q0");
                        presenterField.setAccessible(true);
                        configField.setAccessible(true);
                        Object presenter = presenterField.get(ui);
                        Object config = configField.get(ui);
                        StringBuilder flags = new StringBuilder();
                        for (String name : new String[] { "z3", "w3", "y3", "h3" }) {
                            Method method = requireMethod(presenter.getClass(), name);
                            method.setAccessible(true);
                            flags.append(' ').append(name).append('=').append(method.invoke(presenter));
                        }
                        for (String name : new String[] { "b", "c" }) {
                            Method method = requireMethod(callback.getClass(), name);
                            method.setAccessible(true);
                            flags.append(" cb.").append(name).append('=').append(method.invoke(callback));
                        }
                        Field cfgD = requireField(config.getClass(), "D");
                        Field cfgI = requireField(config.getClass(), "i");
                        cfgD.setAccessible(true);
                        cfgI.setAccessible(true);
                        log("zoom touch flags result=" + result
                                + " shown=" + v.isShown() + " enabled=" + v.isEnabled()
                                + " alpha=" + v.getAlpha()
                                + " state.front=" + frontEnabled.getBoolean(state)
                                + " target=" + targetField.getFloat(view)
                                + " cfg.D=" + cfgD.getBoolean(config)
                                + " cfg.i=" + cfgI.getBoolean(config)
                                + flags);
                    } catch (Throwable t) {
                        log("zoom touch flag probe failed: " + t);
                    }
                }
                return result;
            }
        });
        if (probe) {
            log("zoom touch probe installed");
        }
    }

    private static boolean isFrontZoomView(Object view) {
        try {
            Field stateField = findField(view.getClass(), "T6");
            if (stateField == null) return false;
            stateField.setAccessible(true);
            Object state = stateField.get(view);
            if (state == null) return false;
            Field front = findField(state.getClass(), "i");
            if (front == null) return false;
            front.setAccessible(true);
            return front.getBoolean(state);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static Object frontZoomPresenter(Object view, Class<?> seekClass) throws Throwable {
        Field callbackField = requireField(seekClass, "o5");
        callbackField.setAccessible(true);
        Object callback = callbackField.get(view);
        Field uiField = requireField(callback.getClass(), "a");
        uiField.setAccessible(true);
        Object ui = uiField.get(callback);
        Field presenterField = requireField(ui.getClass(), "F0");
        presenterField.setAccessible(true);
        return presenterField.get(ui);
    }

    private static float frontZoomAt(Object view, Class<?> seekClass, float x) {
        try {
            Field pointsField = requireField(seekClass, "H1");
            pointsField.setAccessible(true);
            Object value = pointsField.get(view);
            if (!(value instanceof java.util.List)) return -1.0f;
            java.util.List<?> list = (java.util.List<?>) value;
            if (list.size() != 4) return -1.0f;

            float[] ratios = new float[4];
            float[] positions = new float[] {
                    requireField(seekClass, "l4").getFloat(view),
                    requireField(seekClass, "k4").getFloat(view),
                    requireField(seekClass, "r4").getFloat(view),
                    requireField(seekClass, "p4").getFloat(view)
            };
            for (int i = 0; i < 4; i++) {
                ratios[i] = ((Number) list.get(i)).floatValue();
            }
            for (int i = 0; i < 4; i++) {
                for (int j = i + 1; j < 4; j++) {
                    if (positions[j] < positions[i]) {
                        float t = positions[i];
                        positions[i] = positions[j];
                        positions[j] = t;
                        t = ratios[i];
                        ratios[i] = ratios[j];
                        ratios[j] = t;
                    }
                }
            }
            if (x <= positions[0]) return ratios[0];
            if (x >= positions[3]) return ratios[3];
            for (int i = 0; i < 3; i++) {
                if (x <= positions[i + 1]) {
                    float f = (x - positions[i]) / (positions[i + 1] - positions[i]);
                    return (float) (ratios[i]
                            * Math.pow(ratios[i + 1] / ratios[i], f));
                }
            }
        } catch (Throwable ignored) {
        }
        return -1.0f;
    }

    private void hookZoomBarTypeProbe(ClassLoader cl) throws Throwable {
        if (!new java.io.File("/data/data/com.oplus.camera/files/x10port_zoom_probe").exists()) {
            return;
        }
        Class<?> seek = Class.forName(
                "com.oplus.camera.feature.zoom.view.ZoomSeekBar", false, cl);
        Method setType = seek.getDeclaredMethod("ue", int.class, boolean.class);
        setType.setAccessible(true);
        final Field type = findField(seek, "W2");
        type.setAccessible(true);
        hook(setType).intercept(new XposedInterface.Hooker() {
            @Override
            public Object intercept(XposedInterface.Chain chain) throws Throwable {
                Object view = chain.getThisObject();
                int before = type.getInt(view);
                Object result = chain.proceed();
                int after = type.getInt(view);
                if (before != after) {
                    log("zoom bar type " + before + " -> " + after
                            + " anim=" + chain.getArg(1) + " view=" + view);
                }
                return result;
            }
        });
        log("zoom bar type probe installed");
    }

    private void hookZoomAcProbe(ClassLoader cl) throws Throwable {
        if (!new java.io.File("/data/data/com.oplus.camera/files/x10port_zoom_probe").exists()) {
            return;
        }
        int n = 0;
        for (String name : new String[] {
                "com.oplus.camera.feature.zoom.view.ZoomSeekBar",
                "com.oplus.camera.feature.zoom.view.f"
        }) {
            try {
                n += installZoomAcHook(Class.forName(name, false, cl), name);
            } catch (Throwable t) {
                log("zoom Ac " + name + " failed: " + t);
            }
        }
        log("zoom Ac probes installed=" + n);
    }

    private int installZoomAcHook(Class<?> owner, final String ownerName) {
        Method ac = null;
        for (Method m : owner.getDeclaredMethods()) {
            if ("Ac".equals(m.getName()) && m.getParameterTypes().length == 20
                    && m.getParameterTypes()[0] == float.class) {
                ac = m;
                break;
            }
        }
        if (ac == null) {
            return 0;
        }
        ac.setAccessible(true);
        hook(ac).intercept(new XposedInterface.Hooker() {
            @Override
            public Object intercept(XposedInterface.Chain chain) throws Throwable {
                StringBuilder args = new StringBuilder();
                for (int i : new int[] {
                        0, 2, 3, 7, 8, 9, 10, 11, 12, 13, 15, 16, 17, 19
                }) {
                    args.append(' ').append(i).append('=').append(chain.getArg(i));
                }
                log("zoom Ac " + ownerName + args + " p5=" + chain.getArg(5)
                        + " p6=" + chain.getArg(6) + " p7=" + chain.getArg(7)
                        + " p15=" + chain.getArg(15) + " p19=" + chain.getArg(19)
                        + " p20=" + chain.getArg(20));
                return chain.proceed();
            }
        });
        return 1;
    }

    private static Object invokeFloatOrInt(Object target, String name) {
        try {
            Method m = requireMethod(target.getClass(), name);
            m.setAccessible(true);
            return m.invoke(target);
        } catch (Throwable t) {
            return "?";
        }
    }

    /** 直接收起 X10 惯性轮盘容器；不动后摄 ZoomSeekBar 和中段/长焦原生动画。 */
    private static void setInertialWheelVisible(Object ui, boolean visible) {
        if (ui == null) return;
        try {
            Field wheelField = findField(ui.getClass(), "Z");
            if (wheelField == null) return;
            wheelField.setAccessible(true);
            Object value = wheelField.get(ui);
            if (value instanceof android.view.View) {
                ((android.view.View) value).setVisibility(
                        visible ? android.view.View.VISIBLE : android.view.View.GONE);
            }
        } catch (Throwable ignored) {
        }
    }

    /** Front wheel experiment: hide the normal seek bar, restore it for rear. */
    private static void setFrontSeekBarVisible(Object ui, boolean visible) {
        if (ui == null) return;
        try {
            Field seekField = findField(ui.getClass(), "X");
            if (seekField == null) return;
            seekField.setAccessible(true);
            Object seek = seekField.get(ui);
            if (!(seek instanceof android.view.View)) return;
            android.view.View view = (android.view.View) seek;
            android.view.ViewParent parent = view.getParent();
            android.view.View target = parent instanceof android.view.View
                    ? (android.view.View) parent : view;
            target.setVisibility(visible ? android.view.View.VISIBLE : android.view.View.GONE);
        } catch (Throwable ignored) {
        }
    }

    private static Field requireField(Class<?> cls, String name) throws NoSuchFieldException {
        for (Class<?> c = cls; c != null; c = c.getSuperclass()) {
            try {
                return c.getDeclaredField(name);
            } catch (NoSuchFieldException ignored) {
            }
        }
        throw new NoSuchFieldException(name);
    }

    private static Method requireMethod(Class<?> cls, String name) throws NoSuchMethodException {
        for (Class<?> c = cls; c != null; c = c.getSuperclass()) {
            try {
                return c.getDeclaredMethod(name);
            } catch (NoSuchMethodException ignored) {
            }
        }
        throw new NoSuchMethodException(name);
    }

    /**
     * X10 7.013.40 uses preview.hdr.brightness.ratio=5 in this config, but the X9s
     * HAL preview path does not provide the GTM data that would normally tone-map
     * that headroom.  Ratio 5 is visibly over-bright; ratio 1 renders HLG as SDR
     * and looks washed out.  BaseMode.aa() is the final App-side ratio getter, so
     * clamp it to a moderate HDR value while leaving capture and HDR metadata alone.
     */
    private static volatile boolean sPreviewHdrLogged;

    private static float getPreviewHdrLimit() {
        java.io.File cfg = new java.io.File("/data/data/com.oplus.camera/files/x10port_preview_hdr_ratio");
        if (cfg.isFile()) {
            java.io.BufferedReader br = null;
            try {
                br = new java.io.BufferedReader(new java.io.FileReader(cfg));
                String line = br.readLine();
                if (line != null) {
                    float v = Float.parseFloat(line.trim());
                    if (!Float.isNaN(v) && !Float.isInfinite(v)) {
                        if (v < 1.0f) return 1.0f;
                        if (v > 5.0f) return 5.0f;
                        return v;
                    }
                }
            } catch (Throwable ignored) {
            } finally {
                if (br != null) {
                    try { br.close(); } catch (Throwable ignored) {}
                }
            }
        }
        return 1.5f;
    }

    private void hookPreviewHdrRatio(ClassLoader cl) {
        try {
            Class<?> baseMode = Class.forName("com.oplus.camera.module.BaseMode", false, cl);
            Method target = null;
            String matched = null;
            for (String name : new String[] { "Y9", "ca", "aa" }) {
                try {
                    Method m = baseMode.getDeclaredMethod(name);
                    if (m.getParameterTypes().length == 0 && m.getReturnType() == float.class) {
                        target = m;
                        matched = "BaseMode." + name + "()F";
                        break;
                    }
                } catch (NoSuchMethodException ignored) {
                }
            }
            if (target == null) {
                log("preview HDR ratio hook: float getter not found on BaseMode");
                return;
            }
            target.setAccessible(true);
            hook(target).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object ret = chain.proceed();
                    if (!(ret instanceof Float)) {
                        return ret;
                    }
                    float orig = ((Float) ret).floatValue();
                    float limit = getPreviewHdrLimit();
                    if (orig > limit) {
                        if (!sPreviewHdrLogged) {
                            sPreviewHdrLogged = true;
                            log("preview HDR ratio clamped: " + orig + " -> " + limit);
                        }
                        return Float.valueOf(limit);
                    }
                    return ret;
                }
            });
            log("preview HDR ratio hook installed on " + matched + " (defaultLimit=1.5)");
        } catch (Throwable t) {
            log("preview HDR ratio hook failed " + t);
        }
    }

    /**
     * The stock HAL advertises only 15fps for the YUV/PRIVATE 4080x3072 stream,
     * while 3840x2880 keeps 4:3 and is advertised at 30fps. Substitute that
     * close full-sensor mode by default; an opt-out keeps 4080x3072 at 15fps.
     */
    private static final ThreadLocal<Boolean> IN_VIDEO_FPS_FIX = new ThreadLocal<Boolean>();
    private static final ThreadLocal<Boolean> IN_VIDEO_SIZE_FIX = new ThreadLocal<Boolean>();

    private void hookVideoFrameRate(ClassLoader cl) {
        try {
            Method setFps = android.media.MediaRecorder.class.getDeclaredMethod(
                    "setVideoFrameRate", int.class);
            final boolean force = new java.io.File(
                    "/data/data/com.oplus.camera/files/x10port_force_video_30").exists();
            hook(setFps).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object result = chain.proceed();
                    int fps = ((Number) chain.getArg(0)).intValue();
                    Object previous = IN_VIDEO_FPS_FIX.get();
                    if (previous == null) {
                        log("MediaRecorder.setVideoFrameRate(" + fps + ") force=" + force);
                    }
                    if (force && fps == 15 && previous == null) {
                        IN_VIDEO_FPS_FIX.set(Boolean.TRUE);
                        try {
                            setFps.invoke(chain.getThisObject(), Integer.valueOf(30));
                            log("MediaRecorder.setVideoFrameRate 15 -> 30");
                        } finally {
                            IN_VIDEO_FPS_FIX.remove();
                        }
                    }
                    return result;
                }
            });
            log("hooked MediaRecorder.setVideoFrameRate");

            Method setSize = android.media.MediaRecorder.class.getDeclaredMethod(
                    "setVideoSize", int.class, int.class);
            final boolean forceOg30 = !new java.io.File(
                    "/data/data/com.oplus.camera/files/x10port_og_keep_4080x3072").exists();
            hook(setSize).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object result = chain.proceed();
                    int width = ((Number) chain.getArg(0)).intValue();
                    int height = ((Number) chain.getArg(1)).intValue();
                    Object previous = IN_VIDEO_SIZE_FIX.get();
                    if (previous == null) {
                        log("MediaRecorder.setVideoSize(" + width + "x" + height
                                + ") og30=" + forceOg30);
                    }
                    if (forceOg30 && width == 4080 && height == 3072 && previous == null) {
                        IN_VIDEO_SIZE_FIX.set(Boolean.TRUE);
                        try {
                            setSize.invoke(chain.getThisObject(),
                                    Integer.valueOf(3840), Integer.valueOf(2880));
                            log("MediaRecorder.setVideoSize OpenGate 4080x3072 -> 3840x2880");
                        } finally {
                            IN_VIDEO_SIZE_FIX.remove();
                        }
                    }
                    return result;
                }
            });
            log("hooked MediaRecorder.setVideoSize");
        } catch (Throwable t) {
            log("MediaRecorder fps hook failed " + t);
        }
    }

    /**
     * POP must use the same Ultra-HDR capable capture classification as normal
     * PhotoMode.  On SDR, the X9s APS decision keeps the 2DOL still plan and its
     * final image can come from a non-flash reference frame even though the LED
     * fired.  Marking retroCamera as capture-HDR gives the flash burst the same
     * preflash/trigger treatment as default photo.  A no-HDR escape hatch remains.
     */
    private void hookPopHdrCapture(ClassLoader cl) {
        try {
            Class<?> presenter = null;
            Method target = null;
            String matched = null;
            String[][] candidates = new String[][] {
                { "rd.b", "C2" },  // OplusCamera 7.006.420 (isCaptureHdrAllRoute)
                { "ld.b", "E2" },  // OplusCamera 7.016.29 (isCaptureHdrAllRoute)
                { "od.b", "D2" },  // OplusCamera 7.013.x
            };
            for (String[] cand : candidates) {
                try {
                    Class<?> cls = Class.forName(cand[0], false, cl);
                    Method m = cls.getDeclaredMethod(cand[1]);
                    presenter = cls;
                    target = m;
                    matched = cand[0] + "." + cand[1] + "()";
                    break;
                } catch (Throwable ignored) {
                }
            }
            if (presenter == null || target == null) {
                log("POP HDR capture hook failed: no matching HdrPresenter");
                return;
            }
            final Field mode = findField(presenter, "q");
            if (mode != null) mode.setAccessible(true);
            final Field fMode = mode;
            target.setAccessible(true);
            hook(target).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    String current = null;
                    try {
                        current = fMode == null ? null : String.valueOf(fMode.get(chain.getThisObject()));
                        sInRetroMode = "retroCamera".equals(current);
                    } catch (Throwable ignored) {
                    }
                    Object result = chain.proceed();
                    if ("retroCamera".equals(current) && sRetroFisheyeOpen) {
                        if (!Boolean.FALSE.equals(result)) {
                            log("POP FISHEYE -> rd.b.C2=false");
                        }
                        return Boolean.FALSE;
                    }
                    if (Boolean.TRUE.equals(result)) return result;
                    if (new java.io.File("/data/data/com.oplus.camera/files/x10port_pop_no_hdr").exists()) {
                        return result;
                    }
                    if ("retroCamera".equals(current)) {
                        log("POP HDR capture -> true");
                        return Boolean.TRUE;
                    }
                    return result;
                }
            });
            log("POP HDR capture hook installed on " + matched);
        } catch (Throwable t) {
            log("POP HDR capture hook failed " + t);
        }
    }

    /**
     * Align POP (`retro_camera_mode`) with PhotoMode's Ultra-HDR pipeline:
     * force `UConfigureKeys.ULTRA_HDR_ENABLE="on"` + `ApsRequestTag.mbUltraHdrEnable=true`
     * during `RetroCameraMode.onConfigure` and return true for `retro_camera_mode` in
     * `BaseMode.isUltraHdr(String)` and `BaseMode.isCaptureHdrEnable(String)`.
     */
    private void hookPopUltraHdr(ClassLoader cl) {
        try {
            final Class<?> retroMode = Class.forName(
                    "com.oplus.ocs.camera.producer.mode.RetroCameraMode", false, cl);
            final Class<?> baseMode = Class.forName(
                    "com.oplus.ocs.camera.producer.mode.BaseMode", false, cl);
            final Class<?> cfgKeys = Class.forName(
                    "com.oplus.ocs.camera.metadata.UConfigureKeys", false, cl);
            final Class<?> apsTagCls = Class.forName(
                    "com.oplus.ocs.camera.common.util.ApsRequestTag", false, cl);
            final Class<?> reqKeyCls = Class.forName(
                    "com.oplus.ocs.camera.metadata.RequestKey", false, cl);

            final Object ultraHdrKey = cfgKeys.getField("ULTRA_HDR_ENABLE").get(null);
            final Field fApsUltraHdr = apsTagCls.getField("mbUltraHdrEnable");
            fApsUltraHdr.setAccessible(true);

            final Method mGetModeName = baseMode.getDeclaredMethod("getModeName");
            mGetModeName.setAccessible(true);

            Method onConfigure = null;
            for (Method m : retroMode.getDeclaredMethods()) {
                if ("onConfigure".equals(m.getName()) && m.getParameterTypes().length == 4) {
                    onConfigure = m;
                    break;
                }
            }
            if (onConfigure != null) {
                onConfigure.setAccessible(true);
                hook(onConfigure).intercept(new XposedInterface.Hooker() {
                    @Override
                    public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        boolean bypass = sRetroFisheyeOpen || new java.io.File(
                                "/data/data/com.oplus.camera/files/x10port_pop_no_hdr").exists();
                        if (sRetroFisheyeOpen) {
                            log("POP FISHEYE onConfigure -> SDR bypass");
                        }
                        if (!bypass) {
                            try {
                                Object devCfg = chain.getArg(1);
                                if (devCfg != null) {
                                    Method mGetCfgParam = devCfg.getClass().getMethod("getConfigureParameter");
                                    Object paramObj = mGetCfgParam.invoke(devCfg);
                                    if (paramObj != null) {
                                        Method mSet = paramObj.getClass().getMethod("set", reqKeyCls, Object.class);
                                        mSet.invoke(paramObj, ultraHdrKey, "on");
                                    }
                                }
                            } catch (Throwable e) {
                                log("POP ULTRAHDR set ULTRA_HDR_ENABLE err " + e);
                            }
                        }
                        Object ret = chain.proceed();
                        if (!bypass) {
                            try {
                                Object apsTag = chain.getArg(3);
                                if (apsTag != null && apsTagCls.isInstance(apsTag)) {
                                    if (!fApsUltraHdr.getBoolean(apsTag)) {
                                        fApsUltraHdr.setBoolean(apsTag, true);
                                    }
                                    log("POP ULTRAHDR onConfigure -> true");
                                }
                            } catch (Throwable e) {
                                log("POP ULTRAHDR apsTag err " + e);
                            }
                        }
                        return ret;
                    }
                });
                log("POP ULTRAHDR hooked RetroCameraMode.onConfigure");
            } else {
                log("POP ULTRAHDR RetroCameraMode.onConfigure not found");
            }

            final String[] baseBoolMethods = new String[] { "isUltraHdr", "isCaptureHdrEnable" };
            for (final String name : baseBoolMethods) {
                try {
                    Method target = baseMode.getDeclaredMethod(name, String.class);
                    target.setAccessible(true);
                    hook(target).intercept(new XposedInterface.Hooker() {
                        @Override
                        public Object intercept(XposedInterface.Chain chain) throws Throwable {
                            Object res = chain.proceed();
                            try {
                                Object modeName = mGetModeName.invoke(chain.getThisObject());
                                if ("retro_camera_mode".equals(modeName) && sRetroFisheyeOpen) {
                                    if (!Boolean.FALSE.equals(res)) {
                                        log("POP FISHEYE " + name + " -> false");
                                    }
                                    return Boolean.FALSE;
                                }
                                if (Boolean.TRUE.equals(res)) {
                                    return res;
                                }
                                if (new java.io.File("/data/data/com.oplus.camera/files/x10port_pop_no_hdr").exists()) {
                                    return res;
                                }
                                if ("retro_camera_mode".equals(modeName)) {
                                    log("POP ULTRAHDR " + name + " -> true");
                                    return Boolean.TRUE;
                                }
                            } catch (Throwable e) {
                                log("POP ULTRAHDR " + name + " err " + e);
                            }
                            return res;
                        }
                    });
                    log("POP ULTRAHDR hooked BaseMode." + name);
                } catch (Throwable t) {
                    log("POP ULTRAHDR hook " + name + " failed " + t);
                }
            }
        } catch (Throwable t) {
            log("POP ULTRAHDR hook failed " + t);
        }
    }

    private static boolean isFlashCaptureTag(Object tag) {
        if (tag == null) {
            return false;
        }
        try {
            Class<?> c = tag.getClass();
            try {
                if (c.getField("mCaptureNeedFlash").getInt(tag) == 1) {
                    return true;
                }
            } catch (Throwable ignored) {
            }
            try {
                if (c.getField("mbIsFlashRequired").getBoolean(tag)) {
                    return true;
                }
            } catch (Throwable ignored) {
            }
            try {
                Object list = c.getField("mFlashTypeList").get(tag);
                if (list instanceof int[]) {
                    for (int v : (int[]) list) {
                        if (v >= 2) {
                            return true;
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    /**
     * 移植 Reno17 Pro MTK featurepolicy 的 oplusOverrideZslPolicy（闪光拍走 non-ZSL + preCollect=0），
     * 覆盖全模式（POP / 照片 / 人像 / 专业等），消除 X9s MT6993 HAL 取预闪前 ZSL 帧导致的 ~1s 错位。
     */
    private void hookReno17FlashPipeline(ClassLoader cl) {
        try {
            final Class<?> mtkDiff = Class.forName(
                    "com.oplus.ocs.camera.platform.mtk.MtkPlatformDiff", false, cl);
            final Class<?> tagCls = Class.forName(
                    "com.oplus.ocs.camera.common.util.CameraRequestTag", false, cl);
            final Class<?> builderCls = Class.forName(
                    "com.oplus.ocs.camera.metadata.parameter.ICaptureRequestBuilderInternal", false, cl);
            final Class<?> paramCls = Class.forName(
                    "com.oplus.ocs.camera.metadata.parameter.Parameter", false, cl);
            final Class<?> metaKeyCls = Class.forName(
                    "com.oplus.ocs.camera.producer.device.CameraMetadataKey", false, cl);

            final Field fPreCollect = tagCls.getField("mPreCollectFrameCount");
            final Field fMode = tagCls.getField("mCaptureMode");
            final Field fFeat = tagCls.getField("mApsDecisionFeatureType");
            final Field fNeedFlash = tagCls.getField("mCaptureNeedFlash");
            final Method mBuilderSet = builderCls.getMethod(
                    "setParameter", android.hardware.camera2.CaptureRequest.Key.class, Object.class);
            final Method mParamSet = paramCls.getMethod(
                    "set", android.hardware.camera2.CaptureRequest.Key.class, Object.class);

            Object preCollectKeyObj = null;
            try {
                preCollectKeyObj = metaKeyCls.getField("KEY_MTK_CONTROL_CAPTURE_PRE_COLLECT_ENABLE").get(null);
            } catch (Throwable t) {
                log("R17FLASH preCollectKey err " + t);
            }
            final Object preCollectKey = preCollectKeyObj;

            Method mZsl = null;
            for (Method m : mtkDiff.getDeclaredMethods()) {
                if ("processCaptureRequestForZsl".equals(m.getName()) && m.getParameterTypes().length == 6) {
                    mZsl = m;
                    break;
                }
            }
            if (mZsl != null) {
                mZsl.setAccessible(true);
                hook(mZsl).intercept(new XposedInterface.Hooker() {
                    @Override
                    public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        Object ret = chain.proceed();
                        if (new java.io.File("/data/data/com.oplus.camera/files/x10port_no_r17_flash").exists()) {
                            return ret;
                        }
                        try {
                            Object builder = chain.getArg(1);
                            Object tag = chain.getArg(2);
                            boolean reqFlash = Boolean.TRUE.equals(chain.getArg(4));
                            if (reqFlash || isFlashCaptureTag(tag)) {
                                if (tag != null) {
                                    fPreCollect.setInt(tag, 0);
                                }
                                if (builder != null) {
                                    mBuilderSet.invoke(builder,
                                            android.hardware.camera2.CaptureRequest.CONTROL_ENABLE_ZSL,
                                            Boolean.FALSE);
                                }
                                log("R17FLASH processCaptureRequestForZsl -> ZSL=false, preCollect=0 mode="
                                        + (tag == null ? "null" : fMode.get(tag))
                                        + " feat=" + (tag == null ? -1 : fFeat.getInt(tag))
                                        + " needFlash=" + (tag == null ? -1 : fNeedFlash.getInt(tag)));
                                return Boolean.FALSE;
                            }
                        } catch (Throwable e) {
                            log("R17FLASH processCaptureRequestForZsl err " + e);
                        }
                        return ret;
                    }
                });
                log("R17FLASH hooked processCaptureRequestForZsl");
            } else {
                log("R17FLASH processCaptureRequestForZsl not found");
            }

            Method mPreCollect = null;
            for (Method m : mtkDiff.getDeclaredMethods()) {
                if ("setPreCollectEnable".equals(m.getName()) && m.getParameterTypes().length == 3) {
                    mPreCollect = m;
                    break;
                }
            }
            if (mPreCollect != null) {
                mPreCollect.setAccessible(true);
                hook(mPreCollect).intercept(new XposedInterface.Hooker() {
                    @Override
                    public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        if (!new java.io.File("/data/data/com.oplus.camera/files/x10port_no_r17_flash").exists()) {
                            try {
                                Object builder = chain.getArg(0);
                                Object tag = chain.getArg(1);
                                if (isFlashCaptureTag(tag)) {
                                    if (builder != null && preCollectKey != null) {
                                        mBuilderSet.invoke(builder, preCollectKey, new int[] { 0 });
                                    }
                                    return null;
                                }
                            } catch (Throwable e) {
                                log("R17FLASH setPreCollectEnable err " + e);
                            }
                        }
                        return chain.proceed();
                    }
                });
                log("R17FLASH hooked setPreCollectEnable");
            } else {
                log("R17FLASH setPreCollectEnable not found");
            }

            Method mPhotoZsl = null;
            for (Method m : mtkDiff.getDeclaredMethods()) {
                if ("photoModeSetControlEnableZsl".equals(m.getName()) && m.getParameterTypes().length == 4) {
                    mPhotoZsl = m;
                    break;
                }
            }
            if (mPhotoZsl != null) {
                mPhotoZsl.setAccessible(true);
                hook(mPhotoZsl).intercept(new XposedInterface.Hooker() {
                    @Override
                    public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        Object ret = chain.proceed();
                        if (new java.io.File("/data/data/com.oplus.camera/files/x10port_no_r17_flash").exists()) {
                            return ret;
                        }
                        try {
                            Object paramObj = chain.getArg(0);
                            Object tag = chain.getArg(1);
                            if (paramObj != null && isFlashCaptureTag(tag)) {
                                mParamSet.invoke(paramObj,
                                        android.hardware.camera2.CaptureRequest.CONTROL_ENABLE_ZSL,
                                        Boolean.FALSE);
                            }
                        } catch (Throwable e) {
                            log("R17FLASH photoModeSetControlEnableZsl err " + e);
                        }
                        return ret;
                    }
                });
                log("R17FLASH hooked photoModeSetControlEnableZsl");
            } else {
                log("R17FLASH photoModeSetControlEnableZsl not found");
            }

            try {
                Class<?> retroMode = Class.forName(
                        "com.oplus.ocs.camera.producer.mode.RetroCameraMode", false, cl);
                Method mUseCase = retroMode.getDeclaredMethod(
                        "getSurfaceUseCase", String.class, boolean.class, Float.class);
                mUseCase.setAccessible(true);
                hook(mUseCase).intercept(new XposedInterface.Hooker() {
                    @Override
                    public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        if (!new java.io.File("/data/data/com.oplus.camera/files/x10port_no_r17_flash").exists()) {
                            Object camType = chain.getArg(0);
                            if ("rear_sat".equals(camType)) {
                                return "sat_photo_none_yuv_full_size_case";
                            }
                        }
                        return chain.proceed();
                    }
                });
                log("R17FLASH hooked RetroCameraMode.getSurfaceUseCase");
            } catch (Throwable t) {
                log("R17FLASH getSurfaceUseCase hook err " + t);
            }
        } catch (Throwable t) {
            log("R17FLASH hook failed " + t);
        }
    }

    /**
     * POP 专业 PRO（retro_professional）下，App 会把 ApsRequestTag.mModeName 设成
     * "professional_mode" 但仍在 0x8001 会话下拍照；X9s ApsDataConvert 会将其映射为
     * "master"，导致 APS 命中 ALGO_HR_MASTER_DCG 丢帧锁死。仅在 sInRetroMode 为真时把它
     * 映射为 "common"，真实大师模式完全不受影响。
     */
    private void hookPopProModeName(ClassLoader cl) {
        try {
            final Class<?> baseMode = Class.forName("com.oplus.camera.module.BaseMode", false, cl);
            final Method onStart = baseMode.getDeclaredMethod("onStart");
            final Field fModeName = findField(baseMode, "U0");
            if (fModeName != null) {
                fModeName.setAccessible(true);
            }
            onStart.setAccessible(true);
            hook(onStart).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    try {
                        Object self = chain.getThisObject();
                        sActiveBaseMode = self;
                        boolean isRetro = "im.k2".equals(self.getClass().getName());
                        String m = self.getClass().getName();
                        if (!isRetro) {
                            for (Field f : baseMode.getDeclaredFields()) {
                                if (f.getType() == String.class) {
                                    f.setAccessible(true);
                                    Object v = f.get(self);
                                    if ("retroCamera".equals(v)) {
                                        isRetro = true;
                                        m = "retroCamera";
                                        break;
                                    }
                                }
                            }
                        } else {
                            m = "retroCamera";
                        }
                        sInRetroMode = isRetro;
                        log("POP mode track onStart mode=" + m + " sInRetroMode=" + sInRetroMode);
                    } catch (Throwable ignored) {
                    }
                    return chain.proceed();
                }
            });
            log("POP mode track hook installed on BaseMode.onStart");
        } catch (Throwable t) {
            log("POP mode track hook failed " + t);
        }
    }

    /**
     * 移轴成片（参考 OmniCam-Muse TiltShiftCapture）：拍照算法清单取自预览决策，决策配置里没有移轴节点，
     * aps_algo_tilt_shift 永远进不了清单 → 成片不模糊。mbTiltShiftOpen && mTiltShiftBlurValue>0 时
     * 在 createMetaItemInfo 结果里把它插到 aps_algo_rotate_mirror 之前（无则追加到末尾）。
     */
    private void hookTiltShiftCapture(ClassLoader cl) {
        try {
            final Class<?> tagCls = Class.forName("com.oplus.ocs.camera.common.util.CameraRequestTag", false, cl);
            final Field fOpen = tagCls.getField("mbTiltShiftOpen");
            final Field fBlur = tagCls.getField("mTiltShiftBlurValue");
            final Object algoKey = Class.forName("com.oplus.ocs.camera.common.util.ParameterKeys", false, cl)
                    .getField("KEY_CAPTURE_ALGO_LIST").get(null);
            Method target = null;
            for (Method m : Class.forName("com.oplus.ocs.camera.consumer.ApsProcessor", false, cl).getDeclaredMethods()) {
                if ("createMetaItemInfo".equals(m.getName()) && m.getParameterTypes().length == 1) target = m;
            }
            if (target == null) { log("tilt: createMetaItemInfo not found"); return; }
            hook(target).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object ret = chain.proceed();
                    try {
                        Object tag = chain.getArg(0);
                        if (tag == null || !tagCls.isInstance(tag) || !fOpen.getBoolean(tag) || fBlur.getInt(tag) <= 0) return ret;
                        Object cur = call(ret, "get", algoKey);
                        if (!(cur instanceof String[])) return ret;
                        java.util.ArrayList<String> l = new java.util.ArrayList<String>(java.util.Arrays.asList((String[]) cur));
                        if (l.contains("aps_algo_tilt_shift")) return ret;
                        int at = l.indexOf("aps_algo_rotate_mirror");
                        l.add(at < 0 ? l.size() : at, "aps_algo_tilt_shift");
                        call(ret, "setParameter", algoKey, l.toArray(new String[0]));
                        log("tilt: inserted aps_algo_tilt_shift blur=" + fBlur.getInt(tag) + " " + l);
                    } catch (Throwable t) {
                        log("tilt: insert failed " + t);
                    }
                    return ret;
                }
            });
            log("tilt shift capture hooked");
        } catch (Throwable t) {
            log("tilt shift hook failed " + t);
        }
    }

    /**
     * POP 快门诊断：RetroCameraMode(gm.z1) 拍照时 BaseMode.m8(decision,ZZ) 返回 false →
     * "isReadyToCapture, decisionResult is null or mCameraId not matched"。m8 对 z1 额外比较
     * 当前滤镜(P4()) 与决策滤镜(bb.f.d)，再比较 bb.f.b 与 getCameraId()，两处失败都不打日志。这里把值打出来。
     * 放行（仅验证用）：建 /data/data/com.oplus.camera/files/x10port_pop_bypass。
     */
    private void hookPopCaptureCheck(ClassLoader cl) {
        try {
            final Class<?> baseMode = Class.forName("com.oplus.camera.module.BaseMode", false, cl);
            // 7.013.40：决策类 cb.e，检查方法 n8(cb.e,ZZ)，只比 cb.e.b 与 getCameraId()（滤镜比较已移除）
            final Class<?> decision = Class.forName("cb.e", false, cl);
            final Method m8 = baseMode.getDeclaredMethod("n8", decision, boolean.class, boolean.class);
            final Method camId = baseMode.getDeclaredMethod("getCameraId");
            final Field fd = decision.getDeclaredField("d");
            final Field fb = decision.getDeclaredField("b");
            final Field fa = decision.getDeclaredField("a");
            for (Field f : new Field[] {fd, fb, fa}) f.setAccessible(true);
            hook(m8).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object r = chain.proceed();
                    Object self = chain.getThisObject();
                    if (!Boolean.FALSE.equals(r)) return r;
                    try {
                        Object d = chain.getArg(0);
                        String info = d == null ? "decision=null"
                                : "decision.d=" + fd.get(d) + " decision.b=" + fb.get(d) + " allow=" + fa.get(d);
                        log("POPCAP mode=" + self.getClass().getName() + " n8=" + r + " camId=" + camId.invoke(self) + " " + info);
                        if (Boolean.FALSE.equals(r) && d != null && Boolean.TRUE.equals(fa.get(d))
                                && new java.io.File("/data/data/com.oplus.camera/files/x10port_pop_bypass").exists()) {
                            log("POPCAP bypass -> true");
                            return Boolean.TRUE;
                        }
                    } catch (Throwable t) {
                        log("POPCAP log failed " + t);
                    }
                    return r;
                }
            });
            log("pop capture check hooked");
        } catch (Throwable t) {
            log("pop capture check hook failed " + t);
        }
    }

    /** 诊断：AlgoSwitchConfig.getPreviewConfig 取不到时打印 key（"name@cameraId"），每个 key 只打一次。 */
    private void hookAlgoCfgMiss(ClassLoader cl) {
        try {
            final java.util.Set<String> seen = java.util.Collections.synchronizedSet(new java.util.HashSet<String>());
            int n = 0;
            for (Method m : Class.forName("com.oplus.ocs.camera.consumer.apsAdapter.config.AlgoSwitchConfig", false, cl).getDeclaredMethods()) {
                if (!"getPreviewConfig".equals(m.getName()) || m.getParameterTypes().length != 9) continue;
                hook(m).intercept(new XposedInterface.Hooker() {
                    @Override
                    public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        Object r = chain.proceed();
                        if (r == null) {
                            String name = String.valueOf(chain.getArg(0));
                            if ("vibemode".equalsIgnoreCase(name) || "vibe_mode".equalsIgnoreCase(name) || "vibe".equalsIgnoreCase(name)) {
                                Object[] args = new Object[9];
                                for (int i = 0; i < 9; i++) args[i] = chain.getArg(i);
                                args[0] = "photomode";
                                r = chain.proceed(args);
                                if (r == null) {
                                    args[0] = "common";
                                    r = chain.proceed(args);
                                }
                                if (r != null) {
                                    String k = name + "@" + chain.getArg(1);
                                    if (seen.add(k + ":fb")) log("ALGOCFG fallback " + k + " -> " + args[0]);
                                    return r;
                                }
                            }
                            String k = name + "@" + chain.getArg(1);
                            if (seen.add(k)) log("ALGOCFG miss " + k + " sizes=" + chain.getArg(2) + "," + chain.getArg(3));
                        }
                        return r;
                    }
                });
                n++;
            }
            log("algocfg miss hooked " + n);
        } catch (Throwable t) {
            log("algocfg miss hook failed " + t);
        }
    }

    /** POP 资源路径：pld_watermark 与 retro 动画/引导图从 files/pop_port 读取。 */
    private void hookPopResources(ClassLoader cl) {
        final String pld = "/data/user/0/com.oplus.camera/files/pop_port/pld_watermark";
        final String res = "/data/user/0/com.oplus.camera/files/pop_port/apk_resources";
        final String pldFull = new java.io.File(pld, "pld").getAbsolutePath();

        // ── 1 & 2. 优先使用官方 /odm/etc/camera/pld_watermark（meta-overlayfs 提供，清数据不丢失）；
        //          仅当 /odm 下尚无 pld_watermark 时才回退到 files/pop_port 重定向。
        if (new java.io.File("/odm/etc/camera/pld_watermark/pld/pld.json").isFile()) {
            log("pop: /odm/etc/camera/pld_watermark/pld/pld.json present, skip pld redirect");
        } else {
            // ── 1. AiMasterWatermarkResPath 枚举：把所有静态 String 字段里含 pld_watermark 或
            //       RETRO_LIMIT 的都改成我们的路径（适配 7.013.30 的 RETRO_LIMIT_RES_PATH 字段
            //       和 7.013.51 的 OTHER/NIGHT/... 枚举字段）。
            try {
                Class<?> pathCls = Class.forName(
                        "com.oplus.ocs.ipu.watermark.masterwatermark.MasterWatermarkJsonReader$AiMasterWatermarkResPath",
                        false, cl);
                int replaced = 0;
                for (Field f : pathCls.getDeclaredFields()) {
                    if (!java.lang.reflect.Modifier.isStatic(f.getModifiers())) continue;
                    if (!String.class.equals(f.getType())) continue;
                    f.setAccessible(true);
                    String v = (String) f.get(null);
                    if (v != null && (v.contains("pld_watermark") || f.getName().contains("RETRO"))) {
                        f.set(null, pldFull);
                        log("pop: AiMasterResPath." + f.getName() + " -> " + pldFull);
                        replaced++;
                    }
                }
                if (replaced == 0) {
                    // 没找到含 pld_watermark 的字段，退而求其次：改 OTHER
                    try {
                        Field f = pathCls.getDeclaredField("OTHER");
                        f.setAccessible(true);
                        f.set(null, pldFull);
                        log("pop: AiMasterResPath.OTHER -> " + pldFull);
                    } catch (Throwable ignored) {}
                }
            } catch (Throwable t) {
                log("pop: AiMasterResPath failed " + t);
            }

            // ── 2. 旧版 PldPath 类（l9.a$a 或类似短名）：遍历所有含单个静态 String 字段且
            //       当前值含 pld_watermark 的类（多版本通用，无需硬编码类名）。
            //       通过 ClassLoader 遍历太慢，改为尝试已知名单 + 特征扫描已加载类。
            final String[] pldCandidates = new String[]{
                "l9.a$a", "m9.a$a", "n9.a$a",   // 7.013.30 / 近邻版本
            };
            boolean pldFixed = false;
            for (String cn : pldCandidates) {
                try {
                    Class<?> c = Class.forName(cn, false, cl);
                    for (Field f : c.getDeclaredFields()) {
                        if (!java.lang.reflect.Modifier.isStatic(f.getModifiers())) continue;
                        if (!String.class.equals(f.getType())) continue;
                        f.setAccessible(true);
                        Object v = f.get(null);
                        if (v instanceof String && ((String) v).contains("pld_watermark")) {
                            f.set(null, pld);
                            log("pop: PldPath(" + cn + ")." + f.getName() + " -> " + pld);
                            pldFixed = true;
                            break;
                        }
                    }
                    if (pldFixed) break;
                } catch (Throwable ignored) {}
            }
            if (!pldFixed) log("pop: PldPath short-class not found (OK for 7.013.51+)");
        }

        // ── 3. ApkResourcesUtil：(String dir, String name) -> Uri
        //       类名在不同版本混淆不同，用特征匹配找到后 hook。
        //       已知：7.013.30=i0, 7.013.40=g0, 7.013.51=未知。
        //       特征：public static Uri xxx(String, String)，方法体引用 "filter_retro_"。
        final String[] apkResCandidates = new String[]{
            "com.oplus.camera.util.g0",
            "com.oplus.camera.util.i0",
            "com.oplus.camera.util.h0",
            "com.oplus.camera.util.j0",
        };
        Method apkResMethod = null;
        for (String cn : apkResCandidates) {
            try {
                Class<?> util = Class.forName(cn, false, cl);
                for (Method m : util.getDeclaredMethods()) {
                    Class<?>[] pt = m.getParameterTypes();
                    if (pt.length == 2
                            && String.class.equals(pt[0])
                            && String.class.equals(pt[1])
                            && android.net.Uri.class.equals(m.getReturnType())) {
                        apkResMethod = m;
                        break;
                    }
                }
                if (apkResMethod != null) break;
            } catch (Throwable ignored) {}
        }
        if (apkResMethod == null) {
            log("pop: ApkResources uri method not found in known classes");
        } else {
            apkResMethod.setAccessible(true);
            final Method fTarget = apkResMethod;
            hook(apkResMethod).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    String name = String.valueOf(chain.getArg(1));
                    if (name != null) {
                        boolean anim = name.endsWith(".json")
                                && (name.startsWith("filter_retro_")
                                    || "retro_mode_title_selected_anim.json".equals(name));
                        boolean guide = name.startsWith("retro_") && name.endsWith(".webp");
                        if (anim || guide) {
                            java.io.File file = new java.io.File(
                                    new java.io.File(res, anim ? "json" : "img"), name);
                            if (file.isFile()) {
                                log("pop: apk resource remap " + name);
                                return Uri.fromFile(file);
                            }
                        }
                    }
                    return chain.proceed();
                }
            });
            log("pop: apk resource hook installed on " + fTarget);
        }
    }

    private static volatile String sPendingLaunchMode = null;

    private void hookDirectModeLaunch(final ClassLoader cl) {
        try {
            final int MAGIC_MODE = 9001;
            final Class<?> cameraCls = Class.forName("com.oplus.camera.Camera", false, cl);
            Class<?> imageTmp = null;
            try {
                imageTmp = Class.forName("com.oplus.camera.component.CameraImageActivity", false, cl);
            } catch (Throwable ignored) {
            }
            final Class<?> imageCls = imageTmp;

            final Class<?> entryCls = Class.forName("com.oplus.camera.entry.CameraEntry", false, cl);
            final Class<?> cursorCls = Class.forName("com.oplus.camera.entry.CameraInfoCursor", false, cl);

            XposedInterface.Hooker tagIntent = new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object target = chain.getThisObject();
                    if (cameraCls.isInstance(target) || (imageCls != null && imageCls.isInstance(target))) {
                        android.content.Intent intent = chain.getArgs().size() > 0
                                && chain.getArg(0) instanceof android.content.Intent
                                ? (android.content.Intent) chain.getArg(0)
                                : ((android.app.Activity) target).getIntent();
                        if (intent != null) {
                            String m = intent.getStringExtra("x10_mode");
                            if (m != null && !m.isEmpty()) {
                                sPendingLaunchMode = m;
                                intent.putExtra("mode", MAGIC_MODE);
                            }
                        }
                    }
                    return chain.proceed();
                }
            };
            Method onCreate = android.app.Activity.class.getDeclaredMethod("onCreate", android.os.Bundle.class);
            onCreate.setAccessible(true);
            hook(onCreate).intercept(tagIntent);
            Method onNewIntent = android.app.Activity.class.getDeclaredMethod("onNewIntent", android.content.Intent.class);
            onNewIntent.setAccessible(true);
            hook(onNewIntent).intercept(tagIntent);

            Method parseExtra = entryCls.getDeclaredMethod("t0", android.content.Intent.class, android.os.Bundle.class);
            parseExtra.setAccessible(true);
            hook(parseExtra).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object a0 = chain.getArg(0);
                    if (a0 instanceof android.content.Intent) {
                        android.content.Intent intent = (android.content.Intent) a0;
                        String m = intent.getStringExtra("x10_mode");
                        if (m != null && !m.isEmpty()) {
                            sPendingLaunchMode = m;
                            intent.putExtra("mode", MAGIC_MODE);
                        }
                    }
                    return chain.proceed();
                }
            });

            Method modeName = cursorCls.getDeclaredMethod("a", int.class);
            modeName.setAccessible(true);
            hook(modeName).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object a0 = chain.getArg(0);
                    if (a0 instanceof Integer && ((Integer) a0).intValue() == MAGIC_MODE) {
                        String pending = sPendingLaunchMode;
                        if (pending != null && !pending.isEmpty()) {
                            log("DIRECT_LAUNCH -> " + pending);
                            return pending;
                        }
                    }
                    return chain.proceed();
                }
            });
            log("hookDirectModeLaunch installed");
        } catch (Throwable t) {
            log("hookDirectModeLaunch failed " + t);
        }
    }

    private static String safe(String s) {
        return s == null ? "null" : s;
    }

    private void ensureMuseLabelHook() {
        if (sMuseLabelsHooked) return;
        sMuseLabelsHooked = true;
        try {
            Method gs = android.content.res.Resources.class.getDeclaredMethod("getString", int.class);
            hook(gs).intercept(new XposedInterface.Hooker() {
                @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object a0 = chain.getArg(0);
                    if (a0 instanceof Integer) {
                        switch (((Integer) a0).intValue()) {
                            case ID_MUSE_HNCS: return "哈苏 HNCS";
                            case ID_MUSE_LEICA_M9: return "徕卡 M9";
                            case ID_MUSE_LUMIX_NEO: return "松下 Neo";
                            case ID_MUSE_CANON_R5: return "佳能 R5";
                            case ID_MUSE_AGX_FILM: return "AgX 胶片";
                            case ID_MUSE_PORTRA: return "Portra 400";
                            case ID_MUSE_50D: return "50D 电影";
                            default: break;
                        }
                    }
                    return chain.proceed();
                }
            });
            log("Muse color science labels hook installed");
        } catch (Throwable t) {
            log("Muse labels hook err: " + t);
        }
    }

    private static void log(String msg) {
        try {
            // 版本标记：用于区分新旧代码
            android.util.Log.i(TAG, "[v20241108-1530] " + msg);
        } catch (Throwable ignored) {
        }
        HookLog.log(msg);
    }
}
