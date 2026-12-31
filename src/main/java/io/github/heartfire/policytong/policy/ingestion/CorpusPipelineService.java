package io.github.heartfire.policytong.policy.ingestion;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.heartfire.policytong.policy.admin.CollectorAdminClient;
import io.github.heartfire.policytong.policy.chunking.PolicyChunker;
import io.github.heartfire.policytong.policy.document.CorpusFiles;
import io.github.heartfire.policytong.policy.document.ObjectStore;
import io.github.heartfire.policytong.policy.document.ObjectStores;
import io.github.heartfire.policytong.policy.document.PolicyCorpusRepository;
import io.github.heartfire.policytong.policy.parsing.HtmlPolicyParser;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Element;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import javax.sql.DataSource;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 语料处理管道（下载与解析/向量解耦）：
 * 1) PARSE：读取抓取批次清单（数据库清单或旧 MinIO 清单），把原始页面解析成 version/chunk（不调用向量模型）；完成后可按需链式创建 VECTOR 任务；
 * 2) VECTOR：只为已解析文档的片段生成向量并发布索引指针，不重新解析正文。
 * 每个阶段是独立的后台任务，进度写入 policy_ingestion.t_corpus_pipeline_job，可在管理后台查看/停止。
 */
@Service
public class CorpusPipelineService {
    private static final Logger log = LoggerFactory.getLogger(CorpusPipelineService.class);
    private static final String SOURCE_ID = "beijing-gov-policy";
    private static final int EMBED_BATCH = 8;
    /** 单条 Embedding 输入最大字符数：DashScope 批量接口要求输入长度 ≤ 33000，这里保守截断，原文仍完整保存在 chunk 中供检索展示。 */
    private static final int MAX_EMBED_TEXT_CHARS = 4_000;
    /** 单次 Embedding 请求的最大累计字符数，避免多条长文本合计超过接口上限。 */
    private static final int MAX_EMBED_BATCH_CHARS = 16_000;

    private final DataSource dataSource;
    private final JdbcTemplate jdbc;
    private final PolicyCorpusRepository repository;
    private final PolicyCorpusRepository.Profile profile;
    private final ObjectProvider<EmbeddingModel> embeddingModels;
    private final CollectorAdminClient collector;
    private final ObjectMapper mapper;
    private final String corpusLocation;
    private final IngestTaskRepository ingestTasks;
    private final PolicyChunker.Config chunkConfig;
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "corpus-pipeline");
        thread.setDaemon(true);
        return thread;
    });

    public CorpusPipelineService(DataSource dataSource, JdbcTemplate jdbc, PolicyCorpusRepository repository,
                                 PolicyCorpusRepository.Profile profile,
                                 @Qualifier("dashscopeEmbeddingModel") ObjectProvider<EmbeddingModel> embeddingModels,
                                 CollectorAdminClient collector, ObjectMapper mapper,
                                 @Value("${policy.storage.corpus-location:minio://policy-corpus/corpus}") String corpusLocation,
                                 @Value("${policy.chunking.chunk-size:800}") int chunkSize,
                                 @Value("${policy.chunking.chunk-overlap:100}") int chunkOverlap,
                                 @Value("${policy.chunking.token-limit:1500}") int tokenLimit,
                                 @Value("${policy.chunking.strategy:auto}") String chunkStrategy) {
        this.dataSource = dataSource;
        this.jdbc = jdbc;
        this.repository = repository;
        this.profile = profile;
        this.embeddingModels = embeddingModels;
        this.collector = collector;
        this.mapper = mapper;
        this.corpusLocation = corpusLocation;
        this.chunkConfig = new PolicyChunker.Config(chunkSize, chunkOverlap, tokenLimit, chunkStrategy,
                List.of("\n\n", "\n", "。"));
        this.ingestTasks = new IngestTaskRepository(dataSource::getConnection);
        try {
            this.ingestTasks.initializeSchema();
            // 服务重启时，上次未结束的解析/向量任务无法继续执行，标记为失败避免永久占用「进行中」状态
            int recovered = jdbc.update("""
                    UPDATE policy_ingestion.t_corpus_pipeline_job
                    SET status='FAILED', finished_at=clock_timestamp(), updated_at=clock_timestamp(),
                        message=COALESCE(NULLIF(message, ''), '服务重启中断，请重新开始')
                    WHERE status IN ('PENDING', 'RUNNING')
                    """);
            if (recovered > 0) log.info("恢复上次未完成的语料任务 {} 个（标记为失败）", recovered);
        } catch (Exception e) {
            log.warn("语料处理任务表初始化失败：{}", e.getMessage());
        }
    }

    // ── 查询 ─────────────────────────────────────────────────────────────

    /** 站点管道汇总：文档/片段/向量/附件计数 + 最近解析与向量任务。 */
    public Map<String, Object> sitePipeline(String siteCode, String sourceId) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("siteCode", siteCode);
        result.put("sourceId", sourceId);
        result.put("downloadedDocuments", count("SELECT count(*) FROM policy_corpus.t_source_capture WHERE source_id=?", sourceId));
        result.put("parsedDocuments", count("""
                SELECT count(DISTINCT s.version_id) FROM policy_corpus.t_source_capture s
                WHERE s.source_id=? AND s.version_id IS NOT NULL
                """, sourceId));
        result.put("parsedPendingIndex", count("""
                SELECT count(DISTINCT s.version_id) FROM policy_corpus.t_source_capture s
                WHERE s.source_id=? AND s.version_id IS NOT NULL AND s.status <> 'INDEXED'
                """, sourceId));
        result.put("indexedDocuments", count("""
                SELECT count(*) FROM policy_corpus.t_document_index i
                JOIN policy_corpus.t_policy_document d ON d.id=i.document_id WHERE d.source_id=?
                """, sourceId));
        result.put("documents", count("SELECT count(*) FROM policy_corpus.t_policy_document WHERE source_id=?", sourceId));
        result.put("chunks", count("""
                SELECT count(*) FROM policy_corpus.t_policy_chunk c
                JOIN policy_corpus.t_policy_version v ON v.id=c.version_id
                JOIN policy_corpus.t_policy_document d ON d.id=v.document_id WHERE d.source_id=?
                """, sourceId));
        result.put("embeddings", count("""
                SELECT count(*) FROM policy_corpus.t_policy_embedding e
                JOIN policy_corpus.t_policy_version v ON v.id=e.version_id
                JOIN policy_corpus.t_policy_document d ON d.id=v.document_id WHERE d.source_id=?
                """, sourceId));
        result.put("attachments", count("SELECT count(*) FROM policy_corpus.t_policy_attachment WHERE source_id=?", sourceId));
        Map<String, Long> attachmentStatus = new LinkedHashMap<>();
        try {
            jdbc.query("SELECT status, count(*) AS c FROM policy_corpus.t_policy_attachment WHERE source_id=? GROUP BY status", rs -> {
                attachmentStatus.put(rs.getString("status"), rs.getLong("c"));
            }, sourceId);
        } catch (RuntimeException ignored) { }
        result.put("attachmentStatus", attachmentStatus);
        result.put("latestParseJob", latestJob(siteCode, "PARSE"));
        result.put("latestVectorJob", latestJob(siteCode, "VECTOR"));
        result.put("activeJob", activeJob(siteCode));
        return result;
    }

    public Map<String, Object> batchPipeline(String siteCode, String batchId) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("parse", null);
        result.put("vector", null);
        jdbc.query("""
                SELECT DISTINCT ON (stage) * FROM policy_ingestion.t_corpus_pipeline_job
                WHERE site_code=? AND batch_id=?
                ORDER BY stage, created_at DESC, id DESC
                """, (RowCallbackHandler) row -> {
            result.put("PARSE".equals(row.getString("stage")) ? "parse" : "vector", jobView(row));
        }, siteCode, batchId);
        return result;
    }

    public Map<String, Map<String, String>> batchStatuses(String siteCode, List<String> batchIds) {
        if (batchIds.isEmpty()) return Map.of();
        Map<String, Map<String, String>> statuses = new HashMap<>();
        var namedJdbc = new NamedParameterJdbcTemplate(jdbc);
        namedJdbc.query("""
                SELECT DISTINCT ON (batch_id, stage) batch_id, stage, status
                FROM policy_ingestion.t_corpus_pipeline_job
                WHERE site_code=:site AND batch_id IN (:batches)
                ORDER BY batch_id, stage, created_at DESC, id DESC
                """, Map.of("site", siteCode, "batches", batchIds), row -> {
            statuses.computeIfAbsent(row.getString("batch_id"), ignored -> new HashMap<>())
                    .put(row.getString("stage"), row.getString("status"));
        });
        return statuses;
    }

    public Map<String, Object> job(UUID jobId) {
        return jdbc.query("SELECT * FROM policy_ingestion.t_corpus_pipeline_job WHERE id=?", (rs, n) -> jobView(rs), jobId)
                .stream().findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "任务不存在"));
    }

    // ── 控制 ─────────────────────────────────────────────────────────────

    /**
     * 开始解析：抓取完成后的批次清单解析成 version/chunk（不向量化）；完成后自动链式创建向量导入任务。
     * batchId 为空时默认取最新已完成的抓取批次。
     */
    public Map<String, Object> startParse(String siteCode, String batchId) {
        ensureNoActiveJob(siteCode);
        JsonNode batch = resolveBatch(siteCode, batchId);
        return startBatchParse(siteCode, batch, sourceIdForSite(siteCode));
    }

    private Map<String, Object> startBatchParse(String siteCode, JsonNode batch, String sourceId) {
        long runId = batch.path("id").asLong();
        String resolvedBatchId = batch.path("batchId").asText();
        UUID jobId = createJob(siteCode, sourceId, resolvedBatchId, runId, "PARSE");
        executor.submit(() -> runParseJob(jobId, siteCode, sourceId, runId, resolvedBatchId, true));
        return job(jobId);
    }

    /** 单独开始向量导入：只处理已解析但未索引的文档（含附件解析完成的版本）。 */
    public Map<String, Object> startVector(String siteCode, String batchId) {
        ensureNoActiveJob(siteCode);
        String resolved = batchId == null || batchId.isBlank() ? null : batchId.trim();
        Long runId = null;
        if (resolved != null) {
            JsonNode batch = resolveBatch(siteCode, resolved);
            runId = batch.path("id").asLong();
            resolved = batch.path("batchId").asText();
        }
        return startBatchVector(siteCode, sourceIdForSite(siteCode), resolved, runId);
    }

    public synchronized Map<String, Object> startBatchStage(String siteCode, long runId, boolean parse) {
        ensureNoActiveJob(siteCode);
        var batch = collector.batch(siteCode, runId);
        var siteBatches = collector.batches(siteCode, 1, 0);
        var latest = siteBatches.path("items").path(0);
        if (List.of("PENDING", "RUNNING").contains(latest.path("status").asText())) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "请等待该站点抓取结束后再开始处理");
        }
        if (!List.of("SUCCESS", "PARTIAL", "STOPPED").contains(batch.path("status").asText())
                || batch.path("successCount").asInt() == 0) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "该批次暂无可处理的抓取内容");
        }
        String sourceId = siteBatches.path("site").path("sourceId").asText("");
        if (sourceId.isBlank()) throw new ResponseStatusException(HttpStatus.CONFLICT, "站点缺少数据源标识");
        return parse ? startBatchParse(siteCode, batch, sourceId)
                : startBatchVector(siteCode, sourceId, batch.path("batchId").asText(), runId);
    }

    private String sourceIdForSite(String siteCode) {
        return collector.batches(siteCode, 1, 0).path("site").path("sourceId").asText(SOURCE_ID);
    }

    private Map<String, Object> startBatchVector(String siteCode, String sourceId, String batchId, Long runId) {
        UUID jobId = createJob(siteCode, sourceId, batchId, runId, "VECTOR");
        executor.submit(() -> runVectorJob(jobId, sourceId, batchId));
        return job(jobId);
    }

    public Map<String, Object> stopJob(UUID jobId) {
        int updated = jdbc.update("""
                UPDATE policy_ingestion.t_corpus_pipeline_job
                SET stop_requested=true, updated_at=clock_timestamp()
                WHERE id=? AND status IN ('PENDING','RUNNING')
                """, jobId);
        if (updated == 0) {
            Map<String, Object> existing = job(jobId);
            if (!List.of("PENDING", "RUNNING").contains(String.valueOf(existing.get("status")))) return existing;
        }
        return job(jobId);
    }

    private void ensureNoActiveJob(String siteCode) {
        Integer active = jdbc.queryForObject("""
                SELECT count(*) FROM policy_ingestion.t_corpus_pipeline_job
                WHERE site_code=? AND status IN ('PENDING','RUNNING')
                """, Integer.class, siteCode);
        if (active != null && active > 0)
            throw new ResponseStatusException(HttpStatus.CONFLICT, "当前已有解析或向量任务在运行，请等待完成后再开始");
    }

    /** 取最新已完成抓取批次（若传 batchId 则按 batchId 匹配），并拒绝抓取进行中的状态。 */
    private JsonNode resolveBatch(String siteCode, String batchId) {
        JsonNode data;
        try {
            data = collector.batches(siteCode, 50, 0);
        } catch (RuntimeException e) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "暂时无法读取抓取服务，请稍后重试");
        }
        JsonNode items = data == null ? null : data.path("items");
        if (items == null || !items.isArray() || items.isEmpty())
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "暂无可处理的抓取批次");
        for (JsonNode item : items) {
            String status = item.path("status").asText("");
            if ("RUNNING".equals(status) || "PENDING".equals(status))
                throw new ResponseStatusException(HttpStatus.CONFLICT, "抓取仍在进行中，请等待抓取下载完成后再开始解析/向量导入");
        }
        if (batchId != null && !batchId.isBlank()) {
            String target = batchId.trim();
            for (JsonNode item : items) {
                if (target.equals(item.path("batchId").asText()) || target.equals(item.path("id").asText()))
                    return item;
            }
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "未找到抓取批次：" + batchId);
        }
        for (JsonNode item : items) {
            String status = item.path("status").asText("");
            if ("SUCCESS".equals(status) || "PARTIAL".equals(status)) return item;
        }
        throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "暂无可解析的已完成抓取批次");
    }

    private UUID createJob(String siteCode, String sourceId, String batchId, Long runId, String stage) {
        UUID id = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO policy_ingestion.t_corpus_pipeline_job
                  (id, site_code, source_id, batch_id, crawl_run_id, stage, status)
                VALUES (?,?,?,?,?,?, 'PENDING')
                """, id, siteCode, sourceId, batchId, runId, stage);
        return id;
    }

    // ── PARSE 任务 ───────────────────────────────────────────────────────

    private record ManifestItem(String externalId, String changeType, JsonNode entry) { }

    private void runParseJob(UUID jobId, String siteCode, String sourceId, long runId, String batchId, boolean chainVector) {
        markRunning(jobId);
        int processed = 0;
        int failed = 0;
        boolean stopped = false;
        List<String> errors = new ArrayList<>();
        try {
            ObjectStore store = ObjectStores.fromLocation(corpusLocation);
            List<ManifestItem> targets = loadTargets(store, sourceId, runId, batchId);
            updateJobTotal(jobId, targets.size());
            for (ManifestItem item : targets) {
                if (stopRequested(jobId)) { stopped = true; break; }
                try {
                    HtmlPolicyParser.Parsed parsed = parseEntry(store, item.entry());
                    // WeKnora 风格自适应分块（标题面包屑 / token 预算 / 表格按行切分 / 校验回退，配方 html-chunks-v2）
                    parsed = PolicyChunker.apply(parsed, chunkConfig);
                    repository.save(store.location(), item.entry(), parsed, null, null, "PARSED", null);
                    processed++;
                } catch (Exception e) {
                    failed++;
                    if (errors.size() < 10) errors.add(item.externalId() + ": " + shortMessage(e));
                    log.warn("【解析失败】job={} item={} 错误={}", jobId, item.externalId(), shortMessage(e));
                }
                updateJobProgress(jobId, processed, failed);
                if (Thread.currentThread().isInterrupted()) { stopped = true; break; }
            }
            String status = stopped ? "STOPPED"
                    : failed == 0 ? "COMPLETED" : processed > 0 ? "PARTIAL" : "FAILED";
            finishJob(jobId, status, processed, failed, buildMessage(status, processed, failed, errors));
            log.info("【解析结束】job={} batch={} status={} 成功={} 失败={}", jobId, batchId, status, processed, failed);
            if (chainVector && !stopped && processed > 0) {
                UUID vectorJob = createJob(siteCode, sourceId, batchId, runId, "VECTOR");
                runVectorJob(vectorJob, sourceId, batchId);
            }
        } catch (Exception e) {
            log.warn("【解析任务异常】job={} 错误={}", jobId, e.getMessage());
            finishJob(jobId, "FAILED", processed, failed, shortMessage(e));
        }
    }

    private List<ManifestItem> loadTargets(ObjectStore store, String sourceId, long runId, String batchId) throws Exception {
        List<ManifestItem> result = new ArrayList<>();
        JsonNode manifest = null;
        try {
            manifest = collector.manifest(runId);
        } catch (RuntimeException ignored) {
            // 旧版抓取服务或旧批次：回退到 MinIO 清单文件
        }
        JsonNode entries = manifest == null ? null : manifest.path("entries");
        if (entries != null && entries.isArray() && !entries.isEmpty()) {
            for (JsonNode row : entries) {
                String changeType = row.path("changeType").asText("NEW");
                if (!"NEW".equals(changeType) && !"CHANGED".equals(changeType)) continue;
                JsonNode entry = row.path("entry");
                if (entry.isTextual()) entry = mapper.readTree(entry.asText());
                if (!entry.isObject()) continue;
                result.add(new ManifestItem(row.path("externalId").asText(""), changeType, normalizeEntry(entry, sourceId, batchId)));
            }
            return result;
        }
        // 旧清单：capture/<source>/<batch>/manifest.jsonl + changes.json
        String base = "capture/" + sourceId + "/" + batchId + "/";
        Map<String, String> changeTypes = new HashMap<>();
        try {
            JsonNode changes = mapper.readTree(store.get(base + "changes.json"));
            for (JsonNode item : changes.path("items")) {
                changeTypes.put(item.path("external_id").asText(), item.path("change_type").asText("NEW"));
            }
        } catch (Exception ignored) { }
        String lines = new String(store.get(base + "manifest.jsonl"), StandardCharsets.UTF_8);
        for (String line : lines.split("\n")) {
            if (line.isBlank()) continue;
            JsonNode entry = mapper.readTree(line);
            String externalId = entry.path("external_id").asText("");
            String changeType = changeTypes.isEmpty() ? "NEW" : changeTypes.get(externalId);
            if (!"NEW".equals(changeType) && !"CHANGED".equals(changeType)) continue;
            result.add(new ManifestItem(externalId, changeType, normalizeEntry(entry, sourceId, batchId)));
        }
        return result;
    }

    private JsonNode normalizeEntry(JsonNode entry, String sourceId, String batchId) {
        ObjectNode copy = entry.deepCopy();
        if (!copy.hasNonNull("source_id")) copy.put("source_id", sourceId);
        if (!copy.hasNonNull("batch_id")) copy.put("batch_id", batchId);
        if (!copy.hasNonNull("fetched_at")) copy.put("fetched_at", OffsetDateTime.now().toString());
        if (!copy.hasNonNull("url")) copy.put("url", copy.path("final_url").asText(""));
        return copy;
    }

    /** 解析单条清单：优先使用规范化正文（旧清单），否则读取原始页面并抽取正文。 */
    private HtmlPolicyParser.Parsed parseEntry(ObjectStore store, JsonNode entry) throws Exception {
        String url = entry.path("final_url").asText(entry.path("url").asText());
        String titleHint = entry.path("title").asText("");
        JsonNode normalized = entry.get("normalized_html");
        if (normalized != null && !normalized.isNull() && !normalized.path("path").asText("").isBlank()) {
            byte[] bytes = store.get(normalized.path("path").asText());
            String expected = normalized.path("sha256").asText("");
            if (!expected.isBlank() && !CorpusFiles.hash(bytes).equalsIgnoreCase(expected))
                throw new IllegalArgumentException("规范化正文在验收后发生变化");
            return new HtmlPolicyParser().parse(bytes, url, "article", titleHint);
        }
        JsonNode raw = entry.path("raw_page");
        String rawPath = raw.path("raw_path").asText("");
        if (rawPath.isBlank()) throw new IllegalArgumentException("清单缺少原始页面对象");
        byte[] rawBytes = store.get(rawPath);
        String expectedRaw = raw.path("raw_sha256").asText("");
        if (!expectedRaw.isBlank() && !CorpusFiles.hash(rawBytes).equalsIgnoreCase(expectedRaw))
            throw new IllegalArgumentException("原始页面在验收后发生变化");
        Element main = Jsoup.parse(new ByteArrayInputStream(rawBytes), null, url).selectFirst(".mainTextBox");
        if (main == null) return new HtmlPolicyParser().parse(rawBytes, url, "", titleHint);
        Element noise = main.getElementById("div_div");
        if (noise != null) noise.remove();
        main.select("script,style,noscript").remove();
        byte[] article = ("<article>\n" + main.html() + "\n</article>\n").getBytes(StandardCharsets.UTF_8);
        return new HtmlPolicyParser().parse(article, url, "article", titleHint);
    }

    // ── VECTOR 任务 ──────────────────────────────────────────────────────

    private record VectorTarget(UUID documentId, UUID versionId) { }

    private void runVectorJob(UUID jobId, String sourceId, String batchId) {
        markRunning(jobId);
        int processed = 0;
        int failed = 0;
        boolean stopped = false;
        List<String> errors = new ArrayList<>();
        try {
            EmbeddingModel model = embeddingModels.getIfAvailable();
            if (model == null) throw new IllegalStateException("主应用未配置 DashScope 嵌入模型，无法生成向量");
            List<VectorTarget> targets = loadVectorTargets(sourceId, batchId);
            updateJobTotal(jobId, targets.size());
            for (VectorTarget target : targets) {
                if (stopRequested(jobId)) { stopped = true; break; }
                try {
                    List<String> texts = jdbc.query(
                            "SELECT embedding_text FROM policy_corpus.t_policy_chunk WHERE version_id=? ORDER BY ordinal",
                            (rs, n) -> rs.getString(1), target.versionId());
                    if (texts.isEmpty()) throw new IllegalArgumentException("片段为空");
                    List<float[]> vectors = embedSafely(model, texts);
                    repository.publishParsed(target.documentId(), target.versionId(), profile, vectors);
                    processed++;
                } catch (Exception e) {
                    failed++;
                    if (errors.size() < 10) errors.add(target.versionId() + ": " + shortMessage(e));
                    log.warn("【向量失败】job={} version={} 错误={}", jobId, target.versionId(), shortMessage(e));
                }
                updateJobProgress(jobId, processed, failed);
                if (Thread.currentThread().isInterrupted()) { stopped = true; break; }
            }
            String status = stopped ? "STOPPED"
                    : failed == 0 ? "COMPLETED" : processed > 0 ? "PARTIAL" : "FAILED";
            finishJob(jobId, status, processed, failed, buildMessage(status, processed, failed, errors));
            log.info("【向量结束】job={} batch={} status={} 成功={} 失败={}", jobId, batchId, status, processed, failed);
        } catch (Exception e) {
            log.warn("【向量任务异常】job={} 错误={}", jobId, e.getMessage());
            finishJob(jobId, "FAILED", processed, failed, shortMessage(e));
        }
    }

    /**
     * 安全调用 Embedding：单条文本按字符上限截断（原文仍完整保留在 t_policy_chunk.text 与引用展示中），
     * 并按条数与累计字符数双重分批，避免超长表格片段触发 HTTP 400（Range of input length should be [1, 33000]）。
     */
    private List<float[]> embedSafely(EmbeddingModel model, List<String> texts) {
        List<float[]> vectors = new ArrayList<>(texts.size());
        List<String> batch = new ArrayList<>();
        int batchChars = 0;
        for (String raw : texts) {
            String text = truncateForEmbedding(raw);
            if (!batch.isEmpty() && (batch.size() >= EMBED_BATCH || batchChars + text.length() > MAX_EMBED_BATCH_CHARS)) {
                vectors.addAll(model.embed(batch));
                batch.clear();
                batchChars = 0;
            }
            batch.add(text);
            batchChars += text.length();
        }
        if (!batch.isEmpty()) vectors.addAll(model.embed(batch));
        if (vectors.size() != texts.size())
            throw new IllegalStateException("向量数量与片段不一致：" + vectors.size() + " != " + texts.size());
        return vectors;
    }

    private static String truncateForEmbedding(String text) {
        if (text == null) return "空片段";
        String value = text.strip();
        if (value.isEmpty()) return "空片段";
        if (value.length() <= MAX_EMBED_TEXT_CHARS) return value;
        int end = MAX_EMBED_TEXT_CHARS;
        if (Character.isHighSurrogate(value.charAt(end - 1))) end--;
        return value.substring(0, end);
    }

    private List<VectorTarget> loadVectorTargets(String sourceId, String batchId) {
        Set<String> seen = new LinkedHashSet<>();
        List<VectorTarget> targets = new ArrayList<>();
        String htmlSql = """
                SELECT DISTINCT ON (s.version_id) v.document_id, s.version_id
                FROM policy_corpus.t_source_capture s
                JOIN policy_corpus.t_policy_version v ON v.id = s.version_id
                WHERE s.source_id = ? AND s.version_id IS NOT NULL AND s.status = 'PARSED'
                """ + (batchId == null ? "" : " AND s.batch_id = ?") + " ORDER BY s.version_id, s.observed_at DESC";
        Object[] htmlArgs = batchId == null ? new Object[]{sourceId} : new Object[]{sourceId, batchId};
        jdbc.query(htmlSql, rs -> {
            UUID versionId = rs.getObject("version_id", UUID.class);
            if (seen.add(versionId.toString()))
                targets.add(new VectorTarget(rs.getObject("document_id", UUID.class), versionId));
        }, htmlArgs);
        String attachmentSql = """
                SELECT DISTINCT a.document_id, a.version_id
                FROM policy_corpus.t_policy_attachment a
                JOIN policy_corpus.t_policy_version pv ON pv.id = a.parent_version_id
                JOIN policy_corpus.t_source_capture ps ON ps.id = pv.origin_capture_id
                WHERE a.status = 'PARSED' AND a.version_id IS NOT NULL AND ps.source_id = ?
                """ + (batchId == null ? "" : " AND ps.batch_id = ?") + " ORDER BY a.version_id";
        Object[] attArgs = batchId == null ? new Object[]{sourceId} : new Object[]{sourceId, batchId};
        jdbc.query(attachmentSql, rs -> {
            UUID versionId = rs.getObject("version_id", UUID.class);
            if (seen.add(versionId.toString()))
                targets.add(new VectorTarget(rs.getObject("document_id", UUID.class), versionId));
        }, attArgs);
        return targets;
    }

    // ── 任务状态 ─────────────────────────────────────────────────────────

    private void markRunning(UUID jobId) {
        if (stopRequested(jobId)) return;
        jdbc.update("""
                UPDATE policy_ingestion.t_corpus_pipeline_job
                SET status='RUNNING', started_at=clock_timestamp(), updated_at=clock_timestamp()
                WHERE id=?
                """, jobId);
    }

    private boolean stopRequested(UUID jobId) {
        try {
            Boolean stop = jdbc.queryForObject(
                    "SELECT stop_requested FROM policy_ingestion.t_corpus_pipeline_job WHERE id=?", Boolean.class, jobId);
            return Boolean.TRUE.equals(stop);
        } catch (RuntimeException e) {
            return false;
        }
    }

    private void updateJobTotal(UUID jobId, int total) {
        jdbc.update("UPDATE policy_ingestion.t_corpus_pipeline_job SET total=?, updated_at=clock_timestamp() WHERE id=?", total, jobId);
    }

    private void updateJobProgress(UUID jobId, int processed, int failed) {
        jdbc.update("""
                UPDATE policy_ingestion.t_corpus_pipeline_job
                SET processed=?, failed=?, updated_at=clock_timestamp() WHERE id=?
                """, processed, failed, jobId);
    }

    private void finishJob(UUID jobId, String status, int processed, int failed, String message) {
        jdbc.update("""
                UPDATE policy_ingestion.t_corpus_pipeline_job
                SET status=?, processed=?, failed=?, message=?, finished_at=clock_timestamp(), updated_at=clock_timestamp()
                WHERE id=?
                """, status, processed, failed, message == null ? null : message.length() > 2000 ? message.substring(0, 2000) : message, jobId);
    }

    private static String buildMessage(String status, int processed, int failed, List<String> errors) {
        if ("COMPLETED".equals(status)) return "处理完成：" + processed + " 条";
        String base = ("STOPPED".equals(status) ? "已停止：" : "部分失败：") + "成功 " + processed + "，失败 " + failed;
        return errors.isEmpty() ? base : base + "；" + String.join("；", errors);
    }

    private static String shortMessage(Exception e) {
        String message = e.getMessage();
        if (message == null || message.isBlank()) message = e.getClass().getSimpleName();
        return message.length() > 200 ? message.substring(0, 200) : message;
    }

    private Map<String, Object> latestJob(String siteCode, String stage) {
        try {
            return jdbc.query("""
                    SELECT * FROM policy_ingestion.t_corpus_pipeline_job
                    WHERE site_code=? AND stage=? ORDER BY created_at DESC LIMIT 1
                    """, (rs, n) -> jobView(rs), siteCode, stage).stream().findFirst().orElse(null);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private Map<String, Object> activeJob(String siteCode) {
        try {
            return jdbc.query("""
                    SELECT * FROM policy_ingestion.t_corpus_pipeline_job
                    WHERE site_code=? AND status IN ('PENDING','RUNNING') ORDER BY created_at DESC LIMIT 1
                    """, (rs, n) -> jobView(rs), siteCode).stream().findFirst().orElse(null);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private Map<String, Object> jobView(java.sql.ResultSet rs) throws java.sql.SQLException {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", rs.getObject("id", UUID.class).toString());
        row.put("siteCode", rs.getString("site_code"));
        row.put("sourceId", rs.getString("source_id"));
        row.put("batchId", rs.getString("batch_id"));
        long runId = rs.getLong("crawl_run_id");
        row.put("crawlRunId", rs.wasNull() ? null : runId);
        row.put("stage", rs.getString("stage"));
        row.put("status", rs.getString("status"));
        row.put("total", rs.getInt("total"));
        row.put("processed", rs.getInt("processed"));
        row.put("failed", rs.getInt("failed"));
        row.put("stopRequested", rs.getBoolean("stop_requested"));
        row.put("message", rs.getString("message"));
        row.put("createdAt", iso(rs.getTimestamp("created_at")));
        row.put("startedAt", iso(rs.getTimestamp("started_at")));
        row.put("finishedAt", iso(rs.getTimestamp("finished_at")));
        row.put("updatedAt", iso(rs.getTimestamp("updated_at")));
        return row;
    }

    private static String iso(Timestamp value) {
        return value == null ? null : value.toInstant().toString();
    }

    private long count(String sql, Object... args) {
        try {
            Long value = jdbc.queryForObject(sql, Long.class, args);
            return value == null ? 0 : value;
        } catch (RuntimeException e) {
            return 0;
        }
    }
}
