package dev.dubbox.discovery;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 极小 JSON 解析（零第三方依赖）：仅覆盖发现解析所需的对象/数组/字符串/数字/布尔/null。
 * 不是通用 JSON 库；仅在本模块内部用作 Nacos OpenAPI 与 ZooKeeper 节点 JSON 的解析。
 */
final class DiscoveryJson {
    private final String s;
    private int p;

    private DiscoveryJson(String s) { this.s = s; }

    static Object parse(String json) {
        DiscoveryJson p = new DiscoveryJson(json);
        p.ws();
        Object v = p.value();
        return v;
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> asObj(Object o) {
        return o instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }

    @SuppressWarnings("unchecked")
    static List<Object> asList(Object o) {
        return o instanceof List<?> l ? (List<Object>) l : List.of();
    }

    private void ws() { while (p < s.length() && Character.isWhitespace(s.charAt(p))) p++; }

    private Object value() {
        ws();
        if (p >= s.length()) throw new IllegalArgumentException("unexpected end of json");
        char c = s.charAt(p);
        return switch (c) {
            case '{' -> obj();
            case '[' -> arr();
            case '"' -> str();
            case 't', 'f' -> bool();
            case 'n' -> nul();
            default -> num();
        };
    }

    private Map<String, Object> obj() {
        p++; // {
        Map<String, Object> m = new LinkedHashMap<>();
        ws();
        if (p < s.length() && s.charAt(p) == '}') { p++; return m; }
        while (true) {
            ws();
            String k = str();
            ws();
            if (s.charAt(p) != ':') throw new IllegalArgumentException("expected ':' at " + p);
            p++;
            m.put(k, value());
            ws();
            char c = s.charAt(p++);
            if (c == '}') return m;
            if (c != ',') throw new IllegalArgumentException("expected ',' or '}' at " + (p - 1));
        }
    }

    private List<Object> arr() {
        p++; // [
        List<Object> out = new ArrayList<>();
        ws();
        if (p < s.length() && s.charAt(p) == ']') { p++; return out; }
        while (true) {
            out.add(value());
            ws();
            char c = s.charAt(p++);
            if (c == ']') return out;
            if (c != ',') throw new IllegalArgumentException("expected ',' or ']' at " + (p - 1));
        }
    }

    private String str() {
        if (s.charAt(p) != '"') throw new IllegalArgumentException("expected string at " + p);
        p++;
        StringBuilder b = new StringBuilder();
        while (p < s.length()) {
            char c = s.charAt(p++);
            if (c == '"') return b.toString();
            if (c == '\\') {
                char e = s.charAt(p++);
                switch (e) {
                    case '"', '\\', '/' -> b.append(e);
                    case 'n' -> b.append('\n');
                    case 'r' -> b.append('\r');
                    case 't' -> b.append('\t');
                    case 'b' -> b.append('\b');
                    case 'f' -> b.append('\f');
                    case 'u' -> {
                        b.append((char) Integer.parseInt(s.substring(p, p + 4), 16));
                        p += 4;
                    }
                    default -> b.append(e);
                }
            } else {
                b.append(c);
            }
        }
        throw new IllegalArgumentException("unterminated string");
    }

    private Boolean bool() {
        if (s.startsWith("true", p)) { p += 4; return Boolean.TRUE; }
        if (s.startsWith("false", p)) { p += 5; return Boolean.FALSE; }
        throw new IllegalArgumentException("bad literal at " + p);
    }

    private Object nul() {
        if (s.startsWith("null", p)) { p += 4; return null; }
        throw new IllegalArgumentException("bad literal at " + p);
    }

    private Number num() {
        int start = p;
        while (p < s.length() && "+-0123456789.eE".indexOf(s.charAt(p)) >= 0) p++;
        String t = s.substring(start, p);
        if (t.isEmpty()) throw new IllegalArgumentException("bad number at " + start);
        if (t.indexOf('.') >= 0 || t.indexOf('e') >= 0 || t.indexOf('E') >= 0) return Double.parseDouble(t);
        return Long.parseLong(t);
    }
}
