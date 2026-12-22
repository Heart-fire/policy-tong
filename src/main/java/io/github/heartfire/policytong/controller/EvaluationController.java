package io.github.heartfire.policytong.controller;

import io.github.heartfire.policytong.policy.kb.KbAccessService;
import io.github.heartfire.policytong.policy.kb.KbException;
import io.github.heartfire.policytong.policy.kb.KnowledgeEvaluationService;
import io.github.heartfire.policytong.policy.kb.QaMetricsRepository;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** 知识库评测中心与单次问答运行指标查询接口。 */
@RestController
@RequestMapping("/ai")
public class EvaluationController {
    public record StartRequest(String dataset, String model, String asOf) { }

    private final KnowledgeEvaluationService evaluations;
    private final QaMetricsRepository metrics;
    private final KbAccessService access;

    public EvaluationController(KnowledgeEvaluationService evaluations, QaMetricsRepository metrics,
                                KbAccessService access) {
        this.evaluations = evaluations;
        this.metrics = metrics;
        this.access = access;
    }

    @GetMapping("/evaluation/datasets")
    public List<Map<String, Object>> datasets() {
        return evaluations.datasets();
    }

    @GetMapping("/kbs/{kbId}/evaluations")
    public List<Map<String, Object>> list(@PathVariable String kbId, HttpServletRequest request) throws Exception {
        UUID kb = uuid(kbId, "知识库标识无效");
        access.requireReadable(KnowledgeBaseController.caller(request), kb);
        return evaluations.listRuns(kb);
    }

    @PostMapping("/kbs/{kbId}/evaluations")
    public Map<String, Object> start(@PathVariable String kbId, @RequestBody StartRequest body,
                                     HttpServletRequest request) throws Exception {
        if (body == null) throw KbException.badRequest("INVALID_REQUEST", "请求体不能为空");
        LocalDate asOf = null;
        if (body.asOf() != null && !body.asOf().isBlank()) {
            try { asOf = LocalDate.parse(body.asOf().trim()); }
            catch (RuntimeException e) { throw KbException.badRequest("INVALID_DATE", "基准日格式需为 YYYY-MM-DD"); }
        }
        return evaluations.startRun(KnowledgeBaseController.caller(request), uuid(kbId, "知识库标识无效"),
                body.dataset(), body.model(), asOf);
    }

    @GetMapping("/kbs/{kbId}/evaluations/{runId}")
    public Map<String, Object> detail(@PathVariable String kbId, @PathVariable String runId,
                                      HttpServletRequest request) throws Exception {
        UUID kb = uuid(kbId, "知识库标识无效");
        access.requireReadable(KnowledgeBaseController.caller(request), kb);
        return evaluations.getRun(kb, uuid(runId, "评测任务标识无效"));
    }

    @GetMapping("/kbs/{kbId}/metrics")
    public List<Map<String, Object>> metrics(@PathVariable String kbId,
                                             @RequestParam(defaultValue = "30") int limit,
                                             HttpServletRequest request) throws Exception {
        UUID kb = uuid(kbId, "知识库标识无效");
        access.requireReadable(KnowledgeBaseController.caller(request), kb);
        return metrics.recent(kb, limit);
    }

    @ExceptionHandler(KbException.class)
    public ResponseEntity<Map<String, Object>> handleKbException(KbException e) {
        return ResponseEntity.status(e.status()).body(Map.of("code", e.code(), "message", e.getMessage()));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, Object>> handleException(Exception e) {
        return ResponseEntity.status(500).body(Map.of("code", "EVALUATION_ERROR",
                "message", e.getMessage() == null ? "评测服务异常" : e.getMessage()));
    }

    private static UUID uuid(String raw, String message) {
        try { return UUID.fromString(raw == null ? "" : raw.trim()); }
        catch (IllegalArgumentException e) { throw KbException.badRequest("INVALID_ID", message); }
    }
}
