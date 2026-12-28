package dev.codewalk.runner;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Runs inside the debugged JVM: binds the developer's JSON input to the target
 * method's parameters, calls it and writes the result for the engine.
 *
 * <p>The debug adapter never steps into this package, so the walkthrough only
 * shows the developer's own code.
 */
public final class Bootstrap {
    private Bootstrap() {}

    public static void main(String[] argv) throws Exception {
        @SuppressWarnings("unchecked")
        Map<String, Object> spec = (Map<String, Object>) Json.parse(read(argv[0]));
        Map<String, Object> result = new LinkedHashMap<String, Object>();
        try {
            Object value = run(spec);
            result.put("ok", Boolean.TRUE);
            result.put("value", Json.parse(Json.writeSafely(value)));
            result.put("repr", repr(value));
        } catch (Throwable t) {
            Throwable cause = t instanceof InvocationTargetException && t.getCause() != null ? t.getCause() : t;
            StringWriter trace = new StringWriter();
            cause.printStackTrace(new PrintWriter(trace));
            result.put("ok", Boolean.FALSE);
            result.put("error", cause.getClass().getName() + (cause.getMessage() == null ? "" : ": " + cause.getMessage()));
            result.put("traceback", trace.toString());
        }
        System.out.flush();
        System.err.flush();
        Files.write(Paths.get((String) spec.get("result_path")), Json.write(result).getBytes(StandardCharsets.UTF_8));
        // Background threads (executors, pools) must not keep the walkthrough open.
        System.exit(0);
    }

    static String read(String path) throws Exception {
        return new String(Files.readAllBytes(Paths.get(path)), StandardCharsets.UTF_8);
    }

    static String repr(Object value) {
        if (value == null) return "null";
        if (value instanceof String) return Json.quote((String) value);
        try {
            return String.valueOf(value);
        } catch (Throwable t) {
            return value.getClass().getName();
        }
    }

    @SuppressWarnings("unchecked")
    static Object run(Map<String, Object> spec) throws Throwable {
        String[] target = splitTarget((String) spec.get("target"));
        Class<?> cls = loadClass(target[0]);
        List<Object> args = spec.get("args") instanceof List ? (List<Object>) spec.get("args") : new ArrayList<Object>();
        Map<String, Object> kwargs = spec.get("kwargs") instanceof Map ? (Map<String, Object>) spec.get("kwargs") : Collections.<String, Object>emptyMap();

        List<Method> candidates = new ArrayList<Method>();
        for (Class<?> c = cls; c != null; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                if (m.getName().equals(target[1]) && !m.isSynthetic() && !m.isBridge()) candidates.add(m);
            }
        }
        if (candidates.isEmpty()) throw new NoSuchMethodException("no method '" + target[1] + "' in " + cls.getName());
        int wanted = args.size() + kwargs.size();
        Throwable lastError = null;
        for (Method m : candidates) {
            if (m.getParameterTypes().length != wanted) continue;
            Object[] values;
            try {
                values = bindArguments(m, args, kwargs);
            } catch (Throwable t) {
                lastError = t;
                continue;
            }
            Object instance = Modifier.isStatic(m.getModifiers()) ? null : Boundaries.wire(cls, 0);
            if (instance == null && !Modifier.isStatic(m.getModifiers())) {
                throw new IllegalStateException("cannot create a " + cls.getName() + " to call " + m.getName() + " on");
            }
            m.setAccessible(true);
            try {
                return m.invoke(instance, values);
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
        }
        if (lastError != null) {
            throw new IllegalArgumentException("could not bind the input to " + cls.getSimpleName() + "." + target[1] + ": " + lastError.getMessage(), lastError);
        }
        StringBuilder found = new StringBuilder();
        for (Method m : candidates) found.append("\n  ").append(m.toGenericString());
        throw new IllegalArgumentException("the input has " + wanted + " argument(s), but no '" + target[1]
                + "' takes that many. Found:" + found);
    }

    static Object[] bindArguments(Method m, List<Object> args, Map<String, Object> kwargs) throws Exception {
        java.lang.reflect.Parameter[] params = m.getParameters();
        Object[] values = new Object[params.length];
        for (int k = 0; k < params.length; k++) {
            Object json;
            if (k < args.size()) {
                json = args.get(k);
            } else {
                if (!params[k].isNamePresent()) {
                    throw new IllegalArgumentException("named arguments need classes compiled with -parameters; pass \"args\": [...] instead");
                }
                if (!kwargs.containsKey(params[k].getName())) throw new IllegalArgumentException("missing argument '" + params[k].getName() + "'");
                json = kwargs.get(params[k].getName());
            }
            values[k] = Binder.bind(json, params[k].getParameterizedType());
        }
        return values;
    }

    /** "com.shop.Checkout#checkout", "com.shop.Checkout:checkout" or "com.shop.Checkout.checkout". */
    public static String[] splitTarget(String target) {
        int cut = target.lastIndexOf('#');
        if (cut < 0) cut = target.lastIndexOf(':');
        if (cut < 0) cut = target.lastIndexOf('.');
        if (cut <= 0) throw new IllegalArgumentException("target must look like 'com.example.Class#method', got '" + target + "'");
        return new String[] {target.substring(0, cut), target.substring(cut + 1)};
    }

    /** Accepts "Outer.Inner" as well as the binary name "Outer$Inner". */
    static Class<?> loadClass(String name) throws ClassNotFoundException {
        ClassLoader loader = Thread.currentThread().getContextClassLoader();
        String candidate = name;
        while (true) {
            try {
                return Class.forName(candidate, true, loader);
            } catch (ClassNotFoundException e) {
                int dot = candidate.lastIndexOf('.');
                if (dot < 0) throw new ClassNotFoundException(name + " is not on the classpath. Is the project compiled?");
                candidate = candidate.substring(0, dot) + "$" + candidate.substring(dot + 1);
            }
        }
    }
}
