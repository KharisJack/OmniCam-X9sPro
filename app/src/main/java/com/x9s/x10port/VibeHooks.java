package com.x9s.x10port;

import android.content.Context;
import android.os.Bundle;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import io.github.libxposed.api.XposedInterface;

/**
 * Realme Vibe (影调) mode enabler for OplusCamera 7.006.420 (Find X9s Pro).
 * X9s Pro ships VibeCapMode, VibePhotoPresenter, and localized "影调" resources built-in,
 * gated only by feature config flags and protobuf mode table fallback.
 */
final class VibeHooks {

    private static final String TAG = "VibeMode: ";
    private static final Set<String> VIBE_BOOL_KEYS = new HashSet<String>(Arrays.asList(
            "com.oplus.vibe.mode.support",
            "com.oplus.camera.feature.vibe_photo",
            "com.oplus.vibe.global.ev.support",
            "com.oplus.vibe.tele.zoom.point.show"
    ));

    private static volatile boolean sMappedOnce;
    private static volatile Bundle sCfg;
    private static volatile long sCfgAt;

    private VibeHooks() { }

    static void installCamera(final MainEntry m, final ClassLoader cl) {
        try {
            hookConfigFlags(m, cl);
        } catch (Throwable t) {
            log("config flags err: " + t);
        }
        try {
            hookProtobufModeTable(m, cl);
        } catch (Throwable t) {
            log("protobuf fallback err: " + t);
        }
        try {
            hookOperationModeMap(m, cl);
        } catch (Throwable t) {
            log("operation mode map err: " + t);
        }
        try {
            hookVibeUseCase(m, cl);
        } catch (Throwable t) {
            log("vibe usecase err: " + t);
        }
        log("VibeHooks installed");
    }

    private static boolean enabled() {
        long now = System.currentTimeMillis();
        Bundle b = sCfg;
        if (b == null || now - sCfgAt > 1000L) {
            try {
                Class<?> at = Class.forName("android.app.ActivityThread");
                Method cur = at.getDeclaredMethod("currentApplication");
                cur.setAccessible(true);
                Context ctx = (Context) cur.invoke(null);
                if (ctx != null) {
                    Bundle fresh = ctx.getContentResolver().call(
                            ConfigProvider.URI, ConfigProvider.METHOD_GET_ALL, null, null);
                    if (fresh != null) {
                        b = fresh;
                        sCfg = fresh;
                        sCfgAt = now;
                    }
                }
            } catch (Throwable ignored) { }
        }
        return b == null || b.getBoolean("vibe_mode", true);
    }

    private static void hookConfigFlags(final MainEntry m, final ClassLoader cl) throws Throwable {
        Class<?> cfg = Class.forName("com.oplus.camera.configure.CameraConfig", false, cl);
        int hooked = 0;
        for (Method mm : cfg.getDeclaredMethods()) {
            if (!"getConfigBooleanValue".equals(mm.getName())) continue;
            Class<?>[] pt = mm.getParameterTypes();
            if (pt.length >= 1 && pt[0] == String.class) {
                mm.setAccessible(true);
                m.hook(mm).intercept(new XposedInterface.Hooker() {
                    @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                        Object a0 = chain.getArg(0);
                        if (a0 instanceof String && VIBE_BOOL_KEYS.contains((String) a0) && enabled()) {
                            return Boolean.TRUE;
                        }
                        return chain.proceed();
                    }
                });
                hooked++;
            }
        }
        try {
            Class<?> helper = Class.forName("com.oplus.ocs.camera.producer.info.CameraConfigHelper", false, cl);
            Method gcv = helper.getDeclaredMethod("getConfigValue", String.class);
            gcv.setAccessible(true);
            m.hook(gcv).intercept(new XposedInterface.Hooker() {
                @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object a0 = chain.getArg(0);
                    if (a0 instanceof String && VIBE_BOOL_KEYS.contains((String) a0) && enabled()) {
                        return "1";
                    }
                    return chain.proceed();
                }
            });
            hooked++;
        } catch (Throwable ignored) { }
        log("config hooks=" + hooked);
    }

    private static void hookProtobufModeTable(final MainEntry m, final ClassLoader cl) throws Throwable {
        Class<?> cftCls = Class.forName(
                "com.oplus.ocs.camera.configure.ProtobufFeatureConfig$CameraFeatureTable", false, cl);
        m.hook(cftCls.getDeclaredMethod("getModeFeatureTablesMap")).intercept(new XposedInterface.Hooker() {
            @Override @SuppressWarnings("unchecked")
            public Object intercept(XposedInterface.Chain chain) throws Throwable {
                Object res = chain.proceed();
                if (!(res instanceof Map) || !enabled()) return res;
                Map<Object, Object> map = (Map<Object, Object>) res;
                if (!map.containsKey("vibe_mode") || !map.containsKey("vibeMode")) {
                    Object fallback = map.containsKey("common") ? map.get("common")
                            : map.containsKey("common_mode") ? map.get("common_mode")
                            : map.get("professional_mode");
                    if (fallback != null) {
                        try {
                            if (!map.containsKey("vibe_mode")) map.put("vibe_mode", fallback);
                            if (!map.containsKey("vibeMode")) map.put("vibeMode", fallback);
                        } catch (UnsupportedOperationException e) {
                            Map<Object, Object> copy = new HashMap<Object, Object>(map);
                            if (!copy.containsKey("vibe_mode")) copy.put("vibe_mode", fallback);
                            if (!copy.containsKey("vibeMode")) copy.put("vibeMode", fallback);
                            map = copy;
                        }
                        if (!sMappedOnce) {
                            sMappedOnce = true;
                            log("ProtobufFeatureConfig: mapped vibeMode/vibe_mode -> fallback table");
                        }
                    }
                }
                return map;
            }
        });
    }

    private static void hookOperationModeMap(final MainEntry m, final ClassLoader cl) throws Throwable {
        Class<?> helperCls = Class.forName("com.oplus.ocs.camera.producer.info.CameraConfigHelper", false, cl);
        m.hook(helperCls.getDeclaredMethod("getModeOperationModeMap")).intercept(new XposedInterface.Hooker() {
            @Override @SuppressWarnings("unchecked")
            public Object intercept(XposedInterface.Chain chain) throws Throwable {
                Object res = chain.proceed();
                if (!(res instanceof Map) || !enabled()) return res;
                Map<Object, Object> map = (Map<Object, Object>) res;
                if (!map.containsKey("vibe_mode")) {
                    Object opMode = map.containsKey("common") ? map.get("common")
                            : map.containsKey("common_mode") ? map.get("common_mode")
                            : map.get("professional_mode");
                    if (opMode != null) {
                        try {
                            map.put("vibe_mode", opMode);
                        } catch (UnsupportedOperationException e) {
                            Map<Object, Object> copy = new HashMap<Object, Object>(map);
                            copy.put("vibe_mode", opMode);
                            return copy;
                        }
                        log("getModeOperationModeMap: mapped vibe_mode -> " + opMode);
                    }
                }
                return map;
            }
        });
    }

    private static void hookVibeUseCase(final MainEntry m, final ClassLoader cl) throws Throwable {
        final Class<?> vibeCls = Class.forName("com.oplus.ocs.camera.producer.mode.VibeMode", false, cl);
        final Class<?> photoCls = Class.forName("com.oplus.ocs.camera.producer.mode.PhotoMode", false, cl);
        delegateToPhoto(m, vibeCls, photoCls, "getModeName");
        delegateToPhoto(m, vibeCls, photoCls, "onConfigure",
                Class.forName("com.oplus.ocs.camera.producer.device.CameraSessionEntity", false, cl),
                Class.forName("com.oplus.ocs.camera.common.parameter.SdkCameraDeviceConfig", false, cl),
                String.class,
                Class.forName("com.oplus.ocs.camera.common.util.ApsRequestTag", false, cl));
        delegateToPhoto(m, vibeCls, photoCls, "getSurfaceUseCase", String.class, boolean.class, Float.class);
        log("VibeMode delegated to PhotoMode (getModeName/onConfigure/getSurfaceUseCase)");
    }

    private static void delegateToPhoto(final MainEntry m, final Class<?> target, final Class<?> donor,
                                        final String name, final Class<?>... pts) {
        try {
            Method tm = findMethodHierarchy(target, name, pts);
            final Method dm = findMethodHierarchy(donor, name, pts);
            if (tm == null || dm == null) {
                log("delegate skip " + name + " tm=" + tm + " dm=" + dm);
                return;
            }
            tm.setAccessible(true);
            dm.setAccessible(true);
            m.hook(tm).intercept(new XposedInterface.Hooker() {
                @Override public Object intercept(XposedInterface.Chain chain) throws Throwable {
                    Object self = chain.getThisObject();
                    if (self != null && target.isInstance(self) && enabled()) {
                        try {
                            Object[] args = new Object[pts.length];
                            for (int i = 0; i < pts.length; i++) args[i] = chain.getArg(i);
                            if (dm.getDeclaringClass().isAssignableFrom(self.getClass())) {
                                return dm.invoke(self, args);
                            }
                            if ("getSurfaceUseCase".equals(name)) {
                                Object r = chain.proceed();
                                if (r instanceof String && ((String) r).contains("vibe_mode")) {
                                    return "sat_photo_case";
                                }
                                return r;
                            }
                            if ("getModeName".equals(name)) {
                                return "photo_mode";
                            }
                        } catch (Throwable ignored) { }
                    }
                    return chain.proceed();
                }
            });
        } catch (Throwable t) {
            log("delegate err " + name + ": " + t);
        }
    }

    private static Method findMethodHierarchy(Class<?> cls, String name, Class<?>... pts) {
        Class<?> c = cls;
        while (c != null && c != Object.class) {
            try {
                return c.getDeclaredMethod(name, pts);
            } catch (NoSuchMethodException ignored) { }
            c = c.getSuperclass();
        }
        return null;
    }

    private static void log(String s) {
        HookLog.log(TAG + s);
    }
}
