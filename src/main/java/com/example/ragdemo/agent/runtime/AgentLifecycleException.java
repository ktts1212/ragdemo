package com.example.ragdemo.agent.runtime;

/**
 * Agent Run 生命周期中断（P1-C）：取消请求或截止时间已到。
 *
 * <p>执行节点在**启动新步骤前**检查；抛出后由 {@link AgentDurableRunService} 用 owner+token
 * 保护地写入终态（CANCELLED / TIMED_OUT），并且**不提交**本轮 Chat/Memory。
 *
 * <p>注意：它只表示"不应再继续"，不表示外部仍在执行的 HTTP/LLM 请求已被强制终止；
 * 迟到结果由终态 CAS + Fencing 拒绝。
 */
public class AgentLifecycleException extends RuntimeException {

    public enum Kind {
        CANCELLED,
        TIMED_OUT
    }

    private final Kind kind;

    public AgentLifecycleException(Kind kind, String message) {
        super(message);
        this.kind = kind;
    }

    public Kind kind() {
        return kind;
    }
}
