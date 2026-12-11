package com.example.ragdemo.agent.context;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import lombok.Data;

/** P2-C2：单次 LLM 请求的上下文预算配置（与 Run 级预算相互独立）。 */
@Data
@Component
@ConfigurationProperties(prefix = "rag.agent.context")
public class ContextProperties {

    /** 是否启用 ContextBuilder 的 token 预算与裁剪（false=保持旧行为）。 */
    private boolean enabled = true;

    /** 模型上下文窗口（token）。默认值偏保守；请按实际模型配置覆盖。 */
    private int modelWindow = 64_000;

    /** 为模型输出预留的 token。 */
    private int outputReserve = 4_000;

    /** 安全余量（协议/模板/估算误差）。 */
    private int safetyMargin = 1_000;

    /** 近似换算：字符/token。仅用于估算，不是精确 tokenizer。 */
    private int charsPerToken = 4;
}
