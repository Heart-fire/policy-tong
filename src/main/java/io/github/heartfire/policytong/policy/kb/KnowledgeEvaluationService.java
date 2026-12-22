package io.github.heartfire.policytong.policy.kb;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.heartfire.policytong.app.PolicyApp;
import io.github.heartfire.policytong.config.ChatModelRegistry;
import io.github.heartfire.policytong.policy.document.CorpusFiles;
import io.github.heartfire.policytong.prompt.PromptRegistry;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.memory.MessageWindowChatMemory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 知识库评测中心：数据集读取、异步评测任务、规则校验、LLM 答案/引用评审与指标汇总。 */
@Service
public class KnowledgeEvaluationService {
    private static final Logger log = LoggerFactory.getLogger(KnowledgeEvaluationService.class);
    private static final Pattern SAFE_DATASET = Pattern.compile("[A-Za-z0-9._-]{1,120}");
    private static final Pattern CITATION = Pattern.compile("[\\[［](E\\d+)[\\]］]");
    private static final int MAX_CASES = 60;

    private final JdbcTemplate jdbc;
    private final KbAccessService access;
    private final PolicyApp policyApp;
    private final ChatModelRegistry modelRegistry;
    private final String datasetDir;
    private final boolean enabled;
    private final long intervalMs;
    private final long initialDelayMs;
    private final int caseConcurrency;
    private final String judgeBaseUrl;
    private final String judgeApiKey;
    private final String judgeModel;
    private final AtomicBoolean running = new AtomicBoolean(false);
    private ScheduledExecutorService scheduler;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();

    public KnowledgeEvaluationService(JdbcTemplate jdbc, KbAccessService access, PolicyApp policyApp,
                                      ChatModelRegistry modelRegistry,
                                      @Value("${policy.evaluation.dataset-dir:evaluation}") String datasetDir,
                                      @Value("${policy.evaluation.worker.enabled:true}") boolean enabled,
                                      @Value("${policy.evaluation.worker.interval-ms:3000}") long intervalMs,
                                      @Value("${policy.evaluation.worker.initial-delay-ms:5000}") long initialDelayMs,
                                      @Value("${policy.evaluation.worker.case-concurrency:2}") int caseConcurrency,
                                      @Value("${spring.ai.deepseek.base-url:https://api.deepseek.com/v1}") String judgeBaseUrl,
                                      @Value("${spring.ai.deepseek.api-key:}") String judgeApiKey,
                                      @Value("${spring.ai.deepseek.chat.options.model:deepseek-chat}") String judgeModel) {
        this.jdbc = jdbc;
        this.access = access;
        this.policyApp = policyApp;
        this.modelRegistry = modelRegistry;
        this.datasetDir = datasetDir == null || datasetDir.isBlank() ? "evaluation" : datasetDir;
        this.enabled = enabled;
        this.intervalMs = Math.max(500, intervalMs);
        this.initialDelayMs = Math.max(0, initialDelayMs);
        this.caseConcurrency = Math.max(1, Math.min(4, caseConcurrency));
        this.judgeBaseUrl = judgeBaseUrl == null ? "" : judgeBaseUrl.replaceAll("/+$", "");
        this.judgeApiKey = judgeApiKey == null ? "" : judgeApiKey.trim();
        this.judgeModel = judgeModel == null || judgeModel.isBlank() ? "deepseek-chat" : judgeModel;
    }

    @PostConstruct
    void start() {
        if (!enabled || !running.compareAndSet(false, true)) {
            if (!enabled) log.info("知识库评测 Worker 未启用");
            return;
        }
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "kb-evaluation-worker");
            t.setDaemon(true);
            return t;
        });
        scheduler.scheduleWithFixedDelay(this::tick, initialDelayMs, intervalMs, TimeUnit.MILLISECONDS);
        log.info("知识库评测 Worker 已启动：interval={}ms, concurrency={}", intervalMs, caseConcurrency);
    }

    @PreDestroy
    void stop() {
        running.set(false);
        if (scheduler != null) scheduler.shutdownNow();
    }

    private void tick() {
        if (!running.get()) return;
        try {
            for (int i = 0; i < 2 && processOnce(); i++) {
                if (!running.get()) break;
            }
        } catch (Exception e) {
            log.warn("知识库评测 Worker 轮询失败：{}", e.getMessage());
        }
    }

    public List<Map<String, Object>> datasets() {
        List<Map<String, Object>> list = new ArrayList<>();
        Path dir = Path.of(datasetDir);
        if (!Files.isDirectory(dir)) return list;
        try (var files = Files.list(dir)) {
            files.filter(path -> path.getFileName().toString().endsWith(".json"))
                    .sorted(Comparator.comparing(path -> path.getFileName().toString()))
                    .forEach(path -> {
                        String fileName = path.getFileName().toString();
                        String id = fileName.substring(0, fileName.length() - 5);
                        if (!SAFE_DATASET.matcher(id).matches()) return;
                        try {
                            JsonNode root = CorpusFiles.JSON.readTree(Files.readString(path));
                            JsonNode cases = root.path("cases");
                            if (!cases.isArray()) return;
                            int qa = 0;
                            var difficulties = new LinkedHashMap<String, Integer>();
                            difficulties.put("easy", 0); difficulties.put("medium", 0); difficulties.put("hard", 0);
                            for (JsonNode c : cases) {
                                String mode = c.path("mode").asText("qa");
                                if (mode.isBlank() || "qa".equals(mode)) qa++;
                                String difficulty = normalizeDifficulty(c.path("difficulty").asText("medium"));
                                difficulties.merge(difficulty, 1, Integer::sum);
                            }
                            Map<String, Object> item = new LinkedHashMap<>();
                            item.put("id", id);
                            item.put("name", id);
                            item.put("caseCount", cases.size());
                            item.put("qaCount", qa);
                            item.put("difficultyCounts", difficulties);
                            item.put("description", root.path("description").asText(""));
                            list.add(item);
                        } catch (Exception ignored) { }
                    });
        } catch (Exception ignored) { }
        return list;
    }

    public Map<String, Object> startRun(KbAccessService.Caller caller, UUID kbId, String datasetId,
                                        String model, LocalDate asOf) throws Exception {
        access.requireRole(caller, kbId, KnowledgeBase.Role.EDITOR);
        String dataset = normalizeDatasetId(datasetId);
        if (!datasetExists(dataset)) throw KbException.notFound("评测数据集不存在");
        String selectedModel = model == null || model.isBlank() ? modelRegistry.view().defaultModel() : model.trim();
        try { modelRegistry.resolve(selectedModel); }
        catch (IllegalArgumentException e) { throw KbException.badRequest("INVALID_MODEL", "所选模型不存在"); }
        UUID runId = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO policy_corpus.t_kb_evaluation_run
                  (id,kb_id,dataset_id,model,as_of,status,created_by)
                VALUES (?,?,?,?,?,'PENDING',?)
                """, runId, kbId, dataset, selectedModel, asOf == null ? null : java.sql.Date.valueOf(asOf),
                caller.userId());
        return getRun(kbId, runId);
    }

    public List<Map<String, Object>> listRuns(UUID kbId) throws Exception {
        return jdbc.query("""
                SELECT id,kb_id,dataset_id,model,as_of,status,total_cases,completed_cases,passed_cases,
                       metrics::text AS metrics, error_message, created_at, started_at, finished_at
                FROM policy_corpus.t_kb_evaluation_run
                WHERE kb_id=? ORDER BY created_at DESC LIMIT 50
                """, (rs, n) -> mapRun(rs, false), kbId);
    }

    public Map<String, Object> getRun(UUID kbId, UUID runId) throws Exception {
        var rows = jdbc.query("""
                SELECT id,kb_id,dataset_id,model,as_of,status,total_cases,completed_cases,passed_cases,
                       metrics::text AS metrics, report::text AS report, error_message,
                       created_at, started_at, finished_at
                FROM policy_corpus.t_kb_evaluation_run
                WHERE id=? AND kb_id=?
                """, (rs, n) -> mapRun(rs, true), runId, kbId);
        if (rows.isEmpty()) throw KbException.notFound("评测任务不存在");
        return rows.getFirst();
    }

    private static Map<String, Object> mapRun(java.sql.ResultSet rs, boolean withReport) throws java.sql.SQLException {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", rs.getObject("id", UUID.class).toString());
        row.put("kbId", rs.getObject("kb_id", UUID.class).toString());
        row.put("datasetId", rs.getString("dataset_id"));
        row.put("model", rs.getString("model"));
        row.put("asOf", rs.getDate("as_of") == null ? null : rs.getDate("as_of").toLocalDate().toString());
        row.put("status", rs.getString("status"));
        row.put("totalCases", rs.getInt("total_cases"));
        row.put("completedCases", rs.getInt("completed_cases"));
        row.put("passedCases", rs.getInt("passed_cases"));
        try { row.put("metrics", CorpusFiles.JSON.readValue(rs.getString("metrics"), Map.class)); }
        catch (Exception e) { row.put("metrics", Map.of()); }
        row.put("errorMessage", rs.getString("error_message"));
        row.put("createdAt", time(rs.getObject("created_at", OffsetDateTime.class)));
        row.put("startedAt", time(rs.getObject("started_at", OffsetDateTime.class)));
        row.put("finishedAt", time(rs.getObject("finished_at", OffsetDateTime.class)));
        if (withReport) {
            try { row.put("report", CorpusFiles.JSON.readValue(rs.getString("report"), List.class)); }
            catch (Exception e) { row.put("report", List.of()); }
        }
        return row;
    }

    private static String time(OffsetDateTime value) { return value == null ? null : value.toString(); }

    public boolean processOnce() {
        if (!enabled) return false;
        UUID runId = claimPending();
        if (runId == null) return false;
        execute(runId);
        return true;
    }

    private UUID claimPending() {
        try {
            List<UUID> ids = jdbc.query("""
                    UPDATE policy_corpus.t_kb_evaluation_run
                    SET status='RUNNING', started_at=clock_timestamp(), updated_at=clock_timestamp()
                    WHERE id = (
                        SELECT id FROM policy_corpus.t_kb_evaluation_run
                        WHERE status='PENDING' ORDER BY created_at ASC LIMIT 1 FOR UPDATE SKIP LOCKED
                    )
                    RETURNING id
                    """, (rs, n) -> rs.getObject(1, UUID.class));
            return ids.isEmpty() ? null : ids.getFirst();
        } catch (Exception e) {
            log.warn("领取评测任务失败：{}", e.getMessage());
            return null;
        }
    }

    private void execute(UUID runId) {
        UUID kbId = null;
        try {
            Map<String, Object> run = jdbc.queryForMap(
                    "SELECT kb_id,dataset_id,model,as_of FROM policy_corpus.t_kb_evaluation_run WHERE id=?", runId);
            final UUID kbFinal = (UUID) run.get("kb_id");
            kbId = kbFinal;
            String datasetId = String.valueOf(run.get("dataset_id"));
            String model = String.valueOf(run.get("model"));
            LocalDate runAsOf = run.get("as_of") == null ? null
                    : ((java.sql.Date) run.get("as_of")).toLocalDate();
            List<JsonNode> cases = loadCases(datasetId);
            if (cases.isEmpty()) throw new IllegalStateException("数据集没有可执行的 qa 用例");
            ChatModelRegistry.Resolved resolved = modelRegistry.resolve(model);
            jdbc.update("UPDATE policy_corpus.t_kb_evaluation_run SET total_cases=?, updated_at=clock_timestamp() WHERE id=?",
                    cases.size(), runId);
            List<Map<String, Object>> report = new ArrayList<>();
            ExecutorService pool = Executors.newFixedThreadPool(Math.min(caseConcurrency, cases.size()));
            List<Future<Map<String, Object>>> futures = new ArrayList<>();
            for (int i = 0; i < cases.size(); i++) {
                int index = i;
                JsonNode c = cases.get(i);
                futures.add(pool.submit(() -> runCase(runId, kbFinal, datasetId, index, c, resolved, runAsOf)));
            }
            int completed = 0;
            int passed = 0;
            for (Future<Map<String, Object>> future : futures) {
                Map<String, Object> caseResult = future.get();
                report.add(caseResult);
                completed++;
                if (Boolean.TRUE.equals(caseResult.get("pass"))) passed++;
                final int completedNow = completed;
                final int passedNow = passed;
                jdbc.update("""
                        UPDATE policy_corpus.t_kb_evaluation_run
                        SET completed_cases=?, passed_cases=?, updated_at=clock_timestamp() WHERE id=?
                        """, completedNow, passedNow, runId);
            }
            pool.shutdownNow();
            Map<String, Object> metrics = aggregate(report);
            jdbc.update("""
                    UPDATE policy_corpus.t_kb_evaluation_run
                    SET status='COMPLETED', completed_cases=?, passed_cases=?, metrics=?::jsonb, report=?::jsonb,
                        error_message='', finished_at=clock_timestamp(), updated_at=clock_timestamp()
                    WHERE id=?
                    """, completed, passed, CorpusFiles.JSON.writeValueAsString(metrics),
                    CorpusFiles.JSON.writeValueAsString(report), runId);
        } catch (Throwable e) {
            String message = e.getMessage() == null ? "评测执行失败" : e.getMessage();
            if (message.length() > 1000) message = message.substring(0, 1000);
            try {
                jdbc.update("""
                        UPDATE policy_corpus.t_kb_evaluation_run
                        SET status='FAILED', error_message=?, finished_at=clock_timestamp(), updated_at=clock_timestamp()
                        WHERE id=?
                        """, message, runId);
            } catch (Exception ignored) { }
        }
    }

    private Map<String, Object> runCase(UUID runId, UUID kbId, String datasetId, int index, JsonNode c,
                                        ChatModelRegistry.Resolved resolved, LocalDate runAsOf) {
        String caseId = c.path("id").asText("case-" + index);
        String question = c.path("question").asText("");
        String category = c.path("category").asText("qa");
        String difficulty = normalizeDifficulty(c.path("difficulty").asText("medium"));
        LocalDate caseAsOf = runAsOf;
        String asOfText = c.path("asOf").asText("");
        if (!asOfText.isBlank()) {
            try { caseAsOf = LocalDate.parse(asOfText); } catch (RuntimeException ignored) { }
        }
        long started = System.nanoTime();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("id", caseId);
        result.put("category", category);
        result.put("difficulty", difficulty);
        StringBuilder answer = new StringBuilder();
        List<Map<String, Object>> sources = new ArrayList<>();
        java.util.concurrent.atomic.AtomicReference<Map<String, Object>> diagRef = new java.util.concurrent.atomic.AtomicReference<>(Map.of());
        String error = null;
        try {
            var memory = MessageWindowChatMemory.builder().build();
            var events = policyApp.streamAnswer(question, "eval-" + runId + "-" + caseId, resolved.chatModel(),
                    memory, resolved.options(), caseAsOf, new KbScope(List.of(kbId)), diagRef::set)
                    .collectList().block(Duration.ofSeconds(240));
            if (events != null) {
                for (var event : events) {
                    if (event.event() == null && event.data() != null) answer.append(event.data());
                    else if ("sources".equals(event.event()) && event.data() instanceof List<?> list) {
                        for (Object item : list) if (item instanceof Map<?, ?> map) {
                            Map<String, Object> source = new LinkedHashMap<>();
                            map.forEach((k, v) -> source.put(String.valueOf(k), v));
                            sources.add(source);
                        }
                    }
                }
            }
            if (answer.length() == 0) error = "空回答";
        } catch (Throwable e) {
            error = e.getMessage() == null ? "执行异常" : e.getMessage();
        }
        long latencyMs = (System.nanoTime() - started) / 1_000_000;
        String text = answer.toString();
        String keywordText = text.replace("**", "").replace("__", "").replace("`", "");
        List<String> keywordMissing = new ArrayList<>();
        boolean keywordsOk = true;
        List<List<String>> keywordGroups = keywordGroups(c);
        for (List<String> group : keywordGroups) {
            boolean hit = group.stream().anyMatch(keywordText::contains);
            if (!hit) { keywordsOk = false; keywordMissing.add(String.join("|", group)); }
        }
        List<String> forbiddenHits = new ArrayList<>();
        JsonNode forbidden = c.path("forbiddenPatterns");
        if (forbidden.isArray()) {
            for (JsonNode pattern : forbidden) {
                try {
                    Matcher m = Pattern.compile(pattern.asText(), Pattern.MULTILINE).matcher(text);
                    if (m.find()) forbiddenHits.add(m.group().substring(0, Math.min(40, m.group().length())));
                } catch (RuntimeException ignored) { }
            }
        }
        List<String> citationIds = new ArrayList<>();
        Matcher cm = CITATION.matcher(text);
        while (cm.find()) if (!citationIds.contains(cm.group(1))) citationIds.add(cm.group(1));
        java.util.Set<String> sourceIds = new java.util.HashSet<>();
        for (Map<String, Object> s : sources) if (s.get("id") != null) sourceIds.add(String.valueOf(s.get("id")));
        List<String> invalidCitations = citationIds.stream().filter(id -> !sourceIds.contains(id)).toList();
        boolean requireCitations = c.path("requireCitations").asBoolean(false);
        Boolean sourceMatched = null;
        List<String> expectedSources = stringList(c.path("expectedSourceAnyOf"));
        if (!expectedSources.isEmpty()) {
            sourceMatched = sources.stream().anyMatch(s -> {
                String hay = String.valueOf(s.get("title")) + "\n" + s.get("url") + "\n" + s.get("text");
                return expectedSources.stream().anyMatch(hay::contains);
            });
        }
        Boolean effectiveMatched = null;
        List<String> expectedEffective = stringList(c.path("expectedEffectiveStatusAnyOf"));
        if (!expectedEffective.isEmpty()) {
            effectiveMatched = sources.stream()
                    .filter(s -> expectedSources.isEmpty() || expectedSources.stream().anyMatch(marker -> {
                        String hay = String.valueOf(s.get("title")) + "\n" + s.get("url") + "\n" + s.get("text");
                        return hay.contains(marker);
                    }))
                    .anyMatch(s -> expectedEffective.contains(String.valueOf(s.get("effectiveStatus"))));
        }
        boolean evidenceOk = !requireCitations || (!citationIds.isEmpty() && !sources.isEmpty() && invalidCitations.isEmpty());
        boolean pass = error == null && keywordsOk && forbiddenHits.isEmpty() && evidenceOk
                && !Boolean.FALSE.equals(sourceMatched) && !Boolean.FALSE.equals(effectiveMatched);
        Map<String, Object> judge = judge(question, text, sources, c);
        result.put("pass", pass);
        result.put("error", error);
        result.put("keywordMissing", keywordMissing);
        result.put("forbiddenHits", forbiddenHits);
        result.put("citations", citationIds.size());
        result.put("invalidCitations", invalidCitations);
        result.put("sourceMatched", sourceMatched);
        result.put("effectiveStatusMatched", effectiveMatched);
        result.put("sources", sources.size());
        result.put("latencyMs", latencyMs);
        result.put("answerChars", text.length());
        result.put("answer", text.length() > 4000 ? text.substring(0, 4000) : text);
        result.put("sourceTitles", sources.stream().map(s -> String.valueOf(s.get("title"))).limit(10).toList());
        result.put("diagnostics", diagRef.get());
        result.putAll(judge);
        return result;
    }

    private static List<List<String>> keywordGroups(JsonNode c) {
        List<List<String>> groups = new ArrayList<>();
        JsonNode expected = c.path("expectedKeywordGroups");
        if (expected.isArray()) {
            for (JsonNode g : expected) {
                if (g.isArray()) {
                    List<String> words = new ArrayList<>();
                    for (JsonNode w : g) if (w.isTextual()) words.add(w.asText());
                    if (!words.isEmpty()) groups.add(words);
                }
            }
        }
        if (groups.isEmpty()) {
            JsonNode keywords = c.path("expectedKeywords");
            if (keywords.isArray()) for (JsonNode k : keywords) if (k.isTextual()) groups.add(List.of(k.asText()));
        }
        return groups;
    }

    private static List<String> stringList(JsonNode node) {
        List<String> list = new ArrayList<>();
        if (node != null && node.isArray()) for (JsonNode n : node) if (n.isTextual()) list.add(n.asText());
        return list;
    }

    private Map<String, Object> judge(String question, String answer, List<Map<String, Object>> sources, JsonNode c) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (judgeApiKey.isBlank() || judgeBaseUrl.isBlank()) {
            out.put("judged", false);
            out.put("falseAnswer", null);
            out.put("citationSupported", null);
            out.put("judgeReason", "未配置评审模型密钥，跳过 LLM 评审");
            return out;
        }
        try {
            String system = PromptRegistry.text("judge/answer-system");
            StringBuilder sourceText = new StringBuilder();
            int count = 0;
            for (Map<String, Object> s : sources) {
                if (count++ >= 3) break;
                String text = String.valueOf(s.get("text"));
                sourceText.append('[').append(s.get("id")).append("] ").append(s.get("title")).append("\n")
                        .append(text.length() > 1200 ? text.substring(0, 1200) : text).append("\n\n");
            }
            String user = PromptRegistry.render("judge/answer-user", Map.of(
                    "question", question,
                    "expectedBehavior", c.path("expectedBehavior").asText("answer"),
                    "basis", c.path("basis").asText(""),
                    "mustGetRight", c.path("mustGetRight").toString(),
                    "forbiddenConclusions", c.path("forbiddenConclusions").toString(),
                    "answer", answer.length() > 6000 ? answer.substring(0, 6000) : answer,
                    "sources", sourceText.toString()));
            String body = CorpusFiles.JSON.writeValueAsString(Map.of(
                    "model", judgeModel, "temperature", 0,
                    "response_format", Map.of("type", "json_object"),
                    "messages", List.of(Map.of("role", "system", "content", system),
                            Map.of("role", "user", "content", user))));
            HttpRequest request = HttpRequest.newBuilder(URI.create(judgeBaseUrl + "/chat/completions"))
                    .timeout(Duration.ofSeconds(60))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + judgeApiKey)
                    .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)).build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new IllegalStateException("judge HTTP " + response.statusCode());
            }
            JsonNode root = CorpusFiles.JSON.readTree(response.body());
            String content = root.path("choices").path(0).path("message").path("content").asText("");
            String cleaned = content.trim().replaceAll("^```(?:json)?\\s*", "").replaceAll("```\\s*$", "");
            int start = cleaned.indexOf('{');
            int end = cleaned.lastIndexOf('}');
            JsonNode parsed = CorpusFiles.JSON.readTree(start >= 0 && end > start ? cleaned.substring(start, end + 1) : cleaned);
            out.put("judged", true);
            out.put("falseAnswer", parsed.path("falseAnswer").asBoolean(false));
            out.put("citationSupported", parsed.path("citationSupported").asBoolean(true));
            out.put("judgeReason", parsed.path("reason").asText(""));
        } catch (Throwable e) {
            out.put("judged", false);
            out.put("falseAnswer", null);
            out.put("citationSupported", null);
            out.put("judgeReason", "评审调用失败：" + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
        }
        return out;
    }

    private static String normalizeDifficulty(String raw) {
        String value = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        return switch (value) {
            case "easy", "简单" -> "easy";
            case "hard", "困难" -> "hard";
            default -> "medium";
        };
    }

    private Map<String, Object> aggregate(List<Map<String, Object>> report) {
        Map<String, Object> metrics = aggregateGroup(report);
        Map<String, Object> byDifficulty = new LinkedHashMap<>();
        for (String difficulty : List.of("easy", "medium", "hard")) {
            List<Map<String, Object>> group = report.stream()
                    .filter(c -> difficulty.equals(c.get("difficulty"))).toList();
            if (!group.isEmpty()) byDifficulty.put(difficulty, aggregateGroup(group));
        }
        metrics.put("byDifficulty", byDifficulty);
        return metrics;
    }

    private Map<String, Object> aggregateGroup(List<Map<String, Object>> report) {
        int total = report.size();
        int completed = 0, passed = 0, judged = 0, falseAnswers = 0, citationOk = 0, emptyAnswers = 0;
        long latencySum = 0, sourceSum = 0, citationSum = 0;
        List<Long> latencies = new ArrayList<>();
        for (Map<String, Object> c : report) {
            if (c.get("error") == null) completed++; else emptyAnswers++;
            if (Boolean.TRUE.equals(c.get("pass"))) passed++;
            long latency = c.get("latencyMs") instanceof Number n ? n.longValue() : 0L;
            latencySum += latency;
            latencies.add(latency);
            sourceSum += c.get("sources") instanceof Number n ? n.longValue() : 0L;
            citationSum += c.get("citations") instanceof Number n ? n.longValue() : 0L;
            if (Boolean.TRUE.equals(c.get("judged"))) {
                judged++;
                if (Boolean.TRUE.equals(c.get("falseAnswer"))) falseAnswers++;
                if (Boolean.TRUE.equals(c.get("citationSupported"))) citationOk++;
            }
        }
        latencies.sort(Long::compare);
        long p95 = latencies.isEmpty() ? 0 : latencies.get(Math.max(0, (int) Math.ceil(latencies.size() * 0.95) - 1));
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("totalCases", total);
        m.put("completedCases", completed);
        m.put("failedCases", emptyAnswers);
        m.put("passedCases", passed);
        m.put("rulePassRate", total == 0 ? 0 : round(passed * 1.0 / total));
        m.put("judgedCases", judged);
        m.put("falseAnswerCount", falseAnswers);
        m.put("falseAnswerRate", judged == 0 ? null : round(falseAnswers * 1.0 / judged));
        m.put("citationSupportedCount", citationOk);
        m.put("citationSupportRate", judged == 0 ? null : round(citationOk * 1.0 / judged));
        m.put("avgLatencyMs", total == 0 ? 0 : Math.round(latencySum * 1.0 / total));
        m.put("p95LatencyMs", p95);
        m.put("avgSources", total == 0 ? 0 : round(sourceSum * 1.0 / total));
        m.put("avgCitations", total == 0 ? 0 : round(citationSum * 1.0 / total));
        return m;
    }

    private static double round(double value) { return Math.round(value * 1000.0) / 1000.0; }

    private String normalizeDatasetId(String raw) {
        String value = raw == null ? "" : raw.trim();
        if (value.endsWith(".json")) value = value.substring(0, value.length() - 5);
        if (!SAFE_DATASET.matcher(value).matches()) throw KbException.badRequest("INVALID_DATASET", "评测数据集标识无效");
        return value;
    }

    private boolean datasetExists(String id) {
        return Files.isRegularFile(Path.of(datasetDir, id + ".json"));
    }

    private List<JsonNode> loadCases(String datasetId) throws Exception {
        String id = normalizeDatasetId(datasetId);
        Path file = Path.of(datasetDir, id + ".json");
        if (!Files.isRegularFile(file)) throw new IllegalStateException("评测数据集不存在：" + id);
        JsonNode root = CorpusFiles.JSON.readTree(Files.readString(file));
        List<JsonNode> list = new ArrayList<>();
        for (JsonNode c : root.path("cases")) {
            String mode = c.path("mode").asText("qa");
            if (mode.isBlank() || "qa".equals(mode)) {
                if (c.path("question").asText("").isBlank()) continue;
                list.add(c);
                if (list.size() >= MAX_CASES) break;
            }
        }
        return list;
    }
}
