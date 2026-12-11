package com.example.ragdemo.agent.discovery;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.example.ragdemo.agent.runtime.ToolArgs;
import com.example.ragdemo.agent.runtime.ToolRegistry;
import com.example.ragdemo.agent.tools.model.ToolResult;

import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.agent.tool.ToolSpecifications;

/**
 * P2-B：应用内部工具搜索（ON_DEMAND 模式的入口工具）。
 * 只返回候选（toolId/name/description）；真正"加载"由 {@link ToolExposure} 从
 * search_tools 的 Tool 消息中恢复已发现集合来完成——候选≠已授权，更≠已执行。
 */
public final class SearchToolsTool {

    private static final int MAX_MATCHES = 5;

    private final ToolCatalog catalog;

    public SearchToolsTool(ToolCatalog catalog) {
        this.catalog = catalog;
    }

    @Tool(name = ToolExposure.SEARCH_TOOL_NAME,
            value = "Search the available tool catalog by task keywords. Returns candidate tools; "
                    + "matched tools become available on the next decision turn.")
    public Map<String, Object> search(@P("query") String query) {
        List<Map<String, Object>> matches = new ArrayList<>();
        for (ToolCatalog.Entry e : catalog.search(query, MAX_MATCHES)) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("toolId", e.toolId());
            m.put("name", e.name());
            m.put("description", e.description());
            m.put("capabilities", e.capabilities());
            matches.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("query", query);
        out.put("matches", matches);
        return out;
    }

    /** 注册用 Binding：demo/生产同一执行入口，受 Run 级 Registry 授权与预算约束。 */
    public ToolRegistry.ToolBinding binding() {
        ToolSpecification spec = ToolSpecifications.toolSpecificationsFrom(this).stream()
                .filter(s -> s.name().equals(ToolExposure.SEARCH_TOOL_NAME))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("search_tools spec not found"));
        return new ToolRegistry.ToolBinding("local." + ToolExposure.SEARCH_TOOL_NAME,
                ToolExposure.SEARCH_TOOL_NAME, ToolRegistry.ToolSource.LOCAL, Set.of("discovery"),
                true, spec,
                args -> ToolResult.ok(search(args.requireString("query"))));
    }

    /** 供测试/诊断：无参搜索不应发生（参数校验由 ToolArgs 负责）。 */
    static void unused(ToolArgs args) {
    }
}
