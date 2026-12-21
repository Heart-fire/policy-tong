package io.github.heartfire.policytong.policy.document;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 面向终端用户的原文预览：返回已发布版本的段落块与片段编号，供问答页在原文中定位并高亮引用段落。
 * 只返回展示所需内容，不暴露采集追溯字段（抓取快照、校验值等）。
 */
@Service
public class PolicyDocumentPreviewService {
    private static final int MAX_BLOCKS = 2000;

    private final JdbcTemplate jdbc;

    public PolicyDocumentPreviewService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 未找到版本时返回 null；versionId 非法时抛 IllegalArgumentException。 */
    public Map<String, Object> preview(String versionIdRaw) {
        UUID versionId;
        try {
            versionId = UUID.fromString(versionIdRaw == null ? "" : versionIdRaw.trim());
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("原文标识无效");
        }
        List<Map<String, Object>> docs = jdbc.query("""
                SELECT v.id, v.document_id, v.title, v.blocks::text AS blocks_json,
                       COALESCE(s.manifest_entry->>'final_url', s.url) AS url
                FROM policy_corpus.t_policy_version v
                LEFT JOIN policy_corpus.t_source_capture s ON s.id = v.origin_capture_id
                WHERE v.id = ?
                """, (rs, rowNum) -> {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("versionId", rs.getObject("id", UUID.class).toString());
            row.put("documentId", rs.getObject("document_id", UUID.class).toString());
            row.put("title", rs.getString("title"));
            row.put("sourceUrl", httpUrl(rs.getString("url")));
            row.put("blocksJson", rs.getString("blocks_json"));
            return row;
        }, versionId);
        if (docs.isEmpty()) return null;
        Map<String, Object> document = docs.get(0);
        String blocksJson = (String) document.remove("blocksJson");
        List<Map<String, Object>> blocks = jdbc.query("""
                SELECT id, ordinal, block_id, kind, location, text
                FROM policy_corpus.t_policy_chunk
                WHERE version_id = ?
                ORDER BY ordinal
                LIMIT ?
                """, (rs, rowNum) -> {
            Map<String, Object> block = new LinkedHashMap<>();
            block.put("chunkId", rs.getObject("id", UUID.class).toString());
            block.put("ordinal", rs.getInt("ordinal"));
            block.put("blockId", rs.getString("block_id"));
            block.put("kind", rs.getString("kind"));
            block.put("location", rs.getString("location"));
            block.put("text", rs.getString("text"));
            return block;
        }, versionId, MAX_BLOCKS);
        if (blocks.isEmpty()) blocks = blocksFromJson(blocksJson);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("document", document);
        result.put("blocks", blocks);
        return result;
    }

    /** 反查版本所属知识库，供原文预览做库级读权限校验。 */
    public UUID kbIdOfVersion(String versionIdRaw) {
        UUID versionId;
        try { versionId = UUID.fromString(versionIdRaw == null ? "" : versionIdRaw.trim()); }
        catch (RuntimeException e) { return null; }
        List<UUID> rows = jdbc.query("""
                SELECT d.kb_id FROM policy_corpus.t_policy_version v
                JOIN policy_corpus.t_policy_document d ON d.id = v.document_id
                WHERE v.id = ?
                """, (rs, rowNum) -> rs.getObject(1, UUID.class), versionId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** 片段表缺失时回退到版本解析结构块，只提供按片段文本定位。 */
    static List<Map<String, Object>> blocksFromJson(String blocksJson) {
        if (blocksJson == null || blocksJson.isBlank()) return List.of();
        try {
            JsonNode root = CorpusFiles.JSON.readTree(blocksJson);
            if (root == null || !root.isArray()) return List.of();
            List<Map<String, Object>> blocks = new ArrayList<>();
            int ordinal = 0;
            for (JsonNode node : root) {
                if (blocks.size() >= MAX_BLOCKS) break;
                String text = node.path("text").asText("");
                if (text.isBlank()) continue;
                Map<String, Object> block = new LinkedHashMap<>();
                block.put("chunkId", null);
                block.put("ordinal", ordinal++);
                block.put("blockId", node.path("id").asText(""));
                block.put("kind", node.path("kind").asText("PARAGRAPH"));
                block.put("location", node.path("location").asText(""));
                block.put("text", text);
                blocks.add(block);
            }
            return blocks;
        } catch (IOException e) {
            return List.of();
        }
    }

    private static String httpUrl(String value) {
        if (value == null || value.isBlank()) return null;
        try {
            URI uri = URI.create(value.trim());
            return ("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))
                    && uri.getHost() != null && uri.getUserInfo() == null ? uri.toString() : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
