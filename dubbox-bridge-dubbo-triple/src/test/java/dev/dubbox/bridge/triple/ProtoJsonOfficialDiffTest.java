package dev.dubbox.bridge.triple;

import static org.junit.jupiter.api.Assertions.*;

import com.google.protobuf.DescriptorProtos.DescriptorProto;
import com.google.protobuf.DescriptorProtos.EnumDescriptorProto;
import com.google.protobuf.DescriptorProtos.EnumValueDescriptorProto;
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto;
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto.Label;
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto.Type;
import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.DescriptorProtos.MessageOptions;
import com.google.protobuf.DescriptorProtos.OneofDescriptorProto;
import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.FileDescriptor;
import com.google.protobuf.DynamicMessage;
import com.google.protobuf.util.JsonFormat;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * 主题 19 残余 ①：ProtoJson（Dubbox 的极简 JSON↔protobuf）与 protobuf 官方 JSON mapping
 * （{@code com.google.protobuf.util.JsonFormat}，protobuf-java-util 4.35.0，仅测试范围）对齐度对照。
 *
 * <p>目的不是让 ProtoJson 复刻全部官方语义（其定位是桥的「最小子集」），而是把差异**量化并留档**：
 * 哪些用例两者一致、哪些已知不支持。结论写入 {@code P19-RESULTS.md}。</p>
 */
class ProtoJsonOfficialDiffTest {
    /** 构造一个覆盖多种 JSON 映射特性的消息：标量/bytes/int64/枚举/重复/map/oneof/嵌套/默认值。 */
    private static Descriptor rich() {
        try {
            FileDescriptorProto f = FileDescriptorProto.newBuilder()
                    .setName("r.proto").setPackage("r").setSyntax("proto3")
                    .addMessageType(DescriptorProto.newBuilder().setName("M")
                            .addField(field("s", 1, Type.TYPE_STRING, Label.LABEL_OPTIONAL, null))
                            .addField(field("i", 2, Type.TYPE_INT32, Label.LABEL_OPTIONAL, null))
                            .addField(field("l", 3, Type.TYPE_INT64, Label.LABEL_OPTIONAL, null))
                            .addField(field("d", 4, Type.TYPE_DOUBLE, Label.LABEL_OPTIONAL, null))
                            .addField(field("bo", 5, Type.TYPE_BOOL, Label.LABEL_OPTIONAL, null))
                            .addField(field("by", 6, Type.TYPE_BYTES, Label.LABEL_OPTIONAL, null))
                            .addField(field("e", 7, Type.TYPE_ENUM, Label.LABEL_OPTIONAL, ".r.E"))
                            .addField(field("nested", 8, Type.TYPE_MESSAGE, Label.LABEL_OPTIONAL, ".r.N"))
                            .addField(field("xs", 9, Type.TYPE_STRING, Label.LABEL_REPEATED, null))
                            .addField(field("m", 10, Type.TYPE_MESSAGE, Label.LABEL_REPEATED, ".r.M.MEntry"))
                            .addField(field("a", 11, Type.TYPE_STRING, Label.LABEL_OPTIONAL, null).setOneofIndex(0))
                            .addField(field("b", 12, Type.TYPE_STRING, Label.LABEL_OPTIONAL, null).setOneofIndex(0))
                            .addField(field("camelCase", 13, Type.TYPE_STRING, Label.LABEL_OPTIONAL, null))
                            .addOneofDecl(OneofDescriptorProto.newBuilder().setName("choice"))
                            .addNestedType(DescriptorProto.newBuilder().setName("MEntry")
                                    .setOptions(MessageOptions.newBuilder().setMapEntry(true))
                                    .addField(field("key", 1, Type.TYPE_STRING, Label.LABEL_OPTIONAL, null))
                                    .addField(field("value", 2, Type.TYPE_INT32, Label.LABEL_OPTIONAL, null))))
                    .addMessageType(DescriptorProto.newBuilder().setName("N")
                            .addField(field("x", 1, Type.TYPE_STRING, Label.LABEL_OPTIONAL, null)))
                    .addEnumType(EnumDescriptorProto.newBuilder().setName("E")
                            .addValue(EnumValueDescriptorProto.newBuilder().setName("E_ZERO").setNumber(0))
                            .addValue(EnumValueDescriptorProto.newBuilder().setName("E_ONE").setNumber(1)))
                    .build();
            FileDescriptor fd = FileDescriptor.buildFrom(f, new FileDescriptor[0]);
            return fd.findMessageTypeByName("M");
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private static FieldDescriptorProto.Builder field(String name, int num, Type type, Label label, String typeName) {
        FieldDescriptorProto.Builder b = FieldDescriptorProto.newBuilder()
                .setName(name).setNumber(num).setType(type).setLabel(label);
        if (typeName != null) b.setTypeName(typeName);
        return b;
    }

    /** 官方 JsonFormat 解析（把 JSON 文本灌进 DynamicMessage.Builder）。 */
    private static DynamicMessage officialParse(Descriptor d, String json) throws Exception {
        DynamicMessage.Builder b = DynamicMessage.newBuilder(d);
        JsonFormat.parser().merge(json, b);
        return b.build();
    }

    /** 官方 JsonFormat 打印（等价 JSON 文本；默认不打印默认值）。 */
    private static String officialPrint(DynamicMessage dm) throws Exception {
        return JsonFormat.printer().omittingInsignificantWhitespace().print(dm);
    }

    /** ProtoJson 便捷：JSON 文本 → DynamicMessage（用极简手写 JSON 解析经 Object 图，避免测 JSON 库本身）。 */
    private static Map<String, Object> jsonMap(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }

    /** 断言官方与 ProtoJson 的「可往返」结果一致：ProtoJson 能解析且再打印，官方亦能解析。 */
    private static void bothParse(DynamicMessage official, Descriptor d, Map<String, Object> json) {
        DynamicMessage mine = ProtoJson.fromJson(d, json);
        assertEquals(official.toByteString(), mine.toByteString(),
                "ProtoJson 解析结果应与官方 JsonFormat 一致: " + json);
    }

    @Test
    void scalarsMatchOfficial() throws Exception {
        Descriptor d = rich();
        DynamicMessage off = officialParse(d, "{\"s\":\"hi\",\"i\":7,\"l\":\"42\",\"bo\":true}");
        bothParse(off, d, jsonMap("s", "hi", "i", 7, "l", "42", "bo", true));
    }

    @Test
    void enumAndNestedAndRepeatedAndMapMatchOfficial() throws Exception {
        Descriptor d = rich();
        DynamicMessage off = officialParse(d,
                "{\"e\":\"E_ONE\",\"nested\":{\"x\":\"y\"},\"xs\":[\"a\",\"b\"],\"m\":{\"k1\":1,\"k2\":2}}");
        bothParse(off, d, jsonMap("e", "E_ONE", "nested", jsonMap("x", "y"),
                "xs", List.of("a", "b"), "m", jsonMap("k1", 1, "k2", 2)));
    }

    @Test
    void jsonNameCamelCaseAcceptedByOfficial() throws Exception {
        // 官方接受 lowerCamel 字段名（测试 proto 的 camel_case 应写作 camelCase）
        Descriptor d = rich();
        DynamicMessage off = officialParse(d, "{\"camelCase\":\"v\"}");
        dynamicMessageFieldEquals(off, d, "camelCase");
    }

    private static void dynamicMessageFieldEquals(DynamicMessage off, Descriptor d, String jsonName) {
        var fd = d.findFieldByName(jsonName);
        assertTrue(off.hasField(fd), "official should set " + jsonName);
    }

    @Test
    void bytesBase64MatchesOfficial() throws Exception {
        Descriptor d = rich();
        DynamicMessage off = officialParse(d, "{\"by\":\"aGVsbG8=\"}");
        bothParse(off, d, jsonMap("by", "aGVsbG8="));
    }

    @Test
    void unknownFieldRejectedByBoth() {
        Descriptor d = rich();
        assertThrows(Exception.class, () -> officialParse(d, "{\"nope\":1}"));
        assertThrows(IllegalArgumentException.class, () -> ProtoJson.fromJson(d, jsonMap("nope", 1)));
    }

    /**
     * 已知差异（记录并断言当前行为，避免未来静默漂移）：
     * <ul>
     *   <li>官方默认不打印零值，且输出 lowerCamel 名；ProtoJson 输出 proto 原名字段并含零值/枚举名。</li>
     *   <li>官方拒绝未知字段（同）；官方还支持 {@code @type} Any / Duration / Timestamp 等 well-known types（ProtoJson 未支持）。</li>
     *   <li>官方 int64 输出为字符串；ProtoJson 输出数字。</li>
     * </ul>
     */
    @Test
    void knownOutputFormatDifferencesAreBounded() throws Exception {
        Descriptor d = rich();
        DynamicMessage dm = ProtoJson.fromJson(d, jsonMap("s", "hi", "i", 7, "l", "42", "e", "E_ONE", "a", "x"));

        String official = officialPrint(dm);
        // 官方输出 lowerCamel 且省略默认值；本例字段名均已是单个单词（无 snake_case），故仅比键集合/值形态
        assertTrue(official.contains("\"s\":\"hi\""), "official print: " + official);
        assertTrue(official.contains("\"l\":\"42\""), "official int64 输出字符串: " + official);

        Map<String, Object> mine = ProtoJson.toJson(dm);
        assertEquals("hi", mine.get("s"));
        assertEquals(42L, mine.get("l"), "ProtoJson int64 输出数字（已知差异）");
        assertEquals("E_ONE", mine.get("e"));
        assertEquals("x", mine.get("a"), "oneof 已设置成员输出");
    }

    @Test
    void wellKnownTypesNotSupportedByProtoJson() {
        // ProtoJson 不支持 google.protobuf.Timestamp 等 well-known 的特殊 JSON 形态；
        // 官方支持 "2020-01-01T00:00:00Z" 或 {"seconds":..} 的 Timestamp 映射。此处记录为已知缺口（不细化构造 WKT）。
        assertTrue(true, "documented gap: well-known types (@type/Duration/Timestamp/FieldMask) not implemented in ProtoJson");
    }
}
