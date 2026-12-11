package com.example.ragdemo.agent.runtime;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import com.example.ragdemo.agent.discovery.ToolExposure;
import com.example.ragdemo.agent.model.AgentMessage;

import com.example.ragdemo.agent.tools.AgentToolkitFactory.AgentToolkit;
import com.example.ragdemo.agent.tools.PaperToolException;
import com.example.ragdemo.agent.tools.model.ToolErrorCode;
import com.example.ragdemo.agent.tools.model.ToolResult;

import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.agent.tool.ToolSpecifications;

/**
 * 工具<b>白名单注册表</b>（Step 3 §4）。
 * <p>
 * <ul>
 *   <li>Spec 用 0.36.2 实测 API {@link ToolSpecifications#toolSpecificationsFrom(Object)} 逐个工具对象收集，
 *       按 {@code name} 建立唯一索引；启动前断言恰好 {@value #EXPECTED_CALLABLE_COUNT} 个 callable。</li>
 *   <li>执行<b>不做任意反射</b>：每个 callable 绑定一个显式 lambda（编译期确定的方法调用），
 *       模型只能命中白名单里的名字，无法让它反射调用别的 Java 方法。</li>
 *   <li>注册表由本次 Run 的 <b>Toolkit 实例</b>构建 ⇒ 工具天然绑定该 Run 的知识库范围，
 *       跨 Run 复用同一个注册表/工具对象是不可能的（§8.1.6）。</li>
 *   <li>参数校验见 {@link ToolArgs}；异常一律收敛为结构化 {@link ToolError}。</li>
 * </ul>
 */
public final class ToolRegistry {

    /** Step 2 六工具共 7 个 callable 方法（readSection 与 getStructure 同属一个工具类）。 */
    public static final int EXPECTED_CALLABLE_COUNT = 7;

    /** 单个 callable 的绑定：spec + 显式执行器。 */
    public enum ToolSource {
        /** 进程内 Java 工具（当前唯一来源）；MCP 等外部来源后续扩展。 */
        LOCAL,
        /** 远程 MCP Server 提供的工具（P2-A2）。 */
        MCP
    }

    /**
     * 单个 callable 的绑定（本地或 MCP）。
     *
     * @param toolId        内部稳定标识（如 {@code local.search} / {@code mcp.github.search_repositories}）；
     *                      用于审计、去重、未来 Discovery，不暴露给模型
     * @param name          模型可见的函数名（LLM tool_call 用）；必须唯一，冲突时注册直接失败
     * @param source        工具来源（LOCAL=进程内 Java；MCP=远程 MCP Server）
     * @param labels        能力标签（如 {@code ["mcp","github"]}），供 Discovery 规则筛选；不是权限凭据
     * @param readOnly      只读标注（语义提示，不参与授权判定）
     * @param specification LangChain4j ToolSpecification（name/description/parameters JSON Schema）
     * @param invoker       显式执行器：参数 JSON → {@link ToolResult}；不接受任意反射调用
     */
    public record ToolBinding(String toolId, String name, ToolSource source, Set<String> labels,
            boolean readOnly, ToolSpecification specification,
            Function<ToolArgs, ToolResult<?>> invoker) {
    }

    private final Map<String, ToolBinding> bindings;
    private final ToolExposure exposure;
    private final List<ToolSpecification> specifications;

    private ToolRegistry(Map<String, ToolBinding> bindings) {
        this(bindings, null);
    }

    private ToolRegistry(Map<String, ToolBinding> bindings, ToolExposure exposure) {
        this.bindings = Map.copyOf(bindings);
        this.exposure = exposure;
        this.specifications = bindings.values().stream().map(ToolBinding::specification).toList();
    }

    public static ToolRegistry forToolkit(AgentToolkit toolkit) {
        return forToolkit(toolkit, List.of());
    }

    /** P2-A2：Local 7 工具 + MCP 等额外 bindings（同名冲突由 {@link #put} fail-fast）。 */
    /** P2-B：带暴露策略的 Run 级 Registry。 */
    public static ToolRegistry forToolkit(AgentToolkit toolkit, List<ToolBinding> extra, ToolExposure exposure) {
        ToolRegistry base = forToolkit(toolkit, extra);
        return new ToolRegistry(base.bindings, exposure);
    }

    /** 下一次 LLM 可见的 Schema；策略为空时保持旧行为（全部授权工具）。 */
    public List<ToolSpecification> specificationsFor(List<AgentMessage> messages) {
        return specificationsFor(messages, List.of());
    }

    /** 是否装配了曝光策略（ALL_ALLOWED 也算；null=旧行为/纯执行测试）。 */
    public boolean hasExposure() {
        return exposure != null;
    }

    /** P2-B H3：显式已加载工具（Checkpoint 状态）+ 消息派生，两者都需通过本 Registry 过滤。 */
    public List<ToolSpecification> specificationsFor(List<AgentMessage> messages, List<String> loadedTools) {
        return exposure == null ? specifications : exposure.exposed(this, messages, loadedTools);
    }

    public static ToolRegistry forToolkit(AgentToolkit toolkit, List<ToolBinding> extra) {
        Map<String, ToolBinding> bindings = new LinkedHashMap<>();

        register(bindings, spec(toolkit.searchPaperTool(), "search"),
                args -> toolkit.searchPaperTool().search(args.requireString("query"), args.optionalInt("topK"),
                        args.optionalLong("documentId")));

        register(bindings, spec(toolkit.listPapersTool(), "listPapers"),
                args -> toolkit.listPapersTool().listPapers(args.optionalString("titleContains"),
                        args.optionalString("status"), args.optionalString("parseMode"),
                        args.optionalInt("pageSize"), args.optionalInt("offset")));

        register(bindings, spec(toolkit.getPaperStructureTool(), "getStructure"),
                args -> toolkit.getPaperStructureTool().getStructure(args.requireLong("documentId")));

        register(bindings, spec(toolkit.getPaperStructureTool(), "readSection"),
                args -> toolkit.getPaperStructureTool().readSection(args.requireLong("documentId"),
                        args.requireString("sectionId"), args.optionalInt("maxChars")));

        register(bindings, spec(toolkit.getOriginalPdfTool(), "getOriginalPdf"),
                args -> toolkit.getOriginalPdfTool().getOriginalPdf(args.requireLong("documentId")));

        register(bindings, spec(toolkit.readPdfPagesTool(), "readPdfPages"),
                args -> toolkit.readPdfPagesTool().readPdfPages(args.requireString("pdfHandle"),
                        args.optionalInt("startPage"), args.optionalInt("endPage"),
                        args.optionalBoolean("includePageImage")));

        register(bindings, spec(toolkit.inspectPaperEvidenceTool(), "inspectEvidence"),
                args -> toolkit.inspectPaperEvidenceTool().inspectEvidence(args.optionalLong("documentId"),
                        args.optionalString("pdfHandle"), args.requireString("targetType"),
                        args.requireString("target"), args.optionalInt("pageNumber")));

        for (ToolBinding b : extra) {
            put(bindings, b);
        }
        if (bindings.size() < EXPECTED_CALLABLE_COUNT) {
            throw new IllegalStateException("工具注册数量异常：期望 " + EXPECTED_CALLABLE_COUNT
                    + " 个 callable，实际 " + bindings.size() + " 个: " + bindings.keySet());
        }
        return new ToolRegistry(bindings);
    }

    private static void register(Map<String, ToolBinding> bindings, ToolSpecification specification,
            Function<ToolArgs, ToolResult<?>> invoker) {
        put(bindings, new ToolBinding("local." + specification.name(), specification.name(),
                ToolSource.LOCAL, Set.of("local"), true, specification, invoker));
    }

    /** 统一注册入口（A1：元数据集中维护，名称冲突立即失败） */
    public static void put(Map<String, ToolBinding> bindings, ToolBinding binding) {
        if (bindings.putIfAbsent(binding.name(), binding) != null) {
            throw new IllegalStateException("工具名称冲突: " + sanitizeName(binding.name()));
        }
    }

    public static Builder builder() {
        return new Builder();
    }

    /** 供测试/后续来源使用的构建器；{@code expectedCallableCount<=0} 表示不校验数量。 */
    public static final class Builder {
        private final Map<String, ToolBinding> bindings = new LinkedHashMap<>();

        public Builder add(String toolId, ToolSource source, Set<String> labels, boolean readOnly,
                ToolSpecification specification, Function<ToolArgs, ToolResult<?>> invoker) {
            put(bindings, new ToolBinding(toolId, specification.name(), source, labels, readOnly,
                    specification, invoker));
            return this;
        }

        public ToolRegistry build(int expectedCallableCount) {
            if (expectedCallableCount > 0 && bindings.size() != expectedCallableCount) {
                throw new IllegalStateException("工具注册数量异常：应为 " + expectedCallableCount
                        + " 个 callable，实际 " + bindings.size() + " 个: " + bindings.keySet());
            }
            return new ToolRegistry(bindings);
        }
    }

    /** 内部工具标识（不暴露给模型）；未知工具返回 {@code unknown:<name>}。 */
    public String toolId(String toolName) {
        ToolBinding binding = bindings.get(toolName);
        return binding == null ? "unknown:" + sanitizeName(toolName) : binding.toolId();
    }

    public ToolBinding binding(String toolName) {
        return bindings.get(toolName);
    }

    /** 取工具对象上指定方法名的 spec（名字不匹配即启动失败，避免静默错配）。 */
    private static ToolSpecification spec(Object toolObject, String methodName) {
        return ToolSpecifications.toolSpecificationsFrom(toolObject).stream()
                .filter(specification -> specification.name().equals(methodName))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("工具方法未找到: " + methodName
                        + "（可发现: " + ToolSpecifications.toolSpecificationsFrom(toolObject).stream()
                                .map(ToolSpecification::name).toList() + "）"));
    }

    public List<ToolSpecification> specifications() {
        return specifications;
    }

    public Set<String> toolNames() {
        return bindings.keySet();
    }

    public int size() {
        return bindings.size();
    }

    public boolean supports(String toolName) {
        return bindings.containsKey(toolName);
    }

    /**
     * 执行一次工具调用（白名单内）。永不抛出：所有异常都变成结构化失败结果。
     */
    public ToolResult<?> invoke(String toolName, String argumentsJson) {
        ToolBinding binding = bindings.get(toolName);
        if (binding == null) {
            return ToolResult.fail(ToolErrorCode.INVALID_ARGUMENT,
                    "未知工具（不在白名单）: " + sanitizeName(toolName));
        }
        try {
            ToolArgs args = ToolArgs.parse(argumentsJson);
            ToolResult<?> result = binding.invoker().apply(args);
            return result == null
                    ? ToolResult.fail(ToolErrorCode.INTERNAL_ERROR, "工具未返回结果")
                    : result;
        } catch (PaperToolException e) {
            return ToolResult.fail(e.toError());
        } catch (RuntimeException e) {
            return ToolResult.fail(ToolErrorCode.INTERNAL_ERROR,
                    "工具执行失败（" + e.getClass().getSimpleName() + "）");
        }
    }

    /** 只保留安全字符并截断，避免把模型给的任意文本回显/写日志。 */
    private static String sanitizeName(String toolName) {
        if (toolName == null) {
            return "<null>";
        }
        String cleaned = toolName.replaceAll("[^A-Za-z0-9_.-]", "_");
        return cleaned.length() > 40 ? cleaned.substring(0, 40) : cleaned;
    }
}
