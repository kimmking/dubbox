package dev.dubbox.agent;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * FileDescriptorSet 最小解析器（仅 JDK，无 protobuf-java 依赖）。
 * 只解出 Agent 视图需要的子集：service / method（含 streaming 标志与
 * {@code MethodOptions.idempotency_level}）、message 字段（编号 / 类型 / JSON 名）与
 * {@code SourceCodeInfo} 注释——注释是工具描述的唯一来源，没有第二份手写定义。
 *
 * <p>输入须为 {@code protoc --include_source_info --descriptor_set_out=...} 的输出字节。</p>
 */
public final class DescriptorSchema {
    private DescriptorSchema() {}

    // FieldDescriptorProto.Type 枚举（google/protobuf/descriptor.proto）
    public static final int TYPE_DOUBLE = 1, TYPE_FLOAT = 2, TYPE_INT64 = 3, TYPE_UINT64 = 4,
            TYPE_INT32 = 5, TYPE_FIXED64 = 6, TYPE_FIXED32 = 7, TYPE_BOOL = 8, TYPE_STRING = 9,
            TYPE_GROUP = 10, TYPE_MESSAGE = 11, TYPE_BYTES = 12, TYPE_UINT32 = 13, TYPE_ENUM = 14,
            TYPE_SFIXED32 = 15, TYPE_SFIXED64 = 16, TYPE_SINT32 = 17, TYPE_SINT64 = 18;

    /** proto3 方法注解：MethodOptions.idempotency_level（0 未声明 / 1 NO_SIDE_EFFECTS / 2 IDEMPOTENT）。 */
    public static final int IDEMPOTENCY_UNKNOWN = 0, NO_SIDE_EFFECTS = 1, IDEMPOTENT = 2;

    public record Field(String name, String jsonName, int number, int protoType, String typeName,
                        boolean repeated, List<String> enumValues, String comment) {
        /** JSON Schema 标量类型（与 E4 Go 实验的映射一致）。 */
        public String jsonType() {
            return switch (protoType) {
                case TYPE_DOUBLE, TYPE_FLOAT -> "number";
                case TYPE_BOOL -> "boolean";
                case TYPE_STRING, TYPE_BYTES, TYPE_ENUM -> "string";
                case TYPE_MESSAGE, TYPE_GROUP -> "object";
                default -> "integer";
            };
        }
    }

    public record Message(String fullName, String name, List<Field> fields, String comment) {
        public Field fieldByJsonName(String n) {
            for (Field f : fields) {
                if (f.jsonName().equals(n) || f.name().equals(n)) return f;
            }
            return null;
        }
    }

    public record Method(String name, String fullName, String inputType, String outputType,
                         boolean clientStreaming, boolean serverStreaming, int idempotencyLevel,
                         String comment) {
        public boolean unary() { return !clientStreaming && !serverStreaming; }
    }

    public record Service(String fullName, String name, String sourceFile, String comment,
                          List<Method> methods, Map<String, Message> messages) {
        public Message message(String typeName) {
            String n = typeName.startsWith(".") ? typeName.substring(1) : typeName;
            Message m = messages.get(n);
            if (m == null) throw new IllegalArgumentException("message not in descriptor set: " + typeName);
            return m;
        }
    }

    // ---- 入口 ----

    public static Service parse(byte[] descriptorSet, String serviceFullName) {
        List<byte[]> files = new ArrayList<>();
        Rd set = new Rd(descriptorSet);
        while (set.more()) {
            long tag = set.varint();
            int fn = (int) (tag >>> 3), wt = (int) (tag & 7);
            if (fn == 1 && wt == 2) files.add(set.bytes());
            else set.skip(wt);
        }
        for (byte[] f : files) {
            Service s = serviceOf(f, serviceFullName);
            if (s != null) return s;
        }
        throw new IllegalArgumentException("service not found in descriptor set: " + serviceFullName);
    }

    /** 解析 descriptor set 中的全部 service（按文件顺序；schema registry 用）。 */
    public static List<Service> parseAll(byte[] descriptorSet) {
        List<Service> out = new ArrayList<>();
        Rd set = new Rd(descriptorSet);
        while (set.more()) {
            long tag = set.varint();
            int fn = (int) (tag >>> 3), wt = (int) (tag & 7);
            if (fn == 1 && wt == 2) {
                byte[] file = set.bytes();
                for (String full : serviceNamesOf(file)) {
                    Service s = serviceOf(file, full);
                    if (s != null) out.add(s);
                }
            } else {
                set.skip(wt);
            }
        }
        return out;
    }

    private static List<String> serviceNamesOf(byte[] file) {
        String pkg = "";
        List<String> shortNames = new ArrayList<>();
        Rd rd = new Rd(file);
        while (rd.more()) {
            long tag = rd.varint();
            int fn = (int) (tag >>> 3), wt = (int) (tag & 7);
            if (fn == 2 && wt == 2) {
                pkg = str(rd.bytes());
            } else if (fn == 6 && wt == 2) {
                byte[] sb = rd.bytes();
                Rd sr = new Rd(sb);
                while (sr.more()) {
                    long t = sr.varint();
                    int f2 = (int) (t >>> 3), w2 = (int) (t & 7);
                    if (f2 == 1 && w2 == 2) {
                        shortNames.add(str(sr.bytes()));
                        break;
                    }
                    sr.skip(w2);
                }
            } else {
                rd.skip(wt);
            }
        }
        List<String> out = new ArrayList<>(shortNames.size());
        for (String n : shortNames) out.add(pkg.isEmpty() ? n : pkg + "." + n);
        return out;
    }

    private static Service serviceOf(byte[] file, String wanted) {
        String fileName = "", pkg = "";
        List<byte[]> msgBufs = new ArrayList<>(), svcBufs = new ArrayList<>(), enumBufs = new ArrayList<>();
        byte[] sourceInfo = null;
        Rd rd = new Rd(file);
        while (rd.more()) {
            long tag = rd.varint();
            int fn = (int) (tag >>> 3), wt = (int) (tag & 7);
            switch (fn) {
                case 1 -> { if (wt == 2) fileName = str(rd.bytes()); else rd.skip(wt); }
                case 2 -> { if (wt == 2) pkg = str(rd.bytes()); else rd.skip(wt); }
                case 4 -> { if (wt == 2) msgBufs.add(rd.bytes()); else rd.skip(wt); }
                case 5 -> { if (wt == 2) enumBufs.add(rd.bytes()); else rd.skip(wt); }
                case 6 -> { if (wt == 2) svcBufs.add(rd.bytes()); else rd.skip(wt); }
                case 9 -> { if (wt == 2) sourceInfo = rd.bytes(); else rd.skip(wt); }
                default -> rd.skip(wt);
            }
        }
        Map<String, String> comments = parseComments(sourceInfo);
        Map<String, List<String>> enums = new LinkedHashMap<>();
        for (byte[] eb : enumBufs) parseEnum(eb, pkg, enums);

        Map<String, Message> messages = new LinkedHashMap<>();
        for (int i = 0; i < msgBufs.size(); i++) {
            Message m = parseMessage(msgBufs.get(i), pkg, i, comments, enums);
            messages.put(m.fullName(), m);
        }

        for (int i = 0; i < svcBufs.size(); i++) {
            String name = "";
            List<byte[]> methodBufs = new ArrayList<>();
            Rd sr = new Rd(svcBufs.get(i));
            while (sr.more()) {
                long t = sr.varint();
                int fn = (int) (t >>> 3), wt = (int) (t & 7);
                if (fn == 1 && wt == 2) name = str(sr.bytes());
                else if (fn == 2 && wt == 2) methodBufs.add(sr.bytes());
                else sr.skip(wt);
            }
            String full = pkg.isEmpty() ? name : pkg + "." + name;
            if (!full.equals(wanted)) continue;
            List<Method> methods = new ArrayList<>();
            for (int j = 0; j < methodBufs.size(); j++) {
                methods.add(parseMethod(methodBufs.get(j), full + ".", j, comments, i));
            }
            return new Service(full, name, fileName, comment(comments, "6," + i), methods, messages);
        }
        return null;
    }

    private static Method parseMethod(byte[] buf, String svcPrefix, int idx, Map<String, String> comments, int svcIdx) {
        String name = "", input = "", output = "";
        int idem = IDEMPOTENCY_UNKNOWN;
        boolean clientStreaming = false, serverStreaming = false;
        Rd rd = new Rd(buf);
        while (rd.more()) {
            long tag = rd.varint();
            int fn = (int) (tag >>> 3), wt = (int) (tag & 7);
            switch (fn) {
                case 1 -> { if (wt == 2) name = str(rd.bytes()); else rd.skip(wt); }
                case 2 -> { if (wt == 2) input = str(rd.bytes()); else rd.skip(wt); }
                case 3 -> { if (wt == 2) output = str(rd.bytes()); else rd.skip(wt); }
                case 4 -> { if (wt == 2) idem = idempotencyLevel(rd.bytes()); else rd.skip(wt); }
                case 5 -> { if (wt == 0) clientStreaming = rd.varint() != 0; else rd.skip(wt); }
                case 6 -> { if (wt == 0) serverStreaming = rd.varint() != 0; else rd.skip(wt); }
                default -> rd.skip(wt);
            }
        }
        return new Method(name, svcPrefix + name, input, output, clientStreaming, serverStreaming, idem,
                comment(comments, "6," + svcIdx + ",2," + idx));
    }

    private static int idempotencyLevel(byte[] methodOptions) {
        int level = IDEMPOTENCY_UNKNOWN;
        Rd rd = new Rd(methodOptions);
        while (rd.more()) {
            long tag = rd.varint();
            int fn = (int) (tag >>> 3), wt = (int) (tag & 7);
            if (fn == 34 && wt == 0) level = (int) rd.varint(); // MethodOptions.idempotency_level = 34
            else rd.skip(wt);
        }
        return level;
    }

    private static Message parseMessage(byte[] buf, String pkg, int idx, Map<String, String> comments,
                                        Map<String, List<String>> enums) {
        String name = "";
        List<byte[]> fieldBufs = new ArrayList<>();
        Rd rd = new Rd(buf);
        while (rd.more()) {
            long tag = rd.varint();
            int fn = (int) (tag >>> 3), wt = (int) (tag & 7);
            if (fn == 1 && wt == 2) name = str(rd.bytes());
            else if (fn == 2 && wt == 2) fieldBufs.add(rd.bytes());
            else rd.skip(wt);
        }
        String full = pkg.isEmpty() ? name : pkg + "." + name;
        List<Field> fields = new ArrayList<>();
        for (int j = 0; j < fieldBufs.size(); j++) {
            fields.add(parseField(fieldBufs.get(j), comment(comments, "4," + idx + ",2," + j), enums));
        }
        return new Message(full, name, fields, comment(comments, "4," + idx));
    }

    private static Field parseField(byte[] buf, String comment, Map<String, List<String>> enums) {
        String name = "", jsonName = "", typeName = "";
        int number = 0, protoType = 0;
        boolean repeated = false;
        Rd rd = new Rd(buf);
        while (rd.more()) {
            long tag = rd.varint();
            int fn = (int) (tag >>> 3), wt = (int) (tag & 7);
            switch (fn) {
                case 1 -> { if (wt == 2) name = str(rd.bytes()); else rd.skip(wt); }
                case 3 -> { if (wt == 0) number = (int) rd.varint(); else rd.skip(wt); }
                case 4 -> { if (wt == 0) repeated = rd.varint() == 3; else rd.skip(wt); } // LABEL_REPEATED = 3
                case 5 -> { if (wt == 0) protoType = (int) rd.varint(); else rd.skip(wt); }
                case 6 -> { if (wt == 2) typeName = str(rd.bytes()); else rd.skip(wt); }
                case 10 -> { if (wt == 2) jsonName = str(rd.bytes()); else rd.skip(wt); }
                default -> rd.skip(wt);
            }
        }
        if (jsonName.isEmpty()) jsonName = camel(name);
        List<String> enumValues = List.of();
        if (protoType == TYPE_ENUM) {
            String t = typeName.startsWith(".") ? typeName.substring(1) : typeName;
            enumValues = enums.getOrDefault(t, List.of());
        }
        return new Field(name, jsonName, number, protoType, typeName, repeated, enumValues, comment);
    }

    private static void parseEnum(byte[] buf, String pkg, Map<String, List<String>> out) {
        String name = "";
        List<String> values = new ArrayList<>();
        Rd rd = new Rd(buf);
        while (rd.more()) {
            long tag = rd.varint();
            int fn = (int) (tag >>> 3), wt = (int) (tag & 7);
            if (fn == 1 && wt == 2) name = str(rd.bytes());
            else if (fn == 2 && wt == 2) {
                Rd vr = new Rd(rd.bytes());
                while (vr.more()) {
                    long vt = vr.varint();
                    int vf = (int) (vt >>> 3), vwt = (int) (vt & 7);
                    if (vf == 1 && vwt == 2) values.add(str(vr.bytes()));
                    else vr.skip(vwt);
                }
            } else rd.skip(wt);
        }
        if (!name.isEmpty()) out.put(pkg.isEmpty() ? name : pkg + "." + name, values);
    }

    /** SourceCodeInfo → path（"6,0,2,1"）→ 注释。取 leading（优先）或 trailing；空注释不登记。 */
    private static Map<String, String> parseComments(byte[] sourceInfo) {
        Map<String, String> out = new LinkedHashMap<>();
        if (sourceInfo == null) return out;
        Rd rd = new Rd(sourceInfo);
        while (rd.more()) {
            long tag = rd.varint();
            int fn = (int) (tag >>> 3), wt = (int) (tag & 7);
            if (fn != 1 || wt != 2) { rd.skip(wt); continue; }
            List<Integer> path = new ArrayList<>();
            String leading = "", trailing = "";
            Rd lr = new Rd(rd.bytes());
            while (lr.more()) {
                long t = lr.varint();
                int f = (int) (t >>> 3), w = (int) (t & 7);
                switch (f) {
                    case 1 -> {
                        if (w == 2) { // packed int32
                            Rd pr = new Rd(lr.bytes());
                            while (pr.more()) path.add((int) pr.varint());
                        } else {
                            path.add((int) lr.varint());
                        }
                    }
                    case 3 -> { if (w == 2) leading = str(lr.bytes()); else lr.skip(w); }
                    case 4 -> { if (w == 2) trailing = str(lr.bytes()); else lr.skip(w); }
                    default -> lr.skip(w);
                }
            }
            if (path.isEmpty()) continue;
            String c = leading.trim();
            if (c.isEmpty()) c = trailing.trim();
            if (!c.isEmpty()) out.put(joinPath(path), c);
        }
        return out;
    }

    private static String comment(Map<String, String> comments, String path) {
        String c = comments.get(path);
        return c == null ? "" : c;
    }

    private static String joinPath(List<Integer> path) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < path.size(); i++) {
            if (i > 0) b.append(',');
            b.append(path.get(i));
        }
        return b.toString();
    }

    private static String camel(String snake) {
        StringBuilder b = new StringBuilder();
        boolean up = false;
        for (int i = 0; i < snake.length(); i++) {
            char c = snake.charAt(i);
            if (c == '_') {
                up = true;
            } else {
                b.append(up ? Character.toUpperCase(c) : c);
                up = false;
            }
        }
        return b.toString();
    }

    private static String str(byte[] b) {
        return new String(b, StandardCharsets.UTF_8);
    }

    /** 线格式游标：varint 与 length-delimited（descriptor 里只有这两类，其余 wire type 跳过）。 */
    private static final class Rd {
        private final byte[] b;
        private int p;
        private final int end;

        Rd(byte[] b) { this(b, 0, b.length); }

        Rd(byte[] b, int p, int end) { this.b = b; this.p = p; this.end = end; }

        boolean more() { return p < end; }

        long varint() {
            long r = 0;
            int shift = 0;
            while (true) {
                int x = b[p++] & 0xFF;
                r |= (long) (x & 0x7F) << shift;
                if ((x & 0x80) == 0) return r;
                shift += 7;
            }
        }

        byte[] bytes() {
            int len = (int) varint();
            byte[] out = java.util.Arrays.copyOfRange(b, p, p + len);
            p += len;
            return out;
        }

        void skip(int wireType) {
            switch (wireType) {
                case 0 -> varint();
                case 1 -> p += 8;
                case 2 -> {
                    int len = (int) varint();
                    p += len;
                }
                case 5 -> p += 4;
                default -> throw new IllegalArgumentException("unsupported wire type " + wireType);
            }
        }
    }
}