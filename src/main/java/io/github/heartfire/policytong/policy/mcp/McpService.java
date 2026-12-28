package io.github.heartfire.policytong.policy.mcp;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/** 外部 MCP 服务配置与目录快照（含服务端凭据，禁止直接序列化下发前端）。 */
public record McpService(
        UUID id,
        String name,
        String description,
        McpTransportType transport,
        String url,
        McpAuthType authType,
        String authHeaderName,
        String authSecret,
        int timeoutMs,
        int retryCount,
        boolean enabled,
        String usageInstructions,
        List<McpToolDescriptor> tools,
        String serverInfoJson,
        OffsetDateTime toolsFetchedAt,
        boolean stale,
        String lastError,
        String createdBy,
        OffsetDateTime createdAt,
        OffsetDateTime updatedAt) {

    public McpService {
        name = name == null ? "" : name.trim();
        description = description == null ? "" : description;
        url = url == null ? "" : url.trim();
        authHeaderName = authHeaderName == null ? "" : authHeaderName.trim();
        authSecret = authSecret == null ? "" : authSecret;
        usageInstructions = usageInstructions == null ? "" : usageInstructions;
        tools = tools == null ? List.of() : List.copyOf(tools);
        serverInfoJson = serverInfoJson == null ? "" : serverInfoJson;
        lastError = lastError == null ? "" : lastError;
        createdBy = createdBy == null ? "" : createdBy;
    }

    public boolean hasSecret() {
        return !authSecret.isBlank();
    }

    /** 认证头名称；未配置认证返回空。 */
    public String credentialHeaderName() {
        return switch (authType) {
            case NONE -> "";
            case BEARER -> "Authorization";
            case HEADER -> authHeaderName.isBlank() ? "X-API-Key" : authHeaderName;
        };
    }

    /** 认证头取值；仅服务端出站请求使用。 */
    public String credentialHeaderValue() {
        return switch (authType) {
            case NONE -> "";
            case BEARER -> "Bearer " + authSecret;
            case HEADER -> authSecret;
        };
    }

    /** 目录可用于运行时：已同步、未过期且工具清单非空。 */
    public boolean catalogUsable() {
        return enabled && !stale && toolsFetchedAt != null && !tools.isEmpty();
    }

    public McpService withStale(boolean value, String error) {
        return new McpService(id, name, description, transport, url, authType, authHeaderName, authSecret,
                timeoutMs, retryCount, enabled, usageInstructions, tools, serverInfoJson, toolsFetchedAt,
                value, error, createdBy, createdAt, updatedAt);
    }
}
