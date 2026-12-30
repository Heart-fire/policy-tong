package io.github.heartfire.policytong.policy.agent;

import org.springframework.ai.document.Document;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 工具执行结果：output 为完整工具输出（最新一轮原样回放给模型），documents 进入统一证据池，details 为结构化展示数据并由 ToolMessageCompactor 生成历史轮次的压缩摘要。 */
public record ToolResult(boolean success, String output, String error, List<Document> documents,
                         Map<String, Object> details) {
    public ToolResult {
        output = output == null ? "" : output;
        error = error == null ? "" : error;
        documents = documents == null ? List.of() : List.copyOf(documents);
        details = details == null || details.isEmpty() ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(details));
    }

    public ToolResult(boolean success, String output, String error, List<Document> documents) {
        this(success, output, error, documents, Map.of());
    }

    public static ToolResult ok(String output, List<Document> documents) {
        return new ToolResult(true, output, "", documents, Map.of());
    }

    public static ToolResult ok(String output, List<Document> documents, Map<String, Object> details) {
        return new ToolResult(true, output, "", documents, details);
    }

    public static ToolResult ok(String output) {
        return ok(output, List.of());
    }

    public static ToolResult fail(String error) {
        return new ToolResult(false, "", error == null ? "" : error, List.of(), Map.of());
    }
}
