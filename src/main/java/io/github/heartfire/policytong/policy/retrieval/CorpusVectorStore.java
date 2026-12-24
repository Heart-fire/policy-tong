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

    private static final java.util.concurrent.ExecutorService CHANNEL_EXECUTOR =
            java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
    private static final java.util.concurrent.ExecutorService EMBEDDING_EXECUTOR =
            java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();

    /** 为 Embedding 调用增加独立上限，避免一次向量请求耗尽整个检索工具的时间预算。 */
    public static Function<String, float[]> timedEncoder(Function<String, float[]> encoder, long timeoutMs) {
        if (timeoutMs <= 0) return encoder;
        return query -> {
            var future = EMBEDDING_EXECUTOR.submit(() -> encoder.apply(query));
            try {
                return future.get(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (java.util.concurrent.TimeoutException e) {
                future.cancel(true);
                throw new IllegalStateException("向量服务调用超时（" + timeoutMs + "ms）");
            } catch (java.util.concurrent.ExecutionException e) {
                Throwable cause = e.getCause();
                if (cause instanceof RuntimeException runtime) throw runtime;
                throw new IllegalStateException(cause == null ? "向量服务调用失败" : cause.getMessage(), cause);
            } catch (InterruptedException e) {
                future.cancel(true);
                Thread.currentThread().interrupt();
                throw new IllegalStateException("向量服务调用已取消", e);
            }
        };
    }

    private record Channel(List<Document> documents, long elapsedMs) {}

    private static Channel timed(java.util.function.Supplier<List<Document>> supplier) {
        long started = System.nanoTime();
        List<Document> documents = supplier.get();
        return new Channel(documents, (System.nanoTime() - started) / 1_000_000);
    }

    private static void validateRequest(SearchRequest request) {
        if (request.hasFilterExpression()) throw new IllegalArgumentException("地域与时效过滤尚未实现，不能忽略传入条件");
        if (request.getQuery() == null || request.getQuery().isBlank() || request.getTopK() < 1 || request.getTopK() > 20)
            throw new IllegalArgumentException("查询内容不能为空，数量为1至20");
    }

    @Override public List<Document> similaritySearch(SearchRequest request) {
        return similaritySearch(request, KbScope.defaultPolicy());
    }

    private List<Document> similaritySearch(SearchRequest request, KbScope scope) {
        validateRequest(request);
        try { return repository.search(profile, encoder.apply(request.getQuery()), request.getTopK(),
                request.getSimilarityThreshold(), scope); }
        catch (SQLException e) { throw databaseFailure("持久证据库查询失败", e); }
    }

    @Override public List<Document> hybridSearch(String originalQuestion, SearchRequest request) {
        return hybridSearch(originalQuestion, request, KbScope.defaultPolicy());
    }

    @Override public List<Document> hybridSearch(String originalQuestion, SearchRequest request, KbScope scope) {
        return hybridSearchDetailed(originalQuestion, request, scope).documents();
    }

    @Override public HybridResult hybridSearchDetailed(String originalQuestion, SearchRequest request, KbScope scope) {
        return hybridSearchDetailed(originalQuestion, originalQuestion, request, scope);
    }

    @Override public HybridResult hybridSearchDetailed(String originalQuestion, String keywordQuestion,
                                                       SearchRequest request, KbScope scope) {
        if (scope == null) throw new IllegalArgumentException("知识库范围不能为空");
        validateRequest(request);
        var diagnostics = new java.util.LinkedHashMap<String, Object>();
        KeywordQuery keywordQuery = keywords(keywordQuestion);
        boolean withOriginal = originalQuestion != null && !originalQuestion.isBlank()
                && (request.getQuery() == null || !request.getQuery().strip().equals(originalQuestion.strip()));
        long hybridStarted = System.nanoTime();
        // 改写向量、原问题向量、关键词三路召回彼此独立，并行执行后按 RRF 融合。
        var semanticFuture = java.util.concurrent.CompletableFuture.supplyAsync(
                () -> timed(() -> similaritySearch(request, scope)), CHANNEL_EXECUTOR);
        var originalFuture = java.util.concurrent.CompletableFuture.supplyAsync(
                () -> withOriginal ? timed(() -> {
                    try {
                        return repository.search(profile, encoder.apply(originalQuestion),
                                request.getTopK(), request.getSimilarityThreshold(), scope);
                    } catch (SQLException e) {
                        throw databaseFailure("持久证据库查询失败", e);
                    }
                }) : new Channel(List.of(), 0L), CHANNEL_EXECUTOR);
        var keywordFuture = java.util.concurrent.CompletableFuture.supplyAsync(
                () -> timed(() -> {
                    try {
                        return repository.searchKeywords(profile, keywordQuery.all(), keywordQuery.candidates(),
                                Math.max(request.getTopK(), 20), scope);
                    } catch (SQLException e) {
                        throw databaseFailure("政策混合检索失败", e);
                    }
                }), CHANNEL_EXECUTOR);
        Channel semantic;
        Channel originalSemantic;
        Channel keyword;
        try {
            java.util.concurrent.CompletableFuture.allOf(semanticFuture, originalFuture, keywordFuture).join();
            semantic = semanticFuture.join();
            originalSemantic = originalFuture.join();
            keyword = keywordFuture.join();
        } catch (java.util.concurrent.CompletionException e) {
            // CompletableFuture.cancel 不会中断底层线程；查询由 JDBC 查询超时自行收尾。
            semanticFuture.cancel(false); originalFuture.cancel(false); keywordFuture.cancel(false);
            Throwable cause = e.getCause() == null ? e : e.getCause();
            if (cause instanceof IllegalStateException state && state.getMessage() != null
                    && state.getMessage().startsWith("持久证据库查询失败")) throw state;
            throw new IllegalStateException("政策混合检索失败", cause);
        }
        try {
            var merged = new java.util.LinkedHashMap<String, Document>();
            var scores = new java.util.HashMap<String, Double>();
            for (List<Document> channel : List.of(semantic.documents(), originalSemantic.documents(), keyword.documents())) {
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
            long hybridMs = (System.nanoTime() - hybridStarted) / 1_000_000;
            long tExpand = System.nanoTime();
            // 条件、材料等条款可能跨段，保留各段原始片段编号；文号/印发等文件级信息在版头版记，补充命中版本的边界片段。
            // 资金/补贴/条件等问题补充命中条款的相邻条款，避免相邻的金额标准段落漏召回。
            List<Document> expanded = repository.expandSections(profile, ranked, 60,
                    asksDocumentBoundary(keywordQuestion), asksNeighborClauses(keywordQuestion));
            long expandMs = (System.nanoTime() - tExpand) / 1_000_000;
            diagnostics.put("scopeKbCount", scope.kbIds().size());
            diagnostics.put("hybridMs", hybridMs);
            diagnostics.put("vectorMs", semantic.elapsedMs());
            diagnostics.put("vectorCount", semantic.documents().size());
            diagnostics.put("originalVectorCount", originalSemantic.documents().size());
            diagnostics.put("originalVectorMs", originalSemantic.elapsedMs());
            diagnostics.put("keywordMs", keyword.elapsedMs());
            diagnostics.put("keywordCount", keyword.documents().size());
            diagnostics.put("mergedCount", merged.size());
            diagnostics.put("rankedCount", ranked.size());
            diagnostics.put("expandMs", expandMs);
            diagnostics.put("expandedCount", expanded.size());
            diagnostics.put("boundaryRequested", asksDocumentBoundary(keywordQuestion));
            diagnostics.put("neighborRequested", asksNeighborClauses(keywordQuestion));
            diagnostics.put("rerank", "disabled");
            return new HybridResult(expanded, diagnostics);
        } catch (SQLException e) {
            throw databaseFailure("政策混合检索失败", e);
        }
    }

    private static final java.util.regex.Pattern DOCUMENT_BOUNDARY_INTENT =
            java.util.regex.Pattern.compile("(?s).*(发文字号|文号|文件号|印发|版记|落款|发文机关|施行|实施|生效|废止|失效|有效期|时效|还有效).*");

    private static IllegalStateException databaseFailure(String message, SQLException e) {
        boolean timeout = e instanceof java.sql.SQLTimeoutException
                || "57014".equals(e.getSQLState())
                || (e.getMessage() != null && e.getMessage().toLowerCase(java.util.Locale.ROOT)
                        .contains("canceling statement due to user request"));
        return new IllegalStateException(timeout ? message + "（SQL 超时）" : message, e);
    }

    private static boolean asksDocumentBoundary(String question) {
        return question != null && DOCUMENT_BOUNDARY_INTENT.matcher(question).matches();
    }

    private static final java.util.regex.Pattern NEIGHBOR_CLAUSE_INTENT = java.util.regex.Pattern.compile(
            "(?s).*(资助|补贴|奖励|金额|标准|经费|每月|一次性|期限|材料|条件|待遇|扶持|费用|多少钱|多少).*");

    private static boolean asksNeighborClauses(String question) {
        return question != null && NEIGHBOR_CLAUSE_INTENT.matcher(question).matches();
    }

    private record KeywordQuery(String[] all, String[] candidates) {}

    private static final java.util.regex.Pattern QUESTION_FILLER = java.util.regex.Pattern.compile(
            "请问|麻烦|帮我|我想|想知道|了解一下|有哪些|是什么|什么是|什么叫|怎么样|怎么|怎样|如何|哪些|哪个|哪里|多少|多久|是否|能否|可以|需要|应该|一下|具体|分别|告诉|以及|或者|还是|关于|有关|的|吗|呢|吧");
    private static final java.util.regex.Pattern REGION_TERM = java.util.regex.Pattern.compile(
            "^\\p{IsHan}{2,4}(省|市|自治区|区|县|旗|镇|街道)$");
    /** 高频泛词保留为打分项，但不作为候选召回的 LIKE 条件，避免候选集膨胀退化为全表扫描。 */
    private static final java.util.Set<String> GENERIC_TERMS = java.util.Set.of(
            "规定", "按照", "应当", "可以", "根据", "有关", "进行", "本办法", "通知", "公告", "关于", "以及", "或者",
            "其他", "相关", "并且", "通过", "以上", "以下", "其中", "对于", "由于", "如果", "但是", "需要", "提供",
            "实施", "执行", "符合", "管理", "办法", "政策", "申请", "办理", "材料", "条件", "标准", "服务", "对象",
            "范围", "时间", "方式", "程序", "要求", "情况", "单位", "个人", "企业", "人员");

    /**
     * 关键词提取：中文按 3/4 字连续片段作为候选召回词（命中 pg_trgm GIN 索引），
     * 2 字词、泛词与行政区划词只参与候选打分，不再拼成 OR LIKE 触发全表扫描。
     */
    private static KeywordQuery keywords(String question) {
        var all = new java.util.LinkedHashSet<String>();
        var candidates = new java.util.LinkedHashSet<String>();
        String text = question == null ? "" : question;
        var numbers = java.util.regex.Pattern.compile("[A-Za-z0-9]{2,}").matcher(text);
        while (numbers.find() && all.size() < 96) {
            String token = numbers.group().toLowerCase(java.util.Locale.ROOT);
            all.add(token);
            if (token.length() >= 3 && candidates.size() < 48) candidates.add(token);
        }
        if (text.matches("(?s).*(旧|原政策|原办法|届满|续领|领过).*"))
            addTerms(all, candidates, List.of("废止", "享受期", "过渡"));
        if (text.matches("(?s).*(能申请|能领|符合|资格|条件).*"))
            addTerms(all, candidates, List.of("适用", "对象", "条件", "户籍"));
        if (text.matches("(?s).*(材料|携带|带什么).*")) addTerms(all, candidates, List.of("提交", "原件"));
        String cleaned = QUESTION_FILLER.matcher(text).replaceAll(" ");
        var chinese = java.util.regex.Pattern.compile("\\p{IsHan}{2,}").matcher(cleaned);
        while (chinese.find() && all.size() < 96) {
            String word = chinese.group();
            if (word.length() == 2) {
                all.add(word);
                continue;
            }
            if (word.length() <= 8) addTerm(all, candidates, word);
            for (int size : new int[]{3, 4}) {
                for (int offset = 0; offset + size <= word.length() && all.size() < 96; offset++) {
                    addTerm(all, candidates, word.substring(offset, offset + size));
                }
            }
        }
        if (candidates.isEmpty()) {
            // 纯短词查询（如“社保”“落户”）没有 3 字片段可用，退回短词召回保证功能可用。
            for (String term : all) if (candidates.size() < 8) candidates.add(term);
        }
        return new KeywordQuery(all.toArray(String[]::new), candidates.toArray(String[]::new));
    }

    private static void addTerms(java.util.Set<String> all, java.util.Set<String> candidates, List<String> values) {
        for (String value : values) addTerm(all, candidates, value);
    }

    private static void addTerm(java.util.Set<String> all, java.util.Set<String> candidates, String value) {
        String term = value.trim().toLowerCase(java.util.Locale.ROOT);
        if (term.isEmpty() || !all.add(term)) return;
        if (candidates.size() >= 48) return;
        if (term.length() >= 3 && !GENERIC_TERMS.contains(term) && !REGION_TERM.matcher(term).matches()) {
            candidates.add(term);
        }
    }

    @Override public void add(List<Document> documents) { throw new UnsupportedOperationException("请通过采集入库流程写入，避免丢失来源与版本"); }
    @Override public void delete(List<String> ids) { throw new UnsupportedOperationException("删除需走版本撤回流程"); }
    @Override public void delete(Filter.Expression filter) { throw new UnsupportedOperationException("删除需走版本撤回流程"); }
}
