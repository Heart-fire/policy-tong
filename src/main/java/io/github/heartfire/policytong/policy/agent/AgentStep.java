package io.github.heartfire.policytong.policy.agent;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/** 回答路径中的单个技能/工具/检索步骤；同一 id 的 RUNNING 与终态通过 upsert 合并，details 为前端结构化展示数据。 */
public record AgentStep(String id, int seq, String type, String name, String title, String status,
                        String inputSummary, String outputSummary, long durationMs,
                        Map<String, Object> details) {
    public static final String SKILL = "SKILL";
    public static final String TOOL = "TOOL";
    public static final String RETRIEVAL = "RETRIEVAL";
    public static final String LLM = "LLM";

    public AgentStep {
        inputSummary = inputSummary == null ? "" : inputSummary;
        outputSummary = outputSummary == null ? "" : outputSummary;
        details = details == null ? Map.of() : details;
    }

    /** 兼容旧构造：无结构化详情。 */
    public AgentStep(String id, int seq, String type, String name, String title, String status,
                     String inputSummary, String outputSummary, long durationMs) {
        this(id, seq, type, name, title, status, inputSummary, outputSummary, durationMs, Map.of());
    }

    public static AgentStep running(int seq, String type, String name, String title, String inputSummary) {
        return new AgentStep(UUID.randomUUID().toString(), seq, type, name, title, "RUNNING",
                inputSummary == null ? "" : inputSummary, "", 0L, Map.of());
    }

    public static AgentStep completed(int seq, String type, String name, String title, String inputSummary,
                                      String outputSummary, long durationMs) {
        return completed(seq, type, name, title, inputSummary, outputSummary, durationMs, Map.of());
    }

    public static AgentStep completed(int seq, String type, String name, String title, String inputSummary,
                                      String outputSummary, long durationMs, Map<String, Object> details) {
        return new AgentStep(UUID.randomUUID().toString(), seq, type, name, title, "COMPLETED",
                inputSummary == null ? "" : inputSummary, outputSummary == null ? "" : outputSummary,
                Math.max(0L, durationMs), details);
    }

    public AgentStep completed(String outputSummary, long durationMs) {
        return new AgentStep(id, seq, type, name, title, "COMPLETED", inputSummary,
                outputSummary == null ? "" : outputSummary, Math.max(0L, durationMs), details);
    }

    public AgentStep failed(String outputSummary, long durationMs) {
        return new AgentStep(id, seq, type, name, title, "FAILED", inputSummary,
                outputSummary == null ? "" : outputSummary, Math.max(0L, durationMs), details);
    }

    public Map<String, Object> toMap() {
        var map = new LinkedHashMap<String, Object>();
        map.put("id", id);
        map.put("seq", seq);
        map.put("type", type);
        map.put("name", name);
        map.put("title", title);
        map.put("status", status);
        map.put("inputSummary", inputSummary);
        map.put("outputSummary", outputSummary);
        map.put("durationMs", durationMs);
        if (details != null && !details.isEmpty()) map.put("details", details);
        return map;
    }
}
