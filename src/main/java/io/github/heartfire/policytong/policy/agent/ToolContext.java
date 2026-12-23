package io.github.heartfire.policytong.policy.agent;

import io.github.heartfire.policytong.policy.kb.KbScope;
import io.github.heartfire.policytong.policy.retrieval.PolicyQuestionScope;
import org.springframework.ai.document.Document;

import java.time.LocalDate;
import java.util.Set;

/** 单次深度思考运行的上下文；知识库范围与基准日由服务端传入，不信任模型参数。 */
public record ToolContext(KbScope kbScope, LocalDate asOf, String question, String requestedRegion,
                          PolicyQuestionScope policyScope, Set<String> coveredRegions) {
    public ToolContext(KbScope kbScope, LocalDate asOf, String question, String requestedRegion) {
        this(kbScope, asOf, question, requestedRegion, null, Set.of());
    }

    public ToolContext(KbScope kbScope, LocalDate asOf, String question, String requestedRegion,
                       PolicyQuestionScope policyScope) {
        this(kbScope, asOf, question, requestedRegion, policyScope, Set.of());
    }

    public ToolContext {
        coveredRegions = coveredRegions == null ? Set.of() : Set.copyOf(coveredRegions);
    }

    public boolean accepts(Document document) {
        return policyScope == null || policyScope.accepts(document, question, coveredRegions);
    }
}
