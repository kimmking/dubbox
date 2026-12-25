package dev.dubbox.bridge.triple;

import com.google.protobuf.ByteString;
import com.google.protobuf.Descriptors.Descriptor;
import com.google.protobuf.Descriptors.EnumValueDescriptor;
import com.google.protobuf.Descriptors.FieldDescriptor;
import com.google.protobuf.DynamicMessage;
import com.google.protobuf.Message;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * schema 驱动的 JSON ↔ protobuf（DynamicMessage）映射，供 Triple 桥使用（不依赖 protoc 生成类）。
 *
 * <p>口径（与 protobuf JSON 映射对齐的最小子集）：字段名接受 proto 名或 json 名（lowerCamel）；
 * bytes = 标准 base64 字符串；enum = 名称或编号；64 位整数接受数字或字符串、输出数字；
 * repeated = 数组；map = 对象（entry 消息在 wire 上按 repeated 编码）；未知字段 / 类型不匹配直接报错。</p>
 */
public final class ProtoJson {
    private ProtoJson() { }

    public static DynamicMessage fromJson(Descriptor descriptor, Object json) {
        if (json == null) json = Map.of();
        if (!(json instanceof Map<?, ?> m)) {
            throw new IllegalArgumentException("message '" + descriptor.getFullName() + "' must be a JSON object");
        }
        DynamicMessage.Builder b = DynamicMessage.newBuilder(descriptor);
        for (Map.Entry<?, ?> e : m.entrySet()) {
            String name = String.valueOf(e.getKey());
            FieldDescriptor fd = field(descriptor, name);
            if (fd == null) {
                throw new IllegalArgumentException("unknown field '" + name + "' in message '" + descriptor.getFullName() + "'");
            }
            Object v = e.getValue();
            if (v == null) continue;
            if (fd.isMapField()) {
                if (!(v instanceof Map<?, ?> mv)) {
                    throw new IllegalArgumentException("field '" + name + "' expects a JSON object (map)");
                }
                FieldDescriptor kf = fd.getMessageType().findFieldByNumber(1);
                FieldDescriptor vf = fd.getMessageType().findFieldByNumber(2);
                for (Map.Entry<?, ?> me : mv.entrySet()) {
                    DynamicMessage entry = DynamicMessage.newBuilder(fd.getMessageType())
                            .setField(kf, scalar(kf, me.getKey() == null ? null : me.getKey()))
                            .setField(vf, me.getValue() == null ? defaultFor(vf) : scalar(vf, me.getValue()))
                            .build();
                    b.addRepeatedField(fd, entry);
                }
            } else if (fd.isRepeated()) {
                if (v instanceof List<?> list) {
                    for (Object item : list) {
                        if (item == null) throw new IllegalArgumentException("field '" + name + "' list must not contain null");
                        b.addRepeatedField(fd, scalar(fd, item));
                    }
                } else {
                    throw new IllegalArgumentException("field '" + name + "' expects a JSON array");
                }
            } else {
                b.setField(fd, scalar(fd, v));
            }
        }
        return b.build();
    }

    public static Map<String, Object> toJson(Message message) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<FieldDescriptor, Object> e : message.getAllFields().entrySet()) {
            FieldDescriptor fd = e.getKey();
            Object v = e.getValue();
            if (fd.isMapField()) {
                Map<String, Object> m = new LinkedHashMap<>();
                FieldDescriptor kf = fd.getMessageType().findFieldByNumber(1);
                FieldDescriptor vf = fd.getMessageType().findFieldByNumber(2);
                for (Object entryObj : (List<?>) v) {
                    Message entry = (Message) entryObj;
                    Object k = entry.hasField(kf) ? entry.getField(kf) : defaultFor(kf);
                    Object val = entry.hasField(vf) ? entry.getField(vf) : defaultFor(vf);
                    m.put(String.valueOf(toJsonValue(kf, k)), toJsonValue(vf, val));
                }
                out.put(fd.getName(), m);
            } else if (fd.isRepeated()) {
                List<Object> list = new ArrayList<>();
                for (Object item : (List<?>) v) list.add(toJsonValue(fd, item));
                out.put(fd.getName(), list);
            } else {
                out.put(fd.getName(), toJsonValue(fd, v));
            }
        }
        return out;
    }

    private static FieldDescriptor field(Descriptor d, String name) {
        FieldDescriptor fd = d.findFieldByName(name);
        if (fd != null) return fd;
        for (FieldDescriptor f : d.getFields()) {
            if (f.getJsonName().equals(name)) return f;
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private static Object toJsonValue(FieldDescriptor fd, Object v) {
        if (v == null) return null;
        if (fd.getJavaType() == FieldDescriptor.JavaType.MESSAGE) {
            if (fd.isMapField()) {
                // 直接以 entry 消息返回时不应走到这里（外层已展开）；保守退化为对象列表
                Message entry = (Message) v;
                Map<String, Object> m = new LinkedHashMap<>();
                for (Map.Entry<FieldDescriptor, Object> e : entry.getAllFields().entrySet()) {
                    m.put(e.getKey().getName(), toJsonValue(e.getKey(), e.getValue()));
                }
                return m;
            }
            return toJson((Message) v);
        }
        if (fd.getJavaType() == FieldDescriptor.JavaType.ENUM) {
            return ((EnumValueDescriptor) v).getName();
        }
        if (fd.getJavaType() == FieldDescriptor.JavaType.BYTE_STRING) {
            return Base64.getEncoder().encodeToString(((ByteString) v).toByteArray());
        }
        return v;
    }

    private static Object scalar(FieldDescriptor fd, Object v) {
        if (v == null) throw new IllegalArgumentException("field '" + fd.getName() + "' must not be null");
        switch (fd.getType()) {
            case DOUBLE:
                return num(v, fd).doubleValue();
            case FLOAT:
                return num(v, fd).floatValue();
            case INT64:
            case SINT64:
            case SFIXED64:
                return asLong(v, fd);
            case UINT64:
            case FIXED64:
                return asLong(v, fd);
            case INT32:
            case SINT32:
            case SFIXED32:
                return asInt(v, fd);
            case UINT32:
            case FIXED32:
                return asInt(v, fd);
            case BOOL:
                if (v instanceof Boolean b) return b;
                if (v instanceof String s && (s.equals("true") || s.equals("false"))) return Boolean.parseBoolean(s);
                throw new IllegalArgumentException("field '" + fd.getName() + "' expects boolean");
            case STRING:
                if (v instanceof String s) return s;
                throw new IllegalArgumentException("field '" + fd.getName() + "' expects string");
            case BYTES:
                if (v instanceof String s) {
                    try {
                        return ByteString.copyFrom(Base64.getDecoder().decode(s));
                    } catch (IllegalArgumentException e) {
                        throw new IllegalArgumentException("field '" + fd.getName() + "' expects base64 bytes: " + e.getMessage());
                    }
                }
                throw new IllegalArgumentException("field '" + fd.getName() + "' expects base64 string for bytes");
            case ENUM:
                if (v instanceof String s) {
                    EnumValueDescriptor ev = fd.getEnumType().findValueByName(s);
                    if (ev == null) throw new IllegalArgumentException("field '" + fd.getName() + "' has no enum value '" + s + "'");
                    return ev;
                }
                if (v instanceof Number n) {
                    EnumValueDescriptor ev = fd.getEnumType().findValueByNumber(n.intValue());
                    if (ev == null) throw new IllegalArgumentException("field '" + fd.getName() + "' has no enum number " + n);
                    return ev;
                }
                throw new IllegalArgumentException("field '" + fd.getName() + "' expects enum name or number");
            case MESSAGE:
                if (v instanceof Map<?, ?>) return fromJson(fd.getMessageType(), v);
                throw new IllegalArgumentException("field '" + fd.getName() + "' expects a JSON object");
            default:
                throw new IllegalArgumentException("unsupported field type " + fd.getType() + " for '" + fd.getName() + "'");
        }
    }

    private static Number num(Object v, FieldDescriptor fd) {
        if (v instanceof Number n) return n;
        if (v instanceof String s) {
            try {
                return Double.parseDouble(s);
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("field '" + fd.getName() + "' expects number");
            }
        }
        throw new IllegalArgumentException("field '" + fd.getName() + "' expects number");
    }

    private static long asLong(Object v, FieldDescriptor fd) {
        if (v instanceof Number n) {
            if (v instanceof Double d && (d != Math.rint(d) || d < Long.MIN_VALUE || d > Long.MAX_VALUE)) {
                throw new IllegalArgumentException("field '" + fd.getName() + "' expects integer");
            }
            return n.longValue();
        }
        if (v instanceof String s) {
            try {
                return Long.parseLong(s);
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("field '" + fd.getName() + "' expects integer");
            }
        }
        throw new IllegalArgumentException("field '" + fd.getName() + "' expects integer");
    }

    private static int asInt(Object v, FieldDescriptor fd) {
        long l = asLong(v, fd);
        if (l < Integer.MIN_VALUE || l > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("field '" + fd.getName() + "' out of int32 range: " + l);
        }
        return (int) l;
    }

    private static Object defaultFor(FieldDescriptor fd) {
        if (fd.getJavaType() == FieldDescriptor.JavaType.MESSAGE) {
            return DynamicMessage.getDefaultInstance(fd.getMessageType());
        }
        return fd.getDefaultValue();
    }
}