package com.example.ragdemo.common;

import org.slf4j.MDC;

/**
 * 请求/任务级日志关联上下文（P1-B）。
 *
 * <p>MDC 字段固定为四个低敏标识：{@code requestId}、{@code taskId}、{@code runId}、{@code jobId}。
 * 业务正文、凭据、用户输入不得写入 MDC。
 *
 * <p>异步线程不会自动继承 ThreadLocal：调用方需显式 {@link #openScope} 并在 finally 中 close。
 */
public final class RequestContext {

    public static final String REQUEST_ID = "requestId";
    public static final String TASK_ID = "taskId";
    public static final String RUN_ID = "runId";
    public static final String JOB_ID = "jobId";

    private RequestContext() {
    }

    public static String currentRequestId() {
        return MDC.get(REQUEST_ID);
    }

    /** 以给定键值开启一个局部作用域；close 时恢复原值（线程复用不泄漏）。 */
    public static Scope openScope(String key, Object value) {
        if (key == null || value == null) {
            return new Scope(key, null);
        }
        String previous = MDC.get(key);
        MDC.put(key, String.valueOf(value));
        return new Scope(key, previous);
    }

    /** 请求级清理：只移除本系统的四个键，避免影响其它框架的 MDC。 */
    public static void clearBusinessKeys() {
        MDC.remove(REQUEST_ID);
        MDC.remove(TASK_ID);
        MDC.remove(RUN_ID);
        MDC.remove(JOB_ID);
    }

    /** 自动恢复上一次的 MDC 值。 */
    public static final class Scope implements AutoCloseable {
        private final String key;
        private final String previous;

        private Scope(String key, String previous) {
            this.key = key;
            this.previous = previous;
        }

        @Override
        public void close() {
            if (key == null) {
                return;
            }
            if (previous == null) {
                MDC.remove(key);
            } else {
                MDC.put(key, previous);
            }
        }
    }
}
