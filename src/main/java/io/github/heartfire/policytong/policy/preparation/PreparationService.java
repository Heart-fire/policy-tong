package io.github.heartfire.policytong.policy.preparation;

import io.github.heartfire.policytong.policy.document.CorpusFiles;
import io.github.heartfire.policytong.policy.retrieval.PolicyEvidenceService;
import io.github.heartfire.policytong.policy.retrieval.PolicyEvidenceService.Evidence;
import io.github.heartfire.policytong.prompt.PromptRegistry;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/** 确定流程与模型提取分工；模型不执行确认。 */
public final class PreparationService {
    private final PolicyEvidenceService evidenceService;
    private final PreparationRepository repository;
    private final String skill;

    public PreparationService(PolicyEvidenceService evidenceService, PreparationRepository repository) {
        this.evidenceService = evidenceService; this.repository = repository;
        this.skill = PromptRegistry.text("system/preparation");
    }

    public PreparationRepository.Draft generate(String owner, PreparationModels.Request request, ChatModel model,
                                                 Runnable checkActive) throws Exception {
        checkActive.run();
        var bundle = evidenceService.retrieveForPreparation(request.query());
        checkActive.run();
        if (bundle.evidence().isEmpty()) {
            return repository.createDraft(owner, "NEEDS_EVIDENCE", new PreparationModels.Snapshot(request,
                    new PreparationModels.Proposal(request.matter() + "准备清单", List.of(),
                            List.of("当前资料未找到足够依据，请补充该事项的官方政策或办事指南。"), List.of()), List.of()));
        }
        String response = ChatClient.builder(model).build().prompt()
                .system(skill + "\n" + PromptRegistry.text("dynamic/preparation-constraints"))
                .user(CorpusFiles.JSON.writeValueAsString(Map.of("request", request, "evidence", bundle.evidence())))
                .call().content();
        checkActive.run();
        var proposal = parse(response);
        Map<String, Evidence> sources = bundle.evidence().stream().collect(Collectors.toMap(Evidence::id, Function.identity()));
        var questions = bounded(proposal.questions(), "追问", 10, 1000);
        var warnings = new ArrayList<>(bounded(proposal.warnings(), "提醒", 10, 1000));
        warnings.add("地域、办理日期与政策效力尚未完成自动认定，请核对官方指南；保存仅用于个人准备。");
        List<PreparationModels.Item> items = proposal.items();
        if (items == null || items.size() > 30) throw invalidOutput();
        boolean review = false;
        var used = new java.util.LinkedHashMap<String, Evidence>();
        var names = new java.util.HashSet<String>();
        for (var item : items) {
            if (item == null || item.name() == null || item.name().isBlank() || item.name().length() > 200
                    || item.requirement() == null || !Set.of("REQUIRED", "CONDITIONAL").contains(item.requirement())
                    || item.condition() == null || item.condition().length() > 1000
                    || item.requirement().equals("CONDITIONAL") && item.condition().isBlank()
                    || !names.add(item.name().strip()) || item.quote() == null || item.quote().length() < 6 || item.quote().length() > 1500)
                throw invalidOutput();
            Evidence evidence = sources.get(item.evidenceId());
            if (evidence == null || !evidence.text().contains(item.quote()))
                throw new PreparationFailure(502, "INVALID_CITATION", "模型清单的引用未通过原文校验，请重试或补充依据");
            used.put(evidence.id(), evidence);
            if (!durable(evidence)) review = true;
        }
        String title = PreparationModels.required(proposal.title(), "清单标题", 200);
        String state = !questions.isEmpty() ? "NEEDS_INPUT" : items.isEmpty() ? "NEEDS_EVIDENCE" : review ? "NEEDS_REVIEW" : "READY";
        if (items.isEmpty() && questions.isEmpty()) questions = List.of("现有依据无法形成材料清单，请补充官方办事指南。");
        if (review) warnings.add("引用尚未关联持久文档版本，补充来源入库后才能确认保存。");
        checkActive.run();
        return repository.createDraft(owner, state, new PreparationModels.Snapshot(request,
                new PreparationModels.Proposal(title, List.copyOf(items), questions, List.copyOf(warnings)), List.copyOf(used.values())));
    }

    private static PreparationModels.Proposal parse(String response) {
        if (response == null || response.length() > 60_000) throw invalidOutput();
        try {
            var node = CorpusFiles.JSON.readTree(response);
            if (node == null || !node.isObject()) throw invalidOutput();
            return CorpusFiles.JSON.treeToValue(node, PreparationModels.Proposal.class);
        } catch (IOException | IllegalArgumentException e) { throw invalidOutput(); }
    }

    private static List<String> bounded(List<String> values, String label, int count, int length) {
        if (values == null || values.size() > count) throw invalidOutput();
        return values.stream().map(value -> PreparationModels.required(value, label, length)).toList();
    }

    private static boolean durable(Evidence evidence) {
        try {
            java.util.UUID.fromString(evidence.documentId()); java.util.UUID.fromString(evidence.versionId());
            java.util.UUID.fromString(evidence.captureId()); java.util.UUID.fromString(evidence.chunkId());
            io.github.heartfire.policytong.tools.GovernmentWebReaderTool.officialUri(evidence.sourceUrl());
            return evidence.rawSha256() != null && evidence.rawSha256().matches("[a-f0-9]{64}")
                    && evidence.profileId() != null && !evidence.profileId().isBlank();
        } catch (RuntimeException e) { return false; }
    }

    private static PreparationFailure invalidOutput() {
        return new PreparationFailure(502, "INVALID_PROPOSAL", "模型未返回有效清单，请重试或补充条件");
    }
}
