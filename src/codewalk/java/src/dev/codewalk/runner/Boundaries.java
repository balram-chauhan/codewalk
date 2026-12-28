package dev.codewalk.runner;

import java.lang.annotation.Annotation;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Side-effect boundaries inside the debugged JVM.
 *
 * <p>The debug adapter does the intercepting: it pauses at the entry of a
 * boundary method and forces it to return the stubbed value (or throw). This
 * class only gives it helpers to build those values in the right types, and
 * gives interface dependencies a stand-in object ({@link #wire}) whose calls all
 * go through {@link #call}, so they can be intercepted the same way.
 */
public final class Boundaries {
    private Boundaries() {}

    /** Every call on a wired interface lands here. The adapter stops at its entry. */
    public static Object call(String target, Method method, Object[] args) {
        return defaultFor(method.getReturnType());
    }

    /** What an unstubbed interface call returns: nothing, in the most harmless shape. */
    public static Object defaultFor(Class<?> type) {
        if (type.isPrimitive()) return Binder.defaultValue(type);
        if (type == Optional.class) return Optional.empty();
        if (type == List.class || type == java.util.Collection.class || type == Iterable.class) return Collections.emptyList();
        if (type == Set.class) return Collections.emptySet();
        if (type == Map.class) return Collections.emptyMap();
        if (type == java.util.stream.Stream.class) return java.util.stream.Stream.empty();
        return null;
    }

    // ------------------------------------------------- helpers the adapter calls

    /** The stub response as the method's declared (generic) return type. */
    public static Object stubValue(String json, String className, String methodName, String paramTypes) throws Throwable {
        Method m = findMethod(className, methodName, paramTypes);
        Type type = m != null ? m.getGenericReturnType() : Object.class;
        return Binder.bind(Json.parse(json), type);
    }

    /** The stub response for a wired interface method. */
    public static Object stubValueFor(String json, Method method) throws Throwable {
        return Binder.bind(Json.parse(json), method.getGenericReturnType());
    }

    /** Builds the exception a stub raises, from "Type: message" or {"type", "message"}. */
    public static Throwable exception(String spec) {
        String type = spec;
        String message = "";
        int colon = spec.indexOf(':');
        if (colon >= 0) {
            type = spec.substring(0, colon).trim();
            message = spec.substring(colon + 1).trim();
        }
        String[] prefixes = {"", "java.lang.", "java.io.", "java.net.", "java.util.", "java.util.concurrent.", "java.sql."};
        Map<String, String> pythonNames = new HashMap<String, String>();
        pythonNames.put("TimeoutError", "java.util.concurrent.TimeoutException");
        pythonNames.put("ConnectionError", "java.net.ConnectException");
        pythonNames.put("ValueError", "java.lang.IllegalArgumentException");
        pythonNames.put("KeyError", "java.util.NoSuchElementException");
        pythonNames.put("RuntimeError", "java.lang.RuntimeException");
        if (pythonNames.containsKey(type)) type = pythonNames.get(type);
        ClassLoader loader = Thread.currentThread().getContextClassLoader();
        for (String prefix : prefixes) {
            try {
                Class<?> cls = Class.forName(prefix + type, true, loader);
                if (!Throwable.class.isAssignableFrom(cls)) continue;
                try {
                    return (Throwable) cls.getConstructor(String.class).newInstance(message);
                } catch (NoSuchMethodException e) {
                    return (Throwable) cls.getConstructor().newInstance();
                }
            } catch (Throwable ignored) {
                // try the next prefix
            }
        }
        return new StubbedFailure(type + (message.isEmpty() ? "" : ": " + message));
    }

    /** The stubbed exception for a wired interface method. */
    public static Throwable exceptionFor(String spec, Method method) {
        return declarable(exception(spec), method);
    }

    /** The stubbed exception for a concrete method. */
    public static Throwable exceptionForMethod(String spec, String className, String methodName, String paramTypes) {
        return declarable(exception(spec), findMethod(className, methodName, paramTypes));
    }

    /**
     * A checked exception the method doesn't declare can't come out of it in real Java,
     * so it is wrapped the way real code would: UncheckedIOException or RuntimeException.
     */
    static Throwable declarable(Throwable t, Method method) {
        if (t instanceof RuntimeException || t instanceof Error || method == null) return t;
        for (Class<?> declared : method.getExceptionTypes()) {
            if (declared.isInstance(t)) return t;
        }
        if (t instanceof java.io.IOException) return new java.io.UncheckedIOException((java.io.IOException) t);
        return new RuntimeException(t);
    }

    /** Raised for a stubbed failure whose exception type is not on the classpath. */
    public static final class StubbedFailure extends RuntimeException {
        public StubbedFailure(String message) { super(message); }
    }

    static Method findMethod(String className, String methodName, String paramTypes) {
        try {
            Class<?> cls = Class.forName(className, false, Thread.currentThread().getContextClassLoader());
            for (Class<?> c = cls; c != null; c = c.getSuperclass()) {
                for (Method m : c.getDeclaredMethods()) {
                    if (m.getName().equals(methodName) && typeNames(m).equals(paramTypes)) return m;
                }
            }
        } catch (Throwable ignored) {
            // the caller falls back to Object
        }
        return null;
    }

    static String typeNames(Method m) {
        StringBuilder sb = new StringBuilder();
        for (Class<?> p : m.getParameterTypes()) {
            if (sb.length() > 0) sb.append(',');
            sb.append(p.getTypeName());
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------ wiring

    /**
     * Creates an instance to call an instance method on, without a framework.
     * Constructor and @Autowired/@Inject dependencies that are interfaces get a
     * stand-in whose calls are boundaries; concrete ones are built the same way.
     */
    public static Object wire(Class<?> cls, int depth) throws Exception {
        if (cls.isInterface()) return stand_in(cls);
        if (cls.isPrimitive()) return Binder.defaultValue(cls);
        if (cls.getName().startsWith("java.") || depth > 6 || Modifier.isAbstract(cls.getModifiers()) || cls.isEnum()) return null;
        Constructor<?> best = null;
        for (Constructor<?> c : cls.getDeclaredConstructors()) {
            if (c.isSynthetic()) continue;
            if (best == null || c.getParameterTypes().length > best.getParameterTypes().length) best = c;
        }
        if (best == null) return null;
        Object[] values = new Object[best.getParameterTypes().length];
        Class<?>[] types = best.getParameterTypes();
        for (int k = 0; k < types.length; k++) values[k] = dependency(types[k], depth);
        best.setAccessible(true);
        Object obj = best.newInstance(values);
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers()) || !injected(f)) continue;
                f.setAccessible(true);
                if (f.get(obj) == null) f.set(obj, dependency(f.getType(), depth));
            }
        }
        return obj;
    }

    private static Object dependency(Class<?> type, int depth) throws Exception {
        if (type.isPrimitive()) return Binder.defaultValue(type);
        if (type == String.class || type.getName().startsWith("java.")) return defaultFor(type);
        return wire(type, depth + 1);
    }

    private static boolean injected(Field f) {
        for (Annotation a : f.getAnnotations()) {
            String n = a.annotationType().getSimpleName();
            if (n.equals("Autowired") || n.equals("Inject") || n.equals("Resource") || n.equals("Mock")) return true;
        }
        return false;
    }

    static final List<Object> STAND_INS = new ArrayList<Object>();

    static Object stand_in(final Class<?> iface) {
        InvocationHandler handler = new InvocationHandler() {
            @Override
            public Object invoke(Object proxy, Method method, Object[] args) {
                if (method.getDeclaringClass() == Object.class) {
                    if (method.getName().equals("toString")) return "codewalk stand-in for " + iface.getSimpleName();
                    if (method.getName().equals("hashCode")) return System.identityHashCode(proxy);
                    if (method.getName().equals("equals")) return proxy == args[0];
                }
                return call(iface.getName() + "." + method.getName(), method, args == null ? new Object[0] : args);
            }
        };
        Object proxy = Proxy.newProxyInstance(iface.getClassLoader(), new Class<?>[] {iface}, handler);
        STAND_INS.add(proxy);
        return proxy;
    }
}
