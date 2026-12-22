package io.github.heartfire.policytong.policy.kb;

import io.github.heartfire.policytong.policy.document.CorpusFiles;
import io.github.heartfire.policytong.policy.ingestion.IngestTaskRepository.Connections;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** 单次问答运行指标持久化：延时、估算 Token、来源/引用数与检索诊断 JSON。 */
public class QaMetricsRepository {
    private final Connections connections;

    public QaMetricsRepository(Connections connections) {
        this.connections = connections;
    }

    public void record(UUID userId, String conversationId, String mode, String model, List<String> kbIds,
                       int questionChars, long retrievalMs, long generationMs, long totalMs,
                       int sourceCount, int citationCount, int estimatedInputTokens, int estimatedOutputTokens,
                       Map<String, Object> diagnostics) {
        try (Connection connection = connections.open(); PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO policy_corpus.t_qa_run_metric
                  (id,user_id,conversation_id,mode,model,kb_ids,question_chars,retrieval_ms,generation_ms,total_ms,
                   source_count,citation_count,estimated_input_tokens,estimated_output_tokens,diagnostics)
                VALUES (?,?,?,?,?,?::jsonb,?,?,?,?,?,?,?,?,?::jsonb)
                """)) {
            statement.setObject(1, UUID.randomUUID());
            if (userId == null) statement.setObject(2, null); else statement.setObject(2, userId);
            statement.setString(3, conversationId == null ? "" : conversationId);
            statement.setString(4, mode == null ? "qa" : mode);
            statement.setString(5, model == null ? "" : model);
            statement.setString(6, CorpusFiles.JSON.writeValueAsString(kbIds == null ? List.of() : kbIds));
            statement.setInt(7, questionChars);
            statement.setLong(8, retrievalMs);
            statement.setLong(9, generationMs);
            statement.setLong(10, totalMs);
            statement.setInt(11, sourceCount);
            statement.setInt(12, citationCount);
            statement.setInt(13, estimatedInputTokens);
            statement.setInt(14, estimatedOutputTokens);
            statement.setString(15, CorpusFiles.JSON.writeValueAsString(diagnostics == null ? Map.of() : diagnostics));
            statement.executeUpdate();
        } catch (Exception ignored) {
            // 指标落库失败不影响问答主链路
        }
    }

    public List<Map<String, Object>> recent(UUID kbId, int limit) throws SQLException {
        int size = Math.max(1, Math.min(100, limit));
        try (Connection connection = connections.open(); PreparedStatement statement = connection.prepareStatement("""
                SELECT id, mode, model, retrieval_ms, generation_ms, total_ms, source_count, citation_count,
                       estimated_input_tokens, estimated_output_tokens, diagnostics::text AS diagnostics, created_at
                FROM policy_corpus.t_qa_run_metric
                WHERE kb_ids @> jsonb_build_array(?::text)
                ORDER BY created_at DESC LIMIT ?
                """)) {
            statement.setString(1, kbId.toString());
            statement.setInt(2, size);
            List<Map<String, Object>> rows = new ArrayList<>();
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("id", result.getObject("id", UUID.class).toString());
                    row.put("mode", result.getString("mode"));
                    row.put("model", result.getString("model"));
                    row.put("retrievalMs", result.getLong("retrieval_ms"));
                    row.put("generationMs", result.getLong("generation_ms"));
                    row.put("totalMs", result.getLong("total_ms"));
                    row.put("sourceCount", result.getInt("source_count"));
                    row.put("citationCount", result.getInt("citation_count"));
                    row.put("estimatedInputTokens", result.getInt("estimated_input_tokens"));
                    row.put("estimatedOutputTokens", result.getInt("estimated_output_tokens"));
                    try { row.put("diagnostics", CorpusFiles.JSON.readValue(result.getString("diagnostics"), Map.class)); }
                    catch (Exception e) { row.put("diagnostics", Map.of()); }
                    OffsetDateTime created = result.getObject("created_at", OffsetDateTime.class);
                    row.put("createdAt", created == null ? null : created.toString());
                    rows.add(row);
                }
            }
            return rows;
        }
    }
}
