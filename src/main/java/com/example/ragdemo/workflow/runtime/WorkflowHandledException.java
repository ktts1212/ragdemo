package com.example.ragdemo.workflow.runtime;

/**
 * 已被协调层"分类并写入状态"的执行异常（P1-A / R-B1）。
 *
 * <p>语义：异常的**状态转换已经由 {@link WorkflowExecutionCoordinator} 完成**
 * （`failed` / `retry_wait` / 失权不写）。上层 Service 收到本异常时**只能记录日志**，
 * 不得再做无条件兜底写入，否则会覆盖协调层的决定。
 *
 * <p>本类不替代 {@link FailureClassifier}：分类结果通过 {@link #kind()} 暴露，便于日志与测试断言。
 */
public class WorkflowHandledException extends RuntimeException {

    private final FailureClassifier.Kind kind;
    private final String code;

    public WorkflowHandledException(FailureClassifier.Kind kind, String code, String message, Throwable cause) {
        super(message, cause);
        this.kind = kind;
        this.code = code;
    }

    public FailureClassifier.Kind kind() {
        return kind;
    }

    public String code() {
        return code;
    }
}
