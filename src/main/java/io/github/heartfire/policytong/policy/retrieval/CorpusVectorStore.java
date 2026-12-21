package io.github.heartfire.policytong.policy.retrieval;

import io.github.heartfire.policytong.policy.document.PolicyCorpusRepository;
import io.github.heartfire.policytong.policy.kb.KbScope;
import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.filter.Filter;

import java.sql.SQLException;
import java.util.List;
import java.util.function.Function;

/** 问答只读已完整发布的同空间向量。 */
public final class CorpusVectorStore implements VectorStore, PolicyHybridRetriever {
    private final PolicyCorpusRepository repository;
    private final PolicyCorpusRepository.Profile profile;
    private final Function<String, float[]> encoder;

    public CorpusVectorStore(PolicyCorpusRepository repository, PolicyCorpusRepository.Profile profile, Function<String, float[]> encoder) {
        this.repository = repository; this.profile = profile; this.encoder = encoder;
    }

    @Override public List<Document> similaritySearch(SearchRequest request) {
        return similaritySearch(request, KbScope.defaultPolicy());
    }

    private List<Document> similaritySearch(SearchRequest request, KbScope scope) {
        if (request.hasFilterExpression()) throw new IllegalArgumentException("地域与时效过滤尚未实现，不能忽略传入条件");
        if (request.getQuery() == null || request.getQuery().isBlank() || request.getTopK() < 1 || request.getTopK() > 20)
            throw new IllegalArgumentException("查询内容不能为空，数量为1至20");
        try { return repository.search(profile, encoder.apply(request.getQuery()), request.getTopK(),
                request.getSimilarityThreshold(), scope); }
        catch (SQLException e) { throw new IllegalStateException("持久证据库查询失败", e); }
    }

    @Override public List<Document> hybridSearch(String originalQuestion, SearchRequest request) {
        return hybridSearch(originalQuestion, request, KbScope.defaultPolicy());
    }

    @Override public List<Document> hybridSearch(String originalQuestion, SearchRequest request, KbScope scope) {
        return hybridSearchDetailed(originalQuestion, request, scope).documents();
    }

    @Override public HybridResult hybridSearchDetailed(String originalQuestion, SearchRequest request, KbScope scope) {
        if (scope == null) throw new IllegalArgumentException("知识库范围不能为空");
        var diagnostics = new java.util.LinkedHashMap<String, Object>();
        long t0 = System.nanoTime();
        List<Document> semantic = similaritySearch(request, scope);
        long vectorMs = (System.nanoTime() - t0) / 1_000_000;
        try {
            // 查询改写可能波动：同时保留原始问题的语义召回，避免改写差异导致关键条款时有时无。
            long tOriginal = System.nanoTime();
            List<Document> originalSemantic = List.of();
            if (originalQuestion != null && !originalQuestion.isBlank()
                    && (request.getQuery() == null || !request.getQuery().strip().equals(originalQuestion.strip()))) {
                originalSemantic = repository.search(profile, encoder.apply(originalQuestion),
                        request.getTopK(), request.getSimilarityThreshold(), scope);
            }
            long originalVectorMs = (System.nanoTime() - tOriginal) / 1_000_000;
            long tKeyword = System.nanoTime();
            List<Document> keyword = repository.searchKeywords(profile, keywords(originalQuestion),
                    Math.max(request.getTopK(), 20), scope);
            long keywordMs = (System.nanoTime() - tKeyword) / 1_000_000;
            var merged = new java.util.LinkedHashMap<String, Document>();
            var scores = new java.util.HashMap<String, Double>();
            for (List<Document> channel : List.of(semantic, originalSemantic, keyword)) {
                for (int rank = 0; rank < channel.size(); rank++) {
                    Document document = channel.get(rank);
                    merged.putIfAbsent(document.getId(), document);
                    scores.merge(document.getId(), 1.0 / (60 + rank + 1), Double::sum);
                }
            }
            List<Document> ranked = merged.values().stream()
                    .sorted(java.util.Comparator.<Document>comparingDouble(document -> scores.get(document.getId())).reversed()
                            .thenComparing(Document::getId))
                    .limit(request.getTopK()).toList();
            long tExpand = System.nanoTime();
            // 条件、材料等条款可能跨段，保留各段原始片段编号；文号/印发等文件级信息在版头版记，补充命中版本的边界片段。
            // 资金/补贴/条件等问题补充命中条款的相邻条款，避免相邻的金额标准段落漏召回。
            List<Document> expanded = repository.expandSections(profile, ranked, 60,
                    asksDocumentBoundary(originalQuestion), asksNeighborClauses(originalQuestion));
            long expandMs = (System.nanoTime() - tExpand) / 1_000_000;
            diagnostics.put("scopeKbCount", scope.kbIds().size());
            diagnostics.put("vectorMs", vectorMs);
            diagnostics.put("vectorCount", semantic.size());
            diagnostics.put("originalVectorCount", originalSemantic.size());
            diagnostics.put("originalVectorMs", originalVectorMs);
            diagnostics.put("keywordMs", keywordMs);
            diagnostics.put("keywordCount", keyword.size());
            diagnostics.put("mergedCount", merged.size());
            diagnostics.put("rankedCount", ranked.size());
            diagnostics.put("expandMs", expandMs);
            diagnostics.put("expandedCount", expanded.size());
            diagnostics.put("boundaryRequested", asksDocumentBoundary(originalQuestion));
            diagnostics.put("neighborRequested", asksNeighborClauses(originalQuestion));
            diagnostics.put("rerank", "disabled");
            return new HybridResult(expanded, diagnostics);
        } catch (SQLException e) {
            throw new IllegalStateException("政策混合检索失败", e);
        }
    }

    private static final java.util.regex.Pattern DOCUMENT_BOUNDARY_INTENT =
            java.util.regex.Pattern.compile("(?s).*(发文字号|文号|文件号|印发|版记|落款|发文机关|施行|实施|生效|废止|失效|有效期|时效|还有效).*");

    private static boolean asksDocumentBoundary(String question) {
        return question != null && DOCUMENT_BOUNDARY_INTENT.matcher(question).matches();
    }

    private static final java.util.regex.Pattern NEIGHBOR_CLAUSE_INTENT = java.util.regex.Pattern.compile(
            "(?s).*(资助|补贴|奖励|金额|标准|经费|每月|一次性|期限|材料|条件|待遇|扶持|费用|多少钱|多少).*");

    private static boolean asksNeighborClauses(String question) {
        return question != null && NEIGHBOR_CLAUSE_INTENT.matcher(question).matches();
    }

    private static String[] keywords(String question) {
        var terms = new java.util.LinkedHashSet<String>();
        String text = question == null ? "" : question;
        var numbers = java.util.regex.Pattern.compile("[A-Za-z0-9]{2,}").matcher(text);
        while (numbers.find() && terms.size() < 20) terms.add(numbers.group());
        if (text.matches("(?s).*(旧|原政策|原办法|届满|续领|领过).*"))
            terms.addAll(List.of("废止", "享受期", "过渡"));
        if (text.matches("(?s).*(能申请|能领|符合|资格|条件).*"))
            terms.addAll(List.of("适用", "对象", "条件", "户籍"));
        if (text.matches("(?s).*(材料|携带|带什么).*")) terms.addAll(List.of("提交", "原件"));
        var chinese = java.util.regex.Pattern.compile("[\\p{IsHan}]{2,}").matcher(text);
        var ignored = java.util.Set.of("请问", "什么", "哪些", "我的", "这个", "现在", "可以", "需要", "已经", "是否", "一下",
                "怎么", "如何", "多久", "哪个", "哪里", "能否", "分别", "具体", "告诉");
        while (chinese.find() && terms.size() < 96) {
            String word = chinese.group();
            if (word.length() <= 8 && !ignored.contains(word)) terms.add(word);
            for (int offset = 0; offset < word.length() - 1 && terms.size() < 96; offset++) {
                String pair = word.substring(offset, offset + 2);
                if (!ignored.contains(pair)) terms.add(pair);
            }
        }
        return terms.toArray(String[]::new);
    }

    @Override public void add(List<Document> documents) { throw new UnsupportedOperationException("请通过采集入库流程写入，避免丢失来源与版本"); }
    @Override public void delete(List<String> ids) { throw new UnsupportedOperationException("删除需走版本撤回流程"); }
    @Override public void delete(Filter.Expression filter) { throw new UnsupportedOperationException("删除需走版本撤回流程"); }
}
