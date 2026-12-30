package io.github.heartfire.policytong.policy.retrieval;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class EvidenceRelevanceTest {
    private static PolicyEvidenceService.Evidence evidence(String id, String title, String text, String url, String location) {
        return new PolicyEvidenceService.Evidence(id, "doc-" + id, title, url, location, text,
                "chunk-" + id, null, null, null, null, "",
                "", "", "海淀区", "", "", "", "", "", "VALID", "", "UNKNOWN", "");
    }

    @Test void materialsQuestionPrefersMaterialClauseOverUnrelatedClause() {
        String question = "海淀区灵活就业社保补贴，线下办理要带什么材料？";
        var materials = evidence("E1", "海淀区鼓励登记失业人员灵活就业社会保险补贴办法",
                "申请人到户籍地街道便民服务中心提交本人身份证、户口本、银行卡原件。", "https://www.beijing.gov.cn/a", "html > p");
        var conditions = evidence("E2", "海淀区鼓励登记失业人员灵活就业社会保险补贴办法",
                "补贴期限累计最长不超过2年，享受期已满的停止享受。", "https://www.beijing.gov.cn/a", "html > p");
        assertTrue(EvidenceRelevance.score(question, materials) > EvidenceRelevance.score(question, conditions));
    }

    @Test void unrelatedHugeAttachmentTableIsDowngraded() {
        String question = "海淀区按照旧办法享受期未满的人员，过渡享受期满后，还能重新申请新办法的补贴吗？";
        var policy = evidence("E1", "北京市海淀区人力资源和社会保障局关于印发《海淀区鼓励登记失业人员灵活就业社会保险补贴办法》的通知",
                "第十三条 本办法自发布之日起执行，原《海淀区农业户籍及农转非劳动力灵活就业社会保险补贴办法》同时废止；按照原政策享受期未满的人员，享受至期满。",
                "https://www.beijing.gov.cn/a", "html > p");
        String table = "| 序号 | 职权编码 | 违法行为目录 | 法律依据 | 裁量基准 |\n".repeat(3000);
        var hugeAttachment = evidence("E2", "北京市人力资源和社会保障局关于修订印发《北京市人力资源社会保障行政处罚裁量基准表》的通知 附件：裁量基准表",
                table, "https://www.beijing.gov.cn/b", "mineru:p1；table");
        int policyScore = EvidenceRelevance.score(question, policy);
        int attachmentScore = EvidenceRelevance.score(question, hugeAttachment);
        assertTrue(policyScore > attachmentScore, "未过相关政策片段应高于无关超长附件");
        int threshold = EvidenceRelevance.selectionThreshold(Math.max(policyScore, attachmentScore));
        assertTrue(policyScore >= threshold);
        assertTrue(attachmentScore < threshold, "无关超长附件不应当选进入 prompt 展开");
    }

    @Test void quotedDocumentTitleGetsStrongBoost() {
        String question = "《海淀区鼓励登记失业人员灵活就业社会保险补贴办法》怎么申请？";
        var quoted = evidence("E1", "海淀区鼓励登记失业人员灵活就业社会保险补贴办法", "申请流程如下。",
                "https://www.beijing.gov.cn/a", "html");
        var other = evidence("E2", "北京市水务局关于城镇污水排入排水管网许可办理有关工作的通知", "申请流程如下。",
                "https://www.beijing.gov.cn/b", "html");
        assertTrue(EvidenceRelevance.score(question, quoted) > EvidenceRelevance.score(question, other));
    }

    @Test void weakQuestionSignalDoesNotFilterEverything() {
        assertEquals(0, EvidenceRelevance.selectionThreshold(0));
        assertEquals(0, EvidenceRelevance.selectionThreshold(2));
        assertTrue(EvidenceRelevance.selectionThreshold(40) >= EvidenceRelevance.MIN_SCORE);
    }
}
