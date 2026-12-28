package dev.codewalk.runner;

import java.lang.reflect.Array;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.GenericArrayType;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.lang.reflect.WildcardType;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Turns the developer's JSON input into Java arguments.
 *
 * <p>Uses Jackson when the project already has it (most Spring apps do), so
 * annotations and custom deserializers apply. Otherwise it binds records,
 * beans, enums, collections, maps, arrays, java.time types and numbers itself.
 */
public final class Binder {
    private Binder() {}

    private static Object jackson;
    private static boolean jacksonChecked;

    public static Object bind(Object json, Type type) throws Exception {
        Object mapper = jackson();
        if (mapper != null) {
            try {
                Method constructType = mapper.getClass().getMethod("constructType", Type.class);
                Object javaType = constructType.invoke(mapper, type);
                Class<?> javaTypeClass = Class.forName("com.fasterxml.jackson.databind.JavaType", false, mapper.getClass().getClassLoader());
                Method readValue = mapper.getClass().getMethod("readValue", String.class, javaTypeClass);
                return readValue.invoke(mapper, Json.write(json), javaType);
            } catch (Throwable t) {
                // Fall back to our own binding: Jackson may not know the type.
            }
        }
        return convert(json, type);
    }

    static synchronized Object jackson() {
        if (jacksonChecked) return jackson;
        jacksonChecked = true;
        try {
            ClassLoader loader = Thread.currentThread().getContextClassLoader();
            Class<?> cls = Class.forName("com.fasterxml.jackson.databind.ObjectMapper", true, loader);
            Object mapper = cls.getConstructor().newInstance();
            try { cls.getMethod("findAndRegisterModules").invoke(mapper); } catch (Throwable ignored) { /* old Jackson */ }
            Class<?> feature = Class.forName("com.fasterxml.jackson.databind.DeserializationFeature", true, loader);
            Object unknown = feature.getField("FAIL_ON_UNKNOWN_PROPERTIES").get(null);
            cls.getMethod("configure", feature, boolean.class).invoke(mapper, unknown, false);
            jackson = mapper;
        } catch (Throwable t) {
            jackson = null;
        }
        return jackson;
    }

    static Class<?> raw(Type type) {
        if (type instanceof Class) return (Class<?>) type;
        if (type instanceof ParameterizedType) return raw(((ParameterizedType) type).getRawType());
        if (type instanceof GenericArrayType) return Array.newInstance(raw(((GenericArrayType) type).getGenericComponentType()), 0).getClass();
        if (type instanceof WildcardType) return raw(((WildcardType) type).getUpperBounds()[0]);
        return Object.class;
    }

    static Type arg(Type type, int index) {
        if (type instanceof ParameterizedType) {
            Type[] args = ((ParameterizedType) type).getActualTypeArguments();
            if (index < args.length) return args[index];
        }
        return Object.class;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    public static Object convert(Object json, Type type) throws Exception {
        Class<?> cls = raw(type);
        if (json == null) return cls.isPrimitive() ? defaultValue(cls) : (cls == Optional.class ? Optional.empty() : null);
        if (cls == Object.class) return json;
        if (cls == Optional.class) return Optional.ofNullable(convert(json, arg(type, 0)));
        if (cls == String.class || cls == CharSequence.class) return json instanceof String ? json : Json.write(json);
        if (cls == boolean.class || cls == Boolean.class) return json instanceof Boolean ? json : Boolean.valueOf(json.toString());
        if (cls == char.class || cls == Character.class) return json.toString().charAt(0);
        if (Number.class.isAssignableFrom(wrap(cls)) || cls.isPrimitive()) return number(json, wrap(cls));
        if (cls.isEnum()) {
            for (Object constant : cls.getEnumConstants()) {
                if (((Enum<?>) constant).name().equalsIgnoreCase(json.toString())) return constant;
            }
            throw new IllegalArgumentException("'" + json + "' is not one of " + java.util.Arrays.toString(cls.getEnumConstants()));
        }
        if (cls.isArray()) {
            List<?> items = (List<?>) json;
            Type component = type instanceof GenericArrayType ? ((GenericArrayType) type).getGenericComponentType() : cls.getComponentType();
            Object array = Array.newInstance(cls.getComponentType(), items.size());
            for (int k = 0; k < items.size(); k++) Array.set(array, k, convert(items.get(k), component));
            return array;
        }
        if (Collection.class.isAssignableFrom(cls)) {
            Collection out;
            if (!cls.isInterface() && !Modifier.isAbstract(cls.getModifiers())) out = (Collection) cls.getConstructor().newInstance();
            else if (SortedSet.class.isAssignableFrom(cls)) out = new TreeSet();
            else if (Set.class.isAssignableFrom(cls)) out = new LinkedHashSet();
            else out = new ArrayList();
            for (Object item : (List<?>) json) out.add(convert(item, arg(type, 0)));
            return out;
        }
        if (Map.class.isAssignableFrom(cls)) {
            Map out;
            if (!cls.isInterface() && !Modifier.isAbstract(cls.getModifiers())) out = (Map) cls.getConstructor().newInstance();
            else if (java.util.SortedMap.class.isAssignableFrom(cls)) out = new TreeMap();
            else out = new LinkedHashMap();
            for (Map.Entry<String, Object> e : ((Map<String, Object>) json).entrySet()) {
                out.put(convert(e.getKey(), arg(type, 0)), convert(e.getValue(), arg(type, 1)));
            }
            return out;
        }
        if (json instanceof String) {
            Object parsed = parseFromString(cls, (String) json);
            if (parsed != null) return parsed;
        }
        if (json instanceof Map) return object((Map<String, Object>) json, cls);
        throw new IllegalArgumentException("cannot turn " + Json.write(json) + " into " + cls.getName());
    }

    static Class<?> wrap(Class<?> c) {
        if (!c.isPrimitive()) return c;
        if (c == int.class) return Integer.class;
        if (c == long.class) return Long.class;
        if (c == double.class) return Double.class;
        if (c == float.class) return Float.class;
        if (c == short.class) return Short.class;
        if (c == byte.class) return Byte.class;
        if (c == boolean.class) return Boolean.class;
        if (c == char.class) return Character.class;
        return Void.class;
    }

    static Object defaultValue(Class<?> c) {
        if (c == boolean.class) return false;
        if (c == char.class) return '\0';
        if (c == void.class) return null;
        try { return number(0L, wrap(c)); } catch (Exception e) { return null; }
    }

    static Object number(Object json, Class<?> cls) {
        BigDecimal d = json instanceof BigDecimal ? (BigDecimal) json
                : json instanceof Number ? new BigDecimal(json.toString()) : new BigDecimal(json.toString().trim());
        if (cls == Integer.class) return d.intValueExact();
        if (cls == Long.class) return d.longValueExact();
        if (cls == Double.class) return d.doubleValue();
        if (cls == Float.class) return d.floatValue();
        if (cls == Short.class) return d.shortValueExact();
        if (cls == Byte.class) return d.byteValueExact();
        if (cls == BigInteger.class) return d.toBigIntegerExact();
        if (cls == BigDecimal.class || cls == Number.class) return d;
        return d.doubleValue();
    }

    /** LocalDate.parse, UUID.fromString, Instant.parse, a String constructor and the like. */
    static Object parseFromString(Class<?> cls, String text) {
        String[] factories = {"parse", "fromString", "valueOf", "of"};
        for (String name : factories) {
            for (Class<?> argType : new Class<?>[] {CharSequence.class, String.class}) {
                try {
                    Method m = cls.getMethod(name, argType);
                    if (Modifier.isStatic(m.getModifiers()) && cls.isAssignableFrom(m.getReturnType())) return m.invoke(null, text);
                } catch (Exception ignored) { /* try the next */ }
            }
        }
        try {
            return cls.getConstructor(String.class).newInstance(text);
        } catch (Exception ignored) {
            return null;
        }
    }

    /** Record component names in order, or null when {@code cls} is not a record (works on Java 8). */
    static List<String> recordComponents(Class<?> cls) {
        try {
            Method isRecord = Class.class.getMethod("isRecord");
            if (!(Boolean) isRecord.invoke(cls)) return null;
            Object[] components = (Object[]) Class.class.getMethod("getRecordComponents").invoke(cls);
            List<String> names = new ArrayList<String>();
            for (Object c : components) names.add((String) c.getClass().getMethod("getName").invoke(c));
            return names;
        } catch (Exception e) {
            return null;
        }
    }

    static Object object(Map<String, Object> json, Class<?> cls) throws Exception {
        List<String> components = recordComponents(cls);
        if (components != null) {
            Object[] componentObjs = (Object[]) Class.class.getMethod("getRecordComponents").invoke(cls);
            Class<?>[] types = new Class<?>[componentObjs.length];
            Object[] values = new Object[componentObjs.length];
            for (int k = 0; k < componentObjs.length; k++) {
                Object c = componentObjs[k];
                types[k] = (Class<?>) c.getClass().getMethod("getType").invoke(c);
                Type generic = (Type) c.getClass().getMethod("getGenericType").invoke(c);
                values[k] = convert(json.get(components.get(k)), generic);
            }
            Constructor<?> ctor = cls.getDeclaredConstructor(types);
            ctor.setAccessible(true);
            return ctor.newInstance(values);
        }
        if (cls.isInterface() || Modifier.isAbstract(cls.getModifiers())) {
            throw new IllegalArgumentException("cannot create " + cls.getName() + " from JSON: it is abstract. Add Jackson type info or pass a concrete type.");
        }
        Constructor<?> ctor;
        try {
            ctor = cls.getDeclaredConstructor();
        } catch (NoSuchMethodException e) {
            return byConstructorParameters(json, cls);
        }
        ctor.setAccessible(true);
        Object obj = ctor.newInstance();
        Set<String> used = new HashSet<String>();
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                String key = jsonName(f, json);
                if (Modifier.isStatic(f.getModifiers()) || key == null || used.contains(f.getName())) continue;
                used.add(f.getName());
                f.setAccessible(true);
                f.set(obj, convert(json.get(key), f.getGenericType()));
            }
        }
        return obj;
    }

    /** The JSON key for a field: its name, or the name in @JsonProperty, @JsonAlias or @SerializedName. */
    static String jsonName(Field f, Map<String, Object> json) {
        for (java.lang.annotation.Annotation a : f.getAnnotations()) {
            String n = a.annotationType().getSimpleName();
            if (!(n.equals("JsonProperty") || n.equals("SerializedName") || n.equals("JsonAlias") || n.equals("Json"))) continue;
            for (String attr : new String[] {"value", "name"}) {
                try {
                    Object v = a.annotationType().getMethod(attr).invoke(a);
                    for (Object name : v instanceof String[] ? (Object[]) v : new Object[] {v}) {
                        if (name instanceof String && json.containsKey(name)) return (String) name;
                    }
                } catch (Exception ignored) {
                    // no such attribute
                }
            }
        }
        return json.containsKey(f.getName()) ? f.getName() : null;
    }

    /** For classes compiled with -parameters (or Kotlin data classes): match JSON keys to constructor names. */
    static Object byConstructorParameters(Map<String, Object> json, Class<?> cls) throws Exception {
        Constructor<?> best = null;
        for (Constructor<?> c : cls.getDeclaredConstructors()) {
            if (best == null || c.getParameterTypes().length > best.getParameterTypes().length) best = c;
        }
        if (best == null) throw new IllegalArgumentException("no constructor for " + cls.getName());
        java.lang.reflect.Parameter[] params = best.getParameters();
        Object[] values = new Object[params.length];
        for (int k = 0; k < params.length; k++) {
            if (!params[k].isNamePresent()) {
                throw new IllegalArgumentException("cannot bind JSON to " + cls.getName()
                        + ": it has no no-arg constructor and was compiled without -parameters");
            }
            values[k] = convert(json.get(params[k].getName()), params[k].getParameterizedType());
        }
        best.setAccessible(true);
        return best.newInstance(values);
    }
}
