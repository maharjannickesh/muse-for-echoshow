package com.musenative.voice;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Tiny JSON reader/writer (org.json is not on the desktop JVM, and no
 * libraries are allowed). Values are: {@code Map<String,Object>}
 * (LinkedHashMap, insertion ordered), {@code List<Object>}, String, Long
 * (integers that fit), Double (everything else numeric), Boolean, and null.
 *
 * The writer matches Python's json.dumps byte for byte for those types:
 * ensure_ascii escaping, and either compact separators or the default
 * ", " / ": ".
 */
public final class Json {
    private Json() {}

    public static final class ParseException extends RuntimeException {
        public ParseException(String message) {
            super(message);
        }
    }

    private static final int MAX_DEPTH = 200;

    /** Parses strict UTF-8 JSON bytes (invalid UTF-8 is an error, as in Python). */
    public static Object parse(byte[] utf8) {
        try {
            return parse(StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(utf8)).toString());
        } catch (CharacterCodingException e) {
            throw new ParseException("invalid UTF-8");
        }
    }

    public static Object parse(String text) {
        Parser p = new Parser(text);
        p.skipWs();
        Object value = p.value(0);
        p.skipWs();
        if (p.pos != text.length()) throw new ParseException("extra data at " + p.pos);
        return value;
    }

    /** The object, or null when {@code value} is not a JSON object. */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> asObject(Object value) {
        return value instanceof Map ? (Map<String, Object>) value : null;
    }

    @SuppressWarnings("unchecked")
    public static List<Object> asList(Object value) {
        return value instanceof List ? (List<Object>) value : null;
    }

    public static Map<String, Object> object() {
        return new LinkedHashMap<String, Object>();
    }

    private static final class Parser {
        final String s;
        int pos;

        Parser(String s) {
            this.s = s;
        }

        void skipWs() {
            while (pos < s.length()) {
                char c = s.charAt(pos);
                if (c == ' ' || c == '\t' || c == '\n' || c == '\r') pos++;
                else break;
            }
        }

        ParseException fail(String what) {
            return new ParseException(what + " at " + pos);
        }

        Object value(int depth) {
            if (depth > MAX_DEPTH) throw fail("nesting too deep");
            if (pos >= s.length()) throw fail("unexpected end");
            char c = s.charAt(pos);
            switch (c) {
                case '{':
                    return object(depth);
                case '[':
                    return array(depth);
                case '"':
                    return string();
                case 't':
                    literal("true");
                    return Boolean.TRUE;
                case 'f':
                    literal("false");
                    return Boolean.FALSE;
                case 'n':
                    literal("null");
                    return null;
                case 'N':
                    literal("NaN");
                    return Double.valueOf(Double.NaN);
                case 'I':
                    literal("Infinity");
                    return Double.valueOf(Double.POSITIVE_INFINITY);
                default:
                    if (c == '-' && s.startsWith("-Infinity", pos)) {
                        pos += 9;
                        return Double.valueOf(Double.NEGATIVE_INFINITY);
                    }
                    return number();
            }
        }

        void literal(String word) {
            if (!s.startsWith(word, pos)) throw fail("invalid literal");
            pos += word.length();
        }

        Map<String, Object> object(int depth) {
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            pos++;
            skipWs();
            if (pos < s.length() && s.charAt(pos) == '}') {
                pos++;
                return out;
            }
            while (true) {
                skipWs();
                if (pos >= s.length() || s.charAt(pos) != '"') throw fail("expected string key");
                String key = string();
                skipWs();
                if (pos >= s.length() || s.charAt(pos) != ':') throw fail("expected ':'");
                pos++;
                skipWs();
                out.put(key, value(depth + 1));
                skipWs();
                if (pos >= s.length()) throw fail("unterminated object");
                char c = s.charAt(pos++);
                if (c == '}') return out;
                if (c != ',') throw fail("expected ',' or '}'");
            }
        }

        List<Object> array(int depth) {
            List<Object> out = new ArrayList<Object>();
            pos++;
            skipWs();
            if (pos < s.length() && s.charAt(pos) == ']') {
                pos++;
                return out;
            }
            while (true) {
                skipWs();
                out.add(value(depth + 1));
                skipWs();
                if (pos >= s.length()) throw fail("unterminated array");
                char c = s.charAt(pos++);
                if (c == ']') return out;
                if (c != ',') throw fail("expected ',' or ']'");
            }
        }

        String string() {
            StringBuilder sb = new StringBuilder();
            pos++;
            while (true) {
                if (pos >= s.length()) throw fail("unterminated string");
                char c = s.charAt(pos++);
                if (c == '"') return sb.toString();
                if (c < 0x20) throw fail("control character in string");
                if (c != '\\') {
                    sb.append(c);
                    continue;
                }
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
                        if (pos + 4 > s.length()) throw fail("truncated \\u escape");
                        int v = 0;
                        for (int i = 0; i < 4; i++) {
                            int d = Character.digit(s.charAt(pos + i), 16);
                            if (d < 0) throw fail("invalid \\u escape");
                            v = v * 16 + d;
                        }
                        pos += 4;
                        sb.append((char) v);
                        break;
                    default:
                        throw fail("invalid escape");
                }
            }
        }

        Object number() {
            int start = pos;
            if (pos < s.length() && s.charAt(pos) == '-') pos++;
            int digitsStart = pos;
            while (pos < s.length() && isDigit(s.charAt(pos))) pos++;
            if (pos == digitsStart) throw fail("invalid value");
            if (s.charAt(digitsStart) == '0' && pos - digitsStart > 1) {
                pos = digitsStart + 1;
                throw fail("leading zero");
            }
            boolean integral = true;
            if (pos < s.length() && s.charAt(pos) == '.') {
                int fracStart = ++pos;
                while (pos < s.length() && isDigit(s.charAt(pos))) pos++;
                if (pos == fracStart) throw fail("invalid fraction");
                integral = false;
            }
            if (pos < s.length() && (s.charAt(pos) == 'e' || s.charAt(pos) == 'E')) {
                int save = pos++;
                if (pos < s.length() && (s.charAt(pos) == '+' || s.charAt(pos) == '-')) pos++;
                int expStart = pos;
                while (pos < s.length() && isDigit(s.charAt(pos))) pos++;
                if (pos == expStart) pos = save;
                else integral = false;
            }
            String text = s.substring(start, pos);
            if (integral) {
                try {
                    return Long.valueOf(Long.parseLong(text));
                } catch (NumberFormatException e) {
                    return Double.valueOf(Double.parseDouble(text));
                }
            }
            return Double.valueOf(Double.parseDouble(text));
        }

        static boolean isDigit(char c) {
            return c >= '0' && c <= '9';
        }
    }

    /** json.dumps(value, separators=(",", ":")). */
    public static String compact(Object value) {
        StringBuilder sb = new StringBuilder();
        write(sb, value, ",", ":");
        return sb.toString();
    }

    /** json.dumps(value) with Python's default separators. */
    public static String spaced(Object value) {
        StringBuilder sb = new StringBuilder();
        write(sb, value, ", ", ": ");
        return sb.toString();
    }

    private static void write(StringBuilder sb, Object v, String itemSep, String keySep) {
        if (v == null) {
            sb.append("null");
        } else if (v instanceof String) {
            quote(sb, (String) v);
        } else if (v instanceof Boolean) {
            sb.append(((Boolean) v).booleanValue() ? "true" : "false");
        } else if (v instanceof Long || v instanceof Integer || v instanceof Short || v instanceof Byte) {
            sb.append(((Number) v).longValue());
        } else if (v instanceof Number) {
            double d = ((Number) v).doubleValue();
            if (Double.isNaN(d)) sb.append("NaN");
            else if (Double.isInfinite(d)) sb.append(d > 0 ? "Infinity" : "-Infinity");
            else sb.append(Double.toString(d));
        } else if (v instanceof Map) {
            sb.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> e : ((Map<?, ?>) v).entrySet()) {
                if (!first) sb.append(itemSep);
                first = false;
                quote(sb, String.valueOf(e.getKey()));
                sb.append(keySep);
                write(sb, e.getValue(), itemSep, keySep);
            }
            sb.append('}');
        } else if (v instanceof List) {
            sb.append('[');
            boolean first = true;
            for (Object item : (List<?>) v) {
                if (!first) sb.append(itemSep);
                first = false;
                write(sb, item, itemSep, keySep);
            }
            sb.append(']');
        } else {
            throw new IllegalArgumentException("not JSON serializable: " + v.getClass().getName());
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
                        String h = Integer.toHexString(c);
                        for (int k = h.length(); k < 4; k++) sb.append('0');
                        sb.append(h);
                    } else {
                        sb.append(c);
                    }
            }
        }
        sb.append('"');
    }
}
