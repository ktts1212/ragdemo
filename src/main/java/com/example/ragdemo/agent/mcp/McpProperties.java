package com.example.ragdemo.agent.mcp;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import lombok.Data;

/**
 * P2-A2：MCP 配置（按 server 独立开关/URL/Header/Allowlist）。
 *
 * <pre>
 * rag:
 *   mcp:
 *     enabled: true
 *     timeout-ms: 20000
 *     servers:
 *       github:
 *         url: https://api.githubcopilot.com/mcp/x/repos/readonly
 *         headers:
 *           Authorization: "Bearer ${GITHUB_MCP_TOKEN:}"
 *         allowlist: [search_repositories, search_code, get_file_contents]
 *       exa:
 *         url: https://mcp.exa.ai/mcp
 *         allowlist: [web_search_exa, web_fetch_exa]
 *       paper-search:
 *         url: ${PAPER_SEARCH_MCP_URL:http://127.0.0.1:18080/mcp}
 *         allowlist: [...]
 * </pre>
 */
@Data
@Component
@ConfigurationProperties(prefix = "rag.mcp")
public class McpProperties {

    /** 总开关；默认关闭，避免未配置时意外外连。 */
    private boolean enabled = false;

    /** 全局请求超时（毫秒）；server 未单独配置时使用。 */
    private long timeoutMs = 20_000;

    /** 兼容既有 flat 配置：rag.mcp.github.{url, token}（本地 profile 已配置，不迁移不覆盖）。 */
    private Github github = new Github();

    @Data
    public static class Github {
        private String url;
        private String token;
    }

    /** server 名 → 配置。名同时用于工具命名空间 {@code mcp.<name>.<tool>}。 */
    private Map<String, Server> servers = new LinkedHashMap<>();

    @Data
    public static class Server {
        /** 单 server 开关（总开关为 true 时才生效）。 */
        private boolean enabled = true;
        /** Streamable HTTP 端点。 */
        private String url;
        /** 附加 HTTP Header（如 Authorization: Bearer xxx）。禁止提交真实值。 */
        private Map<String, String> headers = new LinkedHashMap<>();
        /** 暴露白名单（原始 MCP 工具名）。为空表示不暴露任何工具。 */
        private List<String> allowlist = new ArrayList<>();
        /** 可选覆盖全局超时。 */
        private Long timeoutMs;
    }
}
