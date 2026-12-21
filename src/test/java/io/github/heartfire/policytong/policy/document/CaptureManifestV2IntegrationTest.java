package io.github.heartfire.policytong.policy.document;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.heartfire.policytong.policy.ingestion.CaptureManifestV2Importer;
import io.github.heartfire.policytong.policy.ingestion.CorpusManifestValidator;
import io.github.heartfire.policytong.policy.ingestion.IngestTaskRepository;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** 真实 PG：消费 policy-crawler Capture Manifest v2 的 normalized_html，发布正文并登记附件关联。 */
@EnabledIfEnvironmentVariable(named = "POLICY_INGEST_TEST_DB", matches = "true")
class CaptureManifestV2IntegrationTest {
    private static IngestTaskRepository.Connections connections;
    private static PolicyCorpusRepository repository;
    private static AttachmentCorpusRepository attachments;
    private static final PolicyCorpusRepository.Profile PROFILE = new PolicyCorpusRepository.Profile(
            "capture-v2-3d-v1", "test", "fixed-vector", "test-v1", 3, "title-text-v1");
    private static final String SOURCE = "beijing-gov-policy";
    private static final String URL = "https://www.beijing.gov.cn/zhengce/zhengcefagui/202601/t20260105_4400940.html";
    @TempDir Path root;

    @BeforeAll
    static void initialize() throws Exception {
        String port = System.getenv().getOrDefault("POLICY_INGEST_DB_PORT", "55432");
        if (!port.matches("[0-9]{1,5}")) throw new IllegalArgumentException("本机测试端口无效");
        connections = () -> DriverManager.getConnection("jdbc:postgresql://127.0.0.1:" + port + "/policy_agent_local_test",
                "policy_dev", System.getenv().getOrDefault("POLICY_INGEST_DB_PASSWORD", "policy_local_dev"));
        repository = new PolicyCorpusRepository(connections);
        attachments = new AttachmentCorpusRepository(connections);
        repository.initializeSchema();
    }

    @BeforeEach
    void clean() throws Exception {
        try (var connection = connections.open(); var statement = connection.createStatement()) {
            statement.execute("TRUNCATE policy_corpus.t_kb_document_task,policy_corpus.t_policy_chunk_revision,policy_corpus.t_policy_attachment,policy_corpus.t_document_index,"
                    + "policy_corpus.t_policy_embedding,policy_corpus.t_policy_chunk,policy_corpus.t_source_capture,"
                    + "policy_corpus.t_policy_version,policy_corpus.t_policy_document,policy_corpus.t_policy_metadata_snapshot,policy_corpus.t_embedding_profile");
        }
    }

    @Test
    void importsV2ManifestPublishesAndRegistersAttachmentsIdempotently() throws Exception {
        Fixture fixture = fixture("bj-v2-001", "2026-12-15T14:38:17.310247Z",
                "这是一份合成测试政策正文，不是真实政策。申请人需要准备示例材料甲并核对正式来源。");
        var importer = new CaptureManifestV2Importer(repository);
        var outcomes = importer.importManifest(root, fixture.manifest(), PROFILE,
                text -> text.stream().map(t -> new float[]{1, 0, 0}).toList());
        assertEquals(1, outcomes.size());
        assertEquals("INDEXED", outcomes.getFirst().state());

        assertEquals(1, count("t_policy_document"));
        assertEquals(1, count("t_policy_version"));
        assertEquals(1, count("t_document_index"));
        assertEquals(1, count("t_policy_attachment"));
        assertTrue(count("t_policy_chunk") >= 2);

        List<org.springframework.ai.document.Document> found = repository.search(PROFILE, new float[]{1, 0, 0}, 5, 0.6);
        assertFalse(found.isEmpty());
        Map<String, Object> metadata = found.getFirst().getMetadata();
        assertEquals("北京市合成测试政策", metadata.get("title"));
        assertEquals("2026-01-05", metadata.get("published_at"));
        assertEquals(fixture.rawPath(), metadata.get("raw_path"));
        assertEquals(fixture.rawSha(), metadata.get("raw_sha256"));
        assertEquals(URL, metadata.get("source_url"));
        assertNotNull(metadata.get("capture_id"));
        assertTrue(found.stream().anyMatch(d -> d.getText().contains("示例材料甲")));

        OffsetDateTime observed = OffsetDateTime.parse("2026-12-15T14:38:17.310247Z");
        UUID captureId = CorpusFiles.id(SOURCE + "\n" + "bj-v2-001" + "\n" + URL + "\n" + observed.toInstant());
        var registered = attachments.listByCapture(captureId);
        assertEquals(1, registered.size());
        assertEquals("PENDING", registered.getFirst().status());
        assertEquals("https://www.beijing.gov.cn/files/P020.pdf", registered.getFirst().attachmentUrl());
        assertEquals(fixture.annexPath(), registered.getFirst().rawPath());

        // 重复导入同批次：文档/版本/发布指针/附件关联均保持幂等
        var again = importer.importManifest(root, fixture.manifest(), PROFILE,
                text -> text.stream().map(t -> new float[]{1, 0, 0}).toList());
        assertEquals("INDEXED", again.getFirst().state());
        assertEquals(1, count("t_policy_document"));
        assertEquals(1, count("t_policy_version"));
        assertEquals(1, count("t_document_index"));
        assertEquals(1, count("t_policy_attachment"));
        assertEquals(1, count("t_source_capture"));
    }

    @Test
    void acceptsObjectStoreManifestParseOnlyThenIndexes() throws Exception {
        Fixture fixture = fixture("bj-v2-002", "2026-12-15T15:00:00+08:00",
                "另一份合成测试政策，不是真实政策。先仅解析入库，随后补向量发布并用于检索。");
        var store = new LocalObjectStore(root);
        repository.ensureProfile(PROFILE);
        var report = new CorpusManifestValidator().validate(store, "manifest.jsonl");
        assertTrue(report.valid(), () -> report.issues().toString());
        var importer = new CaptureManifestV2Importer(repository);
        var parseOnly = importer.importManifest(store, "manifest.jsonl", null, null);
        assertEquals("PARSED", parseOnly.getFirst().state());
        assertEquals(1, count("t_policy_version"));
        assertEquals(0, count("t_document_index"));
        assertEquals(1, count("t_policy_attachment"));
        assertTrue(repository.search(PROFILE, new float[]{1, 0, 0}, 5, 0.6).isEmpty());

        var indexed = importer.importManifest(store, "manifest.jsonl", PROFILE,
                text -> text.stream().map(t -> new float[]{1, 0, 0}).toList());
        assertEquals("INDEXED", indexed.getFirst().state());
        assertEquals(1, count("t_document_index"));
        assertEquals(3, repository.search(PROFILE, new float[]{1, 0, 0}, 5, 0.6).size());
    }

    private record Fixture(Path manifest, String rawPath, String rawSha, String annexPath) { }

    private Fixture fixture(String batch, String fetchedAt, String body) throws IOException {
        byte[] raw = ("<html><head><title>原始页面</title></head><body><div class=\"mainTextBox\"><p>"
                + body + "</p></div></body></html>").getBytes(StandardCharsets.UTF_8);
        byte[] normalized = ("<article>\n<h1>北京市合成测试政策</h1>\n<p>" + body + "</p>\n"
                + "<table><tr><th>材料</th><th>要求</th></tr><tr><td>甲</td><td>示例</td></tr></table>\n</article>\n")
                .getBytes(StandardCharsets.UTF_8);
        byte[] markdown = ("# 北京市合成测试政策\n\n" + body + "\n").getBytes(StandardCharsets.UTF_8);
        byte[] annex = "%PDF-1.4 synthetic attachment".getBytes(StandardCharsets.UTF_8);
        String rawPath = "raw/pages/" + CorpusFiles.hash(raw) + ".html";
        String normalizedPath = "normalized/" + SOURCE + "/" + batch + "/4400940.html";
        String markdownPath = "normalized/" + SOURCE + "/" + batch + "/4400940.md";
        String annexPath = "raw/files/" + CorpusFiles.hash(annex) + ".bin";
        for (String key : List.of(rawPath, normalizedPath, markdownPath, annexPath)) {
            Path target = root.resolve(key);
            Files.createDirectories(target.getParent());
            Files.write(target, switch (key) {
                case String p when p.equals(rawPath) -> raw;
                case String p when p.equals(normalizedPath) -> normalized;
                case String p when p.equals(markdownPath) -> markdown;
                default -> annex;
            });
        }
        ObjectNode entry = CorpusFiles.JSON.createObjectNode();
        entry.put("schema_version", "2.0").put("source_id", SOURCE).put("batch_id", batch)
                .put("external_id", "4400940").put("url", URL).put("final_url", URL)
                .put("fetched_at", fetchedAt).put("http_status", 200)
                .put("content_type", "text/html; charset=utf-8")
                .put("title", "北京市合成测试政策").put("document_no", "京政发〔2026〕1号")
                .put("category", "综合政务").put("validity_raw", "是").put("validity_status", "VALID")
                .put("region", "北京市").put("publish_time", "2026-01-05").put("written_time", "2026-01-01")
                .put("content_md5", CorpusFiles.hash(body.getBytes(StandardCharsets.UTF_8)));
        entry.putArray("issuing_organs").add("北京市人民政府");
        entry.putObject("raw_page").put("raw_path", rawPath)
                .put("raw_sha256", CorpusFiles.hash(raw)).put("raw_bytes", raw.length);
        entry.putObject("normalized_html").put("path", normalizedPath)
                .put("sha256", CorpusFiles.hash(normalized));
        entry.putObject("markdown").put("path", markdownPath)
                .put("sha256", CorpusFiles.hash(markdown));
        ObjectNode link = entry.putArray("links").addObject();
        link.put("attachment_id", "att-1").put("placeholder", "{{attachment:" + CorpusFiles.hash(annex) + "}}")
                .put("anchor_text", "附件：补贴标准")
                .put("url", "https://www.beijing.gov.cn/files/P020.pdf")
                .put("final_url", "https://www.beijing.gov.cn/files/P020.pdf")
                .put("relation_hint", "annex").put("content_type", "application/pdf")
                .put("download_status", "success").put("raw_path", annexPath)
                .put("raw_sha256", CorpusFiles.hash(annex)).put("raw_bytes", annex.length)
                .put("downloaded_at", "2026-12-15T14:38:20Z");
        link.putNull("error_message");
        entry.putObject("extra").put("guideId", "1");
        Path manifest = root.resolve("manifest.jsonl");
        Files.writeString(manifest, entry.toString() + "\n", StandardCharsets.UTF_8);
        return new Fixture(manifest, rawPath, CorpusFiles.hash(raw), annexPath);
    }

    private static long count(String table) throws Exception {
        try (var connection = connections.open(); var statement = connection.createStatement();
             var result = statement.executeQuery("SELECT count(*) FROM policy_corpus." + table)) {
            result.next();
            return result.getLong(1);
        }
    }
}
