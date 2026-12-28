package io.github.heartfire.policytong.policy.mcp;

import java.util.List;
import java.util.Map;

/** 单条外部 MCP 连接的协议操作；实现可替换（SDK 或测试伪实现）。 */
public interface McpProtocolClient extends AutoCloseable {
    /** 执行 initialize 握手并返回服务端信息；失败抛异常。 */
    McpServerInfo initialize() throws Exception;

    /** 拉取完整工具目录（自动翻页）。 */
    List<McpToolDescriptor> listTools() throws Exception;

    /** 调用单个工具；协议层失败抛异常，工具业务错误以 success=false 返回。 */
    McpCallResult callTool(String toolName, Map<String, Object> arguments) throws Exception;

    @Override
    void close();
}
