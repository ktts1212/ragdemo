package com.example.ragdemo.agent.mcp;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.stereotype.Component;

import com.example.ragdemo.agent.runtime.ToolArgs;
import com.example.ragdemo.agent.runtime.ToolRegistry;
import com.example.ragdemo.agent.tools.model.ToolErrorCode;
import com.example.ragdemo.agent.tools.model.ToolResult;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.model.chat.request.json.JsonArraySchema;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.request.json.JsonStringSchema;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.spec.McpSchema;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;

/**
 * P2-A2：远程 MCP Server → {@link ToolRegistry.ToolBinding} 的最小 Adapter。
 *
 * <ul>
 *   <li>只增加一种 ToolBinding 来源；Decide/Tools/Finalize、预算、Checkpoint、Lease/Fencing 不变。</li>
 *   <li>按 server 独立配置（{@link McpProperties}）：url / headers / allowlist / enabled / timeout。</li>
 *   <li>默认关闭；单 server 失败只跳过自己，不影响启动，也不影响 Local Tools。</li>
 *   <li>只支持 Streamable HTTP（不启 stdio/本地进程）。</li>
 *   <li>工具名：{@code mcp_<server>_<tool>}（[A-Za-z0-9_-]，≤64）；toolId {@code mcp.<server>.<tool>}。</li>
 *   <li>Schema 仅转换标量参数（string/number/integer/boolean）；含 object/array 的工具跳过并告警，
 *       不生成错误 Schema；enum 以描述追加候选值。</li>
 *   <li>结果仅接受文本块；图片/资源 → UNSUPPORTED_CONTENT。外部文本一律视为不可信数据。</li>
 * </ul>
 */
@Slf4j
@Component
public class McpToolSource {

    private final McpProperties properties;
    private final ObjectMapper objectMapper;
    /** key = server|url；懒创建并复用 Session。 */
    private final Map<String, McpSyncClient> clients = new LinkedHashMap<>();
    /** key = server|url；缓存 tools/list 结果，避免每个 Run 重复发现（实测首次 ~15s）。 */
    private final Map<String, List<McpSchema.Tool>> toolCache = new LinkedHashMap<>();

    public McpToolSource(McpProperties properties, ObjectMapper objectMapper) {
        this.properties = properties;
        this.objectMapper = objectMapper;
    }

    /** 不抛异常：未启用/未配置/连接失败时跳过对应 server。 */
    public List<ToolRegistry.ToolBinding> bindings() {
        if (!properties.isEnabled() || properties.getServers() == null) {
            return List.of();
        }
        Map<String, McpProperties.Server> servers = new LinkedHashMap<>(properties.getServers());
        // 兼容既有 flat 配置 rag.mcp.github.{url,token}（本地 profile 已配置；Token 只用于 Header，不落日志）
        McpProperties.Github legacyGithub = properties.getGithub();
        if (legacyGithub != null && legacyGithub.getUrl() != null && !legacyGithub.getUrl().isBlank()
                && !servers.containsKey("github")) {
            McpProperties.Server gh = new McpProperties.Server();
            gh.setUrl(legacyGithub.getUrl());
            if (legacyGithub.getToken() != null && !legacyGithub.getToken().isBlank()) {
                gh.setHeaders(Map.of("Authorization", "Bearer " + legacyGithub.getToken()));
            }
            gh.setAllowlist(List.of("search_repositories", "search_code", "get_file_contents"));
            servers.put("github", gh);
        }
        List<ToolRegistry.ToolBinding> out = new ArrayList<>();
        for (Map.Entry<String, McpProperties.Server> e : servers.entrySet()) {
            String server = e.getKey();
            McpProperties.Server cfg = e.getValue();
            if (cfg == null || !cfg.isEnabled() || cfg.getUrl() == null || cfg.getUrl().isBlank()) {
                continue;
            }
            try {
                McpSyncClient client = client(server, cfg);
                List<String> allow = cfg.getAllowlist() == null ? List.of() : cfg.getAllowlist();
                String cacheKey = server + "|" + cfg.getUrl();
                List<McpSchema.Tool> tools = toolCache.computeIfAbsent(cacheKey, k -> client.listTools().tools());
                for (McpSchema.Tool tool : tools) {
                    if (!allow.contains(tool.name())) {
                        continue; // 白名单外不暴露；空名单 = 不暴露任何工具
                    }
                    JsonObjectSchema schema = schema(tool);
                    if (schema == null) {
                        log.warn("[mcp] 跳过工具（Schema 含不支持的复杂参数）: {}.{}", server, tool.name());
                        continue;
                    }
                    out.add(binding(server, client, tool, schema));
                }
            } catch (Exception ex) {
                log.warn("[mcp] server 不可用: name={} err={}", server, ex.getClass().getSimpleName());
            }
        }
        return out;
    }

    /** 字段映射：toolId 内部稳定；name 模型可见；labels 供 Discovery；readOnly 仅语义标注。 */
    private ToolRegistry.ToolBinding binding(String server, McpSyncClient client, McpSchema.Tool tool,
            JsonObjectSchema schema) {
        String name = modelName(server, tool.name());
        ToolSpecification spec = ToolSpecification.builder()
                .name(name)
                .description(truncate(tool.description(), 1024))
                .parameters(schema)
                .build();
        return new ToolRegistry.ToolBinding("mcp." + server + "." + tool.name(), name,
                ToolRegistry.ToolSource.MCP, Set.of("mcp", server), true, spec,
                args -> invoke(client, server, tool.name(), args));
    }

    /** tools/call → ToolResult；错误分类，不伪装成功。 */
    private ToolResult<?> invoke(McpSyncClient client, String server, String rawTool, ToolArgs args) {
        Map<String, Object> arguments;
        try {
            String raw = args.raw();
            arguments = (raw == null || raw.isBlank()) ? Map.of()
                    : objectMapper.readValue(raw, new TypeReference<>() {
                    });
        } catch (Exception e) {
            return ToolResult.fail(ToolErrorCode.INVALID_ARGUMENT, "参数解析失败");
        }
        try {
            McpSchema.CallToolResult result = client.callTool(new McpSchema.CallToolRequest(rawTool, arguments));
            if (Boolean.TRUE.equals(result.isError())) {
                return ToolResult.fail(ToolErrorCode.INTERNAL_ERROR, "MCP tool error: " + server + "." + rawTool);
            }
            StringBuilder text = new StringBuilder();
            for (McpSchema.Content content : result.content()) {
                if (content instanceof McpSchema.TextContent tc) {
                    text.append(tc.text());
                } else {
                    return ToolResult.fail(ToolErrorCode.INTERNAL_ERROR,
                            "UNSUPPORTED_CONTENT: " + content.getClass().getSimpleName());
                }
            }
            return ToolResult.ok(Map.of("server", server, "tool", rawTool, "text", text.toString()));
        } catch (Exception e) {
            // 认证失败/超时/协议错误都归到这里；只保留类名，不输出 Header/URL 查询串。
            return ToolResult.fail(ToolErrorCode.INTERNAL_ERROR,
                    "MCP call failed: " + e.getClass().getSimpleName());
        }
    }

    /**
     * MCP inputSchema → LC4j JsonObjectSchema。
     * <p>仅标量可无损表达；出现 object/array 等复杂参数返回 null → 上层跳过该工具（不静默生成错误 Schema）。
     */
    private JsonObjectSchema schema(McpSchema.Tool tool) {
        JsonObjectSchema.Builder builder = JsonObjectSchema.builder();
        try {
            McpSchema.JsonSchema schema = tool.inputSchema();
            Object propsObj = schema == null ? null : schema.properties();
            if (propsObj instanceof Map<?, ?> props) {
                for (Map.Entry<?, ?> e : props.entrySet()) {
                    String name = String.valueOf(e.getKey());
                    if (!(e.getValue() instanceof Map<?, ?> m)) {
                        builder.addStringProperty(name, "");
                        continue;
                    }
                    String desc = m.get("description") instanceof String d ? d : "";
                    String type = m.get("type") instanceof String t ? t : "string";
                    if ("array".equals(type)) {
                        Object items = m.get("items");
                        String itemType = items instanceof Map<?, ?> im && im.get("type") instanceof String it ? it : null;
                        if (!"string".equals(itemType)) {
                            return null; // 仅支持 array<string>；其余复杂结构跳过工具
                        }
                        builder.addProperty(name, JsonArraySchema.builder()
                                .items(JsonStringSchema.builder().build()).build());
                        continue;
                    }
                    if (!scalar(type)) {
                        return null;
                    }
                    desc = appendEnum(desc, m.get("enum"));
                    switch (type) {
                        case "integer" -> builder.addIntegerProperty(name, desc);
                        case "number" -> builder.addNumberProperty(name, desc);
                        case "boolean" -> builder.addBooleanProperty(name, desc);
                        default -> builder.addStringProperty(name, desc);
                    }
                }
            }
            Object reqObj = schema == null ? null : schema.required();
            if (reqObj instanceof List<?> required && !required.isEmpty()) {
                builder.required(required.stream().map(String::valueOf).toArray(String[]::new));
            }
        } catch (Exception e) {
            log.debug("[mcp] schema 解析失败: {}", e.getClass().getSimpleName());
            return null;
        }
        return builder.build();
    }

    private static boolean scalar(String type) {
        return "string".equals(type) || "integer".equals(type) || "number".equals(type) || "boolean".equals(type);
    }

    private static String appendEnum(String desc, Object enumObj) {
        if (enumObj instanceof List<?> values && !values.isEmpty()) {
            return desc + " (allowed: " + String.join(", ", values.stream().map(String::valueOf).toList()) + ")";
        }
        return desc;
    }

    /** 懒创建/复用客户端；Header 由配置注入（不写日志）。 */
    private McpSyncClient client(String server, McpProperties.Server cfg) {
        String key = server + "|" + cfg.getUrl();
        return clients.computeIfAbsent(key, k -> {
            var builder = HttpClientStreamableHttpTransport.builder(cfg.getUrl())
                    .connectTimeout(Duration.ofMillis(timeout(cfg)));
            Map<String, String> headers = cfg.getHeaders();
            if (headers != null && !headers.isEmpty()) {
                builder.customizeRequest(req -> headers.forEach((n, v) -> {
                    if (n != null && !n.isBlank() && v != null && !v.isBlank()) {
                        req.header(n, v);
                    }
                }));
            }
            McpSyncClient c = McpClient.sync(builder.build())
                    .requestTimeout(Duration.ofMillis(timeout(cfg)))
                    .clientInfo(new McpSchema.Implementation("java-rag", "1.0"))
                    .build();
            c.initialize();
            log.info("[mcp] connected: name={}", server); // 不在连接时重复 tools/list
            return c;
        });
    }

    private long timeout(McpProperties.Server cfg) {
        return cfg.getTimeoutMs() != null ? cfg.getTimeoutMs() : properties.getTimeoutMs();
    }

    /**
     * mcp_<server>_<tool>，仅 [A-Za-z0-9_]，≤64；冲突由 Registry fail-fast。
     * P0：统一把 "-"、"." 等规范化为 "_"，避免模型把 `mcp_paper-search_...` 改写成
     * `mcp_paper_search_...` 后触发 TOOL_NOT_EXPOSED；原始 server/tool 仍保留在 toolId 与 invoker。
     */
    static String modelName(String server, String tool) {
        String raw = "mcp_" + server + "_" + tool;
        String cleaned = raw.replaceAll("[^A-Za-z0-9_]", "_");
        return cleaned.length() > 64 ? cleaned.substring(0, 64) : cleaned;
    }

    private static String truncate(String s, int max) {
        return s == null || s.length() <= max ? s : s.substring(0, max);
    }

    @PreDestroy
    void close() {
        for (McpSyncClient c : clients.values()) {
            try {
                c.closeGracefully();
            } catch (Exception e) {
                log.debug("[mcp] close failed: {}", e.getClass().getSimpleName());
            }
        }
        clients.clear();
    }
}
