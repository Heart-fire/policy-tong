package io.github.heartfire.policytong.policy.mcp;

import java.util.Locale;

/** 外部 MCP 服务传输方式；出于命令注入风险禁用 stdio，仅允许远程 HTTP 传输。 */
public enum McpTransportType {
    STREAMABLE_HTTP,
    SSE;

    public static McpTransportType parse(String raw) {
        String text = raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT);
        if (text.isEmpty()) return STREAMABLE_HTTP;
        if ("STDIO".equals(text)) throw new IllegalArgumentException("出于安全原因不支持 stdio 传输");
        return switch (text) {
            case "STREAMABLE_HTTP", "STREAMABLE-HTTP", "HTTP" -> STREAMABLE_HTTP;
            case "SSE" -> SSE;
            default -> throw new IllegalArgumentException("不支持的传输方式：" + raw);
        };
    }
}
