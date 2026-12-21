package io.github.heartfire.policytong.policy.document;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.heartfire.policytong.policy.ingestion.AttachmentParseWorker;
import io.github.heartfire.policytong.policy.ingestion.AttachmentTaskInput;
import io.github.heartfire.policytong.policy.ingestion.HtmlCorpusImporter;
import io.github.heartfire.policytong.policy.ingestion.IngestTaskRepository;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 本地合成压测（默认跳过）：验证并发 Worker 吞吐与事务无重复。
 * 只测本机 PG + 本地文件 + 固定向量，不代表生产容量或外部模型耗时。
 */
@EnabledIfEnvironmentVariable(named = "POLICY_ATTACHMENT_LOAD", matches = "true")
class AttachmentLoadTest {
    private static final int DOCUMENTS = 80;
    private static final PolicyCorpusRepository.Profile PROFILE = new PolicyCorpusRepository.Profile(
            "attachment-load-3d-v1", "test", "fixed-vector", "test-v1", 3, "title-text-v1");
    private static final String HTML_URL = "https://zyk.bjhd.gov.cn/__load__/policy.html";
    @TempDir Path root;

    @Test
    void measuresSyntheticThroughputAtDifferentWorkerConcurrency() throws Exception {
        String port = System.getenv().getOrDefault("POLICY_INGEST_DB_PORT", "55432");
        IngestTaskRepository.Connections connections = () -> DriverManager.getConnection(
                "jdbc:postgresql://127.0.0.1:" + port + "/policy_agent_local_test",
                "policy_dev", System.getenv().getOrDefault("POLICY_INGEST_DB_PASSWORD", "policy_local_dev"));
        var tasks = new IngestTaskRepository(connections);
        var corpus = new PolicyCorpusRepository(connections);
        var attachments = new AttachmentCorpusRepository(connections);
        tasks.initializeSchema();
        corpus.initializeSchema();
        for (int concurrency : List.of(1, 2, 4, 8)) {
            clean(connections);
            String batch = "load-c" + concurrency;
            String fetchedAt = "2026-12-15T12:00:00+08:00";
            List<ObjectNode> links = new ArrayList<>();
            for (int i = 0; i < DOCUMENTS; i++) {
                byte[] bytes = docx("压测附件第 " + i + " 号，补贴金额 " + (100 + i) + " 元，正文满足解析条件。");
                links.add(link("https://zyk.bjhd.gov.cn/files/load-" + concurrency + "-" + i + ".docx",
                        "压测附件" + i, bytes));
            }
            var fixture = importManifest(connections, corpus, batch, fetchedAt, links);
            for (var record : fixture) {
                String payload = CorpusFiles.JSON.writeValueAsString(new AttachmentTaskInput(
                        AttachmentTaskInput.RECIPE, record.id(), PROFILE.id()));
                tasks.submit(IngestTaskRepository.TASK_PARSE_ATTACHMENT,
                        AttachmentTaskInput.operationKey(record.id(), record.rawSha256(), PROFILE.id()), payload, 3);
            }
            var worker = new AttachmentParseWorker(tasks, attachments,
                    new AttachmentParseWorker.Publisher(PROFILE, texts -> texts.stream().map(t -> new float[]{1, 0, 0}).toList()));
            long start = System.nanoTime();
            var summary = worker.runAvailable(DOCUMENTS, concurrency);
            long elapsedMs = (System.nanoTime() - start) / 1_000_000;
            assertEquals(DOCUMENTS, summary.claimed());
            assertEquals(DOCUMENTS, summary.indexed());
            double perSecond = DOCUMENTS * 1000.0 / Math.max(1, elapsedMs);
            System.out.printf("LOAD concurrency=%d documents=%d elapsedMs=%d throughput=%.1f/s%n",
                    concurrency, DOCUMENTS, elapsedMs, perSecond);
        }
    }

    private static void clean(IngestTaskRepository.Connections connections) throws Exception {
        try (var connection = connections.open(); var statement = connection.createStatement()) {
            statement.execute("TRUNCATE policy_ingestion.t_policy_ingest_task");
            statement.execute("TRUNCATE policy_corpus.t_kb_document_task,policy_corpus.t_policy_chunk_revision,policy_corpus.t_policy_attachment,policy_corpus.t_document_index,"
                    + "policy_corpus.t_policy_embedding,policy_corpus.t_policy_chunk,policy_corpus.t_source_capture,"
                    + "policy_corpus.t_policy_version,policy_corpus.t_policy_document,policy_corpus.t_policy_metadata_snapshot,policy_corpus.t_embedding_profile");
        }
    }

    private List<AttachmentCorpusRepository.AttachmentRecord> importManifest(
            IngestTaskRepository.Connections connections, PolicyCorpusRepository corpus,
            String batch, String fetchedAt, List<ObjectNode> links) throws Exception {
        Files.createDirectories(root);
        byte[] html = ("<meta charset='utf-8'><title>压测政策</title><article><p>压测用父政策正文，仅用于本地并发压力测试，不是真实政策内容。</p></article>")
                .getBytes(StandardCharsets.UTF_8);
        String htmlKey = CorpusFiles.saveRaw(root, html, true);
        var entry = CorpusFiles.JSON.createObjectNode().put("schema_version", "1.0")
                .put("source_id", "load-source").put("batch_id", batch).put("external_id", "load-policy")
                .put("url", HTML_URL).put("content_type", "text/html").put("fetched_at", fetchedAt)
                .put("http_status", 200).put("raw_path", htmlKey).put("raw_sha256", CorpusFiles.hash(html))
                .put("raw_bytes", html.length).put("content_selector", "article");
        ArrayNode array = entry.putArray("links");
        links.forEach(array::add);
        Path manifest = root.resolve(batch + ".jsonl");
        Files.writeString(manifest, entry.toString() + "\n", StandardCharsets.UTF_8);
        new HtmlCorpusImporter(corpus).importManifest(root, manifest, PROFILE,
                texts -> texts.stream().map(t -> new float[]{1, 0, 0}).toList());
        var attachments = new AttachmentCorpusRepository(connections);
        java.util.UUID captureId = CorpusFiles.id("load-source\n" + batch + "\n" + HTML_URL + "\n"
                + OffsetDateTime.parse(fetchedAt).toInstant());
        var records = attachments.listByCapture(captureId);
        assertEquals(DOCUMENTS, records.size());
        return records;
    }

    private ObjectNode link(String url, String anchor, byte[] bytes) throws Exception {
        String key = CorpusFiles.saveRaw(root, bytes, false);
        return CorpusFiles.JSON.createObjectNode().put("url", url).put("final_url", url)
                .put("anchor_text", anchor).put("relation_hint", "annex")
                .put("content_type", "application/vnd.openxmlformats-officedocument.wordprocessingml.document")
                .put("download_status", "success").put("parse_status", "pending")
                .put("downloaded_at", OffsetDateTime.now().toString())
                .put("raw_path", key).put("raw_sha256", CorpusFiles.hash(bytes)).put("raw_bytes", bytes.length);
    }

    private static byte[] docx(String text) throws Exception {
        try (XWPFDocument document = new XWPFDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            document.createParagraph().createRun().setText(text);
            document.write(out);
            return out.toByteArray();
        }
    }
}
