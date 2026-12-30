package io.github.heartfire.policytong.policy.retrieval;

import io.github.heartfire.policytong.rag.QueryRewriter;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class PolicyEvidenceServiceTest {

    private static final LocalDate DAY = LocalDate.of(2026, 12, 16);

    private static PolicyEvidenceService serviceReturning(List<Document> documents) {
        VectorStore store = mock(VectorStore.class);
        QueryRewriter rewriter = mock(QueryRewriter.class);
        when(rewriter.doQueryRewrite(any())).thenReturn("query");
        when(store.similaritySearch(any(SearchRequest.class))).thenReturn(documents);
        return new PolicyEvidenceService(store, rewriter, 5, 0.6);
    }

    private static Document doc(String title, String validity, String implementation) {
        Map<String, Object> metadata = new java.util.HashMap<>();
        metadata.put("title", title);
        metadata.put("validity_status", validity);
        if (implementation != null) metadata.put("implementation_date", implementation);
        return new Document(title + "正文", metadata);
    }

    @Test void currentQuestionRanksEffectiveBeforeUnknownNotYetAndAbolished() {
        var service = serviceReturning(List.of(
                doc("已废止文件", "INVALID", "2020-01-01"),
                doc("尚未施行文件", "VALID", "2026-12-28"),
                doc("时效缺失文件", "VALID", null),
                doc("已施行文件", "VALID", "2026-11-20")));

        var bundle = service.retrieve("办理需要哪些材料", DAY);

        assertEquals(List.of("已施行文件", "时效缺失文件", "尚未施行文件", "已废止文件"),
                bundle.evidence().stream().map(PolicyEvidenceService.Evidence::title).toList());
        assertEquals(List.of("EFFECTIVE", "UNKNOWN", "NOT_YET_EFFECTIVE", "ABOLISHED"),
                bundle.evidence().stream().map(PolicyEvidenceService.Evidence::effectiveStatus).toList());
        assertEquals("E1", bundle.evidence().getFirst().id());
        assertEquals(DAY, bundle.asOf());
    }

    @Test void historicalQuestionKeepsRetrievalOrderWithoutReranking() {
        var service = serviceReturning(List.of(
                doc("已废止旧文件", "INVALID", "2020-01-01"),
                doc("现行文件", "VALID", "2026-11-20")));

        var bundle = service.retrieve("旧办法还有效吗？", DAY);

        assertEquals(List.of("已废止旧文件", "现行文件"),
                bundle.evidence().stream().map(PolicyEvidenceService.Evidence::title).toList());
        assertEquals("ABOLISHED", bundle.evidence().getFirst().effectiveStatus());
    }

    @Test void contextCarriesEffectivenessLabelAndBasis() {
        var service = serviceReturning(List.of(
                doc("尚未施行文件", "VALID", "2026-12-28"),
                doc("时效缺失文件", "VALID", null)));

        String context = service.retrieve("办理需要哪些材料", DAY).context();

        assertTrue(context.contains("时效标注（截至 2026-12-16） 尚未施行（依据：实施日期 2026-12-28）"));
        assertTrue(context.contains("时效标注（截至 2026-12-16） 资料未收录施行或废止日期（依据：未收录实施日期或废止日期）"));
    }

    @Test void unparseableDateFallsBackToUnknownInsteadOfThrowing() {
        var service = serviceReturning(List.of(doc("脏日期文件", "VALID", "2026/12/28")));

        var bundle = service.retrieve("办理条件", DAY);

        assertEquals("UNKNOWN", bundle.evidence().getFirst().effectiveStatus());
    }

    @Test void duplicateEvidenceTextIsNumberedOnce() {
        var service = serviceReturning(List.of(
                new Document("第九条 区人力社保局负责监督检查。", Map.of("title", "HTML正文")),
                new Document("第九条  区人力社保局负责监督检查。\n", Map.of("title", "附件副本")),
                new Document("第十条 公示期为5个工作日。", Map.of("title", "其他条款"))));

        var bundle = service.retrieve("由哪个部门监督检查？", DAY);

        assertEquals(2, bundle.evidence().size());
        assertEquals(List.of("E1", "E2"), bundle.evidence().stream().map(PolicyEvidenceService.Evidence::id).toList());
        assertEquals("HTML正文", bundle.evidence().getFirst().title());
        assertEquals("其他条款", bundle.evidence().get(1).title());
    }

    @Test void districtFilterDropsOtherDistrictsWhileKeepingLocalCityAndUnknownEvidence() {
        var service = serviceReturning(List.of(
                new Document("顺义区的历史标注资料", Map.of("title", "北京市顺义区惠企申报办法", "region", "北京市")),
                new Document("朝阳区的机关资料", Map.of("title", "惠企材料清单",
                        "issuing_organs", "[\"北京市朝阳区人力资源和社会保障局\"]")),
                new Document("通州区申报条件", Map.of("title", "本区申报规则", "region", "通州区")),
                new Document("全市通用材料", Map.of("title", "北京市申报通则", "region", "北京市")),
                new Document("地区待确认的条款", Map.of("title", "申报注意事项"))));
        String question = "通州区惠企补贴需要哪些材料？";

        var unscoped = service.retrieve(question, DAY, null);
        var scoped = service.retrieve(question, DAY);

        assertEquals(5, unscoped.evidence().size());
        assertEquals(List.of("本区申报规则", "北京市申报通则", "申报注意事项"),
                scoped.evidence().stream().map(PolicyEvidenceService.Evidence::title).toList());
        assertEquals(List.of("E1", "E2", "E3"),
                scoped.evidence().stream().map(PolicyEvidenceService.Evidence::id).toList());
    }

    @Test void comparisonOrConflictingDistrictMetadataDoesNotDiscardEvidence() {
        var service = serviceReturning(List.of(
                new Document("通州申请依据", Map.of("title", "通州区申领办法", "region", "通州区")),
                new Document("海淀申请依据", Map.of("title", "海淀区申领办法", "region", "海淀区")),
                new Document("联发文件正文", Map.of("title", "顺义区联合行动文件", "region", "顺义区",
                        "issuing_organs", "[\"顺义区商务局\",\"朝阳区商务局\"]")),
                new Document("市区联发正文", Map.of("title", "市区联发文件", "region", "顺义区",
                        "issuing_organs", "[\"顺义区商务局\",\"北京市商务局\"]"))));

        assertEquals(4, service.retrieve("比较通州区和海淀区的条件", DAY).evidence().size());
        assertEquals(4, service.retrieve("惠企政策有什么条件？", DAY).evidence().size());
        assertEquals(List.of("通州区申领办法", "顺义区联合行动文件", "市区联发文件"),
                service.retrieve("通州区有什么条件？", DAY).evidence().stream()
                        .map(PolicyEvidenceService.Evidence::title).toList());
    }

    @Test void crossProvinceDocumentsAreFilteredWhileKeepingLocalOfficialGuides() {
        var service = serviceReturning(List.of(
                new Document("北京市就业援助政策正文", Map.of("title", "北京市人力资源和社会保障局关于就业援助的通知",
                        "source_url", "https://www.beijing.gov.cn/a")),
                new Document("杭州灵活就业补贴材料正文", Map.of("title", "杭州市灵活就业社保补贴办法",
                        "source_url", "https://www.hangzhou.gov.cn/a")),
                new Document("西湖区办事指南正文", Map.of("title", "@灵活就业人员：办理参保、领社保补贴，指南来了→",
                        "issuing_organs", "杭州市西湖区人民政府",
                        "source_url", "https://www.hzxh.gov.cn/a"))));

        var bundle = service.retrieve("杭州市西湖区灵活就业社保补贴需要什么材料？", DAY);

        assertEquals(List.of("杭州市灵活就业社保补贴办法", "@灵活就业人员：办理参保、领社保补贴，指南来了→"),
                bundle.evidence().stream().map(PolicyEvidenceService.Evidence::title).toList());
    }

    @Test void abolitionNoticeMarksAbolishedDocumentInSameEvidenceAndContextShowsWrittenDate() {
        Map<String, Object> noticeMeta = new java.util.HashMap<>();
        noticeMeta.put("document_id", "notice-1");
        noticeMeta.put("title", "北京市大兴区新兴产业促进服务中心关于废止《旧办法》的通知");
        noticeMeta.put("validity_status", "VALID");
        noticeMeta.put("written_date", "2026-12-07");
        Document notice = Document.builder().id("chunk-notice").text("现决定废止《旧办法》。本通知自发布之日起施行。")
                .metadata(noticeMeta).build();
        Map<String, Object> oldMeta = new java.util.HashMap<>();
        oldMeta.put("document_id", "old-1");
        oldMeta.put("title", "北京市大兴区新兴产业促进服务中心关于废止《旧办法》的通知 附件：旧办法");
        oldMeta.put("validity_status", "VALID");
        Document old = Document.builder().id("chunk-old").text("旧办法规定奖励十万元。").metadata(oldMeta).build();

        var bundle = serviceReturning(List.of(notice, old)).retrieve("旧办法还有效吗？", DAY);

        var oldEvidence = bundle.evidence().stream().filter(item -> item.text().contains("旧办法规定")).findFirst().orElseThrow();
        assertEquals("ABOLISHED", oldEvidence.effectiveStatus());
        assertTrue(oldEvidence.effectiveBasis().contains("废止通知"));
        assertEquals("UNKNOWN", bundle.evidence().getFirst().effectiveStatus(), "废止通知本身不应被标成已废止");
        assertTrue(bundle.context().contains("成文/印发日期 2026-12-07"));

        var before = serviceReturning(List.of(notice, old)).retrieve("旧办法还有效吗？", LocalDate.of(2026, 12, 6));
        var oldBefore = before.evidence().stream().filter(item -> item.text().contains("旧办法规定")).findFirst().orElseThrow();
        assertNotEquals("ABOLISHED", oldBefore.effectiveStatus(), "基准日早于废止通知生效日时不得标为已废止");
    }

    @Test void sameFileChunksRenderTitleAndSourceOnceWhileKeepingEachCitation() {
        Map<String, Object> meta = new java.util.HashMap<>();
        meta.put("document_id", "doc-1");
        meta.put("title", "海淀区鼓励登记失业人员灵活就业社会保险补贴办法");
        meta.put("source_url", "https://www.beijing.gov.cn/a");
        meta.put("validity_status", "VALID");
        meta.put("implementation_date", "2026-01-01");
        Document first = new Document("申请人应提交身份证原件及复印件。", meta);
        Document second = new Document("申请材料还包括户口本和本人银行卡。", meta);
        VectorStore store = mock(VectorStore.class);
        QueryRewriter rewriter = mock(QueryRewriter.class);
        when(rewriter.doQueryRewrite(any())).thenReturn("办理需要哪些材料");
        when(store.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(first, second));
        var bundle = new PolicyEvidenceService(store, rewriter, 5, 0.6).retrieve("办理需要哪些材料", DAY);

        String context = bundle.context();
        assertEquals(2, bundle.evidence().size());
        assertEquals(1, count(context, "海淀区鼓励登记失业人员灵活就业社会保险补贴办法"), "同一文件标题只渲染一次");
        assertEquals(1, count(context, "https://www.beijing.gov.cn/a"), "同一文件来源只渲染一次");
        assertTrue(context.contains("[E1]"));
        assertTrue(context.contains("[E2]"));
        assertTrue(context.contains("申请人应提交身份证原件及复印件"));
        assertTrue(context.contains("申请材料还包括户口本和本人银行卡"));
        assertTrue(context.contains("时效标注（截至 2026-12-16）"));
    }

    @Test void differingMetadataWithinSameFileStaysOnEachChunk() {
        Map<String, Object> firstMeta = new java.util.HashMap<>();
        firstMeta.put("document_id", "doc-2");
        firstMeta.put("title", "灵活就业补贴办事指南");
        firstMeta.put("source_url", "https://www.beijing.gov.cn/b");
        firstMeta.put("validity_status", "VALID");
        firstMeta.put("region", "通州区");
        firstMeta.put("implementation_date", "2026-01-01");
        Map<String, Object> secondMeta = new java.util.HashMap<>(firstMeta);
        secondMeta.put("region", "海淀区");
        secondMeta.put("implementation_date", "2026-03-01");
        Document first = new Document("通州区申请条件说明。", firstMeta);
        Document second = new Document("海淀区申请条件说明。", secondMeta);
        VectorStore store = mock(VectorStore.class);
        QueryRewriter rewriter = mock(QueryRewriter.class);
        when(rewriter.doQueryRewrite(any())).thenReturn("办理需要哪些材料");
        when(store.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(first, second));
        var bundle = new PolicyEvidenceService(store, rewriter, 5, 0.6).retrieve("办理需要哪些材料", DAY);

        String context = bundle.context();
        assertEquals(1, count(context, "灵活就业补贴办事指南"));
        assertTrue(context.contains("[E1] 时效标注（截至 2026-12-16） 已施行（依据：实施日期 2026-01-01）；地区 通州区；实施日期 2026-01-01"),
                "片段差异元数据必须逐段保留");
        assertTrue(context.contains("[E2] 时效标注（截至 2026-12-16） 已施行（依据：实施日期 2026-03-01）；地区 海淀区；实施日期 2026-03-01"),
                "片段差异元数据必须逐段保留");
        assertEquals("通州区", bundle.evidence().get(0).region());
        assertEquals("海淀区", bundle.evidence().get(1).region());
    }

    private static int count(String text, String needle) {
        int count = 0;
        for (int index = text.indexOf(needle); index >= 0; index = text.indexOf(needle, index + needle.length())) {
            count++;
        }
        return count;
    }

    @Test void lowRelevanceHugeAttachmentIsNotExpandedInPromptButEvidenceStaysComplete() {
        String hugeTable = "| 序号 | 职权编码 | 违法行为目录 | 法律依据 | 裁量基准 |\n".repeat(4000);
        Document relevant = new Document("申请人需提交本人身份证、户口本、银行卡原件。", Map.of(
                "title", "海淀区鼓励登记失业人员灵活就业社会保险补贴办法",
                "location", "html > p:nth-child(16)", "validity_status", "VALID",
                "source_url", "https://www.beijing.gov.cn/a"));
        Document unrelatedAttachment = new Document(hugeTable, Map.of(
                "title", "北京市人力资源和社会保障局关于修订印发《北京市人力资源社会保障行政处罚裁量基准表》的通知 附件：裁量基准表",
                "location", "mineru:p1；table", "validity_status", "VALID",
                "source_url", "https://www.beijing.gov.cn/b"));
        String question = "海淀区灵活就业社保补贴，线下办理要带什么材料？";
        VectorStore store = mock(VectorStore.class);
        QueryRewriter rewriter = mock(QueryRewriter.class);
        when(rewriter.doQueryRewrite(any())).thenReturn(question);
        when(store.similaritySearch(any(SearchRequest.class))).thenReturn(List.of(relevant, unrelatedAttachment));
        var bundle = new PolicyEvidenceService(store, rewriter, 5, 0.6).retrieve(question, DAY);

        assertEquals(2, bundle.evidence().size(), "证据池不因 prompt 相关度筛选而丢证据");
        String context = bundle.context();
        assertTrue(context.contains("申请人需提交本人身份证、户口本、银行卡原件"), "高相关证据应完整展开");
        assertTrue(context.contains("相关度较低"), "低相关证据应显式标记未展开");
        assertTrue(context.contains("裁量基准表"), "低相关证据仍保留编号/标题条目");
        assertFalse(context.contains(hugeTable), "超长无关附件不应整段进入 prompt");
        assertTrue(context.length() < hugeTable.length(), "prompt 上下文应显著缩短");
        assertEquals(hugeTable, bundle.evidence().get(1).text(), "Evidence 原文必须保持完整");
    }
}
