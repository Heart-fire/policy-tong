package io.github.heartfire.policytong.policy.retrieval;

import com.fasterxml.jackson.core.JsonProcessingException;
import io.github.heartfire.policytong.policy.agent.AgentStep;
import io.github.heartfire.policytong.policy.document.CorpusFiles;
import io.github.heartfire.policytong.policy.kb.KbScope;
import io.github.heartfire.policytong.prompt.PromptRegistry;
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

/** 受控 ReAct 循环（Reason → Act → Observe）：在已发布知识库内按证据缺口调用 search_knowledge 补查，最多 3 轮，最后统一整理引用。 */
public final class PolicyResearchService {
    private static final int MAX_ROUNDS = 3;
    private static final int MAX_QUERY_LENGTH = 200;

    public sealed interface Update permits Step, Result, Trace { }
    public record Step(String stage, int round, int evidenceCount, List<String> addedChunkIds,
                       String query, String outcome) implements Update { }
    public record Result(PolicyEvidenceService.Bundle bundle) implements Update { }
    public record Trace(AgentStep step) implements Update { }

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
            var sequence = new java.util.concurrent.atomic.AtomicInteger();
            int limit = evidenceService.searchLimit();
            String requestedDistrict = PolicyDistrictScope.singleRequestedDistrict(currentQuestion);
            checkActive(sink);
            sink.next(new Step("SEARCHING", 1, 0, List.of(), null, null));
            sink.next(new Trace(AgentStep.completed(sequence.incrementAndGet(), AgentStep.SKILL,
                    "beijing-policy-research-plan", "加载技能：深度研究规划", "ReAct Agent（深度思考）",
                    "按证据缺口在已授权知识库内补查，最多 3 轮", 0L)));
            long initialSearchStarted = System.nanoTime();
            AgentStep initialTool = AgentStep.running(sequence.incrementAndGet(), AgentStep.TOOL, "search_knowledge",
                    "开始调用工具：知识库检索", "query=" + question);
            sink.next(new Trace(initialTool));
            var initial = evidenceService.search(question, limit, scope);
            checkActive(sink);
            var documents = initial.documents();
            var bundle = evidenceService.assemble(initial.query(), question, asOf, documents, limit, requestedDistrict);
            var initialChunks = bundle.evidence().stream().map(PolicyEvidenceService.Evidence::chunkId).toList();
            sink.next(new Trace(initialTool.completed(
                    "召回 " + documents.size() + " 条，证据 " + initialChunks.size() + " 条",
                    elapsedMs(initialSearchStarted))));
            sink.next(new Step("ROUND_RESULT", 1, initialChunks.size(), initialChunks, null, null));

            var attempted = new LinkedHashSet<String>();
            attempted.add(initial.query());
            int round = 1;
            int added = bundle.evidence().size();
            String outcome = "LIMIT_REACHED";
            while (round < MAX_ROUNDS) {
                checkActive(sink);
                long planStarted = System.nanoTime();
                AgentStep planStep = AgentStep.running(sequence.incrementAndGet(), AgentStep.SKILL,
                        "beijing-policy-research-plan", "开始调用技能：证据缺口规划",
                        "已检索 " + attempted.size() + " 个检索词，当前证据 " + bundle.evidence().size() + " 条");
                sink.next(new Trace(planStep));
                var decision = decide(question, bundle, attempted, added, model, options);
                checkActive(sink);
                if (decision == null) {
                    sink.next(new Trace(planStep.completed("规划不可用，按现有证据整理", elapsedMs(planStarted))));
                    outcome = "PLAN_UNAVAILABLE";
                    break;
                }
                if (!decision.search()) {
                    sink.next(new Trace(planStep.completed("证据已足够，进入回答生成", elapsedMs(planStarted))));
                    outcome = "REVIEW_COMPLETE";
                    break;
                }
                var nextQuery = decision.query();
                if (queryKey(question).equals(queryKey(nextQuery))
                        || attempted.stream().anyMatch(previous -> queryKey(previous).equals(queryKey(nextQuery)))) {
                    sink.next(new Trace(planStep.completed("检索词重复，停止补查", elapsedMs(planStarted))));
                    outcome = "REPEATED_QUERY";
                    break;
                }
                sink.next(new Trace(planStep.completed("决定补查：" + nextQuery, elapsedMs(planStarted))));

                attempted.add(nextQuery);
                round++;
                sink.next(new Step("SEARCHING", round, bundle.evidence().size(), List.of(), nextQuery, null));
                long searchStarted = System.nanoTime();
                AgentStep toolStep = AgentStep.running(sequence.incrementAndGet(), AgentStep.TOOL, "search_knowledge",
                        "开始调用工具：知识库检索", "query=" + nextQuery);
                sink.next(new Trace(toolStep));
                List<Document> additional;
                try {
                    additional = evidenceService.searchDocuments(nextQuery, nextQuery, limit, scope);
                } catch (CancellationException e) {
                    throw e;
                } catch (RuntimeException e) {
                    sink.next(new Trace(toolStep.failed("检索失败", elapsedMs(searchStarted))));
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
                sink.next(new Trace(toolStep.completed(
                        "新增证据 " + addedChunks.size() + " 条，当前证据 " + bundle.evidence().size() + " 条",
                        elapsedMs(searchStarted))));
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
        String prompt = PromptRegistry.render("dynamic/research-plan", java.util.Map.of(
                "question", question,
                "attempted", String.join("；", attempted),
                "lastAdded", String.valueOf(lastAdded),
                "evidence", bundle.context()));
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

    private static long elapsedMs(long startedNanos) {
        return Math.max(0L, (System.nanoTime() - startedNanos) / 1_000_000);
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
