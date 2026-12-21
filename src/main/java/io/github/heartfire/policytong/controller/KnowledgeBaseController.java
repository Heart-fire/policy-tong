package io.github.heartfire.policytong.controller;

import io.github.heartfire.policytong.policy.auth.AuthPrincipal;
import io.github.heartfire.policytong.policy.kb.KbAccessService;
import io.github.heartfire.policytong.policy.kb.KbException;
import io.github.heartfire.policytong.policy.kb.KnowledgeBase;
import io.github.heartfire.policytong.policy.kb.KnowledgeBaseRepository;
import io.github.heartfire.policytong.policy.kb.UserDocumentService;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartFile;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** 知识库与成员管理接口；权限统一委托 KbAccessService，不信任请求体中的归属字段。 */
@RestController
@RequestMapping("/ai/kbs")
public class KnowledgeBaseController {
    public record CreateRequest(String name, String description, String visibility) { }

    public record UpdateRequest(String name, String description, String visibility) { }

    public record MemberRequest(String userId, String role) { }

    private final KnowledgeBaseRepository repository;
    private final KbAccessService access;
    private final UserDocumentService uploads;

    public KnowledgeBaseController(KnowledgeBaseRepository repository, KbAccessService access,
                                   UserDocumentService uploads) {
        this.repository = repository;
        this.access = access;
        this.uploads = uploads;
    }

    @GetMapping
    public List<Map<String, Object>> list(HttpServletRequest request) throws SQLException {
        var visible = access.listVisible(caller(request));
        var stats = repository.stats(visible.stream().map(item -> item.knowledgeBase().id()).toList());
        return visible.stream().map(item -> view(item.knowledgeBase(), item.role(),
                stats.getOrDefault(item.knowledgeBase().id(), new KnowledgeBaseRepository.Stats(0, 0)))).toList();
    }

    @PostMapping
    public ResponseEntity<Map<String, Object>> create(@RequestBody CreateRequest body, HttpServletRequest request) throws SQLException {
        if (body == null) throw KbException.badRequest("INVALID_REQUEST", "请求体不能为空");
        KnowledgeBase kb = access.create(caller(request), body.name(), body.description(), parseVisibility(body.visibility(), null));
        return ResponseEntity.status(HttpStatus.CREATED).body(view(kb, KnowledgeBase.Role.OWNER, repository.stat(kb.id())));
    }

    @GetMapping("/{id}")
    public Map<String, Object> detail(@PathVariable String id, HttpServletRequest request) throws SQLException {
        UUID kbId = parseUuid(id, "知识库标识无效");
        var visible = access.visible(caller(request), kbId);
        return view(visible.knowledgeBase(), visible.role(), repository.stat(kbId));
    }

    @PatchMapping("/{id}")
    public Map<String, Object> update(@PathVariable String id, @RequestBody UpdateRequest body, HttpServletRequest request) throws SQLException {
        if (body == null) throw KbException.badRequest("INVALID_REQUEST", "请求体不能为空");
        KnowledgeBase current = access.requireRole(caller(request), parseUuid(id, "知识库标识无效"), KnowledgeBase.Role.OWNER);
        KnowledgeBase kb = access.update(caller(request), current.id(), body.name(), body.description(),
                parseVisibility(body.visibility(), null));
        return view(kb, KnowledgeBase.Role.OWNER, repository.stat(kb.id()));
    }

    @DeleteMapping("/{id}")
    public Map<String, Object> delete(@PathVariable String id, HttpServletRequest request) throws SQLException {
        UUID kbId = parseUuid(id, "知识库标识无效");
        access.delete(caller(request), kbId);
        return Map.of("deleted", true, "id", kbId.toString());
    }

    @GetMapping("/{id}/documents")
    public Map<String, Object> documents(@PathVariable String id,
                                         @RequestParam(required = false) String query,
                                         @RequestParam(required = false) String sort,
                                         @RequestParam(required = false) String type,
                                         @RequestParam(required = false) String status,
                                         @RequestParam(required = false) String origin,
                                         @RequestParam(required = false) String validity,
                                         @RequestParam(required = false) String from,
                                         @RequestParam(required = false) String to,
                                         @RequestParam(defaultValue = "1") int page,
                                         @RequestParam(defaultValue = "24") int size,
                                         HttpServletRequest request) throws SQLException {
        UUID kbId = parseUuid(id, "知识库标识无效");
        access.requireReadable(caller(request), kbId);
        return repository.documents(kbId, query, sort, page, size, type, status, origin, validity, from, to);
    }

    @PostMapping(value = "/{id}/documents", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<Map<String, Object>> upload(@PathVariable String id,
                                                      @RequestParam("file") MultipartFile file,
                                                      @RequestParam(required = false) String title,
                                                      HttpServletRequest request) throws SQLException {
        UUID kbId = parseUuid(id, "知识库标识无效");
        if (file == null || file.isEmpty()) throw KbException.badRequest("EMPTY_FILE", "上传文件为空");
        byte[] bytes;
        try { bytes = file.getBytes(); }
        catch (java.io.IOException e) { throw KbException.badRequest("INVALID_FILE", "读取上传文件失败"); }
        Map<String, Object> result = uploads.upload(caller(request), kbId, file.getOriginalFilename(), title, bytes);
        return ResponseEntity.status(Boolean.TRUE.equals(result.get("duplicate"))
                ? HttpStatus.OK : HttpStatus.ACCEPTED).body(result);
    }

    @PostMapping("/{id}/documents/{documentId}/reparse")
    public Map<String, Object> reparse(@PathVariable String id, @PathVariable String documentId,
                                       HttpServletRequest request) throws SQLException {
        return uploads.reparse(caller(request), parseUuid(id, "知识库标识无效"),
                parseUuid(documentId, "文档标识无效"));
    }

    @PostMapping("/{id}/documents/{documentId}/cancel")
    public Map<String, Object> cancelDocument(@PathVariable String id, @PathVariable String documentId,
                                              HttpServletRequest request) throws SQLException {
        return uploads.cancel(caller(request), parseUuid(id, "知识库标识无效"),
                parseUuid(documentId, "文档标识无效"));
    }

    @DeleteMapping("/{id}/documents/{documentId}")
    public Map<String, Object> deleteDocument(@PathVariable String id, @PathVariable String documentId,
                                              HttpServletRequest request) throws SQLException {
        return uploads.deleteDocument(caller(request), parseUuid(id, "知识库标识无效"),
                parseUuid(documentId, "文档标识无效"));
    }

    public record BatchRequest(String action, java.util.List<String> documentIds) { }

    @PostMapping("/{id}/documents/batch")
    public Map<String, Object> batchDocuments(@PathVariable String id, @RequestBody BatchRequest body,
                                              HttpServletRequest request) throws SQLException {
        if (body == null) throw KbException.badRequest("INVALID_REQUEST", "请求体不能为空");
        java.util.List<UUID> ids = new java.util.ArrayList<>();
        if (body.documentIds() != null) {
            for (String raw : body.documentIds()) ids.add(parseUuid(raw, "文档标识无效"));
        }
        return uploads.batch(caller(request), parseUuid(id, "知识库标识无效"), body.action(), ids);
    }

    @GetMapping("/{id}/members")
    public List<Map<String, Object>> members(@PathVariable String id, HttpServletRequest request) throws SQLException {
        UUID kbId = parseUuid(id, "知识库标识无效");
        return access.listMembers(caller(request), kbId).stream().map(member -> Map.<String, Object>of(
                "userId", member.userId().toString(), "role", member.role().name(),
                "createdAt", String.valueOf(member.createdAt()))).toList();
    }

    @PostMapping("/{id}/members")
    public Map<String, Object> addMember(@PathVariable String id, @RequestBody MemberRequest body, HttpServletRequest request) throws SQLException {
        if (body == null) throw KbException.badRequest("INVALID_REQUEST", "请求体不能为空");
        UUID kbId = parseUuid(id, "知识库标识无效");
        UUID userId = parseUuid(body.userId(), "成员账号标识无效");
        KnowledgeBase.Role role = parseRole(body.role());
        access.addMember(caller(request), kbId, userId, role);
        return Map.of("kbId", kbId.toString(), "userId", userId.toString(), "role", role.name());
    }

    @PutMapping("/{id}/members/{userId}")
    public Map<String, Object> updateMember(@PathVariable String id, @PathVariable String userId,
                                            @RequestBody MemberRequest body, HttpServletRequest request) throws SQLException {
        if (body == null) throw KbException.badRequest("INVALID_REQUEST", "请求体不能为空");
        UUID kbId = parseUuid(id, "知识库标识无效");
        UUID memberId = parseUuid(userId, "成员账号标识无效");
        KnowledgeBase.Role role = parseRole(body.role());
        access.updateMember(caller(request), kbId, memberId, role);
        return Map.of("kbId", kbId.toString(), "userId", memberId.toString(), "role", role.name());
    }

    @DeleteMapping("/{id}/members/{userId}")
    public Map<String, Object> removeMember(@PathVariable String id, @PathVariable String userId,
                                            HttpServletRequest request) throws SQLException {
        UUID kbId = parseUuid(id, "知识库标识无效");
        UUID memberId = parseUuid(userId, "成员账号标识无效");
        access.removeMember(caller(request), kbId, memberId);
        return Map.of("removed", true, "kbId", kbId.toString(), "userId", memberId.toString());
    }

    @ExceptionHandler(KbException.class)
    public ResponseEntity<Map<String, Object>> handleKbException(KbException e) {
        return ResponseEntity.status(e.status()).body(Map.of("code", e.code(), "message", e.getMessage()));
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<Map<String, Object>> handleUploadTooLarge(MaxUploadSizeExceededException e) {
        return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE)
                .body(Map.of("code", "FILE_TOO_LARGE", "message", "文件大小不能超过 20MB"));
    }

    @ExceptionHandler(SQLException.class)
    public ResponseEntity<Map<String, Object>> handleSqlException(SQLException e) {
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(Map.of("code", "KB_STORAGE_ERROR", "message", "知识库数据访问失败"));
    }

    static KbAccessService.Caller caller(HttpServletRequest request) {
        if (request.getUserPrincipal() instanceof AuthPrincipal auth) {
            try {
                return KbAccessService.Caller.user(UUID.fromString(auth.id()), auth.isAdmin());
            } catch (IllegalArgumentException ignored) { /* 非法主体按游客处理 */ }
        }
        return KbAccessService.Caller.guest();
    }

    private static Map<String, Object> view(KnowledgeBase kb, KnowledgeBase.Role role, KnowledgeBaseRepository.Stats stats) {
        var result = new java.util.LinkedHashMap<String, Object>();
        result.put("id", kb.id().toString());
        result.put("name", kb.name());
        result.put("description", kb.description());
        result.put("visibility", kb.visibility().name());
        result.put("status", kb.status().name());
        result.put("isDefault", kb.defaultKb());
        result.put("role", role.name());
        result.put("createdBy", kb.createdBy() == null ? null : kb.createdBy().toString());
        result.put("createdAt", kb.createdAt() == null ? null : kb.createdAt().toString());
        result.put("updatedAt", kb.updatedAt() == null ? null : kb.updatedAt().toString());
        result.put("documentCount", stats.documentCount());
        result.put("chunkCount", stats.chunkCount());
        return result;
    }

    private static UUID parseUuid(String raw, String message) {
        try { return UUID.fromString(raw == null ? "" : raw.trim()); }
        catch (IllegalArgumentException e) { throw KbException.badRequest("INVALID_ID", message); }
    }

    private static KnowledgeBase.Visibility parseVisibility(String raw, KnowledgeBase.Visibility fallback) {
        if (raw == null || raw.isBlank()) return fallback;
        try { return KnowledgeBase.Visibility.valueOf(raw.trim().toUpperCase(java.util.Locale.ROOT)); }
        catch (IllegalArgumentException e) { throw KbException.badRequest("INVALID_VISIBILITY", "可见性仅支持 PUBLIC 或 PRIVATE"); }
    }

    private static KnowledgeBase.Role parseRole(String raw) {
        KnowledgeBase.Role role = KnowledgeBase.Role.parse(raw);
        if (role == null) throw KbException.badRequest("INVALID_ROLE", "角色仅支持 OWNER、EDITOR 或 VIEWER");
        return role;
    }
}
