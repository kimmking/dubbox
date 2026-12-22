package dev.dubbox.core.gov;

/** 最小 JSON 转义（无第三方依赖，仅供 Ledger / 遥测 JSONL 使用）。 */
final class Json {
    private Json() {}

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

    static void field(StringBuilder b, boolean first, String name, String value) {
        if (!first) b.append(',');
        b.append('"').append(name).append("\":").append(quote(value));
    }

    static void field(StringBuilder b, boolean first, String name, long value) {
        if (!first) b.append(',');
        b.append('"').append(name).append("\":").append(value);
    }

    static void field(StringBuilder b, boolean first, String name, double value) {
        if (!first) b.append(',');
        if (Double.isNaN(value) || Double.isInfinite(value)) {
            b.append('"').append(name).append("\":null");
        } else {
            b.append('"').append(name).append("\":").append(value);
        }
    }

    static String attributes(java.util.Map<String, String> attrs) {
        if (attrs == null || attrs.isEmpty()) return "{}";
        StringBuilder b = new StringBuilder("{");
        boolean first = true;
        for (java.util.Map.Entry<String, String> e : attrs.entrySet()) {
            if (!first) b.append(',');
            first = false;
            b.append(quote(e.getKey())).append(':').append(quote(e.getValue()));
        }
        return b.append('}').toString();
    }
}
