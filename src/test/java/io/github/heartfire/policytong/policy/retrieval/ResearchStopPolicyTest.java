package io.github.heartfire.policytong.policy.retrieval;

import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ResearchStopPolicyTest {
    private static Document kb(String id, String region, String title, String text) {
        return Document.builder().id(id).text(text)
                .metadata(Map.of("title", title, "region", region, "document_id", "doc-" + id)).build();
    }

    private static Document web(String id, String url, String title, String text) {
        return Document.builder().id(id).text(text)
                .metadata(Map.of("title", title, "source_url", url, "document_kind", "web", "source_kind", "WEB")).build();
    }

    @Test void haidianMaterialsAndLocationCoveredBySameOfficialDocument() {
        String question = "深度分析：海淀区灵活就业社保补贴线下办理材料和办理地点是什么？";
        var policy = new ResearchStopPolicy(question, "海淀区");
        assertEquals(2, policy.gapCount());
        Document method = kb("c1", "海淀区", "海淀区鼓励登记失业人员灵活就业社会保险补贴办法",
                "第五条 申请时需提交本人身份证、户口本、银行卡原件，到户籍地街道（镇）便民服务中心政务大厅办理。");
        assertEquals(2, policy.coveredGaps(List.of(method)));
        assertTrue(policy.complete(List.of(method)));
    }

    @Test void nonOfficialWebResultDoesNotTriggerEarlyStop() {
        String question = "杭州市西湖区灵活就业社保补贴需要什么材料？线下在哪里办理？";
        var policy = new ResearchStopPolicy(question, "西湖区");
        assertTrue(policy.gapCount() >= 2);
        Document unofficial = web("w1", "https://example.com/hz", "杭州灵活就业社保补贴材料",
                "申请材料：身份证、户口本、银行卡；办理地点：街道便民服务中心。");
        assertFalse(policy.complete(List.of(unofficial)));
        Document official = web("w2", "https://rsj.hangzhou.gov.cn/a", "杭州市西湖区灵活就业社保补贴办理指南",
                "申请材料：身份证、户口本、银行卡原件；线下受理地点：户籍地街道便民服务中心。");
        assertTrue(policy.complete(List.of(official)));
    }

    @Test void crossProvinceOfficialDocumentDoesNotCoverHangzhouGaps() {
        String question = "深度分析：杭州市西湖区灵活就业社保补贴需要什么材料？";
        var policy = new ResearchStopPolicy(question, "西湖区");
        Document beijing = web("w3", "https://www.beijing.gov.cn/a", "北京市就业援助通知",
                "申请材料：身份证、户口本、银行卡原件；办理地点：街道便民服务中心。");
        assertEquals(0, policy.coveredGaps(List.of(beijing)));
    }

    @Test void otherRegionDocumentIsIgnoredForGapCoverage() {
        String question = "海淀区灵活就业社保补贴需要什么材料？";
        var policy = new ResearchStopPolicy(question, "海淀区");
        Document other = kb("c1", "朝阳区", "朝阳区灵活就业社会保险补贴办法",
                "申请材料包括身份证、户口本、银行卡原件。");
        assertEquals(0, policy.coveredGaps(List.of(other)));
        assertFalse(policy.complete(List.of(other)));
    }

    @Test void eligibilityQuestionCountsEligibilityMaterialsAndLocation() {
        String question = "深度分析我的海淀区灵活就业社保补贴申请资格与材料：已登记失业并办理灵活就业登记。初步符合吗？线下要带哪些材料？";
        var policy = new ResearchStopPolicy(question, "海淀区");
        assertTrue(policy.aspects().contains(ResearchStopPolicy.Aspect.ELIGIBILITY));
        assertTrue(policy.aspects().contains(ResearchStopPolicy.Aspect.MATERIALS));
        assertTrue(policy.aspects().contains(ResearchStopPolicy.Aspect.LOCATION));
        assertFalse(policy.aspects().contains(ResearchStopPolicy.Aspect.VALIDITY));
    }

    @Test void unrelatedQuestionHasNoGapsAndNeverEarlyStops() {
        var policy = new ResearchStopPolicy("帮我看看这个", null);
        assertEquals(0, policy.gapCount());
        assertFalse(policy.complete(List.of(kb("c1", "", "某政策", "材料包括身份证，办理地点在便民服务中心。"))));
    }
}
