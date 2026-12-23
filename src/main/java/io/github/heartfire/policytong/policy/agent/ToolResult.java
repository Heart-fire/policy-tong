package io.github.heartfire.policytong.policy.agent;

import org.springframework.ai.document.Document;

import java.util.List;

/** 工具执行结果：output 返回给模型，documents 进入统一证据池。 */
public record ToolResult(boolean success, String output, String error, List<Document> documents) {
    public ToolResult {
        output = output == null ? "" : output;
        error = error == null ? "" : error;
        documents = documents == null ? List.of() : List.copyOf(documents);
    }

    public static ToolResult ok(String output, List<Document> documents) {
        return new ToolResult(true, output, "", documents);
    }

    public static ToolResult ok(String output) {
        return ok(output, List.of());
    }

    public static ToolResult fail(String error) {
        return new ToolResult(false, "", error == null ? "" : error, List.of());
    }
}
