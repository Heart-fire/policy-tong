package io.github.heartfire.policytong.policy.kb;

import io.github.heartfire.policytong.policy.ingestion.IngestTaskRepository.Connections;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** 回答路径步骤持久化：同一 step id 的 RUNNING/COMPLETED 事件 upsert 为同一行。 */
public class AgentStepRepository {
    private final Connections connections;

    public AgentStepRepository(Connections connections) {
        this.connections = connections;
    }

    public void upsert(String runId, String conversationId, UUID userId, String mode, Map<String, Object> step) {
        if (step == null) return;
        try {
            UUID id = UUID.fromString(String.valueOf(step.get("id")));
            String type = text(step.get("type"), "TOOL");
            int seq = step.get("seq") instanceof Number number ? number.intValue() : 0;
            long durationMs = step.get("durationMs") instanceof Number number ? number.longValue() : 0L;
            try (Connection connection = connections.open(); PreparedStatement statement = connection.prepareStatement("""
                    INSERT INTO policy_corpus.t_qa_run_step
                      (id, run_id, conversation_id, user_id, mode, seq, step_type, name, title, status,
                       input_summary, output_summary, duration_ms, details_json)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?::jsonb)
                    ON CONFLICT (id) DO UPDATE SET
                      status = EXCLUDED.status,
                      input_summary = EXCLUDED.input_summary,
                      output_summary = EXCLUDED.output_summary,
                      duration_ms = EXCLUDED.duration_ms,
                      details_json = EXCLUDED.details_json,
                      updated_at = clock_timestamp()
                    """)) {
                statement.setObject(1, id);
                statement.setString(2, runId == null ? "" : runId);
                statement.setString(3, conversationId == null ? "" : conversationId);
                if (userId == null) statement.setObject(4, null); else statement.setObject(4, userId);
                statement.setString(5, mode == null ? "qa" : mode);
                statement.setInt(6, seq);
                statement.setString(7, type);
                statement.setString(8, text(step.get("name"), ""));
                statement.setString(9, text(step.get("title"), ""));
                statement.setString(10, text(step.get("status"), "COMPLETED"));
                statement.setString(11, text(step.get("inputSummary"), ""));
                statement.setString(12, text(step.get("outputSummary"), ""));
                statement.setLong(13, Math.max(0L, durationMs));
                statement.setString(14, json(step.get("details")));
                statement.executeUpdate();
            }
        } catch (Exception ignored) {
            // 步骤持久化失败不影响问答主链路
        }
    }

    /** 流式结束后把本次 run 的所有步骤关联到已保存的助手消息，供历史会话回放回答路径。 */
    public void attachToMessage(String runId, UUID messageId) {
        if (runId == null || runId.isBlank() || messageId == null) return;
        try (Connection connection = connections.open();
             PreparedStatement statement = connection.prepareStatement(
                     "UPDATE policy_corpus.t_qa_run_step SET message_id = ? WHERE run_id = ?")) {
            statement.setObject(1, messageId);
            statement.setString(2, runId);
            statement.executeUpdate();
        } catch (Exception ignored) {
            // 关联失败不影响会话保存
        }
    }

    public List<Map<String, Object>> listByRun(String runId) throws SQLException {
        try (Connection connection = connections.open(); PreparedStatement statement = connection.prepareStatement("""
                SELECT id, seq, step_type, name, title, status, input_summary, output_summary, duration_ms, details_json
                FROM policy_corpus.t_qa_run_step
                WHERE run_id = ?
                ORDER BY seq ASC, created_at ASC
                """)) {
            statement.setString(1, runId == null ? "" : runId);
            List<Map<String, Object>> rows = new ArrayList<>();
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) {
                    var row = new java.util.LinkedHashMap<String, Object>();
                    row.put("id", result.getObject("id", UUID.class).toString());
                    row.put("seq", result.getInt("seq"));
                    row.put("type", result.getString("step_type"));
                    row.put("name", result.getString("name"));
                    row.put("title", result.getString("title"));
                    row.put("status", result.getString("status"));
                    row.put("inputSummary", result.getString("input_summary"));
                    row.put("outputSummary", result.getString("output_summary"));
                    row.put("durationMs", result.getLong("duration_ms"));
                    Map<String, Object> details = parseDetails(result.getString("details_json"));
                    if (!details.isEmpty()) row.put("details", details);
                    rows.add(row);
                }
            }
            return rows;
        }
    }

    private static String json(Object value) {
        if (value == null) return "{}";
        try {
            String text = io.github.heartfire.policytong.policy.document.CorpusFiles.JSON.writeValueAsString(value);
            return text.length() > 30_000 ? "{}" : text;
        } catch (Exception e) {
            return "{}";
        }
    }

    private static Map<String, Object> parseDetails(String raw) {
        if (raw == null || raw.isBlank()) return Map.of();
        try {
            Map<String, Object> parsed = io.github.heartfire.policytong.policy.document.CorpusFiles.JSON.readValue(
                    raw, new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() { });
            return parsed == null ? Map.of() : parsed;
        } catch (Exception e) {
            return Map.of();
        }
    }

    private static String text(Object value, String fallback) {
        if (value == null) return fallback;
        String text = value.toString();
        return text.length() > 2000 ? text.substring(0, 2000) : text;
    }
}
