package com.example.ragdemo.model.entity;

import lombok.Data;

/** Agent Run 生命周期只读视图（P1-C）：状态 + 取消请求 + 截止是否已过（由数据库时钟判定）。 */
@Data
public class AgentRunLifecycle {

    private String status;
    private Boolean cancelled;
    private Boolean timedOut;
}
