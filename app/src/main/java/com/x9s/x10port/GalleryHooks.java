package com.x9s.x10port;

import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Collections;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

import io.github.libxposed.api.XposedInterface;

/**
 * 相册（com.coloros.gallery3d 17.10.x）侧的 hook。
 *
 * 1. 相册后期调色盘（参考 OmniCam-Muse docs/MODULE.md「相册调色盘」）：
 *    - feature_is_support_color_palette 通过配置接口按字符串读取，而不是依赖某版 g2/h2；
 *      这里 hook OtherSystemStorage 实际使用的配置后端，只把这个精确字符串答 true；
 *    - X10 unit SDK（已 bind 到 /product/framework）的 PaletteProcessUnitSDK.isTextureRequest() → false：
 *      纹理直送分支要 APS 的 processTextureIfNeeded，X9s 的 libAlgoProcess 没有，改走 GL 流水线。
 * 2. 相机缩略图进相册（ViewGallery）静态照片不显示 HDR：先挂只读探针，定位 PhotoBrightenSection 卡在哪一步。
 *
 * 日志：/sdcard/Android/data/com.coloros.gallery3d/files/x10port_gallery.log
 */
final class GalleryHooks {

    static final String PKG = "com.coloros.gallery3d";
    private static final String LOG = "/sdcard/Android/data/com.coloros.gallery3d/files/x10port_gallery.log";
    private static final String PALETTE_FEATURE = "feature_is_support_color_palette";
    private static final Set<String> HOOKED_CONFIG_BACKENDS =
            Collections.synchronizedSet(new HashSet<String>());
    private static final String LIVE_HDR_HEADROOM_FILE =
            "/data/data/com.coloros.gallery3d/files/x10port_live_hdr_headroom";
    private static final float DEFAULT_LIVE_HDR_HEADROOM = 1.6f;
    private static final Map<SurfaceView, Boolean> OLIVE_SURFACE_VIEWS =
            Collections.synchronizedMap(new WeakHashMap<SurfaceView, Boolean>());
    private static volatile int OLIVE_HEADROOM_LOG_COUNT;
    private static volatile boolean BRIGHTEN_LOG_DONE;
    private static volatile boolean TEXTURE_REJECT_LOG_DONE;
    private static volatile int SHARE_CONTEXT_LOG_COUNT;

    private GalleryHooks() { }

    static void install(MainEntry m, ClassLoader cl) {
        log("gallery hooks install");
        try {
            Class.forName("com.oplus.gallery.framework.abilities.config.storage.OtherSystemStorage", false, cl);
            hookPaletteSwitch(m, cl);
        } catch (ClassNotFoundException ignored) {
            log("palette switch skipped (OtherSystemStorage absent)");
        } catch (Throwable t) {
            log("palette switch failed: " + t);
        }
        if (new File("/data/data/com.coloros.gallery3d/files/x10port_gallery_force_sw_palette").exists()) {
            try { hookTextureRequest(m, cl); } catch (Throwable t) { log("texture request failed: " + t); }
        } else {
            log("texture request override skipped (default GL texture preserved)");
        }
        try { hookCameraEntryHdr(m, cl); } catch (Throwable t) { log("camera-entry hdr failed: " + t); }
        try {
            hookOliveHdrHeadroom(m, cl);
        } catch (Throwable t) {
            log("olive hdr headroom failed: " + t);
        }
        try { GrHooks.installGallery(m, cl, m.getModuleApkPath()); } catch (Throwable t) { log("gr gallery failed: " + t); }
        try { OpusGalleryHooks.install(m, cl, m.getModuleApkPath()); } catch (Throwable t) { log("opus gallery failed: " + t); }
        try { hookGalleryFilterOrder(m, cl); } catch (Throwable t) { log("gallery filter order failed: " + t); }
        if (new File("/data/data/com.coloros.gallery3d/files/x10port_probe").exists()) {
            try { hookHdrProbe(m, cl); } catch (Throwable t) { log("hdr probe failed: " + t); }
        }
    }

    /**
     * 相机缩略图进入（ViewGallery）时静态 Ultra HDR 不提亮。
     *
     * 新版相册把 lambda 类从 j5w 改为 c1w，以后仍可能变化。所有已知路径最终都会在
     * PhotoBrightenSection 创建的 synthetic Function0.invoke() 里调用
     * PhotoIsolationFragment.X0()。因此这里只按调用栈特征识别该 lambda，不再绑定短类名；
     * 故事页等其他调用 X0() 的路径不受影响。
     */
    private static void hookCameraEntryHdr(MainEntry m, ClassLoader cl) throws Throwable {
        Class<?> iso = cl.loadClass("com.oplus.gallery.photo_page.ui.isolatedlayer.PhotoIsolationFragment");
        m.hookMethod(iso.getDeclaredMethod("X0"), new XposedInterface.Hooker() {
            @Override
            public Object intercept(XposedInterface.Chain chain) throws Throwable {
                Object r = chain.proceed();
                if (Boolean.TRUE.equals(r) && isBrightenLambdaCaller(cl)) {
                    if (!BRIGHTEN_LOG_DONE) {
                        BRIGHTEN_LOG_DONE = true;
                        log("brighten: dynamic Function0 caller -> allow HDR");
                    }
                    return Boolean.FALSE;
                }
                return r;
            }
        });
        log("hooked camera-entry HDR (dynamic Function0/X0)");
    }

    private static boolean isBrightenLambdaCaller(ClassLoader cl) {
        for (StackTraceElement e : Thread.currentThread().getStackTrace()) {
            if (!"invoke".equals(e.getMethodName())
                    || !e.getClassName().startsWith("com.oplus.aiunit.vision.")) {
                continue;
            }
            try {
                Class<?> c = Class.forName(e.getClassName(), false, cl);
                while (c != null && !Modifier.isAbstract(c.getModifiers())) {
                    if (implementsFunction0(c)) {
                        return true;
                    }
                    c = c.getSuperclass();
                }
            } catch (Throwable ignored) {
            }
        }
        return false;
    }

    private static boolean implementsFunction0(Class<?> c) {
        for (Class<?> itf : c.getInterfaces()) {
            if ("kotlin.jvm.functions.Function0".equals(itf.getName())
                    || implementsFunction0(itf)) {
                return true;
            }
        }
        return false;
    }

    /**
     * feature_is_support_color_palette.
     *
     * 17.10.36 maps this key to h2(), while older versions used g2(); those short names are
     * obfuscation output and change independently. OtherSystemStorage receives the real handler
     * (com.oplus.aiunit.vision.z7m) in its constructor. Hook that instance's
     * (String, boolean) -> Boolean method and match the stable feature key instead.
     */
    private static void hookPaletteSwitch(MainEntry m, ClassLoader cl) throws Throwable {
        Class<?> c = cl.loadClass("com.oplus.gallery.framework.abilities.config.storage.OtherSystemStorage");
        int hooked = 0;
        for (Constructor<?> ctor : c.getDeclaredConstructors()) {
            if (ctor.getParameterTypes().length != 2) continue;
            m.hookMethod(ctor, new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object result = chain.proceed();
                    try {
                        hookBooleanConfigBackend(m, chain.getArg(1));
                    } catch (Throwable t) {
                        log("palette config backend hook failed: " + t);
                    }
                    return result;
                }
            });
            hooked++;
        }
        if (hooked == 0) {
            throw new NoSuchMethodException("OtherSystemStorage constructor");
        }
        log("hooked OtherSystemStorage constructor (palette dynamic backend)");
    }

    private static void hookBooleanConfigBackend(MainEntry m, Object backend) throws Throwable {
        if (backend == null) return;
        final Class<?> backendClass = backend.getClass();
        if (!HOOKED_CONFIG_BACKENDS.add(backendClass.getName())) return;

        Method found = null;
        Class<?> search = backendClass;
        while (search != null && found == null) {
            for (Method candidate : search.getDeclaredMethods()) {
                Class<?>[] p = candidate.getParameterTypes();
                if (p.length == 2 && p[0] == String.class && p[1] == boolean.class
                        && (candidate.getReturnType() == Boolean.class
                            || candidate.getReturnType() == boolean.class)) {
                    found = candidate;
                    break;
                }
            }
            search = search.getSuperclass();
        }
        if (found == null) {
            HOOKED_CONFIG_BACKENDS.remove(backendClass.getName());
            throw new NoSuchMethodException(backendClass.getName() + " boolean config getter");
        }

        final Method hookedMethod = found;
        m.hookMethod(hookedMethod, new XposedInterface.Hooker() {
            @Override
            public Object intercept(XposedInterface.Chain chain) throws Throwable {
                Object orig = chain.proceed();
                Object k = chain.getArg(0);
                if (PALETTE_FEATURE.equals(k) && !Boolean.TRUE.equals(orig)) {
                    log(PALETTE_FEATURE + " " + orig + " -> true via " + hookedMethod.getName());
                    return Boolean.TRUE;
                }
                if (("feature_is_camera_gr_supported".equals(k)
                        || "feature_is_support_hassel_watermark".equals(k))
                        && !Boolean.TRUE.equals(orig)) {
                    return Boolean.TRUE;
                }
                if ("feature_is_support_uhdr_transform".equals(k)
                        && !new File("/data/data/com.coloros.gallery3d/files/x10port_editor_jump_fix_off").exists()) {
                    return Boolean.FALSE;
                }
                return orig;
            }
        });
        log("hooked palette config backend " + backendClass.getName() + "." + hookedMethod.getName());
    }

    private static void hookTextureRequest(MainEntry m, ClassLoader cl) throws Throwable {
        Class<?> c = cl.loadClass("com.oplus.ocs.camera.ipusdk.processunit.palette.PaletteProcessUnitSDK");
        Method t = c.getDeclaredMethod("isTextureRequest");
        m.hookMethod(t, new XposedInterface.Hooker() {
            @Override
            public Object intercept(XposedInterface.Chain chain) throws Throwable {
                Object orig = chain.proceed();
                if (Boolean.TRUE.equals(orig) && !TEXTURE_REJECT_LOG_DONE) {
                    TEXTURE_REJECT_LOG_DONE = true;
                    log("PaletteProcessUnitSDK.isTextureRequest true -> false");
                }
                return Boolean.FALSE;
            }
        });
        log("hooked PaletteProcessUnitSDK.isTextureRequest");

        // 相册 17.10.7 的纹理通道（udv）只读了当前 EGLContext 打日志，没调 X10 SDK 新增的 setShareGlContext，
        // X10 SDK 的 ensureGlBridge 因 mShareGlContext==null 报 "gallery texture I/O requires a shared GL context"。
        // processImage 在相册 GL 线程执行：此时把当前 display/context 补进去。
        final Method setShare = c.getDeclaredMethod("setShareGlContext",
                android.opengl.EGLDisplay.class, android.opengl.EGLContext.class);
        final java.lang.reflect.Field fCtx = c.getDeclaredField("mShareGlContext");
        fCtx.setAccessible(true);
        m.hookMethod(c.getDeclaredMethod("processImage"), new XposedInterface.Hooker() {
            @Override
            public Object intercept(XposedInterface.Chain chain) throws Throwable {
                try {
                    Object sdk = chain.getThisObject();
                    android.opengl.EGLContext cur = android.opengl.EGL14.eglGetCurrentContext();
                    if (fCtx.get(sdk) == null && cur != null && cur != android.opengl.EGL14.EGL_NO_CONTEXT) {
                        setShare.invoke(sdk, android.opengl.EGL14.eglGetCurrentDisplay(), cur);
                        if (SHARE_CONTEXT_LOG_COUNT++ < 6) {
                            log("palette: setShareGlContext(current) on "
                                    + Thread.currentThread().getName());
                        }
                    }
                } catch (Throwable t) {
                    log("palette: share ctx failed " + t);
                }
                return chain.proceed();
            }
        });
    }

    /** 只读：照片页"提亮"判断 + 窗口色彩模式切换，用于定位相机进入时为何不开 HDR。 */
    private static void hookHdrProbe(MainEntry m, ClassLoader cl) throws Throwable {
        Class<?> sec = cl.loadClass("com.oplus.gallery.photo_page.ui.section.brighten.PhotoBrightenSection");
        for (final String name : new String[] {"X", "Z"}) {
            Method mm = sec.getDeclaredMethod(name);
            m.hookMethod(mm, new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object r = chain.proceed();
                    log("Brighten." + name + "() = " + r);
                    return r;
                }
            });
        }
        Method tm = sec.getDeclaredMethod("T", android.view.View.class);
        m.hookMethod(tm, new XposedInterface.Hooker() {
            @Override
            public Object intercept(XposedInterface.Chain chain) throws Throwable {
                log("Brighten.T(view) camera-entry check");
                return chain.proceed();
            }
        });
        Method y = sec.getDeclaredMethod("Y", int.class);
        m.hookMethod(y, new XposedInterface.Hooker() {
            @Override
            public Object intercept(XposedInterface.Chain chain) throws Throwable {
                Object r = chain.proceed();
                log("Brighten.Y(" + chain.getArg(0) + ") = " + r);
                return r;
            }
        });
        for (Method a0 : sec.getDeclaredMethods()) {
            if (!a0.getName().equals("a0") || a0.getParameterCount() != 2) continue;
            m.hookMethod(a0, new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    log("Brighten.a0(" + chain.getArg(0) + ")");
                    return chain.proceed();
                }
            });
        }
        Class<?> iso = cl.loadClass("com.oplus.gallery.photo_page.ui.isolatedlayer.PhotoIsolationFragment");
        m.hookMethod(iso.getDeclaredMethod("X0"), new XposedInterface.Hooker() {
            @Override
            public Object intercept(XposedInterface.Chain chain) throws Throwable {
                Object r = chain.proceed();
                log("PhotoIsolationFragment.X0() = " + r + " on " + chain.getThisObject().getClass().getSimpleName());
                return r;
            }
        });
        Class<?> bf = cl.loadClass("com.oplus.gallery.basebiz.uikit.fragment.BaseFragment");
        m.hookMethod(bf.getDeclaredMethod("Y1"), new XposedInterface.Hooker() {
            @Override
            public Object intercept(XposedInterface.Chain chain) throws Throwable {
                Object r = chain.proceed();
                String n = chain.getThisObject().getClass().getSimpleName();
                if (n.contains("Photo")) log("BaseFragment.Y1() = " + r + " on " + n);
                return r;
            }
        });
        Method scm = android.view.Window.class.getDeclaredMethod("setColorMode", int.class);
        m.hookMethod(scm, new XposedInterface.Hooker() {
            @Override
            public Object intercept(XposedInterface.Chain chain) throws Throwable {
                Object w = chain.getThisObject();
                String who = "?";
                try {
                    android.content.Context ctx = ((android.view.Window) w).getContext();
                    who = ctx.getClass().getSimpleName();
                } catch (Throwable ignored) { }
                log("Window.setColorMode(" + chain.getArg(0) + ") on " + who);
                return chain.proceed();
            }
        });
        log("hdr probe hooked");
    }

    /**
     * 均衡相册实况照片（BT2020_HLG）与静态 ProXDR（ULTRA_HDR）的 HDR 余量：
     * 仅追踪 OLiveRenderer 拥有的 SurfaceView（不影响全屏常规 HDR 视频），
     * 在保持 BT2020_HLG 真 HDR 的前提下通过 SurfaceView.setDesiredHdrHeadroom(float)
     * 将期望峰值余量限制在默认 1.6f（可由 x10port_live_hdr_headroom 在 [1.0, 5.0] 调节，写 0 关闭）。
     */
    private static void hookOliveHdrHeadroom(MainEntry m, ClassLoader cl) throws Throwable {
        final Method setDesiredHdrHeadroom =
                SurfaceView.class.getMethod("setDesiredHdrHeadroom", float.class);

        // 1) Hook SurfaceControl.Transaction.setExtendedRangeBrightness(SurfaceControl, float, float)
        //    Eliminates both Gallery Editor slider-release/filter-switch HDR jump (1.56 -> 4.93)
        //    and Live Photo (HLG) vs Static ProXDR large brightness gap while preserving balanced HDR.
        try {
            Class<?> txCls = Class.forName("android.view.SurfaceControl$Transaction");
            Class<?> scCls = Class.forName("android.view.SurfaceControl");
            Method setExt = txCls.getMethod("setExtendedRangeBrightness", scCls, float.class, float.class);
            m.hookMethod(setExt, new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    float cap = readLiveHdrHeadroom();
                    if (cap > 0f) {
                        Object a1 = chain.getArg(1);
                        Object a2 = chain.getArg(2);
                        if (a1 instanceof Float && a2 instanceof Float) {
                            float cur = ((Float) a1).floatValue();
                            float des = ((Float) a2).floatValue();
                            if (des > cap || cur > cap) {
                                float newDes = Math.max(1.0f, Math.min(des, cap));
                                float newCur = Math.max(1.0f, Math.min(cur, newDes));
                                if (OLIVE_HEADROOM_LOG_COUNT < 20) {
                                    OLIVE_HEADROOM_LOG_COUNT++;
                                    log("gallery extRange clamp: cur=" + cur + "->" + newCur
                                            + " des=" + des + "->" + newDes);
                                }
                                return chain.proceedWith(chain.getThisObject(),
                                        chain.getArg(0), Float.valueOf(newCur), Float.valueOf(newDes));
                            }
                        }
                    }
                    return chain.proceed();
                }
            });
            log("hooked SurfaceControl$Transaction.setExtendedRangeBrightness (defaultCap="
                    + DEFAULT_LIVE_HDR_HEADROOM + ")");
        } catch (Throwable t) {
            log("setExtendedRangeBrightness hook failed: " + t);
        }

        // 2) Hook Window.setDesiredHdrHeadroom(float) if available (Android 14+)
        try {
            Method winHeadroom = android.view.Window.class.getMethod("setDesiredHdrHeadroom", float.class);
            m.hookMethod(winHeadroom, new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    float cap = readLiveHdrHeadroom();
                    Object a0 = chain.getArg(0);
                    if (cap > 0f && a0 instanceof Float) {
                        float req = ((Float) a0).floatValue();
                        if (req > cap) {
                            if (OLIVE_HEADROOM_LOG_COUNT < 20) {
                                OLIVE_HEADROOM_LOG_COUNT++;
                                log("gallery Window.setDesiredHdrHeadroom clamp: " + req + " -> " + cap);
                            }
                            return chain.proceedWith(chain.getThisObject(), Float.valueOf(cap));
                        }
                    }
                    return chain.proceed();
                }
            });
            log("hooked Window.setDesiredHdrHeadroom");
        } catch (Throwable ignored) {
        }

        // 2b) Hook SurfaceView.setDesiredHdrHeadroom(float) directly so ViewGallery (Camera -> thumbnail)
        //     cannot overwrite our 1.6x cap back to 4.0x/4.9x after onAttachedToWindow!
        try {
            m.hookMethod(setDesiredHdrHeadroom, new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    float cap = readLiveHdrHeadroom();
                    Object a0 = chain.getArg(0);
                    if (cap > 0f && a0 instanceof Float) {
                        float req = ((Float) a0).floatValue();
                        if (req > cap) {
                            if (OLIVE_HEADROOM_LOG_COUNT < 20) {
                                OLIVE_HEADROOM_LOG_COUNT++;
                                log("gallery SurfaceView.setDesiredHdrHeadroom clamp: " + req + " -> " + cap);
                            }
                            return chain.proceedWith(chain.getThisObject(), Float.valueOf(cap));
                        }
                    }
                    return chain.proceed();
                }
            });
            log("hooked SurfaceView.setDesiredHdrHeadroom");
        } catch (Throwable t) {
            log("SurfaceView.setDesiredHdrHeadroom hook err: " + t);
        }

        // 2c) Fix Gallery Editor slider-release & filter-switch brightness/color jump:
        //     On finger release, Gallery runs com.oplus.ocs.camera.hdrtransform.HdrTransform.g(ssq)
        //     (HDRTransformImpl::processGallery + ai_hdr_recovery.dla), which re-brightens the edited
        //     SDR buffer by ~+40% (e.g. mean RGB 77.7 -> 108.9). Skipping HdrTransform.f/g keeps the
        //     exact GPU-edited image intact with zero release jump while preserving ProXDR viewing.
        try {
            Class<?> htCls = cl.loadClass("com.oplus.ocs.camera.hdrtransform.HdrTransform");
            int htHooked = 0;
            for (Method mm : htCls.getDeclaredMethods()) {
                if ("f".equals(mm.getName()) && mm.getParameterTypes().length == 0 && mm.getReturnType() == boolean.class) {
                    mm.setAccessible(true);
                    m.hookMethod(mm, new XposedInterface.Hooker() {
                        @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                            if (!new File("/data/data/com.coloros.gallery3d/files/x10port_editor_jump_fix_off").exists()) {
                                return Boolean.FALSE;
                            }
                            return chain.proceed();
                        }
                    });
                    htHooked++;
                } else if ("g".equals(mm.getName()) && mm.getParameterTypes().length == 1 && mm.getReturnType() == int.class) {
                    mm.setAccessible(true);
                    m.hookMethod(mm, new XposedInterface.Hooker() {
                        @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                            if (!new File("/data/data/com.coloros.gallery3d/files/x10port_editor_jump_fix_off").exists()) {
                                return Integer.valueOf(-1);
                            }
                            return chain.proceed();
                        }
                    });
                    htHooked++;
                }
            }
            log("hooked HdrTransform editor jump fix methods=" + htHooked);
        } catch (Throwable t) {
            log("HdrTransform editor jump fix err: " + t);
        }

        // 3) Hook ALL OLiveRenderer constructors (0-arg on Gallery 17.x) + SurfaceView.onAttachedToWindow
        try {
            Class<?> oliveRendererCls = cl.loadClass("com.oplus.gallery.business.renderer.olive.OLiveRenderer");
            int ctorCount = 0;
            for (Constructor<?> ctor : oliveRendererCls.getDeclaredConstructors()) {
                m.hookMethod(ctor, new XposedInterface.Hooker() {
                    @Override
                    public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        Object res = chain.proceed();
                        try {
                            Object self = chain.getThisObject();
                            SurfaceView sv = null;
                            if (chain.getArgs().size() >= 3) {
                                sv = findSurfaceViewInObject(chain.getArg(2));
                            }
                            if (sv == null) {
                                sv = findSurfaceViewInOliveRenderer(self);
                            }
                            if (sv != null) {
                                OLIVE_SURFACE_VIEWS.put(sv, Boolean.TRUE);
                                applyLiveHdrHeadroom(setDesiredHdrHeadroom, sv, "OLiveRenderer.ctor");
                            }
                        } catch (Throwable t) {
                            log("olive ctor headroom err: " + t);
                        }
                        return res;
                    }
                });
                ctorCount++;
            }
            log("hooked OLiveRenderer ctors=" + ctorCount);
        } catch (Throwable t) {
            log("OLiveRenderer hook err: " + t);
        }

        try {
            Method onAttach = SurfaceView.class.getDeclaredMethod("onAttachedToWindow");
            onAttach.setAccessible(true);
            m.hookMethod(onAttach, new XposedInterface.Hooker() {
                @Override
                public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object res = chain.proceed();
                    try {
                        Object thiz = chain.getThisObject();
                        if (thiz instanceof SurfaceView) {
                            SurfaceView sv = (SurfaceView) thiz;
                            if (isUnderOliveView(sv)) {
                                OLIVE_SURFACE_VIEWS.put(sv, Boolean.TRUE);
                                applyLiveHdrHeadroom(setDesiredHdrHeadroom, sv, "OliveSurface.attach");
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                    return res;
                }
            });
            log("hooked SurfaceView.onAttachedToWindow for OLive views");
        } catch (Throwable t) {
            log("SurfaceView.onAttachedToWindow hook err: " + t);
        }

        m.hookMethod(setDesiredHdrHeadroom, new XposedInterface.Hooker() {
            @Override
            public Object intercept(XposedInterface.Chain chain) throws Throwable {
                Object thiz = chain.getThisObject();
                Object a0 = chain.getArg(0);
                if (thiz instanceof SurfaceView && a0 instanceof Float) {
                    float req = ((Float) a0).floatValue();
                    float cap = readLiveHdrHeadroom();
                    if (cap > 0f && req > cap) {
                        if (OLIVE_HEADROOM_LOG_COUNT < 20) {
                            OLIVE_HEADROOM_LOG_COUNT++;
                            log("gallery SurfaceView headroom clamp: " + req + " -> " + cap);
                        }
                        return chain.proceedWith(thiz, Float.valueOf(cap));
                    }
                }
                return chain.proceed();
            }
        });
    }

    private static boolean isUnderOliveView(View v) {
        android.view.ViewParent p = v.getParent();
        int depth = 0;
        while (p != null && depth++ < 8) {
            String n = p.getClass().getName().toLowerCase(java.util.Locale.ROOT);
            if (n.contains("olive") || n.contains("livephoto")) {
                return true;
            }
            p = p.getParent();
        }
        return false;
    }

    private static float readLiveHdrHeadroom() {
        File f = new File(LIVE_HDR_HEADROOM_FILE);
        if (!f.exists()) return DEFAULT_LIVE_HDR_HEADROOM;
        BufferedReader br = null;
        try {
            br = new BufferedReader(new FileReader(f));
            String line = br.readLine();
            if (line == null) return DEFAULT_LIVE_HDR_HEADROOM;
            float v = Float.parseFloat(line.trim());
            if (v <= 0f) return 0f;
            if (v < 1.0f) return 1.0f;
            if (v > 5.0f) return 5.0f;
            return v;
        } catch (Throwable ignored) {
            return DEFAULT_LIVE_HDR_HEADROOM;
        } finally {
            if (br != null) {
                try { br.close(); } catch (Throwable ignored) { }
            }
        }
    }

    private static void applyLiveHdrHeadroom(
            Method setDesiredHdrHeadroom, SurfaceView sv, String tag) throws Throwable {
        float cap = readLiveHdrHeadroom();
        if (cap <= 0f) return;
        setDesiredHdrHeadroom.invoke(sv, Float.valueOf(cap));
        if (OLIVE_HEADROOM_LOG_COUNT < 12) {
            OLIVE_HEADROOM_LOG_COUNT++;
            log("olive headroom(" + tag + "): setDesiredHdrHeadroom(" + cap + ") on "
                    + sv.getClass().getSimpleName() + "@" + Integer.toHexString(System.identityHashCode(sv)));
        }
    }

    private static SurfaceView findSurfaceViewInObject(Object obj) {
        if (obj == null) return null;
        if (obj instanceof SurfaceView) return (SurfaceView) obj;
        for (Class<?> c = obj.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers())) continue;
                try {
                    f.setAccessible(true);
                    Object val = f.get(obj);
                    if (val instanceof SurfaceView) {
                        return (SurfaceView) val;
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        return null;
    }

    private static SurfaceView findSurfaceViewInOliveRenderer(Object oliveRenderer) {
        if (oliveRenderer == null) return null;
        for (Class<?> c = oliveRenderer.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers())) continue;
                try {
                    f.setAccessible(true);
                    Object val = f.get(oliveRenderer);
                    if (val instanceof SurfaceView) {
                        return (SurfaceView) val;
                    }
                    if (val instanceof View) {
                        SurfaceView found = findSurfaceViewInHierarchy((View) val);
                        if (found != null) return found;
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        return null;
    }

    private static SurfaceView findSurfaceViewInHierarchy(View root) {
        if (root == null) return null;
        if (root instanceof SurfaceView) return (SurfaceView) root;
        if (root instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) root;
            for (int i = 0; i < vg.getChildCount(); i++) {
                SurfaceView found = findSurfaceViewInHierarchy(vg.getChildAt(i));
                if (found != null) return found;
            }
        }
        return null;
    }

    private static void hookGalleryFilterOrder(MainEntry m, ClassLoader cl) throws Throwable {
        Class<?> busCls = null;
        String[] candidates = {
            "com.oplus.aiunit.vision.n9n0",
            "com.oplus.gallery.photoeditor.editingvvm.VVMBusExtKt"
        };
        for (String name : candidates) {
            try {
                busCls = Class.forName(name, false, cl);
                break;
            } catch (ClassNotFoundException ignored) { }
        }
        if (busCls == null) {
            throw new ClassNotFoundException("VVMBusExtKt / n9n0");
        }
        int hooked = 0;
        for (Method mm : busCls.getDeclaredMethods()) {
            if (!"e".equals(mm.getName())) continue;
            Class<?>[] pt = mm.getParameterTypes();
            if (pt.length == 3 && pt[1] == String.class && pt[2] == String.class) {
                mm.setAccessible(true);
                m.hookMethod(mm, new XposedInterface.Hooker() {
                    @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        Object res = chain.proceed();
                        if ("FilterVM/MenuItemList".equals(chain.getArg(1)) && res instanceof java.util.List) {
                            @SuppressWarnings("unchecked")
                            java.util.List<Object> list = (java.util.List<Object>) res;
                            reorderGalleryFilters(list);
                        }
                        return res;
                    }
                });
                hooked++;
            }
        }
        log("gallery filter order hook [" + busCls.getName() + "] installed=" + hooked);
    }

    private static void reorderGalleryFilters(java.util.List<Object> list) {
        if (list == null || list.size() <= 2) return;
        final java.util.HashMap<String, Integer> rankByLabel = new java.util.HashMap<String, Integer>();
        String rawOrder = null;
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Method curApp = at.getDeclaredMethod("currentApplication");
            curApp.setAccessible(true);
            android.content.Context ctx = (android.content.Context) curApp.invoke(null);
            if (ctx != null) {
                android.os.Bundle b = ctx.getContentResolver().call(
                        ConfigProvider.URI, ConfigProvider.METHOD_GET_ALL, null, null);
                if (b != null) rawOrder = b.getString("filter_order", "");
            }
        } catch (Throwable ignored) { }
        if (rawOrder != null && !rawOrder.trim().isEmpty()) {
            int idx = 1;
            for (String line : rawOrder.split("[\\r\\n]+")) {
                line = line.trim();
                if (line.isEmpty() || line.startsWith("#")) continue;
                int bar = line.indexOf('|');
                String label = (bar >= 0 && bar + 1 < line.length()) ? line.substring(bar + 1).trim() : line;
                if (!label.isEmpty() && !rankByLabel.containsKey(label)) {
                    rankByLabel.put(label, Integer.valueOf(idx++));
                }
            }
        } else {
            File cfg = new File("/data/data/com.coloros.gallery3d/files/x10port_filter_order.txt");
            if (!cfg.isFile()) return;
            java.io.BufferedReader br = null;
            try {
                br = new java.io.BufferedReader(new java.io.FileReader(cfg));
                String line;
                int idx = 1;
                while ((line = br.readLine()) != null) {
                    line = line.trim();
                    if (line.isEmpty() || line.startsWith("#")) continue;
                    int bar = line.indexOf('|');
                    if (bar >= 0 && bar + 1 < line.length()) {
                        String label = line.substring(bar + 1).trim();
                        if (!label.isEmpty() && !rankByLabel.containsKey(label)) {
                            rankByLabel.put(label, Integer.valueOf(idx++));
                        }
                    }
                }
            } catch (Throwable ignored) {
                return;
            } finally {
                if (br != null) { try { br.close(); } catch (Throwable ignored) {} }
            }
        }
        if (rankByLabel.isEmpty()) return;
        try {
            Object first = list.get(0);
            java.util.List<Object> tail = new java.util.ArrayList<Object>(list.subList(1, list.size()));
            final java.util.IdentityHashMap<Object, Integer> origPos = new java.util.IdentityHashMap<Object, Integer>();
            for (int i = 0; i < tail.size(); i++) origPos.put(tail.get(i), Integer.valueOf(i));
            java.util.Collections.sort(tail, new java.util.Comparator<Object>() {
                @Override public int compare(Object a, Object b) {
                    int ra = rankOfGalleryItem(a, rankByLabel);
                    int rb = rankOfGalleryItem(b, rankByLabel);
                    if (ra != rb) return ra - rb;
                    Integer pa = origPos.get(a);
                    Integer pb = origPos.get(b);
                    return (pa != null ? pa.intValue() : 0) - (pb != null ? pb.intValue() : 0);
                }
            });
            list.clear();
            list.add(first);
            list.addAll(tail);
        } catch (Throwable ignored) { }
    }

    private static int rankOfGalleryItem(Object item, java.util.HashMap<String, Integer> rankByLabel) {
        if (item == null) return 10000;
        String text = null;
        try {
            Method m = item.getClass().getMethod("getText");
            Object v = m.invoke(item);
            if (v instanceof CharSequence) text = v.toString();
        } catch (Throwable ignored) { }
        if (text == null) {
            String s = String.valueOf(item);
            for (java.util.Map.Entry<String, Integer> e : rankByLabel.entrySet()) {
                if (s.contains(e.getKey())) return e.getValue().intValue();
            }
            return 10000;
        }
        Integer r = rankByLabel.get(text.trim());
        return r != null ? r.intValue() : 10000;
    }

    static synchronized void log(String msg) {
        try {
            File f = new File(LOG);
            File p = f.getParentFile();
            if (p != null && !p.exists()) p.mkdirs();
            FileWriter w = new FileWriter(f, true);
            w.write(System.currentTimeMillis() + " " + msg + "\n");
            w.close();
        } catch (Throwable ignored) { }
    }
}
