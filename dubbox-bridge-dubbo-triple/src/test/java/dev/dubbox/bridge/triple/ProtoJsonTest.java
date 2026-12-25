package dev.dubbox.bridge.triple;

import static org.junit.jupiter.api.Assertions.*;

import com.google.protobuf.ByteString;
import com.google.protobuf.DescriptorProtos.DescriptorProto;
import com.google.protobuf.DescriptorProtos.EnumDescriptorProto;
import com.google.protobuf.DescriptorProtos.EnumValueDescriptorProto;
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto;
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto.Label;
import com.google.protobuf.DescriptorProtos.FieldDescriptorProto.Type;
import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.DescriptorProtos.MessageOptions;
import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.FileDescriptor;
import com.google.protobuf.DynamicMessage;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** schema 驱动 JSON ↔ DynamicMessage 映射：标量/bytes(int64)/repeated/map/enum 往返 + 非法输入报错。 */
class ProtoJsonTest {
    private static Descriptor message() {
        FileDescriptorProto f = FileDescriptorProto.newBuilder()
                .setName("t.proto").setPackage("t").setSyntax("proto3")
                .addMessageType(DescriptorProto.newBuilder().setName("M")
                        .addField(field("b", 1, Type.TYPE_BYTES, Label.LABEL_OPTIONAL, null))
                        .addField(field("n", 2, Type.TYPE_INT64, Label.LABEL_OPTIONAL, null))
                        .addField(field("xs", 3, Type.TYPE_STRING, Label.LABEL_REPEATED, null))
                        .addField(field("pairs", 4, Type.TYPE_MESSAGE, Label.LABEL_REPEATED, ".t.M.PairsEntry"))
                        .addField(field("kind", 5, Type.TYPE_ENUM, Label.LABEL_OPTIONAL, ".t.Kind"))
                        .addNestedType(DescriptorProto.newBuilder().setName("PairsEntry")
                                .setOptions(MessageOptions.newBuilder().setMapEntry(true))
                                .addField(field("key", 1, Type.TYPE_STRING, Label.LABEL_OPTIONAL, null))
                                .addField(field("value", 2, Type.TYPE_INT32, Label.LABEL_OPTIONAL, null))))
                .addEnumType(EnumDescriptorProto.newBuilder().setName("Kind")
                        .addValue(EnumValueDescriptorProto.newBuilder().setName("ZERO").setNumber(0))
                        .addValue(EnumValueDescriptorProto.newBuilder().setName("ONE").setNumber(1)))
                .build();
        try {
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

    @Test
    void roundTripsScalarsBytesRepeatedMapAndEnum() throws Exception {
        Descriptor d = message();
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("b", "aGVsbG8=");       // "hello"
        json.put("n", "42");             // 64 位整数接受字符串
        json.put("xs", List.of("x", "y"));
        json.put("pairs", Map.of("k1", 1, "k2", 2));
        json.put("kind", "ONE");
        DynamicMessage dm = ProtoJson.fromJson(d, json);
        assertEquals(ByteString.copyFromUtf8("hello"), dm.getField(d.findFieldByName("b")));
        assertEquals(42L, dm.getField(d.findFieldByName("n")));
        assertEquals(2, ((List<?>) dm.getField(d.findFieldByName("xs"))).size());

        Map<String, Object> out = ProtoJson.toJson(dm);
        assertEquals("aGVsbG8=", out.get("b"));
        assertEquals(42L, out.get("n"));
        assertEquals(List.of("x", "y"), out.get("xs"));
        assertEquals(Map.of("k1", 1, "k2", 2), out.get("pairs"));
        assertEquals("ONE", out.get("kind"));
        // 再编码回 protobuf → 再解码，字段不丢
        assertEquals(out, ProtoJson.toJson(DynamicMessage.parseFrom(d, dm.toByteArray())));
    }

    @Test
    void acceptsJsonFieldNameAndEnumNumber() {
        Descriptor d = message();
        Map<String, Object> out = ProtoJson.toJson(ProtoJson.fromJson(d, Map.of("kind", 1, "n", 7)));
        assertEquals("ONE", out.get("kind"));
        assertEquals(7L, out.get("n"));
    }

    @Test
    void rejectsUnknownFieldWrongTypeAndBadBytes() {
        Descriptor d = message();
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> ProtoJson.fromJson(d, Map.of("nope", 1))).getMessage().contains("unknown field"));
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> ProtoJson.fromJson(d, Map.of("xs", "not-array"))).getMessage().contains("expects a JSON array"));
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> ProtoJson.fromJson(d, Map.of("b", "!!!not-base64"))).getMessage().contains("base64"));
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> ProtoJson.fromJson(d, Map.of("kind", "MISSING"))).getMessage().contains("no enum value"));
        assertThrows(IllegalArgumentException.class, () -> ProtoJson.fromJson(d, List.of(1, 2)));
    }
}