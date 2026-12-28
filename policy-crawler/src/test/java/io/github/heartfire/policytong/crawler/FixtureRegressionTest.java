package io.github.heartfire.policytong.crawler;

import io.github.heartfire.policytong.crawler.site.bjpersonal.BjPersonalGuideParser;
import io.github.heartfire.policytong.crawler.site.bjpolicy.BeijingPolicyParser;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 真实页面 fixture 回归：站点改版或解析器改动后，关键章节/字段缺失会直接测试失败。 */
class FixtureRegressionTest {
    private static final String GUIDE_URL =
            "https://banshi.beijing.gov.cn/pubtask/task/1/110101000000/8aeafcf7-4a54-449c-8ada-f2099df211e2.html?locationCode=110101000000";

    @Test
    void bjPersonalDongchengGuideFixtureKeepsCoreSections() throws IOException {
        String html = fixture("fixtures/bjpersonal/dongcheng-jiuye-chuangyezheng.html");
        var parsed = new BjPersonalGuideParser().parse(html, GUIDE_URL, "《就业创业证》申领");
        assertEquals("《就业创业证》申领", parsed.title());
        assertEquals("北京市东城区人力资源和社会保障局", parsed.source());
        String md = parsed.markdown();
        for (String section : new String[]{"## 基本信息", "## 受理条件", "## 申请材料", "## 办理流程",
                "## 结果名称及样本", "## 设定依据", "## 收费依据及标准", "## 常见问题", "## 办理地点", "## 附件"}) {
            assertTrue(md.contains(section), "缺少章节：" + section);
        }
        assertTrue(md.contains("毕业后可以申领《就业创业证》吗？"));
        assertTrue(md.contains("东城区政务服务中心"));
        assertTrue(md.length() > 3000);
        assertEquals(6, parsed.attachments().size());
        assertTrue(parsed.normalizedHtml().startsWith("<article>"));
        assertTrue(parsed.normalizedHtml().contains("<h2>设定依据</h2>"));
    }

    @Test
    void bjPersonalChaoyangGuideFixtureKeepsDistrictSpecificContent() throws IOException {
        String html = fixture("fixtures/bjpersonal/chaoyang-jiuye-chuangyezheng.html");
        var parsed = new BjPersonalGuideParser().parse(html, GUIDE_URL, "《就业创业证》申领");
        assertEquals("《就业创业证》申领", parsed.title());
        String md = parsed.markdown();
        for (String section : new String[]{"## 申请材料", "## 办理流程", "## 设定依据", "## 常见问题", "## 办理地点"}) {
            assertTrue(md.contains(section), "缺少章节：" + section);
        }
        assertTrue(md.contains("朝阳区政务服务中心人力资源公共服务分中心"));
        assertTrue(md.contains("什么条件的高校在校生可以申领《就业创业证》？"));
        assertFalse(parsed.attachments().isEmpty());
    }

    @Test
    void bjPolicyRealDetailFixtureKeepsMetadataAndBody() throws IOException {
        String html = fixture("fixtures/bjpolicy/real-policy-detail.html");
        String url = "https://www.beijing.gov.cn/zhengce/zhengcefagui/202612/t20261225_5017625.html";
        var detail = new BeijingPolicyParser().parseDetail(html, url, "北京市政策");
        assertEquals("京工伤发〔2026〕4号", detail.documentNo());
        assertEquals("北京市劳动能力鉴定中心", detail.issuingOrgans().get(0));
        assertEquals("2026-12-24", String.valueOf(detail.writtenTime()));
        assertEquals("2026-12-25", String.valueOf(detail.publishTime()));
        assertEquals("VALID", detail.validityStatus());
        assertEquals("北京市", detail.region());
        assertNotNull(detail.bodyHtml());
        assertTrue(detail.bodyText().contains("制氧机"));
        assertTrue(detail.bodyHtml().contains("工伤保险"));
        assertEquals(4, detail.attachments().size());
        assertFalse(detail.contentMd5().isBlank());
    }

    private static String fixture(String path) throws IOException {
        try (InputStream in = FixtureRegressionTest.class.getClassLoader().getResourceAsStream(path)) {
            assertNotNull(in, "缺少 fixture：" + path);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }
}
