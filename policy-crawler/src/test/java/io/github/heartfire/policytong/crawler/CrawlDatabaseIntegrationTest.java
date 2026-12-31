package io.github.heartfire.policytong.crawler;

import io.github.heartfire.policytong.crawler.domain.CrawlModels;
import io.github.heartfire.policytong.crawler.service.CrawlRunService;
import io.github.heartfire.policytong.crawler.storage.CrawlKeys;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.time.LocalDate;
import java.time.OffsetDateTime;

import static org.junit.jupiter.api.Assertions.*;

/** 显式启用后验证 Flyway 迁移与 MyBatis XML Mapper（独立库 policy_crawl_test）。 */
@EnabledIfEnvironmentVariable(named = "POLICY_CRAWL_TEST_DB", matches = "true")
@SpringBootTest(classes = PolicyCrawlerApplication.class, webEnvironment = SpringBootTest.WebEnvironment.NONE)
class CrawlDatabaseIntegrationTest {
    @DynamicPropertySource
    static void datasource(DynamicPropertyRegistry registry) {
        String port = System.getenv().getOrDefault("POLICY_CRAWL_DB_PORT", "55432");
        registry.add("spring.datasource.url", () -> "jdbc:postgresql://127.0.0.1:" + port + "/policy_crawl_test");
        registry.add("spring.datasource.username", () -> System.getenv().getOrDefault("POLICY_CRAWL_DB_USER", "policy_dev"));
        registry.add("spring.datasource.password", () -> System.getenv().getOrDefault("POLICY_CRAWL_DB_PASSWORD", "policy_local_dev"));
    }

    @Autowired CrawlRunService service;
    @Autowired JdbcTemplate jdbc;

    @BeforeEach
    void clean() {
        jdbc.execute("TRUNCATE policy_crawl.crawl_run CASCADE");
    }

    @Test
    void flywayAppliedAndAllTablesExist() {
        Integer applied = jdbc.queryForObject("SELECT count(*) FROM policy_crawl.flyway_schema_history WHERE success = TRUE", Integer.class);
        assertNotNull(applied);
        assertTrue(applied >= 1);
        Integer tables = jdbc.queryForObject("""
                SELECT count(*) FROM information_schema.tables
                WHERE table_schema='policy_crawl'
                  AND table_name IN ('crawl_run','crawl_root','crawl_index','crawl_guide','crawl_error',
                                     'crawl_attachment','crawl_policy')
                """, Integer.class);
        assertEquals(7, tables);
    }

    @Test
    void generatesSiteIndependentBatchIdWhenOmitted() {
        var run = service.start(new CrawlRunService.StartRunRequest("bjpersonal", null, "MANUAL",
                1, null, null, "tester"));
        assertTrue(run.batchId().matches("crawl-\\d{8}-\\d{6}"));
        assertEquals("bjpersonal", run.siteCode());
    }

    @Test
    void recordsRunRootIndexGuideErrorsAndAttachmentsThroughMappersAndService() {
        var run = service.start(new CrawlRunService.StartRunRequest("bjpolicy", "bj-test-001", "MANUAL", 100,
                LocalDate.of(2026, 1, 1), LocalDate.of(2026, 12, 31), "tester"));
        assertEquals("INIT", run.stage());
        assertEquals(run.id(), service.start(new CrawlRunService.StartRunRequest("bjpolicy", "bj-test-001", "MANUAL",
                100, null, null, "tester")).id());
        assertTrue(service.updateStage(run.id(), "ROOT", "RUNNING", null, null));
        assertEquals("RUNNING", service.findRun(run.id()).orElseThrow().status());

        var root = service.addRoot(run.id(), "https://www.beijing.gov.cn/zhengce/ztfl/list", "bjpolicy",
                "北京市政策文件", "SUCCESS", "{}");
        assertEquals(1, service.listRoots(run.id()).size());

        String title = "北京市测试政策_4400940";
        String itemMd5 = CrawlKeys.sha256(title.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        service.addIndex(run.id(), root.id(), "4400940", title, itemMd5, "北京市测试政策",
                "https://www.beijing.gov.cn/zhengce/zhengcefagui/202601/t20260105_4400940.html",
                LocalDate.of(2026, 1, 5), "综合政务");
        service.addIndex(run.id(), root.id(), "4400940", title, itemMd5, "北京市测试政策",
                "https://www.beijing.gov.cn/zhengce/zhengcefagui/202601/t20260105_4400940.html",
                LocalDate.of(2026, 1, 5), "综合政务");
        assertEquals(1, service.listIndexes(run.id()).size());
        assertEquals(1, service.listPendingIndexes(run.id(), 10).size());
        assertEquals(0, service.markIgnoredDuplicates(run.id()));

        var guide = new CrawlModels.Guide(null, run.id(), "bjpolicy", "beijing-gov-policy", title, itemMd5,
                "4400940", "https://www.beijing.gov.cn/zhengce/zhengcefagui/202601/t20260105_4400940.html",
                "https://www.beijing.gov.cn/zhengce/zhengcefagui/202601/t20260105_4400940.html", "北京市测试政策",
                "京政发〔2026〕1号", "[\"北京市人民政府\"]", "综合政务", LocalDate.of(2026, 1, 1),
                LocalDate.of(2026, 1, 5), LocalDate.of(2026, 2, 1), null, "现行有效", "VALID", "北京市",
                "[\"综合政务\"]", "北京市人民政府", "通知", "bjpolicy-detail-v1", CrawlKeys.sha256("body".getBytes()),
                "raw/pages/a.html", CrawlKeys.sha256("page".getBytes()),
                "normalized/beijing-gov-policy/bj-test-001/4400940.html", CrawlKeys.sha256("html".getBytes()),
                "normalized/beijing-gov-policy/bj-test-001/4400940.md", CrawlKeys.sha256("md".getBytes()),
                "[]", "CAPTURED", null, null, "{}", OffsetDateTime.now(), OffsetDateTime.now());
        var saved = service.addGuide(guide);
        assertNotNull(saved.id());
        assertEquals("京政发〔2026〕1号", service.findGuide(saved.id()).orElseThrow().documentNo());
        assertEquals(1, service.listGuidesByRun(run.id()).size());
        assertEquals(1, service.countGuides("bjpolicy", run.id(), null, "测试政策"));
        assertEquals(1, service.listGuidesPage("bjpolicy", run.id(), null, "测试政策", 10, 0).size());
        assertEquals(1, service.countGuides("bjpolicy", run.id(), null, "京政发 〔2026〕　1号"));
        assertEquals(0, service.countGuides("bjpolicy", run.id(), null, "%"));
        assertEquals(0, service.countGuides("bjpolicy", run.id(), null, "4400940.html"));

        service.addError(run.id(), "bjpolicy", "ATTACHMENT", itemMd5, guide.url(),
                "DOWNLOAD_TIMEOUT", "IOException", "下载超时", "{\"url\":\"https://example\"}");
        assertEquals(1, service.listErrors(run.id(), "ATTACHMENT", 10, 0).size());

        var att = service.addAttachment(run.id(), saved.id(), "bjpolicy", "att-1",
                "{{attachment:" + "a".repeat(64) + "}}", "附件：补贴标准",
                "https://www.beijing.gov.cn/P020.doc", null, "annex");
        assertTrue(service.markAttachmentSuccess(att.id(), "raw/files/abc.bin", "b".repeat(64), 1234,
                "application/msword", OffsetDateTime.now()));
        assertEquals("SUCCESS", service.listAttachments(saved.id()).get(0).downloadStatus());
        assertTrue(service.markAttachmentFailed(att.id(), 2, "timeout"));
        assertEquals(2, service.listAttachments(saved.id()).get(0).retryCount());

        assertTrue(service.updateCounts(run.id(), 1, 1, 1, 1, 0, 0, 1));
        assertTrue(service.finish(run.id(), "SUCCESS", "{\"stage\":\"GUIDE\"}", null, null));
        var finished = service.findRun(run.id()).orElseThrow();
        assertEquals("SUCCESS", finished.status());
        assertEquals("DONE", finished.stage());
        assertNotNull(finished.finishedAt());
        assertEquals(1, finished.attachmentCount());

        Long missing = 999999L;
        assertTrue(service.findRun(missing).isEmpty());
    }
}
