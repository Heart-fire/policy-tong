package io.github.heartfire.policytong.policy.agent;

import com.fasterxml.jackson.databind.JsonNode;

/** 深度思考可调用的只读工具。inputSchema 为 JSON Schema 字符串，用于模型 function calling。 */
public interface AgentTool {
    String name();

    String description();

    String inputSchema();

    /** 只读工具可在同一轮内并行执行。 */
    default boolean readOnly() {
        return true;
    }

    default long timeoutMs() {
        return 60_000L;
    }

    ToolResult execute(ToolContext context, JsonNode arguments) throws Exception;
}
