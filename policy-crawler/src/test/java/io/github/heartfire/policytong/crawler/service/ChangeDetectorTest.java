package io.github.heartfire.policytong.crawler.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.heartfire.policytong.crawler.domain.CrawlModels;
import io.github.heartfire.policytong.crawler.storage.CrawlKeys;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 只改废止日期等元数据变化必须被变更判定捕获；不依赖数据库与外部站点。 */
class ChangeDetectorTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final ChangeDetector detector = new ChangeDetector(mapper);

    private static CrawlModels.Guide guide(LocalDate abolitionDate, String validityStatus, String contentMd5) {
        return new CrawlModels.Guide(1L, 2L, "bj_policy", "bj_policy_source", "item-1", "a".repeat(64),
                "4400940", "https://www.beijing.gov.cn/zhengce/zhengcefagui/202601/t20260105_4400940.html",
                null, "北京市测试政策", "京政发〔2026〕1号", "[\"北京市人民政府\"]", "综合政务",
                LocalDate.of(2026, 1, 1), LocalDate.of(2026, 1, 5), LocalDate.of(2026, 1, 10), abolitionDate,
                "是", validityStatus, "北京市", "[\"综合政务\"]", "政府文件", "通知公告", "bjpolicy-detail-v1", contentMd5,
                null, null, null, null, null, null, "[]", "CAPTURED", null, null, "{}", null, null);
    }

    private static CrawlModels.Attachment attachment(String id, String url, String sha) {
        return new CrawlModels.Attachment(1L, 2L, 1L, "bj_policy", id, "placeholder", "附件", url, url,
                "annex", null, sha, 10L, "application/pdf", "success", 0, null, null, null, null);
    }

    private String fingerprint(CrawlModels.Guide g, List<CrawlModels.Attachment> attachments) throws Exception {
        String json = detector.snapshotJson(g, attachments);
        return CrawlKeys.sha256(json.getBytes(StandardCharsets.UTF_8));
    }

    private List<String> changedFields(String prevJson, String nextJson) throws Exception {
        List<String> fields = new ArrayList<>();
        mapper.readTree(detector.diffFields(prevJson, nextJson)).path("changedFields")
                .forEach(node -> fields.add(node.asText()));
        return fields;
    }

    @Test
    void onlyAbolitionDateChangeIsDetectedAsChanged() throws Exception {
        var before = guide(LocalDate.of(2027, 12, 31), "VALID", "md5-same");
        var after = guide(LocalDate.of(2026, 12, 31), "VALID", "md5-same");
        String beforeJson = detector.snapshotJson(before, List.of());
        String afterJson = detector.snapshotJson(after, List.of());
        assertNotEquals(fingerprint(before, List.of()), fingerprint(after, List.of()));
        assertFalse(detector.sameSnapshot(beforeJson, afterJson));
        assertEquals(List.of("abolitionDate"), changedFields(beforeJson, afterJson));
    }

    @Test
    void identicalSanpshotIsUnchangedAndChangedFieldsEmpty() throws Exception {
        var a = guide(LocalDate.of(2027, 12, 31), "VALID", "md5-same");
        var b = guide(LocalDate.of(2027, 12, 31), "VALID", "md5-same");
        assertEquals(fingerprint(a, List.of()), fingerprint(b, List.of()));
        assertTrue(detector.sameSnapshot(detector.snapshotJson(a, List.of()), detector.snapshotJson(b, List.of())));
        assertEquals(List.of(), changedFields(detector.snapshotJson(a, List.of()), detector.snapshotJson(b, List.of())));
    }

    @Test
    void validityStatusContentAndAttachmentChangesAreDetected() throws Exception {
        var base = guide(LocalDate.of(2027, 12, 31), "VALID", "md5-same");
        String baseJson = detector.snapshotJson(base, List.of());
        var invalid = guide(LocalDate.of(2027, 12, 31), "INVALID", "md5-same");
        assertEquals(List.of("validityStatus"), changedFields(baseJson, detector.snapshotJson(invalid, List.of())));
        var content = guide(LocalDate.of(2027, 12, 31), "VALID", "md5-changed");
        assertEquals(List.of("contentMd5"), changedFields(baseJson, detector.snapshotJson(content, List.of())));
        String attachmentJson = detector.snapshotJson(base,
                List.of(attachment("a1", "https://www.beijing.gov.cn/files/a.pdf", "b".repeat(64))));
        assertTrue(changedFields(baseJson, attachmentJson).contains("attachments"));
    }

    @Test
    void attachmentOrderDoesNotChangeSnapshot() throws Exception {
        var g = guide(LocalDate.of(2027, 12, 31), "VALID", "md5-same");
        var one = attachment("a1", "https://www.beijing.gov.cn/files/a.pdf", "b".repeat(64));
        var two = attachment("a2", "https://www.beijing.gov.cn/files/b.pdf", "c".repeat(64));
        assertEquals(detector.snapshotJson(g, List.of(one, two)), detector.snapshotJson(g, List.of(two, one)));
    }
}
