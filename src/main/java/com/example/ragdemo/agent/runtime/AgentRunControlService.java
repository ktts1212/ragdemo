package com.example.ragdemo.agent.runtime;

import org.springframework.stereotype.Service;

import lombok.extern.slf4j.Slf4j;

/**
 * Agent Run 生命周期控制（P1-C）：目前只提供**服务层**取消入口。
 *
 * <p><b>安全边界</b>：系统尚无用户认证体系（P6），因此**不新增匿名 HTTP 端点**。
 * 该服务供受控运维工具/测试调用；接入 HTTP 时必须先接入身份与资源级授权。
 */
@Slf4j
@Service
public class AgentRunControlService {

    private final AgentRunRegistry registry;

    public AgentRunControlService(AgentRunRegistry registry) {
        this.registry = registry;
    }

    /**
     * 请求取消一个 Run（幂等）。
     *
     * <p>语义：
     * <ul>
     *   <li>CREATED ⇒ 直接 CANCELLED（没有执行者）；</li>
     *   <li>RUNNING ⇒ 写入 `cancel_requested_at`，由持有租约的执行者在下一个安全边界收敛；
     *       若执行者已崩溃，则恢复路径在领取前收敛；</li>
     *   <li>已 COMPLETED/FAILED/TIMED_OUT/CANCELLED ⇒ 不回退。</li>
     * </ul>
     */
    public AgentRunRegistry.CancelOutcome cancel(String runId) {
        AgentRunRegistry.CancelOutcome outcome = registry.requestCancel(runId);
        log.info("[agent-lifecycle] 取消请求: runId={}, outcome={}", runId, outcome);
        return outcome;
    }
}
