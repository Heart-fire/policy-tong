package io.github.heartfire.policytong.policy.mcp;

/** 一次上游工具调用的规范化结果。 */
public record McpCallResult(boolean success, String output, String error, long durationMs) {
    public static McpCallResult ok(String output, long durationMs) {
        return new McpCallResult(true, output == null ? "" : output, "", durationMs);
    }

    public static McpCallResult fail(String error, long durationMs) {
        return new McpCallResult(false, "", error == null ? "" : error, durationMs);
    }
}
