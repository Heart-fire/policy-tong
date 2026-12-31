package io.github.heartfire.policytong.crawler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.heartfire.policytong.crawler.manifest.CrawlArtifacts;
import io.github.heartfire.policytong.crawler.service.CrawlPipeline;
import io.github.heartfire.policytong.crawler.service.CrawlRunService;
import io.github.heartfire.policytong.crawler.http.HttpTransport;
import io.github.heartfire.policytong.crawler.storage.CrawlObjectStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "POLICY_CRAWL_TEST_DB", matches = "true")
@SpringBootTest(classes = {PolicyCrawlerApplication.class, CrawlPipelineIntegrationTest.TestConfig.class},
        webEnvironment = SpringBootTest.WebEnvironment.NONE)
class CrawlPipelineIntegrationTest {
    private static final String LIST_URL = "https://www.beijing.gov.cn/zhengce/ztfl/list";
    private static final String URL1 = "https://www.beijing.gov.cn/zhengce/zhengcefagui/202601/t20260105_4400940.html";
    private static final String URL2 = "https://www.beijing.gov.cn/zhengce/zhengcefagui/202601/t20260104_4400800.html";
    private static final String DOC1 = "https://www.beijing.gov.cn/files/P020.doc";
    private static final String DOC2 = "https://www.beijing.gov.cn/files/P021.pdf";
    private static final Path STORE_DIR = createTempStore();

    static Path createTempStore() {
        try {
            return Files.createTempDirectory("policy-crawler-it-");
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @TestConfiguration
    static class TestConfig {
        @Bean
        @Primary
        FakeTransport testHttpTransport() {
            return new FakeTransport();
        }
    }

    static final class FakeTransport implements HttpTransport {
        final Map<String, Response> responses = new ConcurrentHashMap<>();
        final Map<String, AtomicInteger> calls = new ConcurrentHashMap<>();

        @Override
        public Response get(String url) throws IOException {
            calls.computeIfAbsent(url, k -> new AtomicInteger()).incrementAndGet();
            Response response = responses.get(url);
            if (response == null) throw new IOException("connection failed: " + url);
            return response;
        }

        @Override
        public StreamResponse getStream(String url) throws IOException {
            var response = get(url);
            return new StreamResponse(response.status(), response.contentType(), response.body().length,
                    new ByteArrayInputStream(response.body()));
        }
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        String port = System.getenv().getOrDefault("POLICY_CRAWL_DB_PORT", "55432");
        registry.add("spring.datasource.url", () -> "jdbc:postgresql://127.0.0.1:" + port + "/policy_crawl_test");
        registry.add("spring.datasource.username", () -> System.getenv().getOrDefault("POLICY_CRAWL_DB_USER", "policy_dev"));
        registry.add("spring.datasource.password", () -> System.getenv().getOrDefault("POLICY_CRAWL_DB_PASSWORD", "policy_local_dev"));
        registry.add("crawler.storage.location", STORE_DIR::toString);
        registry.add("crawler.bjpolicy.interval-min-ms", () -> "0");
        registry.add("crawler.bjpolicy.interval-max-ms", () -> "0");
    }

    @Autowired CrawlPipeline pipeline;
    @Autowired CrawlRunService service;
    @Autowired FakeTransport transport;
    @Autowired CrawlObjectStore store;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper mapper;

    @BeforeEach
    void setup() throws Exception {
        jdbc.execute("TRUNCATE policy_crawl.crawl_run CASCADE");
        transport.responses.clear();
        transport.calls.clear();
        transport.responses.put(LIST_URL + "?page=1", json("""
                {"cpage":1,"totalPage":1,"docList":[
                  {"title":"北京市政策一","url":"https://www.beijing.gov.cn/zhengce/zhengcefagui/202601/t20260105_4400940.html"},
                  {"title":"北京市政策二","url":"https://www.beijing.gov.cn/zhengce/zhengcefagui/202601/t20260104_4400800.html"}]}
                """));
        transport.responses.put(URL1, html(detailHtml("北京市政策一", "京政发〔2026〕1号", "/files/P020.doc")));
        transport.responses.put(URL2, html(detailHtml("北京市政策二", "京政发〔2026〕2号", "/files/P021.pdf")));
        transport.responses.put(DOC1, new HttpTransport.Response(200, "application/msword",
                "doc1-bytes".getBytes(StandardCharsets.UTF_8)));
        transport.responses.put(DOC2, new HttpTransport.Response(200, "application/pdf",
                "pdf2-bytes".getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void runsRootIndexGuideFinalizeAndWritesManifest() throws Exception {
        var result = pipeline.run(new CrawlRunService.StartRunRequest("bjpolicy", "bj-pipeline-001", "MANUAL",
                2, null, null, "tester"));
        assertEquals("SUCCESS", result.status());
        assertEquals(2, result.total());
        assertEquals(2, result.success());
        assertEquals(0, result.failed());
        assertEquals(2, result.attachments());
        assertNotNull(result.manifestKey());
        assertEquals("capture/beijing-gov-policy/bj-pipeline-001/manifest.jsonl", result.manifestKey());

        var run = service.findRun(result.runId()).orElseThrow();
        assertEquals("DONE", run.stage());
        assertEquals("SUCCESS", run.status());
        assertEquals(2, run.indexCount());
        assertEquals(2, run.guideCount());
        assertEquals(2, run.successCount());
        assertEquals(2, run.attachmentCount());
        assertEquals(1, service.listRoots(run.id()).size());
        var indexes = service.listIndexes(run.id());
        assertEquals(2, indexes.size());
        assertTrue(indexes.stream().allMatch(i -> "GUIDE_DONE".equals(i.status())));
        var guides = service.listGuidesByRun(run.id());
        assertEquals(2, guides.size());
        assertEquals("北京市政策一", guides.stream().filter(g -> g.externalId().equals("4400940")).findFirst().orElseThrow().title());
        var atts = service.listAttachments(guides.get(0).id());
        assertEquals(1, atts.size());
        assertEquals("SUCCESS", atts.get(0).downloadStatus());

        var rows = jdbc.queryForList("""
                SELECT entry_json::text FROM policy_crawl.t_capture_manifest_entry
                WHERE source_id = ? AND batch_id = ? ORDER BY id
                """, String.class, "beijing-gov-policy", "bj-pipeline-001");
        assertEquals(2, rows.size());
        JsonNode first = mapper.readTree(rows.get(0));
        assertEquals("2.0", first.path("schema_version").asText());
        assertEquals("beijing-gov-policy", first.path("source_id").asText());
        assertEquals("bj-pipeline-001", first.path("batch_id").asText());
        assertEquals("VALID", first.path("validity_status").asText());
        assertTrue(first.path("links").get(0).path("raw_sha256").asText().length() == 64);
        assertTrue(first.path("normalized_html").path("path").asText().endsWith(".html"));
        assertTrue(first.path("markdown").path("path").asText().endsWith(".md"));
        var summary = jdbc.queryForMap("""
                SELECT total, success, failed, status FROM policy_crawl.t_capture_manifest
                WHERE source_id = ? AND batch_id = ?
                """, "beijing-gov-policy", "bj-pipeline-001");
        assertEquals(2, ((Number) summary.get("total")).intValue());
        assertEquals(2, ((Number) summary.get("success")).intValue());
        assertEquals("SUCCESS", summary.get("status"));
        JsonNode report = mapper.readTree(service.findRun(run.id()).orElseThrow().reportJson());
        assertEquals(result.manifestKey(), report.path("manifestKey").asText());
        assertEquals(2, report.path("success").asInt());
    }

    @Test
    void resumeRestoresMissingAttachmentRowWithoutRefetchingStoredGuide() throws Exception {
        var first = pipeline.run(new CrawlRunService.StartRunRequest("bjpolicy", "bj-pipeline-recover", "MANUAL",
                1, null, null, "tester"));
        assertEquals("SUCCESS", first.status());
        var guide = service.listGuidesByRun(first.runId()).getFirst();
        jdbc.update("DELETE FROM policy_crawl.crawl_attachment WHERE guide_id = ?", guide.id());
        service.markIndexStatus(service.listIndexes(first.runId()).getFirst().id(), "PENDING", null);
        service.finish(first.runId(), "FAILED", "{}", "INTERRUPTED", "测试模拟续跑");
        transport.responses.remove(URL1);
        transport.responses.remove(DOC1);

        var resumed = pipeline.resume(first.runId());

        assertEquals("SUCCESS", resumed.status());
        assertEquals("SUCCESS", service.listAttachments(guide.id()).getFirst().downloadStatus());
        assertEquals(1, transport.calls.get(URL1).get());
        assertEquals(1, transport.calls.get(DOC1).get());
    }

    @Test
    void singleGuideFailureBecomesPartialWithErrorRecord() throws Exception {
        transport.responses.put(URL2, new HttpTransport.Response(500, "text/html", new byte[0]));
        var result = pipeline.run(new CrawlRunService.StartRunRequest("bjpolicy", "bj-pipeline-002", "MANUAL",
                2, null, null, "tester"));
        assertEquals("PARTIAL", result.status());
        assertEquals(1, result.success());
        assertEquals(1, result.failed());
        var run = service.findRun(result.runId()).orElseThrow();
        assertEquals(1, run.failedCount());
        assertEquals(1, service.countGuides("bjpolicy", run.id(), null, null));
        var errors = service.listErrors(run.id(), "GUIDE", 10, 0);
        assertEquals(1, errors.size());
        assertTrue(errors.get(0).message().contains("500"));
    }

    @Test
    void resumeContinuesPendingIndexAndWritesManifest() throws Exception {
        var run = service.start(new CrawlRunService.StartRunRequest("bjpolicy", "bj-pipeline-resume", "MANUAL",
                1, null, null, "tester"));
        var root = service.addRoot(run.id(), LIST_URL, "bjpolicy", "北京市政策文件", "SUCCESS", "{}");
        String itemId = "北京市政策一_4400940";
        String itemMd5 = CrawlArtifacts.sha256(itemId.getBytes(StandardCharsets.UTF_8));
        service.addIndex(run.id(), root.id(), "4400940", itemId, itemMd5,
                "北京市政策一", URL1, null, null);
        assertEquals(1, service.listPendingIndexes(run.id(), 10).size());

        var result = pipeline.resume(run.id());
        assertEquals("SUCCESS", result.status());
        assertEquals(1, service.countGuides("bjpolicy", run.id(), null, null));
        assertTrue(service.listPendingIndexes(run.id(), 10).isEmpty());
        assertNotNull(result.manifestKey());
    }

    @Test
    void classifiesNewChangedUnchangedAcrossRuns() throws Exception {
        var first = pipeline.run(new CrawlRunService.StartRunRequest("bjpolicy", "bj-change-001", "MANUAL",
                2, null, null, "tester"));
        assertEquals("SUCCESS", first.status());
        var firstGuides = service.listGuidesByRun(first.runId());
        assertEquals(2, firstGuides.size());
        assertTrue(firstGuides.stream().allMatch(g -> "NEW".equals(g.changeType())));
        assertEquals(2, service.countPolicies("bjpolicy"));
        JsonNode firstReport = mapper.readTree(service.findRun(first.runId()).orElseThrow().reportJson());
        assertEquals(2, firstReport.path("newCount").asInt());
        assertEquals(0, firstReport.path("changedCount").asInt());
        assertEquals(0, firstReport.path("unchangedCount").asInt());
        assertEquals(1, firstReport.path("rootCount").asInt());
        assertEquals(2, firstReport.path("indexTotal").asInt());
        assertEquals(2, firstReport.path("indexProcessed").asInt());
        assertEquals(2, firstReport.path("attachmentTotal").asInt());
        assertEquals(2, firstReport.path("uniqueAttachments").asInt());
        assertEquals(2, firstReport.path("attachmentSuccess").asInt());
        assertEquals(0, firstReport.path("attachmentFailed").asInt());

        // 第二次抓取：一条正文变更、一条完全未变
        transport.responses.put(URL1, html(detailHtml("北京市政策一", "京政发〔2026〕1号", "/files/P020.doc")
                .replace("每月 2000 元", "每月 2600 元")));
        var second = pipeline.run(new CrawlRunService.StartRunRequest("bjpolicy", "bj-change-002", "MANUAL",
                2, null, null, "tester"));
        assertEquals("SUCCESS", second.status());
        var secondGuides = service.listGuidesByRun(second.runId());
        var changed = secondGuides.stream().filter(g -> g.externalId().equals("4400940")).findFirst().orElseThrow();
        var unchanged = secondGuides.stream().filter(g -> g.externalId().equals("4400800")).findFirst().orElseThrow();
        assertEquals("CHANGED", changed.changeType());
        assertTrue(changed.changeDetailJson().contains("contentMd5"));
        assertEquals("UNCHANGED", unchanged.changeType());
        assertEquals("{}", unchanged.changeDetailJson());

        JsonNode secondReport = mapper.readTree(service.findRun(second.runId()).orElseThrow().reportJson());
        assertEquals(0, secondReport.path("newCount").asInt());
        assertEquals(1, secondReport.path("changedCount").asInt());
        assertEquals(1, secondReport.path("unchangedCount").asInt());
        Integer firstNew = jdbc.queryForObject("""
                SELECT count(*) FROM policy_crawl.t_capture_manifest_entry
                WHERE source_id = ? AND batch_id = ? AND change_type = 'NEW'
                """, Integer.class, "beijing-gov-policy", "bj-change-001");
        assertEquals(2, firstNew);
        var firstSummary = jdbc.queryForMap("""
                SELECT new_count, changed_count, unchanged_count FROM policy_crawl.t_capture_manifest
                WHERE source_id = ? AND batch_id = ?
                """, "beijing-gov-policy", "bj-change-001");
        assertEquals(2, ((Number) firstSummary.get("new_count")).intValue());
        assertEquals(0, ((Number) firstSummary.get("changed_count")).intValue());
        assertEquals(0, ((Number) firstSummary.get("unchanged_count")).intValue());

        var secondSummary = jdbc.queryForMap("""
                SELECT new_count, changed_count, unchanged_count FROM policy_crawl.t_capture_manifest
                WHERE source_id = ? AND batch_id = ?
                """, "beijing-gov-policy", "bj-change-002");
        assertEquals(0, ((Number) secondSummary.get("new_count")).intValue());
        assertEquals(1, ((Number) secondSummary.get("changed_count")).intValue());
        assertEquals(1, ((Number) secondSummary.get("unchanged_count")).intValue());
        var secondEntries = jdbc.queryForList("""
                SELECT external_id, change_type, changed_fields::text AS changed_fields
                FROM policy_crawl.t_capture_manifest_entry
                WHERE source_id = ? AND batch_id = ? ORDER BY external_id
                """, "beijing-gov-policy", "bj-change-002");
        assertEquals(2, secondEntries.size());
        var changedRow = secondEntries.stream().filter(r -> "4400940".equals(r.get("external_id"))).findFirst().orElseThrow();
        assertEquals("CHANGED", changedRow.get("change_type"));
        assertTrue(String.valueOf(changedRow.get("changed_fields")).contains("contentMd5"));
        var unchangedRow = secondEntries.stream().filter(r -> "4400800".equals(r.get("external_id"))).findFirst().orElseThrow();
        assertEquals("UNCHANGED", unchangedRow.get("change_type"));
        assertEquals(first.runId(), secondReport.path("compareRunId").asLong());
        assertEquals(2, service.countPolicies("bjpolicy"));
        var policies = service.listPolicies("bjpolicy", 10, 0);
        var changedPolicy = policies.stream().filter(p -> p.externalId().equals("4400940")).findFirst().orElseThrow();
        assertEquals("CHANGED", changedPolicy.latestChangeType());
        assertEquals(second.runId(), changedPolicy.latestRunId());
    }

    private String detailHtml(String title, String docNo, String attachmentPath) {
        return """
                <html><head><title>%s</title></head><body>
                <ul class="doc-info clearfix">
                  <li>[主题分类]<span>综合政务</span></li>
                  <li>[发文机构]<span>北京市人民政府</span></li>
                  <li>[成文日期]<span>2026年01月01日</span></li>
                  <li>[发文字号]<span><span class="fwzhdz">%s</span></span></li>
                  <li>[发布日期]<span>2026-01-05</span></li>
                  <li>[有效性]<span>是</span></li>
                </ul>
                <div class="mainTextBox">
                  <h1>%s</h1>
                  <p>正文第一段，补贴标准为每月 2000 元。</p>
                  <p><a href="%s">附件：补贴标准</a></p>
                </div>
                </body></html>
                """.formatted(title, docNo, title, attachmentPath);
    }

    private static HttpTransport.Response json(String text) {
        return new HttpTransport.Response(200, "application/json; charset=utf-8", text.getBytes(StandardCharsets.UTF_8));
    }

    private static HttpTransport.Response html(String text) {
        return new HttpTransport.Response(200, "text/html; charset=utf-8", text.getBytes(StandardCharsets.UTF_8));
    }
}
