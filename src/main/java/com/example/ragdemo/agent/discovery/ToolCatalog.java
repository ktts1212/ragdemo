package com.example.ragdemo.agent.discovery;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import com.example.ragdemo.agent.runtime.ToolRegistry;

/**
 * P2-B：工具目录（发现视图），不是第二个 Registry。
 * 目录条目由 ToolBinding 生成，含稳定 toolId、能力标签与 schema Token 估算。
 */
public final class ToolCatalog {

    public record Entry(String toolId, String name, ToolRegistry.ToolSource source, String description,
            Set<String> capabilities, boolean readOnly, int estimatedSchemaTokens,
            dev.langchain4j.agent.tool.ToolSpecification specification) {
    }

    private final List<Entry> entries;

    private ToolCatalog(List<Entry> entries) {
        this.entries = List.copyOf(entries);
    }

    /** 由 registry 构建；{@code exclude} 用于排除 search_tools 自身。 */
    public static ToolCatalog of(ToolRegistry registry, Set<String> exclude) {
        List<Entry> list = new ArrayList<>();
        for (String name : registry.toolNames()) {
            if (exclude.contains(name)) {
                continue;
            }
            var binding = registry.binding(name);
            String desc = binding.specification().description() == null ? "" : binding.specification().description();
            list.add(new Entry(binding.toolId(), name, binding.source(), desc, capabilities(binding.toolId(), name),
                    binding.readOnly(), estimateTokens(binding.specification()), binding.specification()));
        }
        return new ToolCatalog(list);
    }

    public List<Entry> entries() {
        return entries;
    }

    public Entry byName(String name) {
        return entries.stream().filter(e -> e.name().equals(name)).findFirst().orElse(null);
    }

    /** 简单词项评分：名称/描述/能力标签匹配（大小写不敏感），按分数+名称稳定排序。 */
    public List<Entry> search(String query, int limit) {
        String q = query == null ? "" : query.toLowerCase(Locale.ROOT).trim();
        if (q.isEmpty()) {
            return List.of();
        }
        List<String> terms = new ArrayList<>(List.of(q.split("\\s+")));
        List<Entry> scored = new ArrayList<>();
        for (Entry e : entries) {
            String hay = (e.name() + " " + e.description() + " " + String.join(" ", e.capabilities()))
                    .toLowerCase(Locale.ROOT);
            int score = 0;
            for (String t : terms) {
                if (!t.isBlank() && hay.contains(t)) {
                    score += 2;
                }
                if (t.equalsIgnoreCase(e.name())) {
                    score += 20; // 精确工具名优先（如 "search"）
                }
            }
            for (String c : e.capabilities()) {
                if (q.contains(c.replace('_', ' ')) || c.contains(q.replace(' ', '_'))) {
                    score += 3;
                }
            }
            if (score > 0) {
                scored.add(e);
            }
        }
        return scored.stream()
                .sorted(Comparator.comparingInt((Entry e) -> -score(e, terms)).thenComparing(Entry::name))
                .limit(Math.max(1, limit))
                .toList();
    }

    private static int score(Entry e, List<String> terms) {
        String hay = (e.name() + " " + e.description() + " " + String.join(" ", e.capabilities()))
                .toLowerCase(Locale.ROOT);
        int s = 0;
        for (String t : terms) {
            if (!t.isBlank() && hay.contains(t)) {
                s += 2;
            }
            if (t.equalsIgnoreCase(e.name())) {
                s += 20;
            }
            if (nameTokenMatch(e.name(), t)) {
                s += 6;
            }
            s += capabilityBoost(e.capabilities(), t);
        }
        return s;
    }

    /** 名称 token（camelCase/分隔符拆分）精确匹配，如 listPapers -> list/papers。 */
    static boolean nameTokenMatch(String name, String term) {
        for (String tok : name.split("(?<!^)(?=[A-Z])|[^A-Za-z0-9]")) {
            if (tok.equalsIgnoreCase(term)) return true;
        }
        return false;
    }

    /** 能力同义词：命中即加权（辅助排序，不做硬过滤）。 */
    static int capabilityBoost(Set<String> caps, String term) {
        int b = 0;
        for (String cap : caps) {
            if (CAP_KEYWORDS.getOrDefault(cap, Set.of()).contains(term.toLowerCase(Locale.ROOT))) b += 4;
        }
        return b;
    }

    private static final java.util.Map<String, Set<String>> CAP_KEYWORDS = java.util.Map.of(
            "academic_search", Set.of("paper", "papers", "arxiv", "pubmed", "doi", "academic", "论文", "文献"),
            "repository_search", Set.of("github", "repo", "repository", "code", "source", "源码", "仓库"),
            "web_search", Set.of("web", "网页", "internet"),
            "pdf_evidence", Set.of("pdf", "evidence", "structure", "read", "证据"),
            "kb_retrieval", Set.of("knowledge", "kb", "检索", "知识库"));

    static Set<String> capabilities(String toolId, String name) {
        Set<String> caps = new LinkedHashSet<>();
        String s = (toolId + " " + name).toLowerCase(Locale.ROOT);
        if (s.contains("paper-search") || s.contains("paper") || s.contains("arxiv") || s.contains("crossref")
                || s.contains("pubmed")) {
            caps.add("academic_search");
        }
        if (s.contains("github") || s.contains("repositories") || s.contains("code")) {
            caps.add("repository_search");
        }
        if (s.contains("exa") || s.contains("web_")) {
            caps.add("web_search");
        }
        if (s.contains("pdf") || s.contains("evidence") || s.contains("structure")) {
            caps.add("pdf_evidence");
        }
        if (s.contains("search") && caps.isEmpty()) {
            caps.add("kb_retrieval");
        }
        if (caps.isEmpty()) {
            caps.add("local_tool");
        }
        return caps;
    }

    /** 粗略 Token 估算：描述字符/4 + 每个参数 8 + required 每个 3 + 固定开销 20。 */
    public static int estimateTokens(dev.langchain4j.agent.tool.ToolSpecification spec) {
        int desc = spec.description() == null ? 0 : spec.description().length() / 4;
        int params = 0;
        if (spec.parameters() != null) {
            String p = spec.parameters().toString();
            params = (int) p.chars().filter(c -> c == ':').count() * 8;
        }
        return Math.max(20, desc + params + 20);
    }
}
