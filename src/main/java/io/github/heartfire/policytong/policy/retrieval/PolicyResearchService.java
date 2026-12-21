package io.github.heartfire.policytong.policy.retrieval;

import com.fasterxml.jackson.core.JsonProcessingException;
import io.github.heartfire.policytong.policy.document.CorpusFiles;
import io.github.heartfire.policytong.policy.kb.KbScope;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.document.Document;
import reactor.core.publisher.Flux;
import reactor.core.publisher.FluxSink;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CancellationException;
import java.util.stream.Collectors;

/** 在已发布知识库内按证据缺口补查，最后统一整理引用。 */
public final class PolicyResearchService {
    private static final int MAX_ROUNDS = 3;
    private static final int MAX_QUERY_LENGTH = 200;

    public sealed interface Update permits Step, Result { }
    public record Step(String stage, int round, int evidenceCount, List<String> addedChunkIds,
                       String query, String outcome) implements Update { }
    public record Result(PolicyEvidenceService.Bundle bundle) implements Update { }

    private record Decision(boolean search, String query) { }

    private final PolicyEvidenceService evidenceService;
    private final String planningSkill;

    public PolicyResearchService(PolicyEvidenceService evidenceService, String planningSkill) {
        this.evidenceService = evidenceService;
        this.planningSkill = planningSkill;
    }

    public Flux<Update> investigate(String question, String currentQuestion, LocalDate asOf,
                                    ChatModel model, ChatOptions options) {
        return investigate(question, currentQuestion, asOf, model, options, KbScope.defaultPolicy());
    }

    public Flux<Update> investigate(String question, String currentQuestion, LocalDate asOf,
                                    ChatModel model, ChatOptions options, KbScope scope) {
        if (scope == null) throw new IllegalArgumentException("知识库范围不能为空");
        return Flux.create(sink -> {
            int limit = evidenceService.searchLimit();
            String requestedDistrict = PolicyDistrictScope.singleRequestedDistrict(currentQuestion);
            checkActive(sink);
            sink.next(new Step("SEARCHING", 1, 0, List.of(), null, null));
            var initial = evidenceService.search(question, limit, scope);
            checkActive(sink);
            var documents = initial.documents();
            var bundle = evidenceService.assemble(initial.query(), question, asOf, documents, limit, requestedDistrict);
            var initialChunks = bundle.evidence().stream().map(PolicyEvidenceService.Evidence::chunkId).toList();
            sink.next(new Step("ROUND_RESULT", 1, initialChunks.size(), initialChunks, null, null));

            var attempted = new LinkedHashSet<String>();
            attempted.add(initial.query());
            int round = 1;
            int added = bundle.evidence().size();
            String outcome = "LIMIT_REACHED";
            while (round < MAX_ROUNDS) {
                checkActive(sink);
                var decision = decide(question, bundle, attempted, added, model, options);
                checkActive(sink);
                if (decision == null) {
                    outcome = "PLAN_UNAVAILABLE";
                    break;
                }
                if (!decision.search()) {
                    outcome = "REVIEW_COMPLETE";
                    break;
                }
                var nextQuery = decision.query();
                if (queryKey(question).equals(queryKey(nextQuery))
                        || attempted.stream().anyMatch(previous -> queryKey(previous).equals(queryKey(nextQuery)))) {
                    outcome = "REPEATED_QUERY";
                    break;
                }

                attempted.add(nextQuery);
                round++;
                sink.next(new Step("SEARCHING", round, bundle.evidence().size(), List.of(), nextQuery, null));
                List<Document> additional;
                try {
                    additional = evidenceService.searchDocuments(nextQuery, nextQuery, limit, scope);
                } catch (CancellationException e) {
                    throw e;
                } catch (RuntimeException e) {
                    checkActive(sink);
                    outcome = "SEARCH_FAILED";
                    break;
                }
                checkActive(sink);
                var merged = merge(additional, documents);
                var candidate = evidenceService.assemble(initial.query(), question, asOf, merged, limit, requestedDistrict);
                var existingChunks = bundle.evidence().stream().map(PolicyEvidenceService.Evidence::chunkId)
                        .collect(Collectors.toSet());
                var addedChunks = candidate.evidence().stream().map(PolicyEvidenceService.Evidence::chunkId)
                        .filter(chunkId -> !existingChunks.contains(chunkId)).toList();
                added = addedChunks.size();
                if (added > 0) {
                    documents = merged;
                    bundle = candidate;
                }
                sink.next(new Step("ROUND_RESULT", round, bundle.evidence().size(), addedChunks, null, null));
            }
            checkActive(sink);
            sink.next(new Step("FINISHED", round, bundle.evidence().size(), List.of(), null, outcome));
            sink.next(new Result(bundle));
            sink.complete();
        });
    }

    private Decision decide(String question, PolicyEvidenceService.Bundle bundle, LinkedHashSet<String> attempted,
                            int lastAdded, ChatModel model, ChatOptions options) {
        String prompt = "待核对的问题与会话信息：\n" + question
                + "\n\n已经使用的检索词：" + String.join("；", attempted)
                + "\n上一轮新增证据：" + lastAdded + " 条"
                + "\n\n" + bundle.context();
        try {
            var request = ChatClient.create(model).prompt().system(planningSkill).user(prompt);
            if (options != null) request = request.options(options);
            var response = request.call().content();
            if (response == null) return null;
            String json = response.strip();
            if (json.startsWith("```") && json.endsWith("```") && json.contains("\n")) {
                json = json.substring(json.indexOf('\n') + 1, json.length() - 3).strip();
            }
            var decision = CorpusFiles.JSON.readTree(json);
            if (decision == null || !decision.isObject()) return null;
            String action = decision.path("action").asText();
            if ("answer".equals(action)) return new Decision(false, null);
            if (!"search".equals(action) || !decision.path("query").isTextual()) return null;
            String query = decision.path("query").asText().replaceAll("\\s+", " ").strip();
            if (query.length() > MAX_QUERY_LENGTH || queryKey(query).isEmpty()) return null;
            return new Decision(true, query);
        } catch (CancellationException e) {
            throw e;
        } catch (JsonProcessingException | RuntimeException e) {
            return null;
        }
    }

    private static String queryKey(String query) {
        return query.toLowerCase(Locale.ROOT).replaceAll("[\\s\\p{P}\\u3000]+", "");
    }

    private static List<Document> merge(List<Document> additional, List<Document> existing) {
        var unique = new LinkedHashMap<String, Document>();
        // 补查命中优先进入证据预算，原有片段继续参与联合时效判断。
        additional.forEach(document -> unique.putIfAbsent(document.getId(), document));
        existing.forEach(document -> unique.putIfAbsent(document.getId(), document));
        return List.copyOf(unique.values());
    }

    private static void checkActive(FluxSink<?> sink) {
        if (sink.isCancelled() || Thread.currentThread().isInterrupted()) throw new CancellationException();
    }
}
