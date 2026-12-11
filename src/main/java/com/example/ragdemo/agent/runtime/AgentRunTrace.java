package com.example.ragdemo.agent.runtime;

import java.util.Map;

import lombok.extern.slf4j.Slf4j;

/**
 * P2-C4：轻量 RunTrace —— 仅在现有日志上补充结构化关联字段，不新建 Trace 存储。
 *
 * 安全约束：只接受 ID/枚举/数字/时长/长度等低敏字段；值统一换行折叠 + 截断，
 * 调用方**禁止**传入 prompt、memory、工具参数/结果原文、Token。
 */
@Slf4j
public final class AgentRunTrace {

    /** 真实模型 usage 不可得时的显式标记（不得用估算冒充）。 */
    public static final String UNAVAILABLE = "UNAVAILABLE";

    private static final int MAX_VALUE_CHARS = 160;

    private AgentRunTrace() {
    }

    public static void event(String eventType, String runId, Map<String, Object> fields) {
        try {
            StringBuilder line = new StringBuilder("[run-trace] event=").append(eventType)
                    .append(" runId=").append(safe(runId));
            if (fields != null) {
                fields.forEach((k, v) -> line.append(' ').append(safe(k)).append('=').append(safeValue(v)));
            }
            log.info(line.toString());
        } catch (RuntimeException ignored) {
            // P2-C4 H5：观测失败不得影响业务，也不得递归记录（静默降级）
        }
    }

    private static String safeValue(Object value) {
        if (value == null) {
            return "null";
        }
        String s = String.valueOf(value).replace('\r', ' ').replace('\n', ' ').trim();
        return s.length() <= MAX_VALUE_CHARS ? s : s.substring(0, MAX_VALUE_CHARS) + "…";
    }

    private static String safe(String s) {
        if (s == null) {
            return "null";
        }
        String cleaned = s.replaceAll("[\\r\\n\\t]", "_");
        return cleaned.length() <= MAX_VALUE_CHARS ? cleaned : cleaned.substring(0, MAX_VALUE_CHARS) + "…";
    }
}
