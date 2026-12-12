package com.x9s.x10port;

import android.graphics.Bitmap;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.SweepGradient;
import android.view.View;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Properties;
import java.util.Set;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;

/**
 * POP mode enhancements & safety guards ported from OmniCam-Opus-Oss:
 *  1) PopShutterGeometry: keep MainShutterButton ring/disc centred across shutter size switches.
 *  2) PopFaceRetouchGuard: remove aps_algo_facebase_retouch from rear POP captures.
 *  3) SeamlessBlurGuard: fall back to input Bitmap if BitmapUtil.cropCenterByScale returns null.
 */
final class PopHooks {

    private static final String TAG = "X10Port";
    private static final float CENTRE_TOLERANCE = 1f;
    private static final String FACE_RETOUCH = "aps_algo_facebase_retouch";
    private static final String POLAROID_FILTER = "polaroid_sdr.mslut";
    private static final String WM_CAPTURE_SWITCH_KEY = "pref_watermark_capture_switch_key";
    private static final String POP_PLD_PREFS_PATH =
            "/data/user/0/com.oplus.camera/files/x10port_pop_pld.properties";
    private static final Object PLD_LOCK = new Object();
    private static Properties sPldProps = null;
    private static volatile Method sBaseModeGetFilter = null;
    private static volatile String sLastPopFilter = "";
    private static volatile java.lang.ref.WeakReference<View> sWmIconRef = null;

    private PopHooks() {
    }

    static void installCamera(XposedModule module, ClassLoader cl, String moduleApkPath) {
        SymbolTable sym = SymbolTable.load(moduleApkPath, "camera", cl);
        installShutterGeometry(module, cl, sym);
        installFaceRetouchGuard(module, cl);
        installSeamlessBlurGuard(module, sym);
        installPopPolaroidToggle(module, cl);
        log("PopHooks installCamera finished");
    }

    private static void installShutterGeometry(XposedModule module, ClassLoader cl, SymbolTable sym) {
        try {
            if (!sym.has("Shutter.outsideGradient")) {
                log("PopHooks shutter skipped: Shutter.outsideGradient missing");
                return;
            }
            final Field keep = sym.field("Shutter.outsideGradient");
            keep.setAccessible(true);
            Class<?> button = Class.forName("com.oplus.camera.control.MainShutterButton", false, cl);
            final List<Field> rects = new ArrayList<Field>();
            final List<Field> gradients = new ArrayList<Field>();
            final List<Field> paints = new ArrayList<Field>();
            for (Field field : button.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers()) || field.equals(keep)) {
                    continue;
                }
                Class<?> type = field.getType();
                List<Field> into = type == RectF.class ? rects
                        : (type == SweepGradient.class || type == LinearGradient.class) ? gradients
                        : type == Paint.class ? paints : null;
                if (into == null) {
                    continue;
                }
                field.setAccessible(true);
                into.add(field);
            }
            if (rects.isEmpty()) {
                log("PopHooks shutter skipped: no RectF fields");
                return;
            }
            Method onSizeChanged = findMethodInHierarchy(
                    button, "onSizeChanged", int.class, int.class, int.class, int.class);
            if (onSizeChanged == null) {
                log("PopHooks shutter skipped: onSizeChanged not found");
                return;
            }
            onSizeChanged.setAccessible(true);
            module.hook(onSizeChanged).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object ret = chain.proceed();
                    int width = ((Integer) chain.getArg(0)).intValue();
                    int height = ((Integer) chain.getArg(1)).intValue();
                    int oldWidth = ((Integer) chain.getArg(2)).intValue();
                    int oldHeight = ((Integer) chain.getArg(3)).intValue();
                    if (oldWidth == 0 || oldHeight == 0 || (width == oldWidth && height == oldHeight)) {
                        return ret;
                    }
                    try {
                        recentre(chain.getThisObject(), rects, gradients, paints,
                                oldWidth / 2f, oldHeight / 2f,
                                (width - oldWidth) / 2f, (height - oldHeight) / 2f);
                    } catch (Throwable t) {
                        log("PopHooks shutter recentre err: " + t);
                    }
                    return ret;
                }
            });
            log("PopHooks shutter geometry installed (rects=" + rects.size() + ")");
        } catch (Throwable t) {
            log("PopHooks shutter geometry failed: " + t);
        }
    }

    private static void recentre(Object view, List<Field> rects, List<Field> gradients,
            List<Field> paints, float oldCentreX, float oldCentreY, float dx, float dy)
            throws IllegalAccessException {
        for (Field field : rects) {
            RectF rect = (RectF) field.get(view);
            if (rect == null) {
                continue;
            }
            if (Math.abs(rect.centerX() - oldCentreX) <= CENTRE_TOLERANCE
                    && Math.abs(rect.centerY() - oldCentreY) <= CENTRE_TOLERANCE) {
                rect.offset(dx, dy);
            }
        }
        Set<Shader> moved = Collections.newSetFromMap(new IdentityHashMap<Shader, Boolean>());
        for (Field field : paints) {
            Paint paint = (Paint) field.get(view);
            Shader shader = paint == null ? null : paint.getShader();
            if (shader instanceof SweepGradient && moved.add(shader)) {
                Matrix matrix = new Matrix();
                shader.getLocalMatrix(matrix);
                matrix.postTranslate(dx, dy);
                shader.setLocalMatrix(matrix);
            }
        }
        for (Field field : gradients) {
            field.set(view, null);
        }
        if (view instanceof View) {
            ((View) view).invalidate();
        }
    }

    private static void installFaceRetouchGuard(XposedModule module, ClassLoader cl) {
        try {
            Class<?> proc = Class.forName("com.oplus.ocs.camera.consumer.ApsProcessor", false, cl);
            Class<?> tagCls = Class.forName("com.oplus.ocs.camera.common.util.CameraRequestTag", false, cl);
            final Field fMode = tagCls.getField("mCaptureMode");
            final Field fCamId = tagCls.getField("mRearFrontCameraId");
            final Field fAlgos = tagCls.getField("mApsAlgoFlags");
            final Field fApsTag = tagCls.getField("mApsRequestTag");
            final Class<?> paramKeysCls = Class.forName(
                    "com.oplus.ocs.camera.common.util.ParameterKeys", false, cl);
            final Object algorithmKey = paramKeysCls.getField("KEY_CAPTURE_ALGO_LIST").get(null);
            Object tmpWmKey = null;
            for (Field pkf : paramKeysCls.getFields()) {
                try {
                    Object kv = pkf.get(null);
                    if (kv != null) {
                        String ks = kv.toString();
                        if (ks.contains("mKeyName: watermark_enable,") || "watermark_enable".equals(ks)) {
                            tmpWmKey = kv;
                            break;
                        }
                    }
                } catch (Throwable ignored) {
                }
            }
            final Object wmEnableKey = tmpWmKey;
            log("PopHooks wmEnableKey=" + wmEnableKey);

            Method target = proc.getDeclaredMethod("createMetaItemInfo", tagCls);
            target.setAccessible(true);
            module.hook(target).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object tag = chain.getArg(0);
                    boolean isRearRetro = false;
                    boolean wantPld = false;
                    try {
                        if (tag != null) {
                            Object mode = fMode.get(tag);
                            if (mode instanceof String
                                    && ((String) mode).toLowerCase(java.util.Locale.ROOT).contains("retro")
                                    && fCamId.getInt(tag) == 0) {
                                isRearRetro = true;
                                wantPld = wantPopPld(null);
                                // Sync mApsAlgoFlags on input tag BEFORE proceed
                                Object curAlgos = fAlgos.get(tag);
                                if (curAlgos instanceof String[]) {
                                    String[] upd = syncPopAlgoList((String[]) curAlgos, wantPld);
                                    if (upd != curAlgos) {
                                        fAlgos.set(tag, upd);
                                    }
                                }
                                // Sync mbPhotoWaterMarkEnable on mApsRequestTag
                                Object apsTag = fApsTag.get(tag);
                                if (apsTag != null) {
                                    try {
                                        Field fPhotoWm = apsTag.getClass().getField("mbPhotoWaterMarkEnable");
                                        fPhotoWm.setBoolean(apsTag, wantPld);
                                    } catch (Throwable ignored) {
                                    }
                                }
                                // Sync mApsWatermarkParam (mStyleId="pld", mbIsAiMasterWatermarkRebuild/Support)
                                try {
                                    Field fWmParam = findFieldInHierarchy(tagCls, "mApsWatermarkParam");
                                    if (fWmParam != null) {
                                        fWmParam.setAccessible(true);
                                        Object wmParam = fWmParam.get(tag);
                                        if (wmParam != null) {
                                            Class<?> wpCls = wmParam.getClass();
                                            Field fSid = findFieldInHierarchy(wpCls, "mStyleId");
                                            if (fSid != null) {
                                                fSid.setAccessible(true);
                                                fSid.set(wmParam, wantPld ? "pld" : null);
                                            }
                                            Field fReb = findFieldInHierarchy(wpCls, "mbIsAiMasterWatermarkRebuild");
                                            if (fReb != null) {
                                                fReb.setAccessible(true);
                                                fReb.setBoolean(wmParam, wantPld);
                                            }
                                            Field fSup = findFieldInHierarchy(wpCls, "mbIsAiMasterWatermarkSupport");
                                            if (fSup != null) {
                                                fSup.setAccessible(true);
                                                fSup.setBoolean(wmParam, wantPld);
                                            }
                                            log("PopHooks wmParam updated wantPld=" + wantPld
                                                    + " sid=" + (fSid != null) + " reb=" + (fReb != null)
                                                    + " sup=" + (fSup != null));
                                        }
                                    }
                                } catch (Throwable t) {
                                    log("PopHooks wmParam err: " + t);
                                }
                            }
                        }
                    } catch (Throwable t) {
                        log("PopHooks pre-createMeta err: " + t);
                    }
                    Object meta = chain.proceed();
                    if (meta == null || !isRearRetro) {
                        return meta;
                    }
                    try {
                        Method mSet = findSetParam(meta.getClass(), algorithmKey.getClass());
                        if (wmEnableKey != null && mSet != null) {
                            try {
                                mSet.invoke(meta, wmEnableKey, wantPld ? "1" : "0");
                            } catch (Throwable t) {
                                try {
                                    mSet.invoke(meta, wmEnableKey, Integer.valueOf(wantPld ? 1 : 0));
                                } catch (Throwable ignored) {
                                }
                            }
                        }
                        Method mGet = meta.getClass().getMethod("get", algorithmKey.getClass());
                        Object cur = mGet.invoke(meta, algorithmKey);
                        if (cur instanceof String[]) {
                            String[] upd = syncPopAlgoList((String[]) cur, wantPld);
                            if (upd != cur && mSet != null) {
                                mSet.invoke(meta, algorithmKey, upd);
                                log("PopHooks rear POP algo list updated wantPld=" + wantPld);
                            }
                        }
                    } catch (Throwable t) {
                        log("PopHooks face retouch guard err: " + t);
                    }
                    return meta;
                }
            });
            log("PopHooks face retouch guard installed");

            // Also hook APSClient.addFrameBuff so native APS receives watermark_enable=1/0
            for (String clientName : new String[] {
                    "com.oplus.ocs.camera.consumer.apsAdapter.APSClient",
                    "com.aps.APSClient" }) {
                try {
                    Class<?> apsClientCls = Class.forName(clientName, false, cl);
                    int hooked = 0;
                    for (Method m : apsClientCls.getDeclaredMethods()) {
                        if (!"addFrameBuff".equals(m.getName())) continue;
                        Class<?>[] pt = m.getParameterTypes();
                        int strArrIdx = -1;
                        for (int i = 0; i < pt.length; i++) {
                            if (pt[i] == String[].class) {
                                strArrIdx = i;
                                break;
                            }
                        }
                        if (strArrIdx < 0) continue;
                        final int sIdx = strArrIdx;
                        m.setAccessible(true);
                        module.hook(m).intercept(new XposedInterface.Hooker() {
                            @Override
                            public Object intercept(XposedInterface.Chain chain) throws Throwable {
                                if (MainEntry.sInRetroMode) {
                                    Object arrObj = chain.getArg(sIdx);
                                    if (arrObj instanceof String[]) {
                                        String[] arr = (String[]) arrObj;
                                        String wantVal = wantPopPld(null) ? "1" : "0";
                                        for (int i = 0; i + 1 < arr.length; i += 2) {
                                            if ("watermark_enable".equals(arr[i])) {
                                                arr[i + 1] = wantVal;
                                                break;
                                            }
                                        }
                                    }
                                }
                                return chain.proceed();
                            }
                        });
                        hooked++;
                    }
                    if (hooked > 0) {
                        log("PopHooks APSClient.addFrameBuff hooked on " + clientName + " (n=" + hooked + ")");
                        break;
                    }
                } catch (ClassNotFoundException ignored) {
                }
            }
        } catch (Throwable t) {
            log("PopHooks face retouch guard failed: " + t);
        }
    }

    private static void installSeamlessBlurGuard(XposedModule module, SymbolTable sym) {
        try {
            if (!sym.has("BitmapUtil.cropCenterByScale")) {
                log("PopHooks seamless blur skipped: symbol missing");
                return;
            }
            Method target = sym.method("BitmapUtil.cropCenterByScale");
            target.setAccessible(true);
            module.hook(target).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object res = chain.proceed();
                    if (res != null) {
                        return res;
                    }
                    Object arg0 = chain.getArg(0);
                    if (arg0 instanceof Bitmap) {
                        return arg0;
                    }
                    return null;
                }
            });
            log("PopHooks seamless blur guard installed on " + target.getDeclaringClass().getName()
                    + "." + target.getName());
        } catch (Throwable t) {
            log("PopHooks seamless blur guard failed: " + t);
        }
    }

    private static void installPopPolaroidToggle(XposedModule module, ClassLoader cl) {
        try {
            Class<?> baseMode = Class.forName("com.oplus.camera.module.BaseMode", false, cl);
            sBaseModeGetFilter = baseMode.getDeclaredMethod("L4");
            sBaseModeGetFilter.setAccessible(true);
        } catch (Throwable t) {
            log("PopHooks L4 lookup err: " + t);
        }

        // 1) Redirect 6-dot submenu watermark button (fq.a) ONLY when in POP mode
        try {
            Class<?> itemCls = Class.forName("fq.a", false, cl);
            final Method mKey = findMethodInHierarchy(itemCls, "s");
            final Field fIcon = itemCls.getDeclaredField("C");
            if (mKey != null) mKey.setAccessible(true);
            fIcon.setAccessible(true);

            int y0Count = 0;
            for (Method m : itemCls.getDeclaredMethods()) {
                if ("y0".equals(m.getName())) {
                    m.setAccessible(true);
                    module.hook(m).intercept(new XposedInterface.Hooker() {
                        @Override
                        public Object intercept(XposedInterface.Chain chain) throws Throwable {
                            Object ret = chain.proceed();
                            try {
                                if (!MainEntry.sInRetroMode || mKey == null) return ret;
                                Object thiz = chain.getThisObject();
                                if (WM_CAPTURE_SWITCH_KEY.equals(mKey.invoke(thiz))) {
                                    Object icon = fIcon.get(thiz);
                                    if (icon instanceof View) {
                                        sWmIconRef = new java.lang.ref.WeakReference<View>((View) icon);
                                        String preset = getCurrentPopPreset();
                                        boolean on = isPopPolaroidEnabled(preset);
                                        ((View) icon).setSelected(on);
                                        log("PopHooks y0 preset=" + preset + " on=" + on);
                                    }
                                }
                            } catch (Throwable t) {
                                log("PopHooks fq.a.y0 err: " + t);
                            }
                            return ret;
                        }
                    });
                    y0Count++;
                }
            }

            Method onClick = itemCls.getDeclaredMethod("onClick", View.class);
            onClick.setAccessible(true);
            module.hook(onClick).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    try {
                        if (MainEntry.sInRetroMode && mKey != null) {
                            Object thiz = chain.getThisObject();
                            if (WM_CAPTURE_SWITCH_KEY.equals(mKey.invoke(thiz))) {
                                String preset = getCurrentPopPreset();
                                boolean next = !isPopPolaroidEnabled(preset);
                                setPopPolaroidEnabled(preset, next);
                                Object icon = fIcon.get(thiz);
                                if (icon instanceof View) {
                                    ((View) icon).setSelected(next);
                                    ((View) icon).invalidate();
                                }
                                log("PopHooks polaroid toggle preset=" + preset + " -> " + next);
                                return null;
                            }
                        }
                    } catch (Throwable t) {
                        log("PopHooks fq.a.onClick err: " + t);
                    }
                    return chain.proceed();
                }
            });
            log("PopHooks submenu watermark redirect installed (y0=" + y0Count + ")");
        } catch (Throwable t) {
            log("PopHooks submenu watermark redirect failed: " + t);
        }

        // 1b) Keep BottomMenuIcon selected state synced whenever 6-dot submenu opens
        try {
            Class<?> bmiCls = Class.forName("com.oplus.camera.common.view.BottomMenuIcon", false, cl);
            Method onVis = findMethodInHierarchy(bmiCls, "onVisibilityChanged", View.class, int.class);
            if (onVis != null) {
                onVis.setAccessible(true);
                module.hook(onVis).intercept(new XposedInterface.Hooker() {
                    @Override
                    public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        Object ret = chain.proceed();
                        try {
                            if (!MainEntry.sInRetroMode) return ret;
                            java.lang.ref.WeakReference<View> ref = sWmIconRef;
                            View wmIcon = ref == null ? null : ref.get();
                            if (wmIcon != null && chain.getThisObject() == wmIcon
                                    && ((Integer) chain.getArg(1)).intValue() == View.VISIBLE) {
                                String preset = getCurrentPopPreset();
                                boolean on = isPopPolaroidEnabled(preset);
                                wmIcon.setSelected(on);
                                wmIcon.invalidate();
                                log("PopHooks icon sync preset=" + preset + " on=" + on);
                            }
                        } catch (Throwable ignored) {
                        }
                        return ret;
                    }
                });
                log("PopHooks BottomMenuIcon.onVisibilityChanged installed");
            }
        } catch (Throwable t) {
            log("PopHooks BottomMenuIcon hook failed: " + t);
        }

        // 2) WatermarkModel (el.e) decision methods: f, n, z, s
        try {
            Class<?> wmModel = Class.forName("el.e", false, cl);
            Method mf = wmModel.getDeclaredMethod("f", String.class);
            mf.setAccessible(true);
            module.hook(mf).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    if (MainEntry.sInRetroMode) {
                        String flt = (String) chain.getArg(0);
                        return Boolean.valueOf(wantPopPld(flt));
                    }
                    return chain.proceed();
                }
            });

            for (final String name : new String[] { "n", "z" }) {
                Method m = wmModel.getDeclaredMethod(name,
                        boolean.class, boolean.class, String.class, long.class, String.class, boolean[].class);
                m.setAccessible(true);
                module.hook(m).intercept(new XposedInterface.Hooker() {
                    @Override
                    public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        String modeName = (String) chain.getArg(2);
                        if (isPopMode(modeName)) {
                            String flt = (String) chain.getArg(4);
                            return Boolean.valueOf(wantPopPld(flt));
                        }
                        return chain.proceed();
                    }
                });
            }

            Method ms = wmModel.getDeclaredMethod("s",
                    android.content.Context.class, long.class, String.class, String.class, boolean[].class);
            ms.setAccessible(true);
            module.hook(ms).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    String modeName = (String) chain.getArg(2);
                    if (isPopMode(modeName)) {
                        String flt = (String) chain.getArg(3);
                        return Boolean.valueOf(wantPopPld(flt));
                    }
                    return chain.proceed();
                }
            });
            log("PopHooks el.e.{f,n,z,s} installed");
        } catch (Throwable t) {
            log("PopHooks el.e hook failed: " + t);
        }

        // 3) BaseWatermarkManager (fl.j): H (pld.json selection) & h (inner shadow + bundle)
        try {
            Class<?> bwm = Class.forName("fl.j", false, cl);
            Method mH = bwm.getDeclaredMethod("H", String.class, String.class, long.class, boolean.class);
            mH.setAccessible(true);
            module.hook(mH).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    String modeName = (String) chain.getArg(0);
                    if (isPopMode(modeName)) {
                        String flt = (String) chain.getArg(1);
                        if (wantPopPld(flt)) {
                            return proceedArgs(chain, new Object[] {
                                    chain.getArg(0), POLAROID_FILTER, chain.getArg(2), chain.getArg(3) });
                        }
                        return null;
                    }
                    return chain.proceed();
                }
            });

            Class<?> appTagCls = Class.forName("com.oplus.camera.device.CameraRequestTag", false, cl);
            final Field fTagQ = appTagCls.getField("q");
            fTagQ.setAccessible(true);

            int hCount = 0;
            for (Method m : bwm.getDeclaredMethods()) {
                if (!"h".equals(m.getName())) continue;
                Class<?>[] pt = m.getParameterTypes();
                int tagIdx = -1;
                for (int i = 0; i < pt.length; i++) {
                    if (pt[i] == appTagCls) {
                        tagIdx = i;
                        break;
                    }
                }
                if (tagIdx < 0) continue;
                final int fIdx = tagIdx;
                m.setAccessible(true);
                module.hook(m).intercept(new XposedInterface.Hooker() {
                    @Override
                    public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        if (!MainEntry.sInRetroMode) return chain.proceed();
                        Object tag = chain.getArg(fIdx);
                        if (tag == null) return chain.proceed();
                        String origQ = (String) fTagQ.get(tag);
                        boolean want = wantPopPld(origQ);
                        fTagQ.set(tag, want ? POLAROID_FILTER : "");
                        try {
                            return chain.proceed();
                        } finally {
                            fTagQ.set(tag, origQ);
                        }
                    }
                });
                hCount++;
            }
            log("PopHooks fl.j.{H,h} installed (h=" + hCount + ")");

            // 4) WatermarkAppHelper (tl.o0): r (CameraRequestTag.q -> ct.g.y=4), i & x (filterType arg)
            Class<?> wah = Class.forName("tl.o0", false, cl);
            int rCount = 0;
            for (Method m : wah.getDeclaredMethods()) {
                String mn = m.getName();
                if ("r".equals(mn)) {
                    Class<?>[] pt = m.getParameterTypes();
                    if (pt.length == 2 && pt[1] == appTagCls) {
                        m.setAccessible(true);
                        module.hook(m).intercept(new XposedInterface.Hooker() {
                            @Override
                            public Object intercept(XposedInterface.Chain chain) throws Throwable {
                                if (!MainEntry.sInRetroMode) return chain.proceed();
                                Object tag = chain.getArg(1);
                                if (tag == null) return chain.proceed();
                                String origQ = (String) fTagQ.get(tag);
                                boolean want = wantPopPld(origQ);
                                fTagQ.set(tag, want ? POLAROID_FILTER : "");
                                try {
                                    return chain.proceed();
                                } finally {
                                    fTagQ.set(tag, origQ);
                                }
                            }
                        });
                        rCount++;
                    }
                } else if ("i".equals(mn) && m.getParameterTypes().length == 13) {
                    m.setAccessible(true);
                    module.hook(m).intercept(new XposedInterface.Hooker() {
                        @Override
                        public Object intercept(XposedInterface.Chain chain) throws Throwable {
                            if (!MainEntry.sInRetroMode) return chain.proceed();
                            Object[] args = chain.getArgs().toArray();
                            String flt = args[11] instanceof String ? (String) args[11] : null;
                            args[11] = wantPopPld(flt) ? POLAROID_FILTER : "";
                            return proceedArgs(chain, args);
                        }
                    });
                    rCount++;
                } else if ("x".equals(mn) && m.getParameterTypes().length == 11) {
                    m.setAccessible(true);
                    module.hook(m).intercept(new XposedInterface.Hooker() {
                        @Override
                        public Object intercept(XposedInterface.Chain chain) throws Throwable {
                            if (!MainEntry.sInRetroMode) return chain.proceed();
                            Object[] args = chain.getArgs().toArray();
                            String flt = args[9] instanceof String ? (String) args[9] : null;
                            args[9] = wantPopPld(flt) ? POLAROID_FILTER : "";
                            return proceedArgs(chain, args);
                        }
                    });
                    rCount++;
                }
            }
            log("PopHooks tl.o0.{r,i,x} installed (count=" + rCount + ")");
        } catch (Throwable t) {
            log("PopHooks fl.j/tl.o0 hook failed: " + t);
        }

        // 5) SysCameraWatermarkBuilder.setWatermarkMode(int): 4 for Polaroid, 0 otherwise in POP
        try {
            Class<?> builderCls = Class.forName(
                    "com.oplus.ocs.camera.ipuapi.process.watermark.entity.WatermarkProcessParameter$SysCameraWatermarkBuilder",
                    false, cl);
            Method setMode = builderCls.getDeclaredMethod("setWatermarkMode", int.class);
            setMode.setAccessible(true);
            module.hook(setMode).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    if (MainEntry.sInRetroMode) {
                        int wmMode = wantPopPld(null) ? 4 : 0;
                        return chain.proceedWith(chain.getThisObject(), Integer.valueOf(wmMode));
                    }
                    return chain.proceed();
                }
            });
            log("PopHooks SysCameraWatermarkBuilder.setWatermarkMode installed");
        } catch (Throwable t) {
            log("PopHooks setWatermarkMode hook failed: " + t);
        }

        // 6) RetroCameraMode (im.k2).za: disable quick-jpeg when Polaroid frame is enabled
        try {
            Class<?> retroCls = Class.forName("im.k2", false, cl);
            Class<?> appTagCls = Class.forName("com.oplus.camera.device.CameraRequestTag", false, cl);
            Method mZa = retroCls.getDeclaredMethod("za", appTagCls);
            mZa.setAccessible(true);
            module.hook(mZa).intercept(new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    if (MainEntry.sInRetroMode && wantPopPld(null)) {
                        return Boolean.FALSE;
                    }
                    return chain.proceed();
                }
            });
            log("PopHooks im.k2.za installed");
        } catch (Throwable t) {
            log("PopHooks im.k2.za hook failed: " + t);
        }

        // 7) CaptureProcessor$i.n(Map): builds the watermark Bundle for APS capture
        try {
            Class<?> cpiCls = Class.forName(
                    "com.oplus.camera.module.processor.captureprocessor.CaptureProcessor$i", false, cl);
            final Class<?> appTagCls = Class.forName("com.oplus.camera.device.CameraRequestTag", false, cl);
            final Field fTagQ = appTagCls.getField("q");
            fTagQ.setAccessible(true);
            final Field fCpiB = cpiCls.getDeclaredField("b");
            fCpiB.setAccessible(true);
            final Field fNmbW = Class.forName("nm.b", false, cl).getDeclaredField("W");
            fNmbW.setAccessible(true);
            final Field fMapQ = Class.forName("tl.o0", false, cl).getDeclaredField("q");
            fMapQ.setAccessible(true);
            Method mN = cpiCls.getDeclaredMethod("n", java.util.Map.class);
            mN.setAccessible(true);
            module.hook(mN).intercept(new XposedInterface.Hooker() {
                @SuppressWarnings("unchecked")
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    if (!MainEntry.sInRetroMode) return chain.proceed();
                    Object self = chain.getThisObject();
                    Object nmb = self == null ? null : fCpiB.get(self);
                    Object tag = nmb == null ? null : fNmbW.get(nmb);
                    if (tag == null) return chain.proceed();
                    String origQ = (String) fTagQ.get(tag);
                    boolean want = wantPopPld(origQ);
                    String spoofQ = want ? POLAROID_FILTER : "";
                    String identity = null;
                    Object mapObj = chain.getArg(0);
                    if (mapObj instanceof java.util.Map) {
                        Object idObj = ((java.util.Map<?, ?>) mapObj).get("identity");
                        if (idObj instanceof String) identity = (String) idObj;
                    }
                    java.util.Map<String, String> qMap = null;
                    String origMapVal = null;
                    boolean hadMapVal = false;
                    if (identity != null) {
                        Object m = fMapQ.get(null);
                        if (m instanceof java.util.Map) {
                            qMap = (java.util.Map<String, String>) m;
                            hadMapVal = qMap.containsKey(identity);
                            origMapVal = qMap.get(identity);
                            qMap.put(identity, spoofQ);
                        }
                    }
                    fTagQ.set(tag, spoofQ);
                    log("PopHooks CaptureProcessor$i.n origQ=" + origQ + " wantPld=" + want);
                    try {
                        return chain.proceed();
                    } finally {
                        fTagQ.set(tag, origQ);
                        if (qMap != null && identity != null) {
                            if (hadMapVal) qMap.put(identity, origMapVal);
                            else qMap.remove(identity);
                        }
                    }
                }
            });
            log("PopHooks CaptureProcessor$i.n installed");
        } catch (Throwable t) {
            log("PopHooks CaptureProcessor$i.n hook failed: " + t);
        }
    }

    private static String[] syncPopAlgoList(String[] algorithms, boolean wantPld) {
        List<String> kept = new ArrayList<String>(algorithms.length + 1);
        boolean hasWm = false;
        boolean changed = false;
        for (String algo : algorithms) {
            if (FACE_RETOUCH.equals(algo)) {
                changed = true;
                continue;
            }
            if ("aps_algo_watermark".equals(algo)) {
                if (!wantPld) {
                    changed = true;
                    continue;
                }
                hasWm = true;
            }
            kept.add(algo);
        }
        if (wantPld && !hasWm) {
            kept.add("aps_algo_watermark");
            changed = true;
        }
        return changed ? kept.toArray(new String[0]) : algorithms;
    }

    private static Object proceedArgs(XposedInterface.Chain chain, Object[] args) throws Throwable {
        Object thiz = chain.getThisObject();
        return thiz == null ? chain.proceed(args) : chain.proceedWith(thiz, args);
    }

    private static boolean isPopMode(String modeName) {
        if ("retroCamera".equals(modeName) || "retro_camera_mode".equals(modeName)) {
            return true;
        }
        return (modeName == null || modeName.isEmpty()) && MainEntry.sInRetroMode;
    }

    private static String getCurrentPopPreset() {
        try {
            Object mode = MainEntry.sActiveBaseMode;
            Method m = sBaseModeGetFilter;
            if (mode != null && m != null) {
                Object v = m.invoke(mode);
                if (v instanceof String && !((String) v).isEmpty()) {
                    sLastPopFilter = (String) v;
                    return sLastPopFilter;
                }
            }
        } catch (Throwable ignored) {
        }
        return sLastPopFilter.isEmpty() ? "default" : sLastPopFilter;
    }

    private static boolean wantPopPld(String filterArg) {
        String preset = (filterArg != null && !filterArg.isEmpty()) ? filterArg : getCurrentPopPreset();
        return isPopPolaroidEnabled(preset);
    }

    private static boolean isPopPolaroidEnabled(String preset) {
        String key = (preset == null || preset.isEmpty()) ? "default" : preset;
        synchronized (PLD_LOCK) {
            Properties p = loadPldPropsLocked();
            String v = p.getProperty(key);
            if (v != null) {
                return "1".equals(v) || "true".equalsIgnoreCase(v);
            }
        }
        return POLAROID_FILTER.equals(key);
    }

    private static void setPopPolaroidEnabled(String preset, boolean enabled) {
        String key = (preset == null || preset.isEmpty()) ? "default" : preset;
        synchronized (PLD_LOCK) {
            Properties p = loadPldPropsLocked();
            p.setProperty(key, enabled ? "1" : "0");
            savePldPropsLocked(p);
        }
    }

    private static Properties loadPldPropsLocked() {
        if (sPldProps != null) return sPldProps;
        sPldProps = new Properties();
        File f = new File(POP_PLD_PREFS_PATH);
        if (f.isFile()) {
            FileInputStream fis = null;
            try {
                fis = new FileInputStream(f);
                sPldProps.load(fis);
            } catch (Throwable ignored) {
            } finally {
                if (fis != null) try { fis.close(); } catch (Throwable ignored) { }
            }
        }
        return sPldProps;
    }

    private static void savePldPropsLocked(Properties p) {
        File f = new File(POP_PLD_PREFS_PATH);
        File parent = f.getParentFile();
        if (parent != null && !parent.exists()) parent.mkdirs();
        FileOutputStream fos = null;
        try {
            fos = new FileOutputStream(f);
            p.store(fos, "X10Port POP per-preset Polaroid toggle");
        } catch (Throwable t) {
            log("PopHooks savePldProps err: " + t);
        } finally {
            if (fos != null) try { fos.close(); } catch (Throwable ignored) { }
        }
    }

    private static Field findFieldInHierarchy(Class<?> cls, String name) {
        for (Class<?> c = cls; c != null; c = c.getSuperclass()) {
            try {
                return c.getDeclaredField(name);
            } catch (NoSuchFieldException ignored) {
            }
        }
        return null;
    }

    private static Method findMethodInHierarchy(Class<?> cls, String name, Class<?>... params) {
        for (Class<?> c = cls; c != null; c = c.getSuperclass()) {
            try {
                return c.getDeclaredMethod(name, params);
            } catch (NoSuchMethodException ignored) {
            }
        }
        return null;
    }

    private static Method findSetParam(Class<?> cls, Class<?> keyCls) {
        for (Method m : cls.getMethods()) {
            if ("setParameter".equals(m.getName())) {
                Class<?>[] pt = m.getParameterTypes();
                if (pt.length == 2 && pt[0].isAssignableFrom(keyCls)) {
                    return m;
                }
            }
        }
        return null;
    }

    private static void log(String msg) {
        try {
            android.util.Log.i(TAG, "[PopHooks] " + msg);
        } catch (Throwable ignored) {
        }
        HookLog.log(msg);
    }
}
