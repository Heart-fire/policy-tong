package io.github.heartfire.policytong.policy.mcp;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 上游 tools/list 返回并持久化的工具描述；inputSchema 为 JSON Schema 对象。 */
public record McpToolDescriptor(String name, String title, String description, Map<String, Object> inputSchema) {
    public McpToolDescriptor {
        name = name == null ? "" : name.trim();
        title = title == null ? "" : title.trim();
        description = description == null ? "" : description;
        inputSchema = inputSchema == null || inputSchema.isEmpty() ? Map.of("type", "object", "properties", Map.of())
                : java.util.Collections.unmodifiableMap(new LinkedHashMap<>(inputSchema));
    }

    public String schemaJson() {
        try {
            return io.github.heartfire.policytong.policy.document.CorpusFiles.JSON.writeValueAsString(inputSchema);
        } catch (Exception e) {
            return "{\"type\":\"object\",\"properties\":{}}";
        }
    }

    public static McpToolDescriptor fromJson(com.fasterxml.jackson.databind.JsonNode node) {
        Map<String, Object> schema = new LinkedHashMap<>();
        if (node.has("inputSchema") && node.get("inputSchema").isObject()) {
            try {
                @SuppressWarnings("unchecked")
                Map<String, Object> parsed = io.github.heartfire.policytong.policy.document.CorpusFiles.JSON
                        .convertValue(node.get("inputSchema"), LinkedHashMap.class);
                schema = parsed;
            } catch (Exception ignored) {
                schema = new LinkedHashMap<>();
            }
        }
        return new McpToolDescriptor(node.path("name").asText(""), node.path("title").asText(""),
                node.path("description").asText(""), schema);
    }

    public static List<McpToolDescriptor> parseList(String json) {
        if (json == null || json.isBlank()) return List.of();
        try {
            var node = io.github.heartfire.policytong.policy.document.CorpusFiles.JSON.readTree(json);
            if (node == null || !node.isArray()) return List.of();
            var result = new java.util.ArrayList<McpToolDescriptor>();
            for (var item : node) {
                McpToolDescriptor tool = fromJson(item);
                if (!tool.name().isBlank()) result.add(tool);
            }
            return List.copyOf(result);
        } catch (Exception e) {
            return List.of();
        }
    }
}
