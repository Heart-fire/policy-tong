package io.github.heartfire.policytong.policy.mcp;

import java.util.Locale;

/** 入站外部 MCP 服务的认证方式；OAuth 2.0 暂不支持。 */
public enum McpAuthType {
    NONE,
    BEARER,
    HEADER;

    public static McpAuthType parse(String raw) {
        String text = raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT);
        if (text.isEmpty()) return NONE;
        return switch (text) {
            case "NONE" -> NONE;
            case "BEARER", "API_KEY" -> BEARER;
            case "HEADER", "CUSTOM_HEADER" -> HEADER;
            default -> throw new IllegalArgumentException("不支持的认证方式：" + raw);
        };
    }
}
