package io.github.heartfire.policytong.controller;

import io.github.heartfire.policytong.policy.kb.ChunkManagementService;
import io.github.heartfire.policytong.policy.kb.KbException;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** 文档详情与分块管理接口：详情、分块列表、编辑/禁用、重建索引、修订历史与回滚。 */
@RestController
@RequestMapping("/ai/kbs/{kbId}/documents/{documentId}")
public class DocumentChunkController {
    public record ChunkUpdateRequest(String text, Boolean isEnabled, Integer expectedRevision, String note) { }

    public record ChunkRevertRequest(Integer revision, Integer expectedRevision) { }

    private final ChunkManagementService service;

    public DocumentChunkController(ChunkManagementService service) {
        this.service = service;
    }

    @GetMapping
    public Map<String, Object> detail(@PathVariable String kbId, @PathVariable String documentId,
                                      HttpServletRequest request) throws SQLException {
        return service.documentDetail(KnowledgeBaseController.caller(request), uuid(kbId, "知识库标识无效"),
                uuid(documentId, "文档标识无效"));
    }

    @GetMapping("/chunks")
    public Map<String, Object> chunks(@PathVariable String kbId, @PathVariable String documentId,
                                      @RequestParam(defaultValue = "1") int page,
                                      @RequestParam(defaultValue = "50") int size,
                                      HttpServletRequest request) throws SQLException {
        return service.listChunks(KnowledgeBaseController.caller(request), uuid(kbId, "知识库标识无效"),
                uuid(documentId, "文档标识无效"), page, size);
    }

    @PutMapping("/chunks/{chunkId}")
    public Map<String, Object> updateChunk(@PathVariable String kbId, @PathVariable String documentId,
                                           @PathVariable String chunkId, @RequestBody ChunkUpdateRequest body,
                                           HttpServletRequest request) throws SQLException {
        if (body == null) throw KbException.badRequest("INVALID_REQUEST", "请求体不能为空");
        return service.updateChunk(KnowledgeBaseController.caller(request), uuid(kbId, "知识库标识无效"),
                uuid(documentId, "文档标识无效"), uuid(chunkId, "分块标识无效"),
                body.text(), body.isEnabled(), body.expectedRevision(), body.note());
    }

    @GetMapping("/chunks/{chunkId}/revisions")
    public List<Map<String, Object>> revisions(@PathVariable String kbId, @PathVariable String documentId,
                                               @PathVariable String chunkId,
                                               HttpServletRequest request) throws SQLException {
        var rows = service.revisions(KnowledgeBaseController.caller(request), uuid(kbId, "知识库标识无效"),
                uuid(documentId, "文档标识无效"), uuid(chunkId, "分块标识无效"));
        return rows.stream().map(row -> {
            Map<String, Object> item = new java.util.LinkedHashMap<String, Object>();
            item.put("id", row.id().toString());
            item.put("revision", row.revision());
            item.put("text", row.text());
            item.put("contextHeader", row.contextHeader());
            item.put("isEnabled", row.enabled());
            item.put("editorId", row.editorId());
            item.put("editNote", row.editNote());
            item.put("createdAt", row.createdAt());
            return item;
        }).toList();
    }

    @PostMapping("/chunks/{chunkId}/revert")
    public Map<String, Object> revertChunk(@PathVariable String kbId, @PathVariable String documentId,
                                           @PathVariable String chunkId, @RequestBody ChunkRevertRequest body,
                                           HttpServletRequest request) throws SQLException {
        if (body == null || body.revision() == null) throw KbException.badRequest("INVALID_REQUEST", "请选择要回滚的历史版本");
        return service.revertChunk(KnowledgeBaseController.caller(request), uuid(kbId, "知识库标识无效"),
                uuid(documentId, "文档标识无效"), uuid(chunkId, "分块标识无效"),
                body.revision(), body.expectedRevision());
    }

    @ExceptionHandler(KbException.class)
    public ResponseEntity<Map<String, Object>> handleKbException(KbException e) {
        return ResponseEntity.status(e.status()).body(Map.of("code", e.code(), "message", e.getMessage()));
    }

    @ExceptionHandler(SQLException.class)
    public ResponseEntity<Map<String, Object>> handleSqlException(SQLException e) {
        return ResponseEntity.status(500).body(Map.of("code", "CHUNK_STORAGE_ERROR", "message", "分块数据访问失败"));
    }

    private static UUID uuid(String raw, String message) {
        try { return UUID.fromString(raw == null ? "" : raw.trim()); }
        catch (IllegalArgumentException e) { throw KbException.badRequest("INVALID_ID", message); }
    }
}
