package com.example.ragdemo.metrics;

import java.util.concurrent.TimeUnit;

import org.springframework.stereotype.Component;

import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;

/**
 * 业务指标门面（P1-B）。
 *
 * <p>标签纪律：**只允许低基数、受控值**（outcome / operation / tool / result）。
 * 严禁把 requestId、taskId、runId、documentId、用户输入、自由文本错误信息放进 tag。
 *
 * <p>埋点失败绝不影响业务：所有方法内部捕获异常（仅 debug 日志）。
 */
@Slf4j
@Component
public class RagMetrics {

    public static final String INGESTION_TASKS = "rag.ingestion.tasks";
    public static final String INGESTION_DURATION = "rag.ingestion.duration";
    public static final String AGENT_RUNS = "rag.agent.runs";
    public static final String AGENT_DURATION = "rag.agent.duration";
    public static final String TOOL_CALLS = "rag.agent.tool.calls";
    public static final String TOOL_DURATION = "rag.agent.tool.duration";
    public static final String MEMORY_JOBS = "rag.memory.jobs";
    public static final String MEMORY_JOB_DURATION = "rag.memory.job.duration";
    public static final String EXTERNAL_CALLS = "rag.external.calls";
    public static final String EXTERNAL_DURATION = "rag.external.duration";

    private final MeterRegistry registry;

    public RagMetrics(MeterRegistry registry) {
        this.registry = registry;
    }

    /** 入库任务终态/重试/失权（每次执行恰好一次）。 */
    public void ingestion(String outcome, long durationMs) {
        try {
            registry.counter(INGESTION_TASKS, "outcome", outcome).increment();
            if (durationMs >= 0) {
                registry.timer(INGESTION_DURATION, "outcome", outcome).record(durationMs, TimeUnit.MILLISECONDS);
            }
        } catch (RuntimeException e) {
            log.debug("[metrics] ingestion 埋点失败: {}", e.toString());
        }
    }

    /** Agent Run 结果（只统计实际执行，不统计终态重入）。 */
    public void agent(String outcome, long durationMs) {
        try {
            registry.counter(AGENT_RUNS, "outcome", outcome).increment();
            if (durationMs >= 0) {
                registry.timer(AGENT_DURATION, "outcome", outcome).record(durationMs, TimeUnit.MILLISECONDS);
            }
        } catch (RuntimeException e) {
            log.debug("[metrics] agent 埋点失败: {}", e.toString());
        }
    }

    /** Tool 调用（tool 名限定为已注册的 7 个 callable；result=ok/error）。 */
    public void tool(String tool, boolean ok, long durationMs) {
        try {
            String safeTool = tool == null || tool.isBlank() ? "unknown" : tool;
            registry.counter(TOOL_CALLS, "tool", safeTool, "result", ok ? "ok" : "error").increment();
            registry.timer(TOOL_DURATION, "tool", safeTool).record(Math.max(0, durationMs), TimeUnit.MILLISECONDS);
        } catch (RuntimeException e) {
            log.debug("[metrics] tool 埋点失败: {}", e.toString());
        }
    }

    /** 记忆提取任务结果（done/failed）。 */
    public void memory(String outcome, long durationMs) {
        try {
            registry.counter(MEMORY_JOBS, "outcome", outcome).increment();
            if (durationMs >= 0) {
                registry.timer(MEMORY_JOB_DURATION, "outcome", outcome).record(durationMs, TimeUnit.MILLISECONDS);
            }
        } catch (RuntimeException e) {
            log.debug("[metrics] memory 埋点失败: {}", e.toString());
        }
    }

    /** 外部依赖（dependency=marker/embedding/llm；operation=parse/embed/chat；result=ok/error）。 */
    public void external(String dependency, String operation, boolean ok, long durationMs) {
        try {
            String dep = dependency == null ? "unknown" : dependency;
            String op = operation == null ? "call" : operation;
            registry.counter(EXTERNAL_CALLS, "dependency", dep, "operation", op, "result", ok ? "ok" : "error")
                    .increment();
            registry.timer(EXTERNAL_DURATION, "dependency", dep, "operation", op)
                    .record(Math.max(0, durationMs), TimeUnit.MILLISECONDS);
        } catch (RuntimeException e) {
            log.debug("[metrics] external 埋点失败: {}", e.toString());
        }
    }
}
