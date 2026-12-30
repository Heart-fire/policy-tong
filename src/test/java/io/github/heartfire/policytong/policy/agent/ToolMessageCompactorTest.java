package io.github.heartfire.policytong.policy.agent;

import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import java.util.LinkedHashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class ToolMessageCompactorTest {

    private static Map<String, Object> chunk(String chunkId, String title, String location, String snippet) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("chunkId", chunkId);
        item.put("documentId", "doc-1");
        item.put("title", title);
        item.put("location", location);
        item.put("region", "海淀区");
        item.put("validityStatus", "VALID");
        item.put("documentNo", "海人社发〔2025〕1号");
        item.put("issuingOrgans", "海淀区人力资源和社会保障局");
        item.put("snippet", snippet);
        return item;
    }

    @Test void searchKnowledgeDigestKeepsHandlesAndSnippetsWithoutFullText() {
        String full = "完整正文".repeat(2_000);
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("kind", "search_knowledge");
        details.put("query", "海淀 材料");
        details.put("count", 2);
        details.put("items", List.of(
                chunk("c1", "海淀区补贴办法", "第五条", "申请人需提交身份证、户口本、银行卡原件。"),
                chunk("c2", "海淀区补贴办法", "第六条", "补贴期限最长3年。")));
        String output = "检索「海淀 材料」返回 2 条片段：\n" + full + full;

        String compact = ToolMessageCompactor.compact("search_knowledge",
                ToolResult.ok(output, List.of(), details));

        assertTrue(compact.contains("chunkId=c1"));
        assertTrue(compact.contains("chunkId=c2"));
        assertTrue(compact.contains("documentId=doc-1"));
        assertTrue(compact.contains("身份证"));
        assertTrue(compact.contains("read_document_chunk"));
        assertEquals(1, count(compact, "海淀区补贴办法"), "同一文档标题只出现一次");
        assertFalse(compact.contains(full), "完整正文不应在历史摘要中重复");
        assertTrue(compact.length() < output.length());
    }

    @Test void readDocumentDigestKeepsChunkHandleAndSnippet() {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("chunkId", "c9");
        item.put("documentId", "doc-9");
        item.put("title", "北京市育儿补贴实施方案");
        item.put("location", "第三条");
        item.put("region", "北京市");
        item.put("snippet", "每孩每年3600元。");
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("kind", "read_document");
        details.put("count", 1);
        details.put("items", List.of(item));
        String output = "读取到 1 条原文片段：\n" + "正文".repeat(2_000);

        String compact = ToolMessageCompactor.compact("read_document_chunk",
                ToolResult.ok(output, List.of(), details));

        assertTrue(compact.contains("chunkId=c9"));
        assertTrue(compact.contains("每孩每年3600元"));
        assertFalse(compact.contains("正文正文正文"));
        assertTrue(compact.length() < output.length());
    }

    @Test void webSearchDigestKeepsUrlAndSummary() {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("index", 1);
        row.put("title", "北京市灵活就业社保补贴办事指南");
        row.put("url", "https://rsj.beijing.gov.cn/a.html");
        row.put("site", "北京市人力资源和社会保障局");
        row.put("publishedAt", "2026-01-05");
        row.put("summary", "补贴标准：养老843.47元、医疗369.04元、失业42.17元。");
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("kind", "web_search");
        details.put("query", "北京 灵活就业 补贴 标准");
        details.put("count", 1);
        details.put("items", List.of(row));
        String output = "联网搜索返回：\n" + "网页摘要".repeat(2_000);

        String compact = ToolMessageCompactor.compact("web_search",
                ToolResult.ok(output, List.of(), details));

        assertTrue(compact.contains("https://rsj.beijing.gov.cn/a.html"));
        assertTrue(compact.contains("843.47"));
        assertTrue(compact.contains("web_fetch"));
        assertFalse(compact.contains("网页摘要网页摘要网页摘要"));
        assertTrue(compact.length() < output.length());
    }

    @Test void webFetchDigestShowsUrlAndOpeningPreviewOnly() {
        String page = "申请条件与材料说明。".repeat(2_000);
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("kind", "web_fetch");
        details.put("url", "https://www.beijing.gov.cn/b.html");
        details.put("title", "官方办事指南");
        details.put("charCount", page.length());
        details.put("truncated", false);
        details.put("preview", "申请条件与材料说明。");
        Document document = Document.builder().id("web-doc").text(page).build();

        String compact = ToolMessageCompactor.compact("web_fetch",
                ToolResult.ok("抓取网页：官方办事指南\nURL：https://www.beijing.gov.cn/b.html\n正文：\n" + page,
                        List.of(document), details));

        assertTrue(compact.contains("https://www.beijing.gov.cn/b.html"));
        assertTrue(compact.contains("已入证据池"));
        assertTrue(compact.contains("申请条件与材料说明"));
        assertFalse(compact.contains(page), "完整网页正文不应在历史摘要中重复");
        assertTrue(compact.length() < page.length());
        assertEquals(page, document.getText(), "证据文档保持完整");
    }

    @Test void unknownProtocolAndFailureResultsStayUnchanged() {
        String protocol = "{\"tools\":[\"maps_weather\"]}";
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("kind", "mcp_load_tools");
        details.put("items", List.of(Map.of("name", "maps_weather")));
        assertEquals(protocol, ToolMessageCompactor.compact("mcp_load_tools",
                ToolResult.ok(protocol, List.of(), details)));
        assertEquals("普通输出", ToolMessageCompactor.compact("custom", ToolResult.ok("普通输出")));
        assertEquals("工具执行失败：页面 404",
                ToolMessageCompactor.compact("web_fetch", ToolResult.fail("页面 404")));
    }

    @Test void repeatedSearchAcrossCallsIsDeduplicatedAndItemsAreCapped() {
        List<Map<String, Object>> items = new java.util.ArrayList<>();
        for (int i = 0; i < 20; i++) {
            items.add(chunk("c" + i, "测试政策", "第" + i + "条", "摘要" + i + "：需提交身份证。"));
        }
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("kind", "search_knowledge");
        details.put("query", "材料");
        details.put("count", items.size());
        details.put("items", items);
        String output = "完整正文".repeat(2_000);
        Set<String> seen = new LinkedHashSet<>();

        String first = ToolMessageCompactor.compact("search_knowledge",
                ToolResult.ok(output, List.of(), details), seen);
        assertTrue(first.contains("chunkId=c0"));
        assertTrue(first.contains("chunkId=c11"));
        assertFalse(first.contains("chunkId=c12"), "超过单次展示上限的片段不逐条列出");
        assertTrue(first.contains("8 条未逐条列出"));
        assertEquals(12, seen.size(), "未展示片段不应被记为已见");

        String second = ToolMessageCompactor.compact("search_knowledge",
                ToolResult.ok(output, List.of(), details), seen);
        assertTrue(second.contains("12 条与先前结果重复已略"));
        assertTrue(second.contains("chunkId=c12"), "先前未展示的片段在后续调用中可被展示");
        assertTrue(second.contains("chunkId=c19"));
    }

    @Test void repeatedUrlAcrossWebSearchAndFetchIsReferencedNotRepeated() {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("index", 1);
        row.put("title", "官方指南");
        row.put("url", "https://www.beijing.gov.cn/a.html");
        row.put("summary", "摘要内容");
        Map<String, Object> searchDetails = new LinkedHashMap<>();
        searchDetails.put("kind", "web_search");
        searchDetails.put("query", "q");
        searchDetails.put("count", 1);
        searchDetails.put("items", List.of(row));
        String page = "网页正文".repeat(1_000);
        Map<String, Object> fetchDetails = new LinkedHashMap<>();
        fetchDetails.put("kind", "web_fetch");
        fetchDetails.put("url", "https://www.beijing.gov.cn/a.html");
        fetchDetails.put("title", "官方指南");
        fetchDetails.put("charCount", page.length());
        fetchDetails.put("preview", "摘要内容");
        Set<String> seen = new LinkedHashSet<>();

        String search = ToolMessageCompactor.compact("web_search",
                ToolResult.ok("完整搜索输出".repeat(500), List.of(), searchDetails), seen);
        assertTrue(search.contains("https://www.beijing.gov.cn/a.html"));
        String fetch = ToolMessageCompactor.compact("web_fetch",
                ToolResult.ok(page, List.of(Document.builder().id("w").text(page).build()), fetchDetails), seen);
        assertTrue(fetch.contains("已在先前结果中出现"));
        assertFalse(fetch.contains("网页正文网页正文"));
    }

    private static int count(String text, String needle) {
        int count = 0;
        for (int index = text.indexOf(needle); index >= 0; index = text.indexOf(needle, index + needle.length())) {
            count++;
        }
        return count;
    }
}
