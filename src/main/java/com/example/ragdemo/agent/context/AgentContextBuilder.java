package com.example.ragdemo.agent.context;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import org.springframework.stereotype.Component;

import com.example.ragdemo.agent.model.AgentMessage;
import com.example.ragdemo.agent.model.AgentMessageRole;

import dev.langchain4j.agent.tool.ToolSpecification;

/**
 * P2-C2（Hardening）：每轮 LLM 输入的**唯一**构建入口（无状态）。
 *
 * <ul>
 *   <li><b>顺序不变</b>：选中消息按原始索引输出；无需裁剪时原样透传。</li>
 *   <li><b>原子分组</b>：AI(tool_calls) 与其后连续匹配的 TOOL 结果为一组；支持一个 AI 多个 call。</li>
 *   <li><b>强制保留</b>：全部 SYSTEM + 最后一条 USER（当前任务）；更早 USER（历史/L3）可裁剪。</li>
 *   <li><b>孤立 TOOL</b>：不进入任何分组（不可保留），计入 dropped。</li>
 *   <li>超预算：从最新分组向前选，按原始顺序输出；必需部分仍超限 → EXCEEDED。</li>
 * </ul>
 */
@Component
public class AgentContextBuilder {

    public enum Status {
        DISABLED, OK, TRIMMED, EXCEEDED
    }

    public record ModelContext(List<AgentMessage> messages, List<ToolSpecification> toolSpecifications,
            int estimatedInputTokens, int reservedOutputTokens, Status status, int droppedMessages) {
    }

    private record Unit(int startIndex, List<AgentMessage> messages, boolean mandatory) {
    }

    private final boolean enabled;
    private final ContextBudget budget;

    public AgentContextBuilder(ContextProperties properties) {
        this.enabled = properties.isEnabled();
        this.budget = ContextBudget.from(properties);
    }

    public ModelContext build(List<AgentMessage> stateMessages, List<ToolSpecification> specs) {
        List<AgentMessage> source = List.copyOf(stateMessages == null ? List.of() : stateMessages);
        List<ToolSpecification> tools = List.copyOf(specs == null ? List.of() : specs);
        int estimate = budget.estimateTokens(source, tools);
        if (!enabled) {
            return new ModelContext(source, tools, estimate, 0, Status.DISABLED, 0);
        }
        int lastUser = lastUserIndex(source);
        List<Unit> units = buildUnits(source, lastUser);
        int keptInUnits = units.stream().mapToInt(u -> u.messages().size()).sum();
        int orphans = source.size() - keptInUnits;
        if (estimate <= budget.inputLimit() && orphans == 0) {
            return new ModelContext(source, tools, estimate, budget.outputReserve(), Status.OK, 0);
        }
        if (estimate <= budget.inputLimit()) {
            List<AgentMessage> sanitized = flatten(units);
            return new ModelContext(sanitized, tools, budget.estimateTokens(sanitized, tools),
                    budget.outputReserve(), Status.TRIMMED, orphans);
        }

        List<Unit> mandatory = units.stream().filter(Unit::mandatory).toList();
        int mandatoryTokens = budget.estimateTokens(flatten(mandatory), tools);
        if (mandatoryTokens > budget.inputLimit()) {
            List<AgentMessage> onlyMandatory = flatten(mandatory);
            return new ModelContext(onlyMandatory, tools, mandatoryTokens,
                    budget.outputReserve(), Status.EXCEEDED, source.size() - onlyMandatory.size());
        }

        List<Unit> selected = new ArrayList<>(mandatory);
        for (int i = units.size() - 1; i >= 0; i--) {
            Unit unit = units.get(i);
            if (unit.mandatory()) {
                continue;
            }
            List<Unit> candidate = new ArrayList<>(selected);
            candidate.add(unit);
            if (budget.estimateTokens(flatten(candidate), tools) <= budget.inputLimit()) {
                selected.add(unit);
            }
        }
        List<AgentMessage> result = flatten(selected);
        return new ModelContext(result, tools, budget.estimateTokens(result, tools),
                budget.outputReserve(), Status.TRIMMED, source.size() - result.size());
    }

    private static List<Unit> buildUnits(List<AgentMessage> source, int lastUserIndex) {
        List<Unit> units = new ArrayList<>();
        for (int i = 0; i < source.size(); i++) {
            AgentMessage m = source.get(i);
            if (m.role() == AgentMessageRole.TOOL) {
                continue; // 只作为 AI 分组的一部分；否则视为孤立 TOOL
            }
            boolean mandatory = m.role() == AgentMessageRole.SYSTEM || i == lastUserIndex;
            if (m.role() == AgentMessageRole.AI && !m.toolCalls().isEmpty()) {
                List<AgentMessage> group = new ArrayList<>();
                group.add(m);
                Set<String> pending = new LinkedHashSet<>();
                m.toolCalls().forEach(c -> pending.add(c.id()));
                int start = i;
                int j = i + 1;
                while (j < source.size() && source.get(j).role() == AgentMessageRole.TOOL) {
                    AgentMessage t = source.get(j);
                    if (pending.remove(t.toolCallId())) {
                        group.add(t);
                        i = j;
                        j++;
                    } else {
                        break;
                    }
                }
                units.add(new Unit(start, group, mandatory));
            } else {
                units.add(new Unit(i, List.of(m), mandatory));
            }
        }
        return units;
    }

    private static List<AgentMessage> flatten(List<Unit> units) {
        List<Unit> ordered = new ArrayList<>(units);
        ordered.sort(Comparator.comparingInt(Unit::startIndex));
        List<AgentMessage> out = new ArrayList<>();
        for (Unit u : ordered) {
            out.addAll(u.messages());
        }
        return out;
    }

    private static int lastUserIndex(List<AgentMessage> source) {
        for (int i = source.size() - 1; i >= 0; i--) {
            if (source.get(i).role() == AgentMessageRole.USER) {
                return i;
            }
        }
        return -1;
    }

    public int inputLimit() {
        return budget.inputLimit();
    }

    public ContextBudget budget() {
        return budget;
    }
}
