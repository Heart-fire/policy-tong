package io.github.heartfire.policytong.policy.retrieval;

import io.github.heartfire.policytong.policy.kb.KbScope;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;

import java.util.List;

/** 支持语义与关键词联合检索的证据库；检索范围由上游授权后显式传入。 */
public interface PolicyHybridRetriever {
    List<Document> hybridSearch(String originalQuestion, SearchRequest request);

    List<Document> hybridSearch(String originalQuestion, SearchRequest request, KbScope scope);
}
