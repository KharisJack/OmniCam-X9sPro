package com.x9s.x10port;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * 预解析符号表（assets/symbols_7006420.json），零 DexKit 开销直接定位 OplusCamera 7.006.420 与 Gallery 类/成员。
 */
final class SymbolTable {

    private static final String ASSET_NAME = "assets/symbols_7006420.json";
    private static final String DATA_KEY_CLS = "com.oplus.camera.data.DataKey";
    private static final Map<Class<?>, Field[]> STRING_FIELDS =
            Collections.synchronizedMap(new IdentityHashMap<Class<?>, Field[]>());

    private final ClassLoader cl;
    private final Map<String, List<Object>> entries = new HashMap<String, List<Object>>();
    private final Map<String, JSONArray> specs = new HashMap<String, JSONArray>();

    private SymbolTable(ClassLoader cl, JSONObject section) {
        this.cl = cl;
        if (section == null) return;
        Iterator<String> keys = section.keys();
        while (keys.hasNext()) {
            String id = keys.next();
            Object v = section.opt(id);
            if (v instanceof JSONArray) {
                specs.put(id, (JSONArray) v);
            } else if (v instanceof JSONObject) {
                JSONArray arr = new JSONArray();
                arr.put(v);
                specs.put(id, arr);
            }
        }
    }

    static SymbolTable load(String moduleApkPath, String sectionName, ClassLoader cl) {
        if (moduleApkPath == null || moduleApkPath.isEmpty()) {
            HookLog.log("SymbolTable: moduleApkPath missing for " + sectionName);
            return new SymbolTable(cl, null);
        }
        ZipFile zf = null;
        try {
            zf = new ZipFile(new File(moduleApkPath));
            ZipEntry entry = zf.getEntry(ASSET_NAME);
            if (entry == null) {
                HookLog.log("SymbolTable: missing " + ASSET_NAME + " in " + moduleApkPath);
                return new SymbolTable(cl, null);
            }
            InputStream in = zf.getInputStream(entry);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) >= 0) {
                bos.write(buf, 0, n);
            }
            in.close();
            JSONObject root = new JSONObject(new String(bos.toByteArray(), StandardCharsets.UTF_8));
            JSONObject sec = root.optJSONObject(sectionName);
            SymbolTable t = new SymbolTable(cl, sec);
            HookLog.log("SymbolTable loaded [" + sectionName + "]: " + t.specs.size() + " entries");
            return t;
        } catch (Throwable t) {
            HookLog.log("SymbolTable load err[" + sectionName + "]: " + t);
            return new SymbolTable(cl, null);
        } finally {
            if (zf != null) {
                try { zf.close(); } catch (Throwable ignored) { }
            }
        }
    }

    boolean has(String id) {
        return specs.containsKey(id) && !all(id).isEmpty();
    }

    int count() {
        return specs.size();
    }

    Class<?> cls(String id) {
        return (Class<?>) one(id);
    }

    Method method(String id) {
        return (Method) one(id);
    }

    Field field(String id) {
        return (Field) one(id);
    }

    @SuppressWarnings("unchecked")
    <T> List<T> all(String id) {
        synchronized (entries) {
            List<Object> cached = entries.get(id);
            if (cached != null) return (List<T>) cached;
        }
        JSONArray arr = specs.get(id);
        if (arr == null) {
            throw new IllegalStateException("Missing symbol: " + id);
        }
        List<Object> list = new ArrayList<Object>(arr.length());
        for (int i = 0; i < arr.length(); i++) {
            JSONObject item = arr.optJSONObject(i);
            if (item == null) continue;
            try {
                Object obj = resolveItem(item);
                if (obj != null) list.add(obj);
            } catch (Throwable t) {
                throw new IllegalStateException("Resolve failed for " + id + "[" + i + "]: " + t, t);
            }
        }
        if (list.isEmpty()) {
            throw new IllegalStateException("Empty symbol resolution: " + id);
        }
        List<Object> ro = Collections.unmodifiableList(list);
        synchronized (entries) {
            entries.put(id, ro);
        }
        return (List<T>) ro;
    }

    private Object one(String id) {
        List<Object> list = all(id);
        return list.get(0);
    }

    Object get(String fieldId, Object target) throws IllegalAccessException {
        return field(fieldId).get(target);
    }

    void set(String fieldId, Object target, Object value) throws IllegalAccessException {
        field(fieldId).set(target, value);
    }

    Object call(String methodId, Object target, Object... args) throws Throwable {
        return method(methodId).invoke(target, args);
    }

    private Object resolveItem(JSONObject item) throws Throwable {
        String kind = item.getString("kind");
        String clsName = item.getString("class");
        Class<?> c = Class.forName(clsName, false, cl);
        if ("class".equals(kind)) {
            return c;
        }
        if ("field".equals(kind)) {
            Field f = c.getDeclaredField(item.getString("name"));
            f.setAccessible(true);
            return f;
        }
        if ("method".equals(kind)) {
            String name = item.getString("name");
            String proto = item.optString("proto", "()V");
            Class<?>[] params = parseParams(proto, cl);
            Method m = c.getDeclaredMethod(name, params);
            m.setAccessible(true);
            return m;
        }
        throw new IllegalArgumentException("Unknown symbol kind: " + kind);
    }

    private static Class<?>[] parseParams(String proto, ClassLoader cl) throws ClassNotFoundException {
        int l = proto.indexOf('(');
        int r = proto.indexOf(')');
        if (l < 0 || r <= l) return new Class<?>[0];
        String s = proto.substring(l + 1, r);
        List<Class<?>> out = new ArrayList<Class<?>>();
        int i = 0;
        while (i < s.length()) {
            int start = i;
            while (i < s.length() && s.charAt(i) == '[') i++;
            char ch = s.charAt(i++);
            if (ch == 'L') {
                int semi = s.indexOf(';', i);
                String desc = s.substring(start, semi + 1).replace('/', '.');
                i = semi + 1;
                if (start == i - desc.length() && desc.charAt(0) == 'L') {
                    // non-array object: strip leading 'L' and trailing ';'
                    out.add(Class.forName(desc.substring(1, desc.length() - 1), false, cl));
                } else {
                    out.add(Class.forName(desc, false, cl));
                }
            } else if (start < i - 1) {
                // primitive array, e.g. [I
                out.add(Class.forName(s.substring(start, i), false, cl));
            } else {
                out.add(primClass(ch));
            }
        }
        return out.toArray(new Class<?>[0]);
    }

    private static Class<?> primClass(char ch) {
        switch (ch) {
            case 'Z': return boolean.class;
            case 'B': return byte.class;
            case 'C': return char.class;
            case 'S': return short.class;
            case 'I': return int.class;
            case 'J': return long.class;
            case 'F': return float.class;
            case 'D': return double.class;
            case 'V': return void.class;
            default: throw new IllegalArgumentException("Unknown primitive: " + ch);
        }
    }

    // --- Reflection / DataStore helpers ---

    private static Field[] stringFields(Class<?> cls) {
        Field[] cached = STRING_FIELDS.get(cls);
        if (cached != null) return cached;
        List<Field> found = new ArrayList<Field>();
        for (Class<?> t = cls; t != null && t != Object.class; t = t.getSuperclass()) {
            for (Field f : t.getDeclaredFields()) {
                if (f.getType() == String.class && !Modifier.isStatic(f.getModifiers())) {
                    f.setAccessible(true);
                    found.add(f);
                }
            }
        }
        cached = found.toArray(new Field[0]);
        STRING_FIELDS.put(cls, cached);
        return cached;
    }

    static boolean hasStringField(Object obj, String value) throws IllegalAccessException {
        if (obj == null) return false;
        for (Field f : stringFields(obj.getClass())) {
            if (value.equals(f.get(obj))) return true;
        }
        return false;
    }

    static Object findFieldByType(Object obj, String typeName) throws IllegalAccessException {
        if (obj == null) return null;
        for (Class<?> t = obj.getClass(); t != null; t = t.getSuperclass()) {
            for (Field f : t.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers()) || !typeName.equals(f.getType().getName())) continue;
                f.setAccessible(true);
                Object v = f.get(obj);
                if (v != null) return v;
            }
        }
        return null;
    }

    static Object findDataKey(SymbolTable sym, String holdersId, String prefName) throws IllegalAccessException {
        for (Class<?> holder : sym.<Class<?>>all(holdersId)) {
            for (Field f : holder.getDeclaredFields()) {
                if (!Modifier.isStatic(f.getModifiers()) || !DATA_KEY_CLS.equals(f.getType().getName())) continue;
                f.setAccessible(true);
                Object key = f.get(null);
                if (key != null && hasStringField(key, prefName)) return key;
            }
        }
        throw new IllegalStateException("DataKey not found: " + prefName);
    }

    Object dataManager() throws Throwable {
        Class<?> dm = Class.forName("com.oplus.camera.data.DataManager", false, cl);
        return dm.getMethod("getInstance").invoke(null);
    }

    void dataPut(Object key, Object value) throws Throwable {
        call("DataManager.put", dataManager(), key, value);
    }
}
