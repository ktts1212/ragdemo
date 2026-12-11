package com.example.ragdemo.agent.runtime;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.example.ragdemo.agent.tools.model.ToolResult;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * P2-B：结构化工具结果的上下文压缩（Agent 可见视图）。
 * 只处理可识别结构：GitHub items[] / 论文 results[]（含 papers[]/data[]）；
 * 无法识别时**原样返回**（仍由 maxToolResultChars 兜底），不伪造字段。
 */
public final class ToolResultCompactor {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int MAX_ITEMS = 10;
    private static final int ABSTRACT_CHARS = 400;

    private ToolResultCompactor() {
    }

    public static ToolResult<?> apply(String toolName, ToolResult<?> result) {
        if (result == null || !result.ok() || !(result.data() instanceof Map<?, ?> data)) {
            return result;
        }
        Object textObj = data.get("text");
        if (!(textObj instanceof String text) || text.isBlank()) {
            return result;
        }
        try {
            JsonNode root = MAPPER.readTree(text);
            if (toolName.contains("github")) {
                return compactGithub(toolName, data, root);
            }
            if (toolName.contains("paper")) {
                return compactPaper(toolName, data, root);
            }
        } catch (Exception ignored) {
            // 非 JSON 或结构未知：保持原样（不丢原始错误/文本）
        }
        return result;
    }

    private static ToolResult<?> compactGithub(String toolName, Map<?, ?> data, JsonNode root) {
        JsonNode items = root.get("items");
        if (items == null || !items.isArray()) {
            return ToolResult.ok(substituted(data, root)); // total_count 等标量结果原样
        }
        List<Map<String, Object>> kept = new ArrayList<>();
        for (JsonNode it : items) {
            if (kept.size() >= MAX_ITEMS) {
                break;
            }
            Map<String, Object> m = new LinkedHashMap<>();
            put(m, "fullName", it, "full_name");
            put(m, "description", it, "description");
            put(m, "htmlUrl", it, "html_url");
            put(m, "language", it, "language");
            put(m, "stars", it, "stargazers_count");
            kept.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("server", data.get("server"));
        out.put("tool", data.get("tool"));
        out.put("totalCount", root.path("total_count").asInt(-1));
        out.put("returned", kept.size());
        out.put("omitted", Math.max(0, items.size() - kept.size()));
        out.put("items", kept);
        return ToolResult.ok(out);
    }

    private static ToolResult<?> compactPaper(String toolName, Map<?, ?> data, JsonNode root) {
        JsonNode arr = firstArray(root, "results", "papers", "data");
        if (arr == null) {
            return ToolResult.ok(substituted(data, root));
        }
        List<Map<String, Object>> kept = new ArrayList<>();
        for (JsonNode it : arr) {
            if (kept.size() >= MAX_ITEMS) {
                break;
            }
            Map<String, Object> m = new LinkedHashMap<>();
            put(m, "title", it, "title");
            put(m, "authors", it, "authors");
            put(m, "year", it, "year");
            put(m, "doi", it, "doi");
            put(m, "source", it, "source");
            put(m, "url", it, "url");
            JsonNode abs = it.get("abstract");
            if (abs != null && abs.isTextual()) {
                String a = abs.asText();
                m.put("abstract", a.length() > ABSTRACT_CHARS ? a.substring(0, ABSTRACT_CHARS) + "…" : a);
            }
            kept.add(m);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("server", data.get("server"));
        out.put("tool", data.get("tool"));
        out.put("total", root.path("total").isNumber() ? root.path("total").asInt() : arr.size());
        out.put("returned", kept.size());
        out.put("omitted", Math.max(0, arr.size() - kept.size()));
        out.put("results", kept);
        return ToolResult.ok(out);
    }

    private static JsonNode firstArray(JsonNode root, String... keys) {
        for (String k : keys) {
            JsonNode n = root.get(k);
            if (n != null && n.isArray()) {
                return n;
            }
        }
        return null;
    }

    private static Map<String, Object> substituted(Map<?, ?> data, JsonNode root) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("server", data.get("server"));
        out.put("tool", data.get("tool"));
        out.put("text", root.toString());
        return out;
    }

    private static void put(Map<String, Object> m, String name, JsonNode node, String field) {
        JsonNode v = node.get(field);
        if (v != null && !v.isNull()) {
            m.put(name, v.isTextual() ? v.asText() : v);
        }
    }
}
