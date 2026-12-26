package dev.dubbox.controlplane;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 控制面 API 的最小 JSON 编解码（仅 JDK，无第三方依赖）。
 * 支持的输入：单层 JSON 对象，值为字符串 / 整数 / 布尔；其他形态一律视为非法请求（CP_INVALID_REQUEST）。
 */
final class CpJson {
    private CpJson() {}

    static String quote(String s) {
        if (s == null) return "null";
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

    /** 解析单层 JSON 对象；空串 / 非对象 / 嵌套 / 非法转义抛 IllegalArgumentException。 */
    static Map<String, Object> parseFlatObject(String text) {
        if (text == null) throw new IllegalArgumentException("null body");
        int[] p = {0};
        skipWs(text, p);
        if (p[0] >= text.length() || text.charAt(p[0]) != '{') {
            throw new IllegalArgumentException("expected object");
        }
        p[0]++;
        Map<String, Object> out = new LinkedHashMap<>();
        skipWs(text, p);
        if (p[0] < text.length() && text.charAt(p[0]) == '}') {
            p[0]++;
            skipWs(text, p);
            if (p[0] != text.length()) throw new IllegalArgumentException("trailing data");
            return out;
        }
        while (true) {
            skipWs(text, p);
            String key = readString(text, p);
            skipWs(text, p);
            expect(text, p, ':');
            skipWs(text, p);
            char c = p[0] < text.length() ? text.charAt(p[0]) : '\0';
            Object val;
            if (c == '"') {
                val = readString(text, p);
            } else if (c == 't' || c == 'f') {
                val = readBool(text, p);
            } else if (c == '-' || (c >= '0' && c <= '9')) {
                val = readInt(text, p);
            } else {
                throw new IllegalArgumentException("unsupported value at " + p[0]);
            }
            if (out.put(key, val) != null) throw new IllegalArgumentException("duplicate key: " + key);
            skipWs(text, p);
            char sep = p[0] < text.length() ? text.charAt(p[0]) : '\0';
            if (sep == ',') {
                p[0]++;
                continue;
            }
            if (sep == '}') {
                p[0]++;
                break;
            }
            throw new IllegalArgumentException("expected , or } at " + p[0]);
        }
        skipWs(text, p);
        if (p[0] != text.length()) throw new IllegalArgumentException("trailing data");
        return out;
    }

    private static void skipWs(String s, int[] p) {
        while (p[0] < s.length() && Character.isWhitespace(s.charAt(p[0]))) p[0]++;
    }

    private static void expect(String s, int[] p, char want) {
        if (p[0] >= s.length() || s.charAt(p[0]) != want) throw new IllegalArgumentException("expected '" + want + "'");
        p[0]++;
    }

    private static String readString(String s, int[] p) {
        expect(s, p, '"');
        StringBuilder b = new StringBuilder();
        while (p[0] < s.length()) {
            char c = s.charAt(p[0]++);
            if (c == '"') return b.toString();
            if (c == '\\') {
                if (p[0] >= s.length()) throw new IllegalArgumentException("dangling escape");
                char e = s.charAt(p[0]++);
                switch (e) {
                    case '"' -> b.append('"');
                    case '\\' -> b.append('\\');
                    case '/' -> b.append('/');
                    case 'n' -> b.append('\n');
                    case 'r' -> b.append('\r');
                    case 't' -> b.append('\t');
                    case 'b' -> b.append('\b');
                    case 'f' -> b.append('\f');
                    case 'u' -> {
                        if (p[0] + 4 > s.length()) throw new IllegalArgumentException("bad \\u escape");
                        b.append((char) Integer.parseInt(s.substring(p[0], p[0] + 4), 16));
                        p[0] += 4;
                    }
                    default -> throw new IllegalArgumentException("bad escape: \\" + e);
                }
            } else if (c < 0x20) {
                throw new IllegalArgumentException("control char in string");
            } else {
                b.append(c);
            }
        }
        throw new IllegalArgumentException("unterminated string");
    }

    private static Boolean readBool(String s, int[] p) {
        if (s.startsWith("true", p[0])) {
            p[0] += 4;
            return Boolean.TRUE;
        }
        if (s.startsWith("false", p[0])) {
            p[0] += 5;
            return Boolean.FALSE;
        }
        throw new IllegalArgumentException("bad literal");
    }

    private static Long readInt(String s, int[] p) {
        int start = p[0];
        if (s.charAt(p[0]) == '-') p[0]++;
        while (p[0] < s.length() && Character.isDigit(s.charAt(p[0]))) p[0]++;
        if (p[0] == start || (p[0] == start + 1 && s.charAt(start) == '-')) {
            throw new IllegalArgumentException("bad number");
        }
        if (p[0] < s.length() && (s.charAt(p[0]) == '.' || s.charAt(p[0]) == 'e' || s.charAt(p[0]) == 'E')) {
            throw new IllegalArgumentException("fractional numbers not supported");
        }
        try {
            return Long.parseLong(s.substring(start, p[0]));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("number out of range");
        }
    }
}
