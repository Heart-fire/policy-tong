package io.github.heartfire.policytong.policy.agent;

import org.springframework.ai.document.Document;

import java.util.List;

/** 深度思考的证据缺口策略：由业务侧定义本轮问题还有哪些缺口、已有证据填补了多少。 */
public interface EvidenceGapPolicy {
    /** 问题涉及、会影响结论的证据缺口数量；为 0 时表示不启用按缺口提前停止。 */
    int gapCount();

    /** 当前证据池已覆盖的缺口数量。 */
    int coveredGaps(List<Document> documents);

    default boolean complete(List<Document> documents) {
        int total = gapCount();
        return total > 0 && coveredGaps(documents) >= total;
    }
}
