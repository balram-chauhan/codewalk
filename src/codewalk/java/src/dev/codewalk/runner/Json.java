package dev.codewalk.runner;

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collection;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * A small JSON reader and writer with no dependencies.
 *
 * <p>Parsed values are {@code Map<String,Object>} (insertion ordered), {@code List<Object>},
 * {@code String}, {@code Long}, {@code BigDecimal}, {@code Boolean} and {@code null}.
 * Writing handles those plus Java objects (records, beans, fields), with a cycle guard.
 * Compiled with --release 8 so it runs in any JVM a project might use.
 */
public final class Json {
    private Json() {}

    // ---------------------------------------------------------------- parse

    public static Object parse(String text) {
        Parser p = new Parser(text);
        p.ws();
        Object value = p.value();
        p.ws();
        if (p.i != text.length()) throw p.error("unexpected text after the JSON value");
        return value;
    }

    private static final class Parser {
        final String s;
        int i;

        Parser(String s) { this.s = s; }

        IllegalArgumentException error(String msg) {
            return new IllegalArgumentException("invalid JSON at " + i + ": " + msg);
        }

        void ws() {
            while (i < s.length() && Character.isWhitespace(s.charAt(i))) i++;
        }

        Object value() {
            if (i >= s.length()) throw error("unexpected end");
            char c = s.charAt(i);
            switch (c) {
                case '{': return object();
                case '[': return array();
                case '"': return string();
                case 't': return literal("true", Boolean.TRUE);
                case 'f': return literal("false", Boolean.FALSE);
                case 'n': return literal("null", null);
                default: return number();
            }
        }

        Object literal(String word, Object value) {
            if (!s.startsWith(word, i)) throw error("expected " + word);
            i += word.length();
            return value;
        }

        Map<String, Object> object() {
            Map<String, Object> map = new LinkedHashMap<String, Object>();
            i++;
            ws();
            if (i < s.length() && s.charAt(i) == '}') { i++; return map; }
            while (true) {
                ws();
                if (i >= s.length() || s.charAt(i) != '"') throw error("expected a key");
                String key = string();
                ws();
                if (i >= s.length() || s.charAt(i) != ':') throw error("expected ':'");
                i++;
                ws();
                map.put(key, value());
                ws();
                if (i >= s.length()) throw error("unexpected end");
                char c = s.charAt(i++);
                if (c == '}') return map;
                if (c != ',') throw error("expected ',' or '}'");
            }
        }

        List<Object> array() {
            List<Object> list = new ArrayList<Object>();
            i++;
            ws();
            if (i < s.length() && s.charAt(i) == ']') { i++; return list; }
            while (true) {
                ws();
                list.add(value());
                ws();
                if (i >= s.length()) throw error("unexpected end");
                char c = s.charAt(i++);
                if (c == ']') return list;
                if (c != ',') throw error("expected ',' or ']'");
            }
        }

        String string() {
            StringBuilder sb = new StringBuilder();
            i++;
            while (true) {
                if (i >= s.length()) throw error("unterminated string");
                char c = s.charAt(i++);
                if (c == '"') return sb.toString();
                if (c != '\\') { sb.append(c); continue; }
                char e = s.charAt(i++);
                switch (e) {
                    case 'n': sb.append('\n'); break;
                    case 't': sb.append('\t'); break;
                    case 'r': sb.append('\r'); break;
                    case 'b': sb.append('\b'); break;
                    case 'f': sb.append('\f'); break;
                    case 'u': sb.append((char) Integer.parseInt(s.substring(i, i + 4), 16)); i += 4; break;
                    default: sb.append(e);
                }
            }
        }

        Object number() {
            int start = i;
            while (i < s.length() && "+-0123456789.eE".indexOf(s.charAt(i)) >= 0) i++;
            String n = s.substring(start, i);
            if (n.isEmpty()) throw error("unexpected character '" + s.charAt(start) + "'");
            if (n.indexOf('.') < 0 && n.indexOf('e') < 0 && n.indexOf('E') < 0) {
                try { return Long.valueOf(n); } catch (NumberFormatException ignored) { /* too big */ }
            }
            return new BigDecimal(n);
        }
    }

    // ---------------------------------------------------------------- write

    public static String write(Object value) {
        StringBuilder sb = new StringBuilder();
        write(sb, value, new IdentityHashMap<Object, Boolean>(), 0);
        return sb.toString();
    }

    /** Called by the debug adapter through JDI. Never throws. */
    public static String writeSafely(Object value) {
        try {
            return write(value);
        } catch (Throwable t) {
            return quote(String.valueOf(value));
        }
    }

    public static String quote(String s) {
        StringBuilder sb = new StringBuilder("\"");
        for (int k = 0; k < s.length(); k++) {
            char c = s.charAt(k);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default:
                    if (c < 0x20) sb.append(String.format("\\u%04x", (int) c));
                    else sb.append(c);
            }
        }
        return sb.append('"').toString();
    }

    private static void write(StringBuilder sb, Object v, IdentityHashMap<Object, Boolean> seen, int depth) {
        if (v == null) { sb.append("null"); return; }
        if (v instanceof String || v instanceof Character || v instanceof Enum) { sb.append(quote(v instanceof Enum ? ((Enum<?>) v).name() : v.toString())); return; }
        if (v instanceof Boolean) { sb.append(v); return; }
        if (v instanceof Double || v instanceof Float) {
            double d = ((Number) v).doubleValue();
            sb.append(Double.isNaN(d) || Double.isInfinite(d) ? "null" : v.toString());
            return;
        }
        if (v instanceof BigDecimal) { sb.append(((BigDecimal) v).toPlainString()); return; }
        if (v instanceof Number) { sb.append(v); return; }
        if (v instanceof Optional) { write(sb, ((Optional<?>) v).orElse(null), seen, depth); return; }
        if (depth > 8 || seen.containsKey(v)) { sb.append(quote(shortName(v.getClass()) + "@" + Integer.toHexString(System.identityHashCode(v)))); return; }
        String pkg = v.getClass().getName();
        if (pkg.startsWith("java.time.") || pkg.startsWith("java.net.") || v instanceof java.util.UUID
                || v instanceof java.io.File || v instanceof java.nio.file.Path || v instanceof Class) {
            sb.append(quote(v instanceof Class ? ((Class<?>) v).getName() : v.toString()));
            return;
        }
        seen.put(v, Boolean.TRUE);
        try {
            if (v instanceof Map) {
                sb.append('{');
                boolean first = true;
                for (Map.Entry<?, ?> e : ((Map<?, ?>) v).entrySet()) {
                    if (!first) sb.append(',');
                    first = false;
                    sb.append(quote(String.valueOf(e.getKey()))).append(':');
                    write(sb, e.getValue(), seen, depth + 1);
                }
                sb.append('}');
            } else if (v instanceof Collection) {
                sb.append('[');
                boolean first = true;
                for (Object item : (Collection<?>) v) {
                    if (!first) sb.append(',');
                    first = false;
                    write(sb, item, seen, depth + 1);
                }
                sb.append(']');
            } else if (v.getClass().isArray()) {
                sb.append('[');
                for (int k = 0; k < Array.getLength(v); k++) {
                    if (k > 0) sb.append(',');
                    write(sb, Array.get(v, k), seen, depth + 1);
                }
                sb.append(']');
            } else if (v instanceof Throwable) {
                sb.append(quote(v.toString()));
            } else {
                writeObject(sb, v, seen, depth);
            }
        } finally {
            seen.remove(v);
        }
    }

    private static void writeObject(StringBuilder sb, Object v, IdentityHashMap<Object, Boolean> seen, int depth) {
        Map<String, Object> props = properties(v);
        if (props == null) { sb.append(quote(v.toString())); return; }
        sb.append('{');
        boolean first = true;
        for (Map.Entry<String, Object> e : props.entrySet()) {
            if (!first) sb.append(',');
            first = false;
            sb.append(quote(e.getKey())).append(':');
            write(sb, e.getValue(), seen, depth + 1);
        }
        sb.append('}');
    }

    /** Record components, else instance fields up the class chain. Null for JDK types. */
    static Map<String, Object> properties(Object v) {
        Class<?> cls = v.getClass();
        if (cls.getName().startsWith("java.") || cls.getName().startsWith("javax.")) return null;
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        List<String> components = Binder.recordComponents(cls);
        if (components != null) {
            for (String name : components) {
                try {
                    Method m = cls.getDeclaredMethod(name);
                    m.setAccessible(true);
                    out.put(name, m.invoke(v));
                } catch (Exception e) {
                    out.put(name, "<unreadable>");
                }
            }
            return out;
        }
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                int mod = f.getModifiers();
                if (Modifier.isStatic(mod) || Modifier.isTransient(mod) || f.isSynthetic() || out.containsKey(f.getName())) continue;
                try {
                    f.setAccessible(true);
                    out.put(f.getName(), f.get(v));
                } catch (Exception e) {
                    out.put(f.getName(), "<unreadable>");
                }
            }
        }
        return out;
    }

    static String shortName(Class<?> cls) {
        String n = cls.getName();
        return n.substring(n.lastIndexOf('.') + 1);
    }

    static BigInteger bigInteger(Object v) {
        return v instanceof BigDecimal ? ((BigDecimal) v).toBigInteger() : BigInteger.valueOf(((Number) v).longValue());
    }
}
