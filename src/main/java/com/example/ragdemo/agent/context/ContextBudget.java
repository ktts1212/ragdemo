package com.example.ragdemo.agent.context;

import java.util.List;

import com.example.ragdemo.agent.model.AgentMessage;

import dev.langchain4j.agent.tool.ToolSpecification;

/**
 * P2-C2：单次请求的 token 预算与近似估算。
 *
 * <p><b>近似说明</b>：使用 {@code chars / charsPerToken} 估算（含消息与 schema 结构开销），
 * 不是精确 tokenizer；因此必须配置输出预留与安全余量。估算器可替换实现，不影响调用方。
 */
public record ContextBudget(int modelWindow, int outputReserve, int safetyMargin, int charsPerToken) {

    public static ContextBudget from(ContextProperties p) {
        return new ContextBudget(Math.max(1, p.getModelWindow()),
                Math.max(0, p.getOutputReserve()), Math.max(0, p.getSafetyMargin()),
                Math.max(1, p.getCharsPerToken()));
    }

    /** 可用输入预算 = 窗口 - 输出预留 - 安全余量。 */
    public int inputLimit() {
        return Math.max(1, modelWindow - outputReserve - safetyMargin);
    }

    /** 中文按 ~1 字 1 token、其余按 charsPerToken 保守估算；非精确 tokenizer（UNCALIBRATED）。 */
    private int estimateText(String s) {
        if (s == null || s.isEmpty()) {
            return 0;
        }
        int cjk = 0;
        for (int i = 0; i < s.length(); i++) {
            if (Character.UnicodeScript.of(s.charAt(i)) == Character.UnicodeScript.HAN) {
                cjk++;
            }
        }
        int rest = s.length() - cjk;
        return cjk + (rest + Math.max(1, charsPerToken) - 1) / Math.max(1, charsPerToken);
    }

    public int estimateTokens(List<AgentMessage> messages, List<ToolSpecification> specs) {
        long tokens = 0;
        if (messages != null) {
            for (AgentMessage m : messages) {
                tokens += 2; // 结构开销
                tokens += estimateText(m.text());
                if (m.toolCalls() != null) {
                    tokens += m.toolCalls().size() * 6;
                }
            }
        }
        if (specs != null) {
            for (ToolSpecification s : specs) {
                tokens += 8;
                tokens += estimateText(s.name());
                tokens += estimateText(s.description());
                tokens += s.parameters() == null ? 0 : estimateText(s.parameters().toString());
            }
        }
        return (int) Math.max(1, tokens);
    }
}
