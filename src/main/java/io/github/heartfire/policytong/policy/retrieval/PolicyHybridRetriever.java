package io.github.heartfire.policytong.policy.retrieval;

import io.github.heartfire.policytong.policy.kb.KbScope;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;

import java.util.List;
import java.util.Map;

/** 支持语义与关键词联合检索的证据库；检索范围由上游授权后显式传入。 */
public interface PolicyHybridRetriever {
    List<Document> hybridSearch(String originalQuestion, SearchRequest request);

    List<Document> hybridSearch(String originalQuestion, SearchRequest request, KbScope scope);

    record HybridResult(List<Document> documents, Map<String, Object> diagnostics) { }

    /** 带检索诊断的混合检索；默认实现不返回额外诊断。 */
    default HybridResult hybridSearchDetailed(String originalQuestion, SearchRequest request, KbScope scope) {
        return new HybridResult(hybridSearch(originalQuestion, request, scope), Map.of());
    }

    default HybridResult hybridSearchDetailed(String originalQuestion, String keywordQuestion,
                                              SearchRequest request, KbScope scope) {
        return hybridSearchDetailed(keywordQuestion, request, scope);
    }
}
