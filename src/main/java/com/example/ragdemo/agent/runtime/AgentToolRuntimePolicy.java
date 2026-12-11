package com.example.ragdemo.agent.runtime;

import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import com.example.ragdemo.agent.model.AgentTraceEntry;
import com.example.ragdemo.agent.tools.model.ToolErrorCode;
import com.example.ragdemo.agent.tools.model.ToolResult;

/**
 * P2-C3：工具执行运行时策略（最小实现）。
 *
 * <ul>
 *   <li><b>有界等待</b>：Local/统一 invoke 在固定大小线程池中执行，超时返回 {@code TIMEOUT}。
 *       注意：{@code Future.cancel(true)} 只是中断请求，**不保证**底层阻塞/远程操作已经停止。</li>
 *   <li><b>资源有界</b>：4 线程 + 32 队列 + AbortPolicy；拒绝时返回 {@code TOOL_BUSY}，绝不无界建线程。</li>
 *   <li><b>连续失败</b>：从持久化 trace 推导（不新增状态字段），同一工具连续失败达到阈值后拒绝继续调用。</li>
 * </ul>
 *
 * 配置（系统属性，缺省即安全默认）：{@code rag.agent.tool-timeout-ms=60000}、
 * {@code rag.agent.max-consecutive-tool-failures=3}。
 */
public final class AgentToolRuntimePolicy {

    public static final long TOOL_TIMEOUT_MS = Long.getLong("rag.agent.tool-timeout-ms", 60_000L);
    public static final int MAX_CONSECUTIVE_FAILURES =
            Integer.getInteger("rag.agent.max-consecutive-tool-failures", 3);

    private static final AtomicInteger SEQ = new AtomicInteger();
    private static final ThreadPoolExecutor POOL = new ThreadPoolExecutor(
            4, 4, 60, TimeUnit.SECONDS,
            new java.util.concurrent.ArrayBlockingQueue<>(32),
            r -> {
                Thread t = new Thread(r, "agent-tool-" + SEQ.incrementAndGet());
                t.setDaemon(true);
                return t;
            },
            new ThreadPoolExecutor.AbortPolicy());

    private AgentToolRuntimePolicy() {
    }

    public static ToolResult<?> invokeWithTimeout(ToolRegistry registry, String toolName, String argumentsJson,
            long timeoutMs) {
        if (timeoutMs <= 0) {
            return ToolResult.fail(ToolErrorCode.TIMEOUT, "TOOL_TIMEOUT: no remaining time for " + toolName);
        }
        Future<ToolResult<?>> future;
        try {
            future = POOL.submit(() -> registry.invoke(toolName, argumentsJson));
        } catch (RejectedExecutionException e) {
            return ToolResult.fail(ToolErrorCode.LIMIT_EXCEEDED, "TOOL_BUSY: executor saturated");
        }
        try {
            return future.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            future.cancel(true);
            removeQueued(future); // H2：未开始的排队任务立即释放队列槽位（FutureTask 已取消则永不会执行）
            return ToolResult.fail(ToolErrorCode.TIMEOUT,
                    "TOOL_TIMEOUT: " + toolName + " exceeded " + timeoutMs
                            + "ms (interrupt requested; underlying work may still run)");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            future.cancel(true);
            removeQueued(future);
            return ToolResult.fail(ToolErrorCode.TIMEOUT, "TOOL_INTERRUPTED: " + toolName);
        } catch (ExecutionException e) {
            return ToolResult.fail(ToolErrorCode.INTERNAL_ERROR,
                    "TOOL_EXECUTION_FAILED: " + e.getCause().getClass().getSimpleName());
        }
    }

    private static void removeQueued(Future<?> future) {
        if (future instanceof Runnable runnable) {
            POOL.remove(runnable);
        }
    }

    /** 仅供测试：直接提交以构造真实饱和（生产路径必须走 invokeWithTimeout）。 */
    static java.util.concurrent.Future<?> submitRaw(java.util.concurrent.Callable<?> task) {
        return POOL.submit(task);
    }

    /** 仅供诊断/测试：当前活跃线程与排队长度（有界）。 */
    public static int activeCount() {
        return POOL.getActiveCount();
    }

    public static int queuedCount() {
        return POOL.getQueue().size();
    }

    /** 统计 trace 末尾"同一工具"的连续失败次数；遇到 OK/其他工具即停止。 */
    public static int consecutiveFailures(List<AgentTraceEntry> trace, String toolName) {
        if (trace == null || toolName == null) {
            return 0;
        }
        int count = 0;
        for (int i = trace.size() - 1; i >= 0; i--) {
            AgentTraceEntry e = trace.get(i);
            if (e == null || !toolName.equals(e.toolName())) {
                break;
            }
            String outcome = e.outcome() == null ? "" : e.outcome();
            if (outcome.startsWith("ERROR:") || outcome.startsWith("TIMEOUT")) {
                count++;
            } else {
                break;
            }
        }
        return count;
    }

    /**
     * Breaker streak: counts DISTINCT consecutive failure kinds for the same tool.
     * Four identical parallel argument errors in one LLM turn therefore count once,
     * while a loop of varied errors still trips the breaker. Raw per-call counting
     * remains available via {@link #consecutiveFailures}.
     */
    public static int distinctConsecutiveFailureKinds(List<AgentTraceEntry> trace, String toolName) {
        if (trace == null || toolName == null) {
            return 0;
        }
        java.util.Set<String> kinds = new java.util.LinkedHashSet<>();
        for (int i = trace.size() - 1; i >= 0; i--) {
            AgentTraceEntry e = trace.get(i);
            if (e == null || !toolName.equals(e.toolName())) {
                break;
            }
            String outcome = e.outcome() == null ? "" : e.outcome();
            if (outcome.startsWith("ERROR:") || outcome.startsWith("TIMEOUT")) {
                kinds.add(outcome);
            } else {
                break;
            }
        }
        return kinds.size();
    }
}
