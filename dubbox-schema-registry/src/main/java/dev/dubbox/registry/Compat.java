package dev.dubbox.registry;

import dev.dubbox.agent.DescriptorSchema.Field;
import dev.dubbox.agent.DescriptorSchema.Message;
import dev.dubbox.agent.DescriptorSchema.Method;
import dev.dubbox.agent.DescriptorSchema.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 兼容性门禁（白皮书 P2「schema 变更有 CI 门禁」）：比较同一 service 的新旧 descriptor，
 * 给出 breaking / 非 breaking 变更清单。
 *
 * <p>breaking 规则（违反任一即门禁失败）：</p>
 * <ul>
 *   <li>方法删除；方法 streaming 形态（unary / client stream / server stream / bidi）变化；
 *       方法输入/输出 message 类型变化；</li>
 *   <li>字段删除；字段编号变化；字段名 / JSON 名变化；字段类型或 repeated 变化；</li>
 *   <li>枚举值删除。</li>
 * </ul>
 * <p>非 breaking：新增方法、新增字段（未复用已删除编号）、新增枚举值、注释变化。</p>
 */
public final class Compat {

    public record Change(String kind, String target, String detail, boolean breaking) {}

    private Compat() {}

    public static List<Change> diff(Service oldSvc, Service newSvc) {
        List<Change> out = new ArrayList<>();
        if (!Objects.equals(oldSvc.comment(), newSvc.comment())) {
            out.add(new Change("service_doc_changed", oldSvc.fullName(), "service comment changed", false));
        }
        Map<String, Method> oldMethods = new LinkedHashMap<>();
        for (Method m : oldSvc.methods()) oldMethods.put(m.name(), m);
        Map<String, Method> newMethods = new LinkedHashMap<>();
        for (Method m : newSvc.methods()) newMethods.put(m.name(), m);

        for (Map.Entry<String, Method> e : oldMethods.entrySet()) {
            Method om = e.getValue();
            Method nm = newMethods.get(e.getKey());
            if (nm == null) {
                out.add(new Change("method_removed", om.fullName(), "method removed", true));
                continue;
            }
            if (om.clientStreaming() != nm.clientStreaming() || om.serverStreaming() != nm.serverStreaming()) {
                out.add(new Change("method_streaming_changed", nm.fullName(),
                        "streaming " + shape(om) + " -> " + shape(nm), true));
            }
            if (!Objects.equals(om.inputType(), nm.inputType())) {
                out.add(new Change("method_input_changed", nm.fullName(),
                        om.inputType() + " -> " + nm.inputType(), true));
            }
            if (!Objects.equals(om.outputType(), nm.outputType())) {
                out.add(new Change("method_output_changed", nm.fullName(),
                        om.outputType() + " -> " + nm.outputType(), true));
            }
            if (!Objects.equals(om.comment(), nm.comment())) {
                out.add(new Change("method_doc_changed", nm.fullName(), "method comment changed", false));
            }
        }
        for (String n : newMethods.keySet()) {
            if (!oldMethods.containsKey(n)) {
                out.add(new Change("method_added", newMethods.get(n).fullName(), "method added", false));
            }
        }

        // 被新旧方法引用的 message 字段（按 fullName 去重）
        List<String> msgNames = new ArrayList<>();
        for (Method m : oldSvc.methods()) addTypes(msgNames, m);
        for (Method m : newSvc.methods()) addTypes(msgNames, m);
        for (String type : msgNames) {
            Message om = messageOrNull(oldSvc, type);
            Message nm = messageOrNull(newSvc, type);
            if (om == null || nm == null) continue; // 类型增删由方法类型变化覆盖
            diffMessage(om, nm, out);
        }
        return out;
    }

    private static void diffMessage(Message om, Message nm, List<Change> out) {
        Map<Integer, Field> oldByNum = new LinkedHashMap<>();
        Map<String, Field> oldByName = new LinkedHashMap<>();
        for (Field f : om.fields()) {
            oldByNum.put(f.number(), f);
            oldByName.put(f.name(), f);
        }
        Map<Integer, Field> newByNum = new LinkedHashMap<>();
        Map<String, Field> newByName = new LinkedHashMap<>();
        for (Field f : nm.fields()) {
            newByNum.put(f.number(), f);
            newByName.put(f.name(), f);
        }
        for (Map.Entry<Integer, Field> e : oldByNum.entrySet()) {
            int num = e.getKey();
            Field of = e.getValue();
            Field nf = newByNum.get(num);
            if (nf == null) {
                Field renamed = newByName.get(of.name());
                if (renamed != null && renamed.number() != num) {
                    out.add(new Change("field_number_changed", nm.fullName() + "." + of.name(),
                            num + " -> " + renamed.number(), true));
                } else {
                    out.add(new Change("field_removed", nm.fullName() + "." + of.name(),
                            "field " + num + " removed", true));
                }
                continue;
            }
            String target = nm.fullName() + "." + of.name();
            if (!of.name().equals(nf.name())) {
                out.add(new Change("field_name_changed", target, of.name() + " -> " + nf.name(), true));
            }
            if (!Objects.equals(of.jsonName(), nf.jsonName())) {
                out.add(new Change("field_json_name_changed", target, of.jsonName() + " -> " + nf.jsonName(), true));
            }
            if (of.protoType() != nf.protoType()
                    || !Objects.equals(SchemaRegistry.stripLeadingDot(of.typeName()),
                    SchemaRegistry.stripLeadingDot(nf.typeName()))) {
                out.add(new Change("field_type_changed", target,
                        typeLabel(of) + " -> " + typeLabel(nf), true));
            }
            if (of.repeated() != nf.repeated()) {
                out.add(new Change("field_repeated_changed", target,
                        "repeated " + of.repeated() + " -> " + nf.repeated(), true));
            }
            if (of.enumValues() != null && nf.enumValues() != null && !of.enumValues().equals(nf.enumValues())) {
                for (String v : of.enumValues()) {
                    if (!nf.enumValues().contains(v)) {
                        out.add(new Change("enum_value_removed", target, "enum value " + v + " removed", true));
                    }
                }
            }
            if (!Objects.equals(of.comment(), nf.comment())) {
                out.add(new Change("field_doc_changed", target, "field comment changed", false));
            }
        }
        for (Map.Entry<Integer, Field> e : newByNum.entrySet()) {
            if (oldByNum.containsKey(e.getKey())) continue;
            Field nf = e.getValue();
            if (oldByName.containsKey(nf.name())) continue; // 字段编号变化已在上面报过
            out.add(new Change("field_added", nm.fullName() + "." + nf.name(),
                    "field " + nf.number() + " added", false));
        }
    }

    private static void addTypes(List<String> into, Method m) {
        for (String t : List.of(m.inputType(), m.outputType())) {
            String n = SchemaRegistry.stripLeadingDot(t);
            if (!into.contains(n)) into.add(n);
        }
    }

    private static Message messageOrNull(Service svc, String type) {
        try {
            return svc.message(type);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String shape(Method m) {
        if (m.clientStreaming() && m.serverStreaming()) return "bidi";
        if (m.clientStreaming()) return "client_stream";
        if (m.serverStreaming()) return "server_stream";
        return "unary";
    }

    private static String typeLabel(Field f) {
        String t = SchemaRegistry.stripLeadingDot(f.typeName());
        return t.isEmpty() ? String.valueOf(f.protoType()) : t;
    }
}
