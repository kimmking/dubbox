package dev.dubbox.bridge.triple;

import com.google.protobuf.DescriptorProtos.FileDescriptorProto;
import com.google.protobuf.DescriptorProtos.FileDescriptorSet;
import com.google.protobuf.Descriptors.FileDescriptor;
import com.google.protobuf.Descriptors.MethodDescriptor;
import com.google.protobuf.Descriptors.ServiceDescriptor;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Triple 桥的 schema 唯一真源：从 protobuf {@code FileDescriptorSet}（.protoset）加载服务/方法描述符，
 * 用于把桥请求 JSON 映射为 protobuf 请求消息（{@link ProtoJson}）并解析响应。
 *
 * <p>加载方式：{@code protoc --include_imports --descriptor_set_out=service.protoset service.proto}，
 * 或由 {@code schema-hash} 门禁发布同一份 descriptor set。</p>
 */
public final class ProtoSchema {
    private final Map<String, ServiceDescriptor> services;
    private final Map<String, Map<String, MethodDescriptor>> methodsByService;

    private ProtoSchema(Map<String, ServiceDescriptor> services) {
        this.services = services;
        Map<String, Map<String, MethodDescriptor>> m = new LinkedHashMap<>();
        for (ServiceDescriptor s : services.values()) {
            Map<String, MethodDescriptor> mm = new LinkedHashMap<>();
            for (MethodDescriptor md : s.getMethods()) mm.put(md.getName(), md);
            m.put(s.getFullName(), mm);
        }
        this.methodsByService = m;
    }

    public static ProtoSchema load(Path protoset) throws IOException {
        return fromBytes(Files.readAllBytes(protoset));
    }

    public static ProtoSchema fromBytes(byte[] descriptorSet) {
        FileDescriptorSet set;
        try {
            set = FileDescriptorSet.parseFrom(descriptorSet);
        } catch (IOException e) {
            throw new IllegalArgumentException("invalid FileDescriptorSet: " + e.getMessage(), e);
        }
        Map<String, FileDescriptor> built = new LinkedHashMap<>();
        List<FileDescriptorProto> pending = new ArrayList<>(set.getFileList());
        while (!pending.isEmpty()) {
            boolean progress = false;
            for (int i = 0; i < pending.size(); ) {
                FileDescriptorProto f = pending.get(i);
                boolean depsReady = true;
                for (String dep : f.getDependencyList()) {
                    if (!built.containsKey(dep)) {
                        depsReady = false;
                        break;
                    }
                }
                if (!depsReady) {
                    i++;
                    continue;
                }
                try {
                    FileDescriptor[] deps = new FileDescriptor[f.getDependencyCount()];
                    for (int d = 0; d < deps.length; d++) deps[d] = built.get(f.getDependency(d));
                    built.put(f.getName(), FileDescriptor.buildFrom(f, deps));
                } catch (Exception e) {
                    throw new IllegalArgumentException("cannot build descriptor " + f.getName() + ": " + e.getMessage(), e);
                }
                pending.remove(i);
                progress = true;
            }
            if (!progress) {
                List<String> names = new ArrayList<>();
                for (FileDescriptorProto f : pending) names.add(f.getName() + " deps=" + f.getDependencyList());
                throw new IllegalArgumentException("unresolved descriptor dependencies (missing imports): " + names);
            }
        }
        Map<String, ServiceDescriptor> services = new LinkedHashMap<>();
        for (FileDescriptor fd : built.values()) {
            for (ServiceDescriptor s : fd.getServices()) services.put(s.getFullName(), s);
        }
        if (services.isEmpty()) throw new IllegalArgumentException("descriptor set contains no service definitions");
        return new ProtoSchema(services);
    }

    public Set<String> serviceNames() {
        return new LinkedHashSet<>(services.keySet());
    }

    /** 默认服务：schema 中只有一个服务时返回它（方便无 service 字段的桥请求）。 */
    public String defaultService() {
        if (services.size() == 1) return services.keySet().iterator().next();
        return null;
    }

    public ServiceDescriptor service(String fullName) {
        ServiceDescriptor s = services.get(fullName);
        if (s == null) throw new IllegalArgumentException("unknown service '" + fullName + "'; schema has " + services.keySet());
        return s;
    }

    /** 按方法名在指定服务中查找；服务为空时仅当 schema 只有一个服务才可用。 */
    public MethodDescriptor method(String serviceFullName, String methodName) {
        String svc = (serviceFullName == null || serviceFullName.isEmpty()) ? defaultService() : serviceFullName;
        if (svc == null) {
            throw new IllegalArgumentException("field 'service' is required (schema has multiple services: " + services.keySet() + ")");
        }
        Map<String, MethodDescriptor> mm = methodsByService.get(svc);
        if (mm == null) throw new IllegalArgumentException("unknown service '" + svc + "'; schema has " + services.keySet());
        MethodDescriptor md = mm.get(methodName);
        if (md == null) throw new IllegalArgumentException("unknown method '" + methodName + "' on service '" + svc + "'; methods=" + mm.keySet());
        return md;
    }
}