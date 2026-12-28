package io.github.heartfire.policytong.policy.mcp;

/** 管理端新建/更新外部 MCP 服务的请求体；authSecret 留空表示不修改已有凭据。 */
public record McpServiceCommand(
        String name,
        String description,
        String transport,
        String url,
        String authType,
        String authHeaderName,
        String authSecret,
        Integer timeoutMs,
        Integer retryCount,
        Boolean enabled,
        String usageInstructions) {
}
