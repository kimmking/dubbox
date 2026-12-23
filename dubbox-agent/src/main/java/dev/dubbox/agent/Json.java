package dev.dubbox.agent;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 最小 JSON 读写（仅 JDK，无第三方依赖）：对象 = LinkedHashMap，数组 = ArrayList，数字 = Long/Double。
 * 供 MCP JSON-RPC 解析与 MCP tools / A2A Agent Card 输出使用（字符串转义按 RFC 8259）。
 */
public final class Json {
    private Json() {}

    // ---- 读 ----

    public static Object parse(String s) {
        Parser p = new Parser(s);
        p.ws();
        Object v = p.value();
        p.ws();
        if (p.pos != s.length()) throw new IllegalArgumentException("trailing JSON content at " + p.pos);
        return v;
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> obj(Object o) {
        if (!(o instanceof Map<?, ?>)) throw new IllegalArgumentException("JSON object expected");
        return (Map<String, Object>) o;
    }

    @SuppressWarnings("unchecked")
    public static List<Object> arr(Object o) {
        if (!(o instanceof List<?>)) throw new IllegalArgumentException("JSON array expected");
        return (List<Object>) o;
    }

    // ---- 写 ----

    /** 2 空格缩进 + 换行（生成产物给人看）。 */
    public static String pretty(Object v) {
        StringBuilder b = new StringBuilder();
        write(b, v, 0, false, true);
        return b.toString();
    }

    /** 无空白压缩形式（工具结果 / 错误体，给模型看时省 token）。 */
    public static String compact(Object v) {
        StringBuilder b = new StringBuilder();
        write(b, v, 0, false, false);
        return b.toString();
    }

    /** 键排序 + 压缩（测试里对两份 JSON 做语义等价比较用）。 */
    public static String canonical(Object v) {
        StringBuilder b = new StringBuilder();
        write(b, v, 0, true, false);
        return b.toString();
    }

    public static String quote(String s) {
        StringBuilder b = new StringBuilder(s.length() + 2).append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> b.append("\\\"");
                case '\\' -> b.append("\\\\");
                case '\n' -> b.append("\\n");
                case '\r' -> b.append("\\r");
                case '\t' -> b.append("\\t");
                case '\b' -> b.append("\\b");
                case '\f' -> b.append("\\f");
                default -> {
                    if (c < 0x20) b.append(String.format("\\u%04x", (int) c));
                    else b.append(c);
                }
            }
        }
        return b.append('"').toString();
    }

    private static void write(StringBuilder b, Object v, int depth, boolean sortKeys, boolean pretty) {
        if (v == null) {
            b.append("null");
            return;
        }
        if (v instanceof String s) {
            b.append(quote(s));
            return;
        }
        if (v instanceof Boolean bool) {
            b.append(bool);
            return;
        }
        if (v instanceof Number n) {
            if (n instanceof Double d && (d.isNaN() || d.isInfinite())) b.append("null");
            else b.append(n);
            return;
        }
        if (v instanceof Map<?, ?> m) {
            if (m.isEmpty()) {
                b.append("{}");
                return;
            }
            List<Map.Entry<?, ?>> entries = new ArrayList<>(m.entrySet());
            if (sortKeys) {
                entries.sort((a, c) -> String.valueOf(a.getKey()).compareTo(String.valueOf(c.getKey())));
            }
            b.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> e : entries) {
                if (!first) b.append(',');
                first = false;
                newline(b, depth + 1, pretty);
                b.append(quote(String.valueOf(e.getKey()))).append(':');
                if (pretty) b.append(' ');
                write(b, e.getValue(), depth + 1, sortKeys, pretty);
            }
            newline(b, depth, pretty);
            b.append('}');
            return;
        }
        if (v instanceof List<?> l) {
            if (l.isEmpty()) {
                b.append("[]");
                return;
            }
            b.append('[');
            boolean first = true;
            for (Object e : l) {
                if (!first) b.append(',');
                first = false;
                newline(b, depth + 1, pretty);
                write(b, e, depth + 1, sortKeys, pretty);
            }
            newline(b, depth, pretty);
            b.append(']');
            return;
        }
        throw new IllegalArgumentException("unsupported JSON value: " + v.getClass());
    }

    private static void newline(StringBuilder b, int depth, boolean pretty) {
        if (!pretty) return;
        b.append('\n');
        b.append("  ".repeat(depth));
    }

    // ---- 解析器（递归下降） ----

    private static final class Parser {
        private final String s;
        private int pos;

        Parser(String s) { this.s = s; }

        void ws() {
            while (pos < s.length()) {
                char c = s.charAt(pos);
                if (c == ' ' || c == '\t' || c == '\n' || c == '\r') pos++;
                else break;
            }
        }

        Object value() {
            if (pos >= s.length()) throw new IllegalArgumentException("unexpected end of JSON");
            char c = s.charAt(pos);
            switch (c) {
                case '{': return object();
                case '[': return array();
                case '"': return string();
                case 't': expect("true"); return Boolean.TRUE;
                case 'f': expect("false"); return Boolean.FALSE;
                case 'n': expect("null"); return null;
                default: return number();
            }
        }

        private Map<String, Object> object() {
            Map<String, Object> m = new LinkedHashMap<>();
            pos++; // {
            ws();
            if (pos < s.length() && s.charAt(pos) == '}') { pos++; return m; }
            while (true) {
                ws();
                String k = string();
                ws();
                if (pos >= s.length() || s.charAt(pos) != ':') throw new IllegalArgumentException("':' expected at " + pos);
                pos++;
                ws();
                m.put(k, value());
                ws();
                if (pos >= s.length()) throw new IllegalArgumentException("unterminated object");
                char c = s.charAt(pos++);
                if (c == '}') return m;
                if (c != ',') throw new IllegalArgumentException("',' expected at " + pos);
            }
        }

        private List<Object> array() {
            List<Object> a = new ArrayList<>();
            pos++; // [
            ws();
            if (pos < s.length() && s.charAt(pos) == ']') { pos++; return a; }
            while (true) {
                ws();
                a.add(value());
                ws();
                if (pos >= s.length()) throw new IllegalArgumentException("unterminated array");
                char c = s.charAt(pos++);
                if (c == ']') return a;
                if (c != ',') throw new IllegalArgumentException("',' expected at " + pos);
            }
        }

        private String string() {
            if (pos >= s.length() || s.charAt(pos) != '"') throw new IllegalArgumentException("'\"' expected at " + pos);
            pos++;
            StringBuilder b = new StringBuilder();
            while (pos < s.length()) {
                char c = s.charAt(pos++);
                if (c == '"') return b.toString();
                if (c != '\\') {
                    b.append(c);
                    continue;
                }
                if (pos >= s.length()) break;
                char e = s.charAt(pos++);
                switch (e) {
                    case '"' -> b.append('"');
                    case '\\' -> b.append('\\');
                    case '/' -> b.append('/');
                    case 'b' -> b.append('\b');
                    case 'f' -> b.append('\f');
                    case 'n' -> b.append('\n');
                    case 'r' -> b.append('\r');
                    case 't' -> b.append('\t');
                    case 'u' -> {
                        if (pos + 4 > s.length()) throw new IllegalArgumentException("bad \\u escape");
                        b.append((char) Integer.parseInt(s.substring(pos, pos + 4), 16));
                        pos += 4;
                    }
                    default -> throw new IllegalArgumentException("bad escape \\" + e);
                }
            }
            throw new IllegalArgumentException("unterminated string");
        }

        private Object number() {
            int start = pos;
            while (pos < s.length() && "+-0123456789.eE".indexOf(s.charAt(pos)) >= 0) pos++;
            String t = s.substring(start, pos);
            if (t.isEmpty()) throw new IllegalArgumentException("bad JSON value at " + start);
            if (t.contains(".") || t.contains("e") || t.contains("E")) return Double.parseDouble(t);
            try {
                return Long.parseLong(t);
            } catch (NumberFormatException e) {
                return Double.parseDouble(t);
            }
        }

        private void expect(String lit) {
            if (!s.startsWith(lit, pos)) throw new IllegalArgumentException(lit + " expected at " + pos);
            pos += lit.length();
        }
    }
}