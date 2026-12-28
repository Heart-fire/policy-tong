package io.github.heartfire.policytong.policy.mcp;

/** MCP 管理或调用错误；status 直接映射为管理接口 HTTP 状态。 */
public class McpException extends RuntimeException {
    private final int status;
    private final String code;

    public McpException(int status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    public int status() {
        return status;
    }

    public String code() {
        return code;
    }

    public static McpException badRequest(String message) {
        return new McpException(400, "MCP_INVALID", message);
    }

    public static McpException notFound(String message) {
        return new McpException(404, "MCP_NOT_FOUND", message);
    }

    public static McpException conflict(String message) {
        return new McpException(409, "MCP_CONFLICT", message);
    }

    public static McpException unavailable(String message) {
        return new McpException(503, "MCP_STORAGE_UNAVAILABLE", message);
    }
}
