package dev.dubbox.agent;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 构建期生成器：{@code descriptor.pb + service → outDir/mcp-tools.json + outDir/agent-card.json}。
 * 不做任何手写描述；缺注释直接 lint 失败（exit 1），让「视图漂移」在构建期就暴露。
 *
 * <p>用法：{@code AgentGen <descriptor.pb> <serviceFullName> <outDir> [agentCardUrl] [version]}</p>
 */
public final class AgentGen {
    private AgentGen() {}

    public static void main(String[] args) throws Exception {
        if (args.length < 3) {
            System.err.println("usage: AgentGen <descriptor.pb> <serviceFullName> <outDir> [agentCardUrl] [version]");
            System.exit(2);
        }
        String descriptorPath = args[0];
        String serviceName = args[1];
        Path outDir = Path.of(args[2]);
        String url = args.length > 3 ? args[3] : "https://localhost:9446/dubbox";
        String version = args.length > 4 ? args[4] : "0.1.0";

        try {
            byte[] descriptor = Files.readAllBytes(Path.of(descriptorPath));
            DescriptorSchema.Service svc = DescriptorSchema.parse(descriptor, serviceName);
            AgentViews.Views views = AgentViews.views(svc);
            Files.createDirectories(outDir);
            Files.writeString(outDir.resolve("mcp-tools.json"), Json.pretty(AgentViews.mcpToolsDoc(views)) + "\n");
            Files.writeString(outDir.resolve("agent-card.json"),
                    Json.pretty(AgentViews.agentCardDoc(views, url, version)) + "\n");

            List<Object> names = new ArrayList<>();
            for (AgentViews.Tool t : views.tools()) names.add(t.name());
            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("service", svc.fullName());
            summary.put("tools", views.tools().size());
            summary.put("skills", views.tools().size());
            summary.put("streaming_methods_skipped", views.streamingSkipped());
            summary.put("tool_names", names);
            summary.put("handwritten_descriptions", 0);
            summary.put("lint", "ok");
            System.out.println(Json.pretty(summary));
        } catch (AgentViews.LintException e) {
            System.err.println("gen error: " + e.getMessage());
            System.exit(1);
        }
    }
}