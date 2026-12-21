package io.github.heartfire.policytong.controller;

import io.github.heartfire.policytong.policy.document.PolicyDocumentPreviewService;
import io.github.heartfire.policytong.policy.kb.KbAccessService;
import io.github.heartfire.policytong.policy.kb.KbException;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.sql.SQLException;
import java.util.Map;
import java.util.UUID;

/** 引用原文预览：按版本所属知识库校验读权限，防止通过版本标识越权读取私有库原文。 */
@RestController
@RequestMapping("/ai/documents")
public class PolicyDocumentController {
    private final PolicyDocumentPreviewService previewService;
    private final KbAccessService kbAccess;

    public PolicyDocumentController(PolicyDocumentPreviewService previewService, KbAccessService kbAccess) {
        this.previewService = previewService;
        this.kbAccess = kbAccess;
    }

    @GetMapping("/{versionId}/preview")
    public Map<String, Object> preview(@PathVariable String versionId, HttpServletRequest request) {
        UUID kbId = previewService.kbIdOfVersion(versionId);
        if (kbId != null) {
            try { kbAccess.requireReadable(KnowledgeBaseController.caller(request), kbId); }
            catch (SQLException e) { throw new ResponseStatusException(HttpStatus.INTERNAL_SERVER_ERROR, "知识库权限校验失败"); }
        }
        Map<String, Object> preview;
        try {
            preview = previewService.preview(versionId);
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "原文标识无效");
        }
        if (preview == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "未找到对应原文");
        return preview;
    }

    @ExceptionHandler(KbException.class)
    public ResponseEntity<Map<String, Object>> handleKbException(KbException e) {
        return ResponseEntity.status(e.status()).body(Map.of("code", e.code(), "message", e.getMessage()));
    }
}
