package io.github.heartfire.policytong.policy.agent.tools;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.heartfire.policytong.policy.agent.AgentTool;
import io.github.heartfire.policytong.policy.agent.ToolContext;
import io.github.heartfire.policytong.policy.agent.ToolResult;
import io.github.heartfire.policytong.policy.document.PolicyCorpusRepository;
import org.springframework.ai.document.Document;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** 深度思考工具：按分块、文档或位置读取已发布政策原文片段及相邻条款。 */
@Component
public class ReadDocumentChunkTool implements AgentTool {
    private final PolicyCorpusRepository repository;
    private final PolicyCorpusRepository.Profile profile;

    public ReadDocumentChunkTool(PolicyCorpusRepository repository, PolicyCorpusRepository.Profile profile) {
        this.repository = repository;
        this.profile = profile;
    }

    @Override
    public String name() {
        return "read_document_chunk";
    }

    @Override
    public String description() {
        return "读取授权知识库内已发布政策文档的指定原文片段或相邻条款，返回片段ID、标题、位置与内容摘要；"
                + "完整正文进入证据池供最终回答引用。"
                + "可传 chunkId（优先）、documentId + location（如“第五条”）或仅 documentId；"
                + "includeNeighbors=true 时返回前后相邻片段，用于核对跨段条件。只读操作。";
    }

    @Override
    public String inputSchema() {
        return """
                {"type":"object","properties":{
                  "chunkId":{"type":"string","description":"分块 ID，来自 search_knowledge 返回结果"},
                  "documentId":{"type":"string","description":"文档 ID；未提供 chunkId 时使用"},
                  "location":{"type":"string","description":"章节或条款位置关键字，例如“第五条”"},
                  "includeNeighbors":{"type":"boolean","description":"是否返回相邻条款，默认 false"}
                }}
                """;
    }

    @Override
    public ToolResult execute(ToolContext context, JsonNode arguments) throws Exception {
        UUID chunkId = uuid(arguments.path("chunkId").asText(""), "chunkId");
        UUID documentId = uuid(arguments.path("documentId").asText(""), "documentId");
        String location = arguments.path("location").asText("").strip();
        boolean includeNeighbors = arguments.path("includeNeighbors").asBoolean(false);
        if (chunkId == null && documentId == null) return ToolResult.fail("需要提供 chunkId 或 documentId");
        List<Document> documents = repository.readPublishedChunks(profile, context.kbScope(), chunkId, documentId,
                location, includeNeighbors, 6).stream().filter(context::accepts).toList();
        if (documents.isEmpty()) {
            Map<String, Object> empty = new LinkedHashMap<>();
            empty.put("kind", "read_document");
            empty.put("count", 0);
            empty.put("items", List.of());
            return ToolResult.ok("未找到可读取的已发布片段（可能超出授权范围或位置不存在）。", List.of(), empty);
        }
        StringBuilder output = new StringBuilder("读取到 " + documents.size() + " 条原文片段：\n");
        List<Map<String, Object>> items = new java.util.ArrayList<>();
        for (Document document : documents) {
            Map<String, Object> metadata = document.getMetadata();
            String title = String.valueOf(metadata.getOrDefault("title", "未命名资料"));
            String itemLocation = String.valueOf(metadata.getOrDefault("location", "未知"));
            output.append("- [chunkId=").append(document.getId()).append(" | documentId=")
                    .append(metadata.getOrDefault("document_id", "")).append("] 《")
                    .append(title).append("》 位置：")
                    .append(itemLocation).append(" | 地区：")
                    .append(metadata.getOrDefault("region", "未标注")).append("\n  ")
                    .append(document.getText() == null ? "" : document.getText()).append("\n");
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("chunkId", document.getId());
            item.put("documentId", metadata.getOrDefault("document_id", ""));
            item.put("title", title);
            item.put("location", itemLocation);
            item.put("region", metadata.getOrDefault("region", ""));
            item.put("snippet", SearchKnowledgeTool.abbreviate(document.getText(), 180));
            items.add(item);
        }
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("kind", "read_document");
        details.put("count", items.size());
        details.put("items", items);
        return ToolResult.ok(output.toString(), documents, details);
    }

    private static UUID uuid(String value, String field) {
        if (value == null || value.isBlank()) return null;
        try {
            return UUID.fromString(value.strip());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(field + " 不是合法 UUID");
        }
    }
}
