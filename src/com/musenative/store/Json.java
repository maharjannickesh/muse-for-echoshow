package com.musenative.store;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A small JSON reader and writer, so the pure-Java layers need neither org.json (Android only) nor a
 * library. Values are {@code Map<String,Object>} (insertion ordered), {@code List<Object>}, String,
 * Boolean, Long (integers that fit), Double and null.
 */
public final class Json {
    private static final int MAX_DEPTH = 64;

    private Json() {}

    public static final class JsonException extends Exception {
        private static final long serialVersionUID = 1L;
        public JsonException(String message) { super(message); }
    }

    // ---- Reading -----------------------------------------------------------------------------

    public static Object parse(String text) throws JsonException {
        if (text == null) throw new JsonException("no text");
        Reader r = new Reader(text);
        r.skipWs();
        Object value = r.value(0);
        r.skipWs();
        if (r.pos != text.length()) throw new JsonException("trailing data at " + r.pos);
        return value;
    }

    /** Parse text that must be a JSON object. */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> parseObject(String text) throws JsonException {
        Object value = parse(text);
        if (!(value instanceof Map)) throw new JsonException("not an object");
        return (Map<String, Object>) value;
    }

    /** The string at {@code key}, or null when absent or not a string. */
    public static String str(Map<String, Object> obj, String key) {
        Object v = obj == null ? null : obj.get(key);
        return v instanceof String ? (String) v : null;
    }

    /** The string at {@code key}, or "" when absent or not a string. */
    public static String text(Map<String, Object> obj, String key) {
        String v = str(obj, key);
        return v == null ? "" : v;
    }

    private static final class Reader {
        final String s;
        int pos;

        Reader(String s) { this.s = s; }

        void skipWs() {
            while (pos < s.length()) {
                char c = s.charAt(pos);
                if (c == ' ' || c == '\t' || c == '\n' || c == '\r') pos++; else break;
            }
        }

        JsonException fail(String what) { return new JsonException(what + " at " + pos); }

        Object value(int depth) throws JsonException {
            if (depth > MAX_DEPTH) throw fail("nested too deeply");
            if (pos >= s.length()) throw fail("unexpected end");
            char c = s.charAt(pos);
            switch (c) {
                case '{': return object(depth);
                case '[': return array(depth);
                case '"': return string();
                case 't': literal("true"); return Boolean.TRUE;
                case 'f': literal("false"); return Boolean.FALSE;
                case 'n': literal("null"); return null;
                default:
                    if (c == '-' || (c >= '0' && c <= '9')) return number();
                    throw fail("unexpected character");
            }
        }

        void literal(String word) throws JsonException {
            if (!s.startsWith(word, pos)) throw fail("bad literal");
            pos += word.length();
        }

        Map<String, Object> object(int depth) throws JsonException {
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            pos++;
            skipWs();
            if (pos < s.length() && s.charAt(pos) == '}') { pos++; return out; }
            while (true) {
                skipWs();
                if (pos >= s.length() || s.charAt(pos) != '"') throw fail("expected a key");
                String key = string();
                skipWs();
                if (pos >= s.length() || s.charAt(pos) != ':') throw fail("expected ':'");
                pos++;
                skipWs();
                out.put(key, value(depth + 1));
                skipWs();
                if (pos >= s.length()) throw fail("unexpected end");
                char c = s.charAt(pos++);
                if (c == '}') return out;
                if (c != ',') { pos--; throw fail("expected ',' or '}'"); }
            }
        }

        List<Object> array(int depth) throws JsonException {
            List<Object> out = new ArrayList<Object>();
            pos++;
            skipWs();
            if (pos < s.length() && s.charAt(pos) == ']') { pos++; return out; }
            while (true) {
                skipWs();
                out.add(value(depth + 1));
                skipWs();
                if (pos >= s.length()) throw fail("unexpected end");
                char c = s.charAt(pos++);
                if (c == ']') return out;
                if (c != ',') { pos--; throw fail("expected ',' or ']'"); }
            }
        }

        String string() throws JsonException {
            StringBuilder sb = new StringBuilder();
            pos++;
            while (true) {
                if (pos >= s.length()) throw fail("unterminated string");
                char c = s.charAt(pos++);
                if (c == '"') return sb.toString();
                if (c < 0x20) { pos--; throw fail("control character in string"); }
                if (c != '\\') { sb.append(c); continue; }
                if (pos >= s.length()) throw fail("unterminated escape");
                char e = s.charAt(pos++);
                switch (e) {
                    case '"': sb.append('"'); break;
                    case '\\': sb.append('\\'); break;
                    case '/': sb.append('/'); break;
                    case 'b': sb.append('\b'); break;
                    case 'f': sb.append('\f'); break;
                    case 'n': sb.append('\n'); break;
                    case 'r': sb.append('\r'); break;
                    case 't': sb.append('\t'); break;
                    case 'u':
                        if (pos + 4 > s.length()) throw fail("short \\u escape");
                        int cp = 0;
                        for (int i = 0; i < 4; i++) {
                            int d = Character.digit(s.charAt(pos + i), 16);
                            if (d < 0) throw fail("bad \\u escape");
                            cp = cp * 16 + d;
                        }
                        pos += 4;
                        sb.append((char) cp);
                        break;
                    default: pos--; throw fail("bad escape");
                }
            }
        }

        Object number() throws JsonException {
            int start = pos;
            boolean integral = true;
            if (s.charAt(pos) == '-') pos++;
            int digits = pos;
            while (pos < s.length() && isDigit(s.charAt(pos))) pos++;
            if (pos == digits) throw fail("bad number");
            if (s.charAt(digits) == '0' && pos - digits > 1) { pos = digits; throw fail("leading zero"); }
            if (pos < s.length() && s.charAt(pos) == '.') {
                integral = false;
                pos++;
                int frac = pos;
                while (pos < s.length() && isDigit(s.charAt(pos))) pos++;
                if (pos == frac) throw fail("bad fraction");
            }
            if (pos < s.length() && (s.charAt(pos) == 'e' || s.charAt(pos) == 'E')) {
                integral = false;
                pos++;
                if (pos < s.length() && (s.charAt(pos) == '+' || s.charAt(pos) == '-')) pos++;
                int exp = pos;
                while (pos < s.length() && isDigit(s.charAt(pos))) pos++;
                if (pos == exp) throw fail("bad exponent");
            }
            String token = s.substring(start, pos);
            if (integral && token.length() <= 18) return Long.valueOf(Long.parseLong(token));
            if (integral) {
                try {
                    return Long.valueOf(Long.parseLong(token));
                } catch (NumberFormatException tooBig) {
                    // falls through to a double, as a reader with no big integers must
                }
            }
            return Double.valueOf(Double.parseDouble(token));
        }

        static boolean isDigit(char c) { return c >= '0' && c <= '9'; }
    }

    // ---- Writing -----------------------------------------------------------------------------

    /** Compact form with no spaces, as Python's {@code json.dumps(separators=(",", ":"))}. */
    public static String compact(Object value) {
        StringBuilder sb = new StringBuilder();
        write(sb, value, -1, 0);
        return sb.toString();
    }

    /** Two-space indented form, as Python's {@code json.dumps(indent=2)}. */
    public static String pretty(Object value) {
        StringBuilder sb = new StringBuilder();
        write(sb, value, 2, 0);
        return sb.toString();
    }

    private static void newline(StringBuilder sb, int indent, int level) {
        if (indent < 0) return;
        sb.append('\n');
        for (int i = 0; i < indent * level; i++) sb.append(' ');
    }

    private static void write(StringBuilder sb, Object v, int indent, int level) {
        if (v == null) {
            sb.append("null");
        } else if (v instanceof String) {
            quote(sb, (String) v);
        } else if (v instanceof Boolean) {
            sb.append(((Boolean) v).booleanValue() ? "true" : "false");
        } else if (v instanceof Double || v instanceof Float) {
            double d = ((Number) v).doubleValue();
            if (Double.isNaN(d) || Double.isInfinite(d)) throw new IllegalArgumentException("not a JSON number");
            sb.append(Double.toString(d));
        } else if (v instanceof Number) {
            sb.append(v.toString());
        } else if (v instanceof Map) {
            Map<?, ?> map = (Map<?, ?>) v;
            if (map.isEmpty()) { sb.append("{}"); return; }
            sb.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> e : map.entrySet()) {
                if (!first) sb.append(',');
                first = false;
                newline(sb, indent, level + 1);
                quote(sb, String.valueOf(e.getKey()));
                sb.append(indent < 0 ? ":" : ": ");
                write(sb, e.getValue(), indent, level + 1);
            }
            newline(sb, indent, level);
            sb.append('}');
        } else if (v instanceof List) {
            List<?> list = (List<?>) v;
            if (list.isEmpty()) { sb.append("[]"); return; }
            sb.append('[');
            boolean first = true;
            for (Object item : list) {
                if (!first) sb.append(',');
                first = false;
                newline(sb, indent, level + 1);
                write(sb, item, indent, level + 1);
            }
            newline(sb, indent, level);
            sb.append(']');
        } else {
            throw new IllegalArgumentException("not a JSON value: " + v.getClass().getName());
        }
    }

    private static void quote(StringBuilder sb, String s) {
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                case '\b': sb.append("\\b"); break;
                case '\f': sb.append("\\f"); break;
                default:
                    if (c < 0x20 || c > 0x7e) {
                        sb.append("\\u");
                        String hex = Integer.toHexString(c);
                        for (int p = hex.length(); p < 4; p++) sb.append('0');
                        sb.append(hex);
                    } else {
                        sb.append(c);
                    }
            }
        }
        sb.append('"');
    }
}
