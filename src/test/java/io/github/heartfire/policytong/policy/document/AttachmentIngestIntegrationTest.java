package io.github.heartfire.policytong.policy.document;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import io.github.heartfire.policytong.policy.ingestion.AttachmentParseWorker;
import io.github.heartfire.policytong.policy.ingestion.AttachmentTaskInput;
import io.github.heartfire.policytong.policy.ingestion.HtmlCorpusImporter;
import io.github.heartfire.policytong.policy.ingestion.IngestTaskRepository;
import io.github.heartfire.policytong.policy.parsing.MineruClient;
import io.github.heartfire.policytong.policy.parsing.MineruResultParser;
import io.github.heartfire.policytong.policy.parsing.ParsedAttachment;
import io.github.heartfire.policytong.policy.parsing.PdfAttachmentParser;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.Random;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/** 真实 PG + 本地对象存储：附件解析、事务发布、父子版本资格与并发任务验证。 */
@EnabledIfEnvironmentVariable(named = "POLICY_INGEST_TEST_DB", matches = "true")
class AttachmentIngestIntegrationTest {
    private static IngestTaskRepository.Connections connections;
    private static IngestTaskRepository tasks;
    private static PolicyCorpusRepository corpus;
    private static AttachmentCorpusRepository attachments;
    private static final PolicyCorpusRepository.Profile PROFILE = new PolicyCorpusRepository.Profile(
            "attachment-3d-v1", "test", "fixed-vector", "test-v1", 3, "title-text-v1");
    private static final String HTML_URL = "https://zyk.bjhd.gov.cn/__synthetic__/policy.html";
    @TempDir Path root;

    @BeforeAll
    static void initialize() throws Exception {
        String port = System.getenv().getOrDefault("POLICY_INGEST_DB_PORT", "55432");
        if (!port.matches("[0-9]{1,5}")) throw new IllegalArgumentException("本机测试端口无效");
        connections = () -> DriverManager.getConnection("jdbc:postgresql://127.0.0.1:" + port + "/policy_agent_local_test",
                "policy_dev", System.getenv().getOrDefault("POLICY_INGEST_DB_PASSWORD", "policy_local_dev"));
        tasks = new IngestTaskRepository(connections);
        corpus = new PolicyCorpusRepository(connections);
        attachments = new AttachmentCorpusRepository(connections);
        tasks.initializeSchema();
        corpus.initializeSchema();
    }

    @BeforeEach void clean() throws Exception {
        try (var connection = connections.open(); var statement = connection.createStatement()) {
            statement.execute("TRUNCATE policy_ingestion.t_policy_ingest_task");
            statement.execute("TRUNCATE policy_corpus.t_kb_document_task,policy_corpus.t_policy_chunk_revision,policy_corpus.t_policy_attachment,policy_corpus.t_document_index,"
                    + "policy_corpus.t_policy_embedding,policy_corpus.t_policy_chunk,policy_corpus.t_source_capture,"
                    + "policy_corpus.t_policy_version,policy_corpus.t_policy_document,policy_corpus.t_policy_metadata_snapshot,policy_corpus.t_embedding_profile");
        }
    }

    @Test
    void parsesDocxXlsxAndTextPdfWhileWholeScannedPdfWaitsForExternalParse() throws Exception {
        byte[] docx = docx("Word 正文：补贴标准为每月 2000 元，需要提供劳动合同。");
        byte[] xlsx = xlsx();
        byte[] textPdf = pdf(List.of("Text PDF page with enough policy content for local extraction."));
        byte[] scanPdf = pdf(List.of(""));
        var fixture = importWithAttachments("batch-1", "2026-12-15T10:00:00+08:00",
                "parent body one with enough text", List.of(
                        link("https://zyk.bjhd.gov.cn/files/notice.docx", "Word 附件", docx, "application/vnd.openxmlformats-officedocument.wordprocessingml.document"),
                        link("https://zyk.bjhd.gov.cn/files/standards.xlsx", "标准表", xlsx, "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"),
                        link("https://zyk.bjhd.gov.cn/files/text.pdf", "文本 PDF", textPdf, "application/pdf"),
                        link("https://zyk.bjhd.gov.cn/files/scan.pdf", "扫描 PDF", scanPdf, "application/pdf")));
        assertEquals(4, fixture.attachments().size());
        assertTrue(fixture.attachments().stream().allMatch(a -> a.status().equals("PENDING")));

        enqueue(fixture.attachments());
        var summary = worker().runAvailable(20, 4);
        assertEquals(4, summary.claimed());
        assertEquals(3, summary.indexed());
        assertEquals(1, summary.needsExternalParse());

        Map<String, AttachmentCorpusRepository.AttachmentRecord> byAnchor = new java.util.LinkedHashMap<>();
        fixture.attachments().forEach(a -> byAnchor.put(a.anchorText(), a));
        assertEquals("INDEXED", attachments.find(byAnchor.get("Word 附件").id()).orElseThrow().status());
        var wordRecord = attachments.find(byAnchor.get("Word 附件").id()).orElseThrow();
        try (var connection = connections.open(); var statement = connection.prepareStatement("""
                SELECT document_no, region, validity_status, validity_raw, publish_date::text AS published,
                       issuing_organs::text AS organs
                FROM policy_corpus.t_policy_version WHERE id=?
                """)) {
            statement.setObject(1, wordRecord.versionId());
            try (var result = statement.executeQuery()) {
                assertTrue(result.next());
                assertEquals("", result.getString("document_no"), "附件不继承父文号");
                assertEquals("北京市", result.getString("region"));
                assertEquals("VALID", result.getString("validity_status"));
                assertEquals("现行有效", result.getString("validity_raw"));
                assertEquals("2026-12-02", result.getString("published"));
                assertTrue(result.getString("organs").contains("合成市人力资源和社会保障局"));
            }
        }
        assertEquals("INDEXED", attachments.find(byAnchor.get("标准表").id()).orElseThrow().status());
        assertEquals("INDEXED", attachments.find(byAnchor.get("文本 PDF").id()).orElseThrow().status());
        var scan = attachments.find(byAnchor.get("扫描 PDF").id()).orElseThrow();
        assertEquals("NEEDS_EXTERNAL_PARSE", scan.status());
        assertNull(scan.versionId());
        assertTrue(scan.metadata().contains("PURE_SCAN"));

        // 全文 Markdown 写入对象存储，便于人工验收。
        var store = new LocalObjectStore(root);
        String wordMarkdownKey = "parsed/attachments/" + byAnchor.get("Word 附件").rawSha256() + "/docx-poi-v1/doc.md";
        assertTrue(store.exists(wordMarkdownKey));
        assertTrue(new String(store.get(wordMarkdownKey), StandardCharsets.UTF_8).contains("补贴标准"));

        // 检索：附件命中带父标题与附件名，扫描件不出现。
        List<org.springframework.ai.document.Document> hits = corpus.search(PROFILE, new float[]{1, 0, 0}, 20, 0.5);
        assertTrue(hits.stream().anyMatch(d -> d.getText().contains("2000 元")
                && String.valueOf(d.getMetadata().get("title")).contains("附件：Word 附件")));
        assertTrue(hits.stream().anyMatch(d -> d.getText().contains("最高补贴(万元)")
                && String.valueOf(d.getMetadata().get("title")).contains("附件：标准表")));
        assertTrue(hits.stream().anyMatch(d -> d.getMetadata().get("source_url").equals("https://zyk.bjhd.gov.cn/files/notice.docx")
                && "VALID".equals(d.getMetadata().get("validity_status"))
                && "北京市".equals(d.getMetadata().get("region"))
                && "".equals(d.getMetadata().get("document_no"))));
        assertTrue(hits.stream().noneMatch(d -> String.valueOf(d.getMetadata().get("source_url")).contains("scan.pdf")));
    }

    @Test
    void newParentVersionHidesOldAttachmentsUntilNewAttachmentIsIndexed() throws Exception {
        byte[] oldDoc = docx("旧版补贴标准为每月 1000 元，请以新通知为准。");
        var first = importWithAttachments("batch-old", "2026-12-14T10:00:00+08:00",
                "old parent policy body with enough characters", List.of(
                        link("https://zyk.bjhd.gov.cn/files/subsidy.docx", "补贴标准附件", oldDoc,
                                "application/vnd.openxmlformats-officedocument.wordprocessingml.document")));
        enqueue(first.attachments());
        worker().runAvailable(10, 2);
        assertTrue(corpus.search(PROFILE, new float[]{1, 0, 0}, 20, 0.5).stream()
                .anyMatch(d -> d.getText().contains("1000 元")));

        // 父政策更新为新版本，并指向一份尚未解析的新附件。
        byte[] newDoc = docx("新版补贴标准为每月 3000 元，旧标准停止执行。");
        var second = importWithAttachments("batch-new", "2026-12-15T10:00:00+08:00",
                "new parent policy body with changed characters", List.of(
                        link("https://zyk.bjhd.gov.cn/files/subsidy.docx", "补贴标准附件", newDoc,
                                "application/vnd.openxmlformats-officedocument.wordprocessingml.document")));
        var newRecord = second.attachments().get(0);
        assertEquals("PENDING", newRecord.status());
        assertNotEquals(first.attachments().get(0).parentVersionId(), newRecord.parentVersionId());

        List<org.springframework.ai.document.Document> before = corpus.search(PROFILE, new float[]{1, 0, 0}, 20, 0.5);
        assertTrue(before.stream().anyMatch(d -> d.getText().contains("new parent policy")));
        // 新版附件未就绪时，旧附件即使仍在版本表里也不能被检索。
        assertTrue(before.stream().noneMatch(d -> d.getText().contains("1000 元")));
        assertTrue(before.stream().noneMatch(d -> d.getText().contains("3000 元")));

        enqueue(second.attachments());
        worker().runAvailable(10, 2);
        List<org.springframework.ai.document.Document> after = corpus.search(PROFILE, new float[]{1, 0, 0}, 20, 0.5);
        assertTrue(after.stream().anyMatch(d -> d.getText().contains("3000 元")));
        assertTrue(after.stream().noneMatch(d -> d.getText().contains("1000 元")));
    }

    @Test
    void expiredLeaseCannotPublishAndChangedAttachmentRejectsStaleTask() throws Exception {
        byte[] doc = docx("租约围栏测试正文，金额 500 元，需完整发布。");
        var fixture = importWithAttachments("batch-lease", "2026-12-15T10:00:00+08:00",
                "lease fence parent body with enough characters", List.of(
                        link("https://zyk.bjhd.gov.cn/files/fence.docx", "围栏附件", doc,
                                "application/vnd.openxmlformats-officedocument.wordprocessingml.document")));
        var record = fixture.attachments().get(0);
        enqueue(fixture.attachments());
        var stale = tasks.claim(IngestTaskRepository.TASK_PARSE_ATTACHMENT, Duration.ofMillis(100)).orElseThrow();
        Thread.sleep(250);
        var fresh = tasks.claim(IngestTaskRepository.TASK_PARSE_ATTACHMENT, Duration.ofMinutes(1)).orElseThrow();
        assertEquals(stale.id(), fresh.id());
        assertEquals(2, fresh.attempts());

        var loaded = attachments.find(record.id()).orElseThrow();
        var parsed = new ParsedAttachment("围栏附件", ParsedAttachment.hash("围栏附件", List.of(
                new io.github.heartfire.policytong.policy.parsing.HtmlPolicyParser.Block("b1", "PARAGRAPH", "租约围栏测试正文", "p:1"))),
                "docx-poi-v1", List.of(new io.github.heartfire.policytong.policy.parsing.HtmlPolicyParser.Block("b1", "PARAGRAPH", "租约围栏测试正文", "p:1")),
                Map.of("mimeType", "application/vnd.openxmlformats-officedocument.wordprocessingml.document"));
        String sha = "a".repeat(64);
        assertEquals(AttachmentCorpusRepository.FinalizeOutcome.LEASE_LOST,
                attachments.publish(stale, loaded, PROFILE, parsed, List.of(new float[]{1, 0, 0}), "{}", "k", sha));
        assertEquals(0, count("policy_corpus.t_policy_chunk WHERE kind='PARAGRAPH' AND text='租约围栏测试正文'"));
        assertEquals(AttachmentCorpusRepository.FinalizeOutcome.PUBLISHED,
                attachments.publish(fresh, loaded, PROFILE, parsed, List.of(new float[]{1, 0, 0}), "{}", "k", sha));
        assertEquals(1, count("policy_corpus.t_policy_chunk WHERE text='租约围栏测试正文'"));

        // 第二个附件：任务领取后附件原件哈希被更新，旧任务发布必须被拒绝。
        byte[] doc2 = docx("附件变更围栏测试正文，金额 600 元。");
        var fixture2 = importWithAttachments("batch-fence", "2026-12-15T11:00:00+08:00",
                "changed attachment parent body with enough characters", List.of(
                        link("https://zyk.bjhd.gov.cn/files/changed.docx", "变更附件", doc2,
                                "application/vnd.openxmlformats-officedocument.wordprocessingml.document")));
        var record2 = fixture2.attachments().get(0);
        enqueue(fixture2.attachments());
        var stale2 = tasks.claim(IngestTaskRepository.TASK_PARSE_ATTACHMENT, Duration.ofMinutes(1)).orElseThrow();
        try (var connection = connections.open(); var statement = connection.prepareStatement(
                "UPDATE policy_corpus.t_policy_attachment SET raw_sha256=? WHERE id=?")) {
            statement.setString(1, "f".repeat(64));
            statement.setObject(2, record2.id());
            assertEquals(1, statement.executeUpdate());
        }
        var loaded2 = attachments.find(record2.id()).orElseThrow();
        assertEquals(attachmentCorpusPublish(loaded2, stale2, record2), AttachmentCorpusRepository.FinalizeOutcome.ATTACHMENT_CHANGED);
        assertEquals("REJECTED", tasks.find(stale2.id()).orElseThrow().status());
        assertEquals(0, count("policy_corpus.t_policy_chunk WHERE text='附件变更围栏测试正文'"));
    }

    private AttachmentCorpusRepository.FinalizeOutcome attachmentCorpusPublish(
            AttachmentCorpusRepository.AttachmentRecord current, io.github.heartfire.policytong.policy.ingestion.IngestTask task,
            AttachmentCorpusRepository.AttachmentRecord original) throws Exception {
        var parsed = new ParsedAttachment("变更附件", ParsedAttachment.hash("变更附件", List.of(
                new io.github.heartfire.policytong.policy.parsing.HtmlPolicyParser.Block("b1", "PARAGRAPH", "附件变更围栏测试正文", "p:1"))),
                "docx-poi-v1", List.of(new io.github.heartfire.policytong.policy.parsing.HtmlPolicyParser.Block("b1", "PARAGRAPH", "附件变更围栏测试正文", "p:1")),
                Map.of("mimeType", "application/vnd.openxmlformats-officedocument.wordprocessingml.document"));
        return attachments.publish(task, original, PROFILE, parsed, List.of(new float[]{1, 0, 0}), "{}", "k", "b".repeat(64));
    }

    @Test
    void concurrentWorkersProcessManyAttachmentsExactlyOnce() throws Exception {
        List<byte[]> docs = new ArrayList<>();
        List<ObjectNode> links = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            byte[] doc = docx("并发测试附件第 " + i + " 号：金额 " + (100 + i) + " 元，正文长度满足解析要求。");
            docs.add(doc);
            links.add(link("https://zyk.bjhd.gov.cn/files/concurrent-" + i + ".docx", "并发附件" + i, doc,
                    "application/vnd.openxmlformats-officedocument.wordprocessingml.document"));
        }
        var fixture = importWithAttachments("batch-concurrent", "2026-12-15T12:00:00+08:00",
                "concurrent parent policy body with enough characters", links);
        assertEquals(12, fixture.attachments().size());

        // 并发重复提交同一批附件，每个附件只生成一个任务。
        try (var executor = Executors.newFixedThreadPool(6)) {
            List<Callable<UUID>> calls = new ArrayList<>();
            for (var record : fixture.attachments()) {
                for (int k = 0; k < 3; k++) {
                    calls.add(() -> enqueueOne(record));
                }
            }
            Set<UUID> ids = new HashSet<>();
            for (var future : executor.invokeAll(calls)) {
                ids.add(future.get());
            }
            assertEquals(12, ids.size());
        }
        assertEquals(12, count("policy_ingestion.t_policy_ingest_task WHERE task_type='PARSE_ATTACHMENT'"));

        List<AttachmentParseWorker.Summary> summaries = new ArrayList<>();
        try (var executor = Executors.newFixedThreadPool(3)) {
            List<Callable<AttachmentParseWorker.Summary>> workers = List.of(
                    () -> worker().runAvailable(50, 2),
                    () -> worker().runAvailable(50, 2),
                    () -> worker().runAvailable(50, 2));
            for (var future : executor.invokeAll(workers)) {
                summaries.add(future.get());
            }
        }
        assertTrue(summaries.stream().mapToInt(AttachmentParseWorker.Summary::claimed).sum() == 12);
        assertTrue(summaries.stream().mapToInt(AttachmentParseWorker.Summary::indexed).sum() == 12);
        for (var record : fixture.attachments()) {
            assertEquals("INDEXED", attachments.find(record.id()).orElseThrow().status());
        }
        assertEquals(12, count("policy_ingestion.t_policy_ingest_task WHERE status='SUCCEEDED'"));
        assertEquals(0, count("policy_ingestion.t_policy_ingest_task WHERE status NOT IN ('SUCCEEDED')"));
        // 每个附件一个版本、一个片段、一个向量，没有并发重复写入。
        assertEquals(12, count("policy_corpus.t_policy_version WHERE parser_recipe='docx-poi-v1'"));
        assertEquals(12, count("policy_corpus.t_policy_chunk WHERE kind='PARAGRAPH' AND text LIKE '并发测试附件%'"));
        assertEquals(12, count("policy_corpus.t_policy_embedding e JOIN policy_corpus.t_policy_chunk c ON c.id=e.chunk_id "
                + "WHERE c.text LIKE '并发测试附件%'"));
        assertEquals(0, worker().runAvailable(50, 2).claimed());
    }

    @Test
    void mineruParsesWholeScannedPdfWhileTextPdfStaysLocal() throws Exception {
        byte[] contentList = ("""
                [
                  {"type":"title","text":"海淀扫描政策标题","text_level":1,"page_idx":0},
                  {"type":"text","text":"扫描页补贴金额为 4000 元，需要满足本区户籍条件。","page_idx":0},
                  {"type":"text","text":"第二页补充说明：申请材料包括身份证和银行卡。","page_idx":1}
                ]
                """).getBytes(StandardCharsets.UTF_8);
        byte[] resultZip = zip(Map.of("content_list.json", contentList));
        AtomicInteger batchRequests = new AtomicInteger();
        AtomicInteger uploads = new AtomicInteger();
        AtomicInteger polls = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        String base = "http://127.0.0.1:" + port;
        server.createContext("/api/v4/file-urls/batch", exchange -> {
            assertEquals("Bearer test-token", exchange.getRequestHeaders().getFirst("Authorization"));
            exchange.getRequestBody().readAllBytes();
            batchRequests.incrementAndGet();
            respond(exchange, "{\"code\":0,\"data\":{\"batch_id\":\"batch-mock-1\",\"file_urls\":[\"" + base + "/upload\"]}}");
        });
        server.createContext("/upload", exchange -> {
            uploads.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            respond(exchange, "");
        });
        server.createContext("/api/v4/extract-results/batch/batch-mock-1", exchange -> {
            if (polls.incrementAndGet() == 1) {
                respond(exchange, "{\"code\":0,\"data\":{\"extract_result\":[{\"state\":\"running\",\"data_id\":\"x\"}]}}");
            } else {
                respond(exchange, "{\"code\":0,\"data\":{\"extract_result\":[{\"state\":\"done\",\"full_zip_url\":\""
                        + base + "/zip\"}]}}");
            }
        });
        server.createContext("/zip", exchange -> {
            exchange.sendResponseHeaders(200, resultZip.length);
            exchange.getResponseBody().write(resultZip);
            exchange.close();
        });
        server.start();
        try {
            var scanned = pdf(List.of(""));
            var textPdf = pdf(List.of("Local text PDF page with enough characters for local parsing."));
            var fixture = importWithAttachments("batch-mineru", "2026-12-15T13:00:00+08:00",
                    "mineru parent policy body with enough characters", List.of(
                            link("https://zyk.bjhd.gov.cn/files/scan-mineru.pdf", "扫描附件", scanned, "application/pdf"),
                            link("https://zyk.bjhd.gov.cn/files/text-local.pdf", "文本附件", textPdf, "application/pdf")));
            enqueue(fixture.attachments());
            var client = new MineruClient(HttpClient.newHttpClient(), URI.create(base + "/"), "test-token");
            var support = new AttachmentParseWorker.MineruSupport(client, Duration.ofMillis(30), Duration.ofSeconds(3));
            var summary = new AttachmentParseWorker(tasks, attachments,
                    new AttachmentParseWorker.Publisher(PROFILE, texts -> texts.stream().map(t -> new float[]{1, 0, 0}).toList()),
                    support).runAvailable(10, 2);
            assertEquals(2, summary.claimed());
            assertEquals(2, summary.indexed());
            assertEquals(0, summary.needsExternalParse());
            assertEquals(1, batchRequests.get());
            assertEquals(1, uploads.get());
            assertTrue(polls.get() >= 2);

            Map<String, AttachmentCorpusRepository.AttachmentRecord> byAnchor = new java.util.LinkedHashMap<>();
            fixture.attachments().forEach(a -> byAnchor.put(a.anchorText(), a));
            var scan = attachments.find(byAnchor.get("扫描附件").id()).orElseThrow();
            assertEquals("INDEXED", scan.status());
            assertEquals(MineruResultParser.RECIPE, scan.parserRecipe());
            assertTrue(scan.metadata().contains("batch-mock-1"));
            assertEquals("pdf-pdfbox-v1", attachments.find(byAnchor.get("文本附件").id()).orElseThrow().parserRecipe());

            assertEquals(1, count("policy_corpus.t_policy_chunk WHERE version_id='" + scan.versionId()
                    + "' AND location='mineru:p1' AND text LIKE '%4000 元%'"));
            var hits = corpus.search(PROFILE, new float[]{1, 0, 0}, 20, 0.5);
            assertTrue(hits.stream().anyMatch(d -> d.getText().contains("4000 元")
                    && String.valueOf(d.getMetadata().get("title")).contains("附件：扫描附件")));
            var store = new LocalObjectStore(root);
            String key = "parsed/attachments/" + scan.rawSha256() + "/" + MineruResultParser.RECIPE + "/doc.md";
            assertTrue(store.exists(key));
            assertTrue(new String(store.get(key), StandardCharsets.UTF_8).contains("4000 元"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void mineruTimeoutRetriesAndResumesWithSavedBatchIdWithoutReupload() throws Exception {
        byte[] resultZip = zip(Map.of("content_list.json",
                ("[{\"type\":\"text\",\"text\":\"续查成功文本：补贴金额为 500 元，需要满足本区户籍条件。\",\"page_idx\":0}]")
                        .getBytes(StandardCharsets.UTF_8)));
        AtomicInteger batchRequests = new AtomicInteger();
        AtomicInteger uploads = new AtomicInteger();
        AtomicBoolean done = new AtomicBoolean(false);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String base = "http://127.0.0.1:" + server.getAddress().getPort();
        server.createContext("/api/v4/file-urls/batch", exchange -> {
            exchange.getRequestBody().readAllBytes();
            batchRequests.incrementAndGet();
            respond(exchange, "{\"code\":0,\"data\":{\"batch_id\":\"batch-resume-1\",\"file_urls\":[\"" + base + "/upload\"]}}");
        });
        server.createContext("/upload", exchange -> {
            uploads.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            respond(exchange, "");
        });
        server.createContext("/api/v4/extract-results/batch/batch-resume-1", exchange -> {
            if (done.get()) {
                respond(exchange, "{\"code\":0,\"data\":{\"extract_result\":[{\"state\":\"done\",\"full_zip_url\":\""
                        + base + "/zip\"}]}}");
            } else {
                respond(exchange, "{\"code\":0,\"data\":{\"extract_result\":[{\"state\":\"running\"}]}}");
            }
        });
        server.createContext("/zip", exchange -> {
            exchange.sendResponseHeaders(200, resultZip.length);
            exchange.getResponseBody().write(resultZip);
            exchange.close();
        });
        server.start();
        try {
            var fixture = importWithAttachments("batch-mineru-timeout", "2026-12-15T15:00:00+08:00",
                    "mineru timeout parent body with enough characters", List.of(
                            link("https://zyk.bjhd.gov.cn/files/timeout-scan.pdf", "超时扫描附件",
                                    pdf(List.of("")), "application/pdf")));
            enqueue(fixture.attachments());
            var record = fixture.attachments().get(0);
            var client = new MineruClient(HttpClient.newHttpClient(), URI.create(base + "/"), "test-token");
            var support = new AttachmentParseWorker.MineruSupport(client, Duration.ofMillis(20), Duration.ofMillis(150));
            var worker = new AttachmentParseWorker(tasks, attachments,
                    new AttachmentParseWorker.Publisher(PROFILE, texts -> texts.stream().map(t -> new float[]{1, 0, 0}).toList()),
                    support);
            var first = worker.runAvailable(5, 1);
            assertEquals(1, first.claimed());
            assertEquals(0, first.indexed());
            assertEquals(1, first.notCommitted());
            var retryTask = tasks.find(fixtureTaskId(record)).orElseThrow();
            assertEquals("MINERU_TIMEOUT", retryTask.lastErrorCode());
            assertEquals(1, retryTask.attempts());
            var paused = attachments.find(record.id()).orElseThrow();
            assertEquals("PENDING", paused.status());
            assertTrue(paused.metadata().contains("batch-resume-1"));
            assertEquals(1, batchRequests.get());
            assertEquals(1, uploads.get());

            done.set(true);
            resetRetryTime();
            var second = worker.runAvailable(5, 1);
            assertEquals(1, second.claimed());
            assertEquals(1, second.indexed());
            assertEquals(1, batchRequests.get());
            assertEquals(1, uploads.get());
            var indexed = attachments.find(record.id()).orElseThrow();
            assertEquals("INDEXED", indexed.status());
            assertEquals(MineruResultParser.RECIPE, indexed.parserRecipe());
            assertEquals("SUCCEEDED", tasks.find(fixtureTaskId(record)).orElseThrow().status());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void mineruFailedClearsBatchIdAndResubmitsOnNextRetry() throws Exception {
        byte[] resultZip = zip(Map.of("content_list.json",
                ("[{\"type\":\"text\",\"text\":\"重试成功文本：补贴金额为 700 元，需要满足本区户籍条件。\",\"page_idx\":0}]")
                        .getBytes(StandardCharsets.UTF_8)));
        AtomicInteger batchRequests = new AtomicInteger();
        AtomicInteger uploads = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String base = "http://127.0.0.1:" + server.getAddress().getPort();
        server.createContext("/api/v4/file-urls/batch", exchange -> {
            exchange.getRequestBody().readAllBytes();
            int n = batchRequests.incrementAndGet();
            String batchId = n == 1 ? "batch-fail-1" : "batch-ok-2";
            respond(exchange, "{\"code\":0,\"data\":{\"batch_id\":\"" + batchId + "\",\"file_urls\":[\"" + base + "/upload\"]}}");
        });
        server.createContext("/upload", exchange -> {
            uploads.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            respond(exchange, "");
        });
        server.createContext("/api/v4/extract-results/batch/batch-fail-1", exchange ->
                respond(exchange, "{\"code\":0,\"data\":{\"extract_result\":[{\"state\":\"failed\",\"err_msg\":\"unreadable\"}]}}"));
        server.createContext("/api/v4/extract-results/batch/batch-ok-2", exchange ->
                respond(exchange, "{\"code\":0,\"data\":{\"extract_result\":[{\"state\":\"done\",\"full_zip_url\":\""
                        + base + "/zip\"}]}}"));
        server.createContext("/zip", exchange -> {
            exchange.sendResponseHeaders(200, resultZip.length);
            exchange.getResponseBody().write(resultZip);
            exchange.close();
        });
        server.start();
        try {
            var fixture = importWithAttachments("batch-mineru-failed", "2026-12-15T16:00:00+08:00",
                    "mineru failed parent body with enough characters", List.of(
                            link("https://zyk.bjhd.gov.cn/files/failed-scan.pdf", "失败重试扫描附件",
                                    pdf(List.of("")), "application/pdf")));
            enqueue(fixture.attachments());
            var record = fixture.attachments().get(0);
            UUID taskId = fixtureTaskId(record);
            var client = new MineruClient(HttpClient.newHttpClient(), URI.create(base + "/"), "test-token");
            var worker = new AttachmentParseWorker(tasks, attachments,
                    new AttachmentParseWorker.Publisher(PROFILE, texts -> texts.stream().map(t -> new float[]{1, 0, 0}).toList()),
                    new AttachmentParseWorker.MineruSupport(client, Duration.ofMillis(20), Duration.ofSeconds(2)));
            var first = worker.runAvailable(5, 1);
            assertEquals(0, first.indexed());
            var failedTask = tasks.find(taskId).orElseThrow();
            assertEquals("RETRY_WAIT", failedTask.status());
            assertEquals("MINERU_FAILED", failedTask.lastErrorCode());
            assertEquals(1, failedTask.attempts());
            var cleared = attachments.find(record.id()).orElseThrow();
            assertFalse(cleared.metadata().contains("batch-fail-1"));
            assertEquals(1, batchRequests.get());

            resetRetryTime();
            var second = worker.runAvailable(5, 1);
            assertEquals(1, second.indexed());
            assertEquals(2, batchRequests.get());
            assertEquals(2, uploads.get());
            var indexed = attachments.find(record.id()).orElseThrow();
            assertEquals("INDEXED", indexed.status());
            assertTrue(indexed.metadata().contains("batch-ok-2"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void mineruUploadFailureClearsBatchIdAndReuploadsOnRetry() throws Exception {
        byte[] resultZip = zip(Map.of("content_list.json",
                ("[{\"type\":\"text\",\"text\":\"上传重试成功：补贴金额为 900 元，需要满足本区户籍条件。\",\"page_idx\":0}]")
                        .getBytes(StandardCharsets.UTF_8)));
        AtomicInteger batchRequests = new AtomicInteger();
        AtomicInteger uploads = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String base = "http://127.0.0.1:" + server.getAddress().getPort();
        server.createContext("/api/v4/file-urls/batch", exchange -> {
            exchange.getRequestBody().readAllBytes();
            int n = batchRequests.incrementAndGet();
            String batchId = n == 1 ? "batch-upload-fail-1" : "batch-upload-ok-2";
            respond(exchange, "{\"code\":0,\"data\":{\"batch_id\":\"" + batchId + "\",\"file_urls\":[\"" + base + "/upload\"]}}");
        });
        server.createContext("/upload", exchange -> {
            exchange.getRequestBody().readAllBytes();
            if (uploads.incrementAndGet() == 1) {
                exchange.sendResponseHeaders(500, -1);
                exchange.close();
            } else {
                respond(exchange, "");
            }
        });
        server.createContext("/api/v4/extract-results/batch/batch-upload-ok-2", exchange ->
                respond(exchange, "{\"code\":0,\"data\":{\"extract_result\":[{\"state\":\"done\",\"full_zip_url\":\""
                        + base + "/zip\"}]}}"));
        server.createContext("/zip", exchange -> {
            exchange.sendResponseHeaders(200, resultZip.length);
            exchange.getResponseBody().write(resultZip);
            exchange.close();
        });
        server.start();
        try {
            var fixture = importWithAttachments("batch-mineru-upload-fail", "2026-12-15T18:00:00+08:00",
                    "mineru upload fail parent body with enough characters", List.of(
                            link("https://zyk.bjhd.gov.cn/files/upload-fail-scan.pdf", "上传失败扫描附件",
                                    pdf(List.of("")), "application/pdf")));
            enqueue(fixture.attachments());
            var record = fixture.attachments().get(0);
            UUID taskId = fixtureTaskId(record);
            var client = new MineruClient(HttpClient.newHttpClient(), URI.create(base + "/"), "test-token");
            var worker = new AttachmentParseWorker(tasks, attachments,
                    new AttachmentParseWorker.Publisher(PROFILE, texts -> texts.stream().map(t -> new float[]{1, 0, 0}).toList()),
                    new AttachmentParseWorker.MineruSupport(client, Duration.ofMillis(20), Duration.ofSeconds(2)));
            var first = worker.runAvailable(5, 1);
            assertEquals(0, first.indexed());
            var failedTask = tasks.find(taskId).orElseThrow();
            assertEquals("RETRY_WAIT", failedTask.status());
            assertEquals(1, failedTask.attempts());
            assertFalse(attachments.find(record.id()).orElseThrow().metadata().contains("batch-upload-fail-1"));
            assertEquals(1, batchRequests.get());
            assertEquals(1, uploads.get());

            resetRetryTime();
            var second = worker.runAvailable(5, 1);
            assertEquals(1, second.indexed());
            assertEquals(2, batchRequests.get());
            assertEquals(2, uploads.get());
            var indexed = attachments.find(record.id()).orElseThrow();
            assertEquals("INDEXED", indexed.status());
            assertTrue(indexed.metadata().contains("batch-upload-ok-2"));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void mineruOcrWebpImageAndCitationPointsToOriginalUrl() throws Exception {
        byte[] webp = webpImage();
        assertTrue(webp.length >= 10_000, "测试 WebP 需达到登记阈值，实际 " + webp.length);
        byte[] resultZip = zip(Map.of("content_list.json",
                ("[{\"type\":\"text\",\"text\":\"图片 OCR：补贴金额为 600 元，需满足本区户籍条件。\",\"page_idx\":0}]")
                        .getBytes(StandardCharsets.UTF_8)));
        java.util.concurrent.atomic.AtomicReference<byte[]> uploaded = new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.atomic.AtomicReference<String> uploadRequest = new java.util.concurrent.atomic.AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String base = "http://127.0.0.1:" + server.getAddress().getPort();
        server.createContext("/api/v4/file-urls/batch", exchange -> {
            uploadRequest.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            respond(exchange, "{\"code\":0,\"data\":{\"batch_id\":\"batch-image-1\",\"file_urls\":[\"" + base + "/upload\"]}}");
        });
        server.createContext("/upload", exchange -> {
            uploaded.set(exchange.getRequestBody().readAllBytes());
            respond(exchange, "");
        });
        server.createContext("/api/v4/extract-results/batch/batch-image-1", exchange ->
                respond(exchange, "{\"code\":0,\"data\":{\"extract_result\":[{\"state\":\"done\",\"full_zip_url\":\""
                        + base + "/zip\"}]}}"));
        server.createContext("/zip", exchange -> {
            exchange.sendResponseHeaders(200, resultZip.length);
            exchange.getResponseBody().write(resultZip);
            exchange.close();
        });
        server.start();
        try {
            var fixture = importWithAttachments("batch-image", "2026-12-15T19:00:00+08:00",
                    "image parent policy body with enough characters", List.of(
                            link("https://zyk.bjhd.gov.cn/files/chart-real.webp", "一图读懂补贴标准",
                                    webp, "image/webp")));
            assertEquals(1, fixture.attachments().size());
            enqueue(fixture.attachments());
            var client = new MineruClient(HttpClient.newHttpClient(), URI.create(base + "/"), "test-token");
            var worker = new AttachmentParseWorker(tasks, attachments,
                    new AttachmentParseWorker.Publisher(PROFILE, texts -> texts.stream().map(t -> new float[]{1, 0, 0}).toList()),
                    new AttachmentParseWorker.MineruSupport(client, Duration.ofMillis(20), Duration.ofSeconds(3)));
            var summary = worker.runAvailable(5, 1);
            assertEquals(1, summary.claimed());
            assertEquals(1, summary.indexed());

            byte[] sent = uploaded.get();
            assertNotNull(sent);
            assertEquals((byte) 0xFF, sent[0]);
            assertEquals((byte) 0xD8, sent[1]);
            assertTrue(uploadRequest.get().contains(".jpg"), "上传文件名应为转换后的 jpg: " + uploadRequest.get());
            BufferedImage decoded = ImageIO.read(new ByteArrayInputStream(sent));
            assertNotNull(decoded);

            var saved = attachments.find(fixture.attachments().get(0).id()).orElseThrow();
            assertEquals("INDEXED", saved.status());
            assertEquals("mineru-vlm-v1", saved.parserRecipe());
            assertTrue(saved.metadata().contains("image/webp"));
            assertEquals(1, count("policy_corpus.t_policy_chunk WHERE version_id='" + saved.versionId()
                    + "' AND location='mineru:p1' AND text LIKE '%600 元%'"));
            var hits = corpus.search(PROFILE, new float[]{1, 0, 0}, 20, 0.5);
            assertTrue(hits.stream().anyMatch(d -> d.getText().contains("600 元")
                    && String.valueOf(d.getMetadata().get("title")).contains("附件：一图读懂补贴标准")
                    && "https://zyk.bjhd.gov.cn/files/chart-real.webp".equals(d.getMetadata().get("source_url"))));
        } finally {
            server.stop(0);
        }
    }

    private static byte[] webpImage() throws Exception {
        BufferedImage image = new BufferedImage(400, 300, BufferedImage.TYPE_INT_RGB);
        Random random = new Random(11);
        for (int y = 0; y < image.getHeight(); y++) {
            for (int x = 0; x < image.getWidth(); x++) {
                image.setRGB(x, y, random.nextInt(0xFFFFFF));
            }
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertTrue(ImageIO.write(image, "webp", out));
        return out.toByteArray();
    }

    private UUID fixtureTaskId(AttachmentCorpusRepository.AttachmentRecord record) throws Exception {
        try (var connection = connections.open(); var statement = connection.prepareStatement(
                "SELECT id FROM policy_ingestion.t_policy_ingest_task WHERE task_type='PARSE_ATTACHMENT' AND operation_key LIKE ?")) {
            statement.setString(1, record.id() + ":%");
            try (var result = statement.executeQuery()) {
                assertTrue(result.next());
                return result.getObject(1, UUID.class);
            }
        }
    }

    private void resetRetryTime() throws Exception {
        try (var connection = connections.open(); var statement = connection.createStatement()) {
            statement.executeUpdate("UPDATE policy_ingestion.t_policy_ingest_task SET next_attempt_at=clock_timestamp() "
                    + "WHERE status='RETRY_WAIT'");
        }
    }

    private static byte[] zip(Map<String, byte[]> entries) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(out)) {
            for (var entry : entries.entrySet()) {
                zos.putNextEntry(new ZipEntry(entry.getKey()));
                zos.write(entry.getValue());
                zos.closeEntry();
            }
        }
        return out.toByteArray();
    }

    private static void respond(com.sun.net.httpserver.HttpExchange exchange, String text) throws IOException {
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(200, bytes.length == 0 ? -1 : bytes.length);
        if (bytes.length > 0) {
            exchange.getResponseBody().write(bytes);
        }
        exchange.close();
    }

    private AttachmentParseWorker worker() {
        return new AttachmentParseWorker(tasks, attachments,
                new AttachmentParseWorker.Publisher(PROFILE, texts -> texts.stream().map(t -> new float[]{1, 0, 0}).toList()));
    }

    private UUID enqueueOne(AttachmentCorpusRepository.AttachmentRecord record) throws Exception {
        String payload = CorpusFiles.JSON.writeValueAsString(new AttachmentTaskInput(
                AttachmentTaskInput.RECIPE, record.id(), PROFILE.id()));
        return tasks.submit(IngestTaskRepository.TASK_PARSE_ATTACHMENT,
                AttachmentTaskInput.operationKey(record.id(), record.rawSha256(), PROFILE.id()), payload, 3).id();
    }

    private void enqueue(List<AttachmentCorpusRepository.AttachmentRecord> records) throws Exception {
        for (var record : records) {
            enqueueOne(record);
        }
    }

    private record Fixture(UUID captureId, List<AttachmentCorpusRepository.AttachmentRecord> attachments) { }

    @Test
    void parentMetadataOnlyChangeUpdatesAttachmentMetadataWithoutReparsing() throws Exception {
        byte[] attachmentDoc = docx("附件补贴标准为每月 2000 元，用于验证父政策元数据更新后附件展示跟随。");
        String url = "https://zyk.bjhd.gov.cn/files/meta-subsidy.docx";
        String type = "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
        String body = "attachment parent metadata body with enough characters";
        var first = importWithAttachments("meta-att-1", "2026-12-14T10:00:00+08:00", body,
                List.of(link(url, "补贴标准附件", attachmentDoc, type)), "2027-12-31", "VALID", "现行有效");
        enqueue(first.attachments());
        worker().runAvailable(10, 2);
        var before = corpus.search(PROFILE, new float[]{1, 0, 0}, 20, 0.5).stream()
                .filter(d -> String.valueOf(d.getMetadata().get("source_url")).equals(url))
                .findFirst().orElseThrow();
        assertEquals("VALID", before.getMetadata().get("validity_status"));
        assertEquals("", before.getMetadata().get("document_no"));

        var firstAttachment = attachments.find(first.attachments().getFirst().id()).orElseThrow();
        UUID firstAttachmentVersion = firstAttachment.versionId();
        assertNotNull(firstAttachmentVersion);
        var second = importWithAttachments("meta-att-2", "2026-12-15T10:00:00+08:00", body,
                List.of(link(url, "补贴标准附件", attachmentDoc, type)), "2026-12-31", "INVALID", "已废止");
        assertEquals(0, second.attachments().size());
        var kept = attachments.find(firstAttachment.id()).orElseThrow();
        assertEquals("INDEXED", kept.status());
        assertEquals(firstAttachmentVersion, kept.versionId());
        assertEquals(2, count("policy_corpus.t_policy_version"));
        var after = corpus.search(PROFILE, new float[]{1, 0, 0}, 20, 0.5).stream()
                .filter(d -> String.valueOf(d.getMetadata().get("source_url")).equals(url))
                .findFirst().orElseThrow();
        assertEquals("INVALID", after.getMetadata().get("validity_status"));
        assertEquals("2026-12-31", after.getMetadata().get("abolition_date"));
        assertEquals("已废止", after.getMetadata().get("validity_raw"));
        assertEquals("", after.getMetadata().get("document_no"));
        assertTrue(after.getMetadata().get("title").toString().contains("附件：补贴标准附件"));
    }

    private Fixture importWithAttachments(String batch, String fetchedAt, String body, List<ObjectNode> links) throws Exception {
        return importWithAttachments(batch, fetchedAt, body, links, "2027-12-31", "VALID", "现行有效");
    }

    private Fixture importWithAttachments(String batch, String fetchedAt, String body, List<ObjectNode> links,
                                          String abolitionDate, String validityStatus, String validityRaw) throws Exception {
        Files.createDirectories(root);
        byte[] html = ("<meta charset='utf-8'><title>合成政策通知</title><article><p>" + body + "</p></article>")
                .getBytes(StandardCharsets.UTF_8);
        String htmlKey = CorpusFiles.saveRaw(root, html, true);
        var entry = CorpusFiles.JSON.createObjectNode().put("schema_version", "1.0")
                .put("source_id", "synthetic-source").put("batch_id", batch).put("external_id", "policy-one")
                .put("url", HTML_URL).put("content_type", "text/html").put("fetched_at", fetchedAt)
                .put("http_status", 200).put("raw_path", htmlKey).put("raw_sha256", CorpusFiles.hash(html))
                .put("raw_bytes", html.length).put("content_selector", "article")
                .put("document_no", "京测〔2026〕1号").put("region", "北京市").put("category", "通知")
                .put("written_time", "2026-12-01").put("publish_time", "2026-12-02")
                .put("implementation_date", "2026-12-10").put("abolition_date", abolitionDate)
                .put("validity_status", validityStatus).put("validity_raw", validityRaw);
        entry.putArray("issuing_organs").add("合成市人力资源和社会保障局").add("合成市财政局");
        ArrayNode array = entry.putArray("links");
        links.forEach(array::add);
        Path manifest = root.resolve(batch + ".jsonl");
        Files.writeString(manifest, entry.toString() + "\n", StandardCharsets.UTF_8);
        new HtmlCorpusImporter(corpus).importManifest(root, manifest, PROFILE,
                texts -> texts.stream().map(t -> new float[]{1, 0, 0}).toList());
        UUID captureId = CorpusFiles.id("synthetic-source\n" + batch + "\n" + HTML_URL + "\n"
                + OffsetDateTime.parse(fetchedAt).toInstant());
        return new Fixture(captureId, attachments.listByCapture(captureId));
    }

    private ObjectNode link(String url, String anchor, byte[] bytes, String contentType) throws Exception {
        String key = CorpusFiles.saveRaw(root, bytes, false);
        return CorpusFiles.JSON.createObjectNode().put("url", url).put("final_url", url)
                .put("anchor_text", anchor).put("relation_hint", "annex").put("content_type", contentType)
                .put("download_status", "success").put("parse_status", "pending")
                .put("downloaded_at", OffsetDateTime.now().toString())
                .put("raw_path", key).put("raw_sha256", CorpusFiles.hash(bytes)).put("raw_bytes", bytes.length);
    }

    private long count(String tableAndWhere) throws Exception {
        try (var connection = connections.open(); var statement = connection.createStatement();
             var result = statement.executeQuery("SELECT count(*) FROM " + tableAndWhere)) {
            result.next();
            return result.getLong(1);
        }
    }

    private static byte[] docx(String text) throws Exception {
        try (XWPFDocument document = new XWPFDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            document.createParagraph().createRun().setText(text);
            document.write(out);
            return out.toByteArray();
        }
    }

    private static byte[] xlsx() throws Exception {
        try (XSSFWorkbook workbook = new XSSFWorkbook(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            var sheet = workbook.createSheet("补贴标准");
            var header = sheet.createRow(0);
            header.createCell(0).setCellValue("项目");
            header.createCell(1).setCellValue("最高补贴(万元)");
            var row = sheet.createRow(1);
            row.createCell(0).setCellValue("房租");
            row.createCell(1).setCellValue(2.5);
            workbook.write(out);
            return out.toByteArray();
        }
    }

    private static byte[] pdf(List<String> pages) throws Exception {
        try (PDDocument document = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            for (String text : pages) {
                PDPage page = new PDPage();
                document.addPage(page);
                if (!text.isEmpty()) {
                    try (PDPageContentStream stream = new PDPageContentStream(document, page)) {
                        stream.beginText();
                        stream.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                        stream.newLineAtOffset(50, 700);
                        stream.showText(text);
                        stream.endText();
                    }
                }
            }
            document.save(out);
            return out.toByteArray();
        }
    }
}
