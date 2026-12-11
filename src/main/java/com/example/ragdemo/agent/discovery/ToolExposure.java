package com.example.ragdemo.agent.discovery;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import com.example.ragdemo.agent.model.AgentMessage;
import com.example.ragdemo.agent.runtime.ToolRegistry;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import dev.langchain4j.agent.tool.ToolSpecification;

/**
 * P2-B：工具暴露策略。
 *
 * <ul>
 *   <li>{@code ALL_ALLOWED}：与旧行为一致，暴露 Run 已授权全部工具。</li>
 *   <li>{@code ON_DEMAND}：核心工具 + {@code search_tools} + 本 Run 已发现工具（从 search_tools
 *       的 Tool 消息恢复，天然随 Checkpoint 持久化，无需额外状态字段）。</li>
 * </ul>
 */
public final class ToolExposure {

    public static final String SEARCH_TOOL_NAME = "search_tools";

    public enum Mode {
        ALL_ALLOWED,
        ON_DEMAND
    }

    private final Mode mode;
    private final Set<String> alwaysVisible;
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private final ObjectMapper mapper;

    public ToolExposure(Mode mode, Set<String> alwaysVisible, ObjectMapper mapper) {
        this.mode = mode;
        this.alwaysVisible = Set.copyOf(alwaysVisible);
        this.mapper = mapper;
    }

    public static ToolExposure of(String mode, Set<String> alwaysVisible, ObjectMapper mapper) {
        Mode m = "ON_DEMAND".equalsIgnoreCase(mode) ? Mode.ON_DEMAND : Mode.ALL_ALLOWED;
        return new ToolExposure(m, alwaysVisible, mapper);
    }

    public static ToolExposure allAllowed() {
        return new ToolExposure(Mode.ALL_ALLOWED, Set.of(), new ObjectMapper());
    }

    public Mode mode() {
        return mode;
    }

    /** 下一次 LLM 请求能看到的 Schema。未知消息/解析失败时退回"仅已加载"，不扩大权限。 */
    public List<ToolSpecification> exposed(ToolRegistry registry, List<AgentMessage> messages) {
        return exposed(registry, messages, List.of());
    }

    /** H2/H3：ALL_ALLOWED 仅业务工具；ON_DEMAND = 核心 + search_tools + 显式已加载 + 消息派生（均需通过 Registry 过滤）。 */
    public List<ToolSpecification> exposed(ToolRegistry registry, List<AgentMessage> messages,
            List<String> loadedTools) {
        if (mode == Mode.ALL_ALLOWED) {
            return registry.specifications().stream()
                    .filter(s -> !SEARCH_TOOL_NAME.equals(s.name())).toList();
        }
        Set<String> visible = new LinkedHashSet<>(alwaysVisible);
        visible.add(SEARCH_TOOL_NAME);
        visible.addAll(loadedTools);
        visible.addAll(loadedFrom(messages));
        return registry.specifications().stream().filter(s -> visible.contains(s.name())).toList();
    }

    /**
     * H3：仅从"成功执行（ok=true）且带合法 toolCallId"的 search_tools Tool 消息恢复；
     * 失败结果、普通文本、其他工具输出一律忽略（fail-closed）。
     */
    public static Set<String> discovered(List<AgentMessage> messages) {
        Set<String> out = new LinkedHashSet<>();
        for (AgentMessage m : messages) {
            if (m.toolName() == null || !SEARCH_TOOL_NAME.equals(m.toolName())
                    || m.toolCallId() == null || m.toolCallId().isBlank() || m.text() == null) {
                continue;
            }
            try {
                JsonNode root = MAPPER.readTree(m.text());
                JsonNode ok = root.get("ok");
                if (ok == null || !ok.asBoolean(false)) {
                    continue;
                }
                collectMatches(root.get("data"), out);
            } catch (Exception ignored) {
                // 不可解析：不加载任何工具
            }
        }
        return out;
    }

    /** 从 tool 消息（toolName=search_tools）的 JSON 中提取已发现工具的模型名。 */
    Set<String> loadedFrom(List<AgentMessage> messages) {
        return discovered(messages);
    }

    private static void collectMatches(JsonNode node, Set<String> out) {
        if (node == null) {
            return;
        }
        if (node.isArray()) {
            node.forEach(n -> collectMatches(n, out));
            return;
        }
        if (node.isObject()) {
            JsonNode matches = node.get("matches");
            if (matches != null && matches.isArray()) {
                matches.forEach(m -> {
                    JsonNode name = m.get("name");
                    if (name != null && name.isTextual()) {
                        out.add(name.asText());
                    }
                });
            }
            node.fields().forEachRemaining(e -> {
                if (!"matches".equals(e.getKey())) {
                    collectMatches(e.getValue(), out);
                }
            });
        }
    }
}
