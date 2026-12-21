package io.github.heartfire.policytong.policy.document;

import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.heartfire.policytong.policy.ingestion.IngestTaskRepository;
import io.github.heartfire.policytong.policy.ingestion.PolicyUpdateService;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** 真实 PG：后台向量更新与 CLI 共用的增量更新链路——只导入 NEW/CHANGED，并回查发布是否真正落地。 */
@EnabledIfEnvironmentVariable(named = "POLICY_INGEST_TEST_DB", matches = "true")
class PolicyUpdateServiceIntegrationTest {
    private static IngestTaskRepository.Connections connections;
    private static PolicyCorpusRepository repository;
    private static final PolicyCorpusRepository.Profile PROFILE = new PolicyCorpusRepository.Profile(
            "update-svc-3d-v1", "test", "fixed-vector", "test-v1", 3, "title-text-v1");
    private static final String SOURCE = "beijing-gov-policy";
    private static final String URL = "https://www.beijing.gov.cn/zhengce/zhengcefagui/202601/t20260105_4400940.html";
    private static final String BODY = "这是一份合成测试政策正文，不是真实政策。申请人需要准备示例材料甲并核对正式来源。";
    @TempDir Path root;

    @BeforeAll
    static void initialize() throws Exception {
        String port = System.getenv().getOrDefault("POLICY_INGEST_DB_PORT", "55432");
        if (!port.matches("[0-9]{1,5}")) throw new IllegalArgumentException("本机测试端口无效");
        connections = () -> DriverManager.getConnection("jdbc:postgresql://127.0.0.1:" + port + "/policy_agent_local_test",
                "policy_dev", System.getenv().getOrDefault("POLICY_INGEST_DB_PASSWORD", "policy_local_dev"));
        repository = new PolicyCorpusRepository(connections);
        repository.initializeSchema();
    }

    @BeforeEach
    void clean() throws Exception {
        try (var connection = connections.open(); var statement = connection.createStatement()) {
            statement.execute("TRUNCATE policy_corpus.t_kb_document_task,policy_corpus.t_policy_chunk_revision,policy_corpus.t_policy_attachment,policy_corpus.t_document_index,"
                    + "policy_corpus.t_policy_embedding,policy_corpus.t_policy_chunk,policy_corpus.t_source_capture,"
                    + "policy_corpus.t_policy_version,policy_corpus.t_policy_document,policy_corpus.t_policy_metadata_snapshot,policy_corpus.t_embedding_profile");
        }
        repository.ensureProfile(PROFILE);
    }

    @Test
    void metadataOnlyChangeVerifiesPublicationAndHandlesRetryAndLateOldBatch() throws Exception {
        LocalObjectStore store = new LocalObjectStore(root);
        var service = new PolicyUpdateService(repository);
        AtomicInteger encoderCalls = new AtomicInteger();
        PolicyUpdateService.Publisher publisher = new PolicyUpdateService.Publisher(PROFILE, texts -> {
            encoderCalls.incrementAndGet();
            return texts.stream().map(t -> new float[]{1, 0, 0}).toList();
        });

        // 首次抓取：新增 1 条，需要真实计算向量。
        writeBatch("update-v1", "2026-12-14T10:00:00+08:00", "2027-12-31", "VALID", "现行有效", "NEW", "4400940");
        Map<String, Object> first = service.apply(store, changesKey("update-v1"), manifestKey("update-v1"), publisher);
        assertEquals("VERIFIED", first.get("status"));
        assertEquals(true, first.get("verified"));
        assertEquals(1, encoderCalls.get());
        assertEquals(1, count("t_policy_version"));
        assertEquals(1, count("t_policy_metadata_snapshot"));
        long chunks = count("t_policy_chunk");
        assertTrue(chunks >= 2);
        assertEquals(chunks, count("t_policy_embedding"));
        assertEquals(1, count("t_source_capture"));
        assertPublication(first, "PUBLISHED", "VALID", "2027-12-31");
        UUID versionId = singleUuid("SELECT version_id FROM policy_corpus.t_document_index");
        UUID firstMetadataId = singleUuid("SELECT metadata_id FROM policy_corpus.t_document_index");

        // 正文不变、只改废止日期与有效性：发布新元数据快照，不新建版本、不调用模型。
        writeBatch("update-v2", "2026-12-15T10:00:00+08:00", "2026-12-31", "INVALID", "已废止", "CHANGED", "4400940");
        Map<String, Object> second = service.apply(store, changesKey("update-v2"), manifestKey("update-v2"), publisher);
        assertEquals("VERIFIED", second.get("status"));
        assertEquals(true, second.get("verified"));
        assertEquals(0, second.get("newCount"));
        assertEquals(1, second.get("changedCount"));
        assertEquals(1, encoderCalls.get(), "正文版本与向量已齐备时不应重复调用 Embedding");
        assertEquals(1, count("t_policy_version"));
        assertEquals(2, count("t_policy_metadata_snapshot"));
        assertEquals(chunks, count("t_policy_embedding"));
        UUID secondMetadataId = singleUuid("SELECT metadata_id FROM policy_corpus.t_document_index");
        assertEquals(versionId, singleUuid("SELECT version_id FROM policy_corpus.t_document_index"));
        assertNotEquals(firstMetadataId, secondMetadataId);
        assertPublication(second, "PUBLISHED", "INVALID", "2026-12-31");
        var doc = repository.search(PROFILE, new float[]{1, 0, 0}, 5, 0.6).getFirst();
        assertEquals("INVALID", doc.getMetadata().get("validity_status"));
        assertEquals("2026-12-31", doc.getMetadata().get("abolition_date"));

        // 同批重试：幂等，向量调用仍为 0 次，发布指针不变。
        Map<String, Object> retried = service.apply(store, changesKey("update-v2"), manifestKey("update-v2"), publisher);
        assertEquals("VERIFIED", retried.get("status"));
        assertEquals(1, encoderCalls.get());
        assertEquals(1, count("t_policy_version"));
        assertEquals(2, count("t_policy_metadata_snapshot"));
        assertEquals(chunks, count("t_policy_embedding"));
        assertEquals(secondMetadataId, singleUuid("SELECT metadata_id FROM policy_corpus.t_document_index"));

        // 旧批次晚到：不回退发布指针，且旧批次自己的发布核验明确失败。
        writeBatch("update-v0", "2026-12-01T10:00:00+08:00", "2027-12-31", "VALID", "现行有效", "NEW", "4400940");
        Map<String, Object> late = service.apply(store, changesKey("update-v0"), manifestKey("update-v0"), publisher);
        assertEquals("FAILED", late.get("status"));
        assertEquals(false, late.get("verified"));
        assertPublication(late, "METADATA_MISMATCH", "INVALID", "2026-12-31");
        assertTrue(String.valueOf(late.get("message")).contains("元数据不一致"));
        assertEquals(secondMetadataId, singleUuid("SELECT metadata_id FROM policy_corpus.t_document_index"));
        assertEquals(versionId, singleUuid("SELECT version_id FROM policy_corpus.t_document_index"));
        assertEquals("INVALID", repository.search(PROFILE, new float[]{1, 0, 0}, 5, 0.6)
                .getFirst().getMetadata().get("validity_status"));
    }

    @Test
    void unchangedBatchSkipsImportAndMissingTargetReportsFailureReason() throws Exception {
        LocalObjectStore store = new LocalObjectStore(root);
        var service = new PolicyUpdateService(repository);
        PolicyUpdateService.Publisher publisher = new PolicyUpdateService.Publisher(PROFILE,
                texts -> texts.stream().map(t -> new float[]{1, 0, 0}).toList());
        writeBatch("skip-v1", "2026-12-14T10:00:00+08:00", "2027-12-31", "VALID", "现行有效", "NEW", "4400940");
        assertEquals("VERIFIED", service.apply(store, changesKey("skip-v1"), manifestKey("skip-v1"), publisher).get("status"));
        long capturesBefore = count("t_source_capture");

        // 未变批次：不导入、不新增观察记录，返回明确的“无需导入”结论。
        writeBatch("skip-v2", "2026-12-15T10:00:00+08:00", "2027-12-31", "VALID", "现行有效", "UNCHANGED", "4400940");
        Map<String, Object> skipped = service.apply(store, changesKey("skip-v2"), manifestKey("skip-v2"), publisher);
        assertEquals("VERIFIED", skipped.get("status"));
        assertEquals(true, skipped.get("skipped"));
        assertTrue(String.valueOf(skipped.get("message")).contains("无需导入"));
        assertEquals(capturesBefore, count("t_source_capture"));

        // 清单中没有的目标：导入 0 条，发布核验指出文档未找到。
        writeChangesOnly("missing-v1", "missing-guide");
        Map<String, Object> missing = service.apply(store, changesKey("missing-v1"), manifestKey("missing-v1"), publisher);
        assertEquals("FAILED", missing.get("status"));
        assertEquals(false, missing.get("verified"));
        assertPublication(missing, "DOCUMENT_NOT_FOUND", null, null);
        assertTrue(String.valueOf(missing.get("message")).contains("未索引 1 条"));

        // changes.json 指向的清单与触发批次不一致时直接拒绝。
        var mismatch = assertThrows(IllegalArgumentException.class,
                () -> service.apply(store, changesKey("skip-v1"), manifestKey("skip-v2"), publisher));
        assertTrue(mismatch.getMessage().contains("不一致"));
    }

    private void assertPublication(Map<String, Object> result, String reason, String validityStatus, String abolitionDate) {
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> publication = (List<Map<String, Object>>) result.get("publication");
        assertEquals(1, publication.size());
        Map<String, Object> entry = publication.getFirst();
        assertEquals("4400940".equals(entry.get("externalId")) || "missing-guide".equals(entry.get("externalId")), true);
        assertEquals(reason, entry.get("reason"));
        assertEquals("PUBLISHED".equals(reason), entry.get("metadataMatches"));
        assertEquals(!"DOCUMENT_NOT_FOUND".equals(reason), entry.get("found"));
        if (validityStatus != null) assertEquals(validityStatus, entry.get("validityStatus"));
        if (abolitionDate != null) assertEquals(abolitionDate, entry.get("abolitionDate"));
        @SuppressWarnings("unchecked")
        Map<String, Object> summary = (Map<String, Object>) result.get("publicationSummary");
        assertEquals(1, summary.get("targets"));
        assertEquals("PUBLISHED".equals(reason) ? 1 : 0, summary.get("published"));
        assertEquals("PUBLISHED".equals(reason), summary.get("verified"));
    }

    private String manifestKey(String batch) { return "capture/" + SOURCE + "/" + batch + "/manifest.jsonl"; }
    private String changesKey(String batch) { return "capture/" + SOURCE + "/" + batch + "/changes.json"; }

    private void writeBatch(String batch, String fetchedAt, String abolitionDate, String validityStatus,
                            String validityRaw, String changeType, String externalId) throws Exception {
        byte[] raw = ("<html><head><title>原始页面</title></head><body><div class=\"mainTextBox\"><p>"
                + BODY + "</p></div></body></html>").getBytes(StandardCharsets.UTF_8);
        byte[] normalized = ("<article>\n<h1>北京市合成测试政策</h1>\n<p>" + BODY + "</p>\n</article>\n")
                .getBytes(StandardCharsets.UTF_8);
        byte[] markdown = ("# 北京市合成测试政策\n\n" + BODY + "\n").getBytes(StandardCharsets.UTF_8);
        String rawPath = "raw/pages/" + CorpusFiles.hash(raw) + ".html";
        String normalizedPath = "normalized/" + SOURCE + "/" + batch + "/4400940.html";
        String markdownPath = "normalized/" + SOURCE + "/" + batch + "/4400940.md";
        for (String key : List.of(rawPath, normalizedPath, markdownPath)) {
            Path target = root.resolve(key);
            Files.createDirectories(target.getParent());
            Files.write(target, switch (key) {
                case String p when p.equals(rawPath) -> raw;
                case String p when p.equals(normalizedPath) -> normalized;
                default -> markdown;
            });
        }
        ObjectNode entry = CorpusFiles.JSON.createObjectNode();
        entry.put("schema_version", "2.0").put("source_id", SOURCE).put("batch_id", batch)
                .put("external_id", externalId).put("url", URL).put("final_url", URL)
                .put("fetched_at", fetchedAt).put("http_status", 200)
                .put("content_type", "text/html; charset=utf-8")
                .put("title", "北京市合成测试政策").put("document_no", "京政发〔2026〕1号")
                .put("category", "综合政务").put("validity_raw", validityRaw).put("validity_status", validityStatus)
                .put("region", "北京市").put("publish_time", "2026-01-05").put("written_time", "2026-01-01")
                .put("abolition_date", abolitionDate)
                .put("content_md5", CorpusFiles.hash(BODY.getBytes(StandardCharsets.UTF_8)));
        entry.putArray("issuing_organs").add("北京市人民政府");
        entry.putObject("raw_page").put("raw_path", rawPath)
                .put("raw_sha256", CorpusFiles.hash(raw)).put("raw_bytes", raw.length);
        entry.putObject("normalized_html").put("path", normalizedPath).put("sha256", CorpusFiles.hash(normalized));
        entry.putObject("markdown").put("path", markdownPath).put("sha256", CorpusFiles.hash(markdown));
        entry.putArray("links");
        entry.putObject("extra").put("guideId", "1");
        putKey(manifestKey(batch), entry.toString() + "\n");
        writeChanges(batch, externalId, changeType);
    }

    private void writeChangesOnly(String batch, String externalId) throws Exception {
        // 清单保留原条目，changes.json 指向不存在的目标，用于验证“未找到”分支。
        writeBatch(batch, "2026-12-15T10:00:00+08:00", "2026-12-31", "INVALID", "已废止", "NEW", "4400940");
        writeChanges(batch, externalId, "NEW");
    }

    private void writeChanges(String batch, String externalId, String changeType) throws Exception {
        Map<String, Object> changes = new LinkedHashMap<>();
        changes.put("schema_version", "1.0");
        changes.put("source_id", SOURCE);
        changes.put("batch_id", batch);
        changes.put("site_code", "bjpolicy");
        changes.put("manifest_key", manifestKey(batch));
        changes.put("generated_at", "2026-12-15T12:00:00+08:00");
        int isNew = "NEW".equals(changeType) ? 1 : 0;
        int isChanged = "CHANGED".equals(changeType) ? 1 : 0;
        int isUnchanged = "UNCHANGED".equals(changeType) ? 1 : 0;
        changes.put("new_count", isNew);
        changes.put("changed_count", isChanged);
        changes.put("unchanged_count", isUnchanged);
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("external_id", externalId);
        item.put("url", URL);
        item.put("title", "北京市合成测试政策");
        item.put("document_no", "京政发〔2026〕1号");
        item.put("publish_time", "2026-01-05");
        item.put("change_type", changeType);
        item.put("content_md5", CorpusFiles.hash(BODY.getBytes(StandardCharsets.UTF_8)));
        item.put("changed_fields", "CHANGED".equals(changeType) ? List.of("abolitionDate") : List.of());
        changes.put("items", List.of(item));
        putKey(changesKey(batch), CorpusFiles.JSON.writeValueAsString(changes));
    }

    private void putKey(String key, String text) throws Exception {
        Path target = root.resolve(key);
        Files.createDirectories(target.getParent());
        Files.writeString(target, text, StandardCharsets.UTF_8);
    }

    private static UUID singleUuid(String sql) throws Exception {
        try (var connection = connections.open(); var statement = connection.createStatement();
             var result = statement.executeQuery(sql)) {
            assertTrue(result.next());
            return result.getObject(1, UUID.class);
        }
    }

    private static long count(String table) throws Exception {
        try (var connection = connections.open(); var statement = connection.createStatement();
             var result = statement.executeQuery("SELECT count(*) FROM policy_corpus." + table)) {
            result.next();
            return result.getLong(1);
        }
    }
}
