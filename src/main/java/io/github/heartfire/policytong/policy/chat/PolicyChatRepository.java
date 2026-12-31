package io.github.heartfire.policytong.policy.chat;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.heartfire.policytong.policy.auth.AuthFailure;
import io.github.heartfire.policytong.policy.document.CorpusFiles;
import io.github.heartfire.policytong.policy.ingestion.IngestTaskRepository.Connections;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** 账号会话历史、收藏集（多选消息快照）与反馈的 PostgreSQL 存储；所有读写都限定 user_id 所有权。 */
public final class PolicyChatRepository {
    private final Connections connections;
    private volatile boolean schemaReady;

    public record ConversationSummary(String id, String title, String mode, String createdAt, String updatedAt) { }
    public record MessageView(String id, String role, String mode, String content, JsonNode sources, int ordinal,
                              String createdAt, List<Map<String, Object>> steps, Integer elapsedMs, Boolean enableWebSearch) { }
    private record MessageRow(String id, String role, String mode, String content, JsonNode sources, int ordinal,
                              String createdAt, Integer elapsedMs, Boolean enableWebSearch) { }
    public record ConversationDetail(ConversationSummary conversation, List<MessageView> messages) { }
    public record SavedTurn(String conversationId, String title, String userMessageId, String assistantMessageId) { }
    public record FavoriteSummary(String id, String title, String mode, String conversationId, String preview,
                                  int messageCount, String createdAt) { }
    public record FavoriteMessage(String id, String messageId, String role, String mode, String content,
                                  JsonNode sources, int ordinal) { }
    public record FavoriteDetail(FavoriteSummary summary, List<FavoriteMessage> messages) { }
    public record FeedbackView(String id, String messageId, String conversationId, int rating, String comment,
                               String createdAt, String updatedAt) { }
    public record ChatMessageRow(String role, String content) { }

    public PolicyChatRepository(Connections connections) { this.connections = connections; }

    private void ensureSchema() {
        if (schemaReady) return;
        synchronized (this) {
            if (schemaReady) return;
            try { initializeSchema(); schemaReady = true; }
            catch (SQLException | IOException e) {
                throw new AuthFailure(503, "CHAT_STORAGE_UNAVAILABLE", "会话存储暂时不可用，请稍后再试");
            }
        }
    }

    public void initializeSchema() throws SQLException, IOException {
        applyMigration(1, "/db/policy-chat/V001__create_chat.sql");
        applyMigration(2, "/db/policy-chat/V002__favorite_collections.sql");
        applyMigration(3, "/db/policy-chat/V003__quick_answer_scope.sql");
        applyMigration(4, "/db/policy-chat/V004__message_elapsed_ms.sql");
        applyMigration(5, "/db/policy-chat/V005__message_web_search.sql");
    }

    private void applyMigration(int version, String resource) throws SQLException, IOException {
        String script;
        try (var input = getClass().getResourceAsStream(resource)) {
            if (input == null) throw new IOException("未找到会话迁移脚本：" + resource);
            script = new String(input.readAllBytes(), StandardCharsets.UTF_8).replace("\r\n", "\n");
        }
        String checksum = CorpusFiles.hash(script.getBytes(StandardCharsets.UTF_8));
        try (Connection connection = connections.open()) {
            connection.setAutoCommit(false);
            try {
                execute(connection, "SELECT pg_advisory_xact_lock(71420261151)");
                execute(connection, "CREATE SCHEMA IF NOT EXISTS policy_chat");
                execute(connection, """
                        CREATE TABLE IF NOT EXISTS policy_chat.schema_migration
                        (version INTEGER PRIMARY KEY, checksum CHAR(64) NOT NULL,
                         applied_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp())
                        """);
                try (var statement = connection.prepareStatement(
                        "SELECT checksum FROM policy_chat.schema_migration WHERE version=?")) {
                    statement.setInt(1, version);
                    try (var result = statement.executeQuery()) {
                        if (result.next()) {
                            if (!checksum.equals(result.getString(1)))
                                throw new IllegalStateException("已执行脚本不可修改，请新增迁移");
                            connection.commit();
                            return;
                        }
                    }
                }
                execute(connection, script);
                try (var statement = connection.prepareStatement(
                        "INSERT INTO policy_chat.schema_migration(version,checksum) VALUES(?,?)")) {
                    statement.setInt(1, version);
                    statement.setString(2, checksum);
                    statement.executeUpdate();
                }
                connection.commit();
            } catch (SQLException | RuntimeException e) {
                connection.rollback();
                throw e;
            }
        }
    }

    public List<ConversationSummary> listConversations(UUID userId) {
        ensureSchema();
        try (Connection connection = connections.open();
             var statement = connection.prepareStatement("""
                     SELECT id,title,mode,created_at,updated_at FROM policy_chat.t_conversation
                     WHERE user_id=? ORDER BY updated_at DESC, id LIMIT 100
                     """)) {
            statement.setObject(1, userId);
            List<ConversationSummary> result = new ArrayList<>();
            try (var rs = statement.executeQuery()) {
                while (rs.next()) result.add(summary(rs));
            }
            return result;
        } catch (SQLException e) {
            throw storageError(e);
        }
    }

    public Optional<ConversationDetail> findConversation(UUID userId, String conversationId) {
        ensureSchema();
        try (Connection connection = connections.open()) {
            ConversationSummary summary = null;
            try (var statement = connection.prepareStatement(
                    "SELECT id,title,mode,created_at,updated_at FROM policy_chat.t_conversation WHERE user_id=? AND id=?")) {
                statement.setObject(1, userId);
                statement.setString(2, conversationId);
                try (var rs = statement.executeQuery()) {
                    if (rs.next()) summary = summary(rs);
                }
            }
            if (summary == null) return Optional.empty();
            List<MessageRow> rows = new ArrayList<>();
            try (var statement = connection.prepareStatement("""
                    SELECT id,role,mode,content,sources,ordinal,created_at,elapsed_ms,enable_web_search FROM policy_chat.t_message
                    WHERE user_id=? AND conversation_id=? ORDER BY ordinal, id
                    """)) {
                statement.setObject(1, userId);
                statement.setString(2, conversationId);
                try (var rs = statement.executeQuery()) {
                    while (rs.next()) {
                        int elapsed = rs.getInt("elapsed_ms");
                        Integer elapsedMs = rs.wasNull() ? null : elapsed;
                        rows.add(new MessageRow(
                                rs.getObject("id", UUID.class).toString(),
                                rs.getString("role"), rs.getString("mode"), rs.getString("content"),
                                CorpusFiles.JSON.readTree(rs.getString("sources")),
                                rs.getInt("ordinal"), instant(rs, "created_at"), elapsedMs,
                                rs.getObject("enable_web_search", Boolean.class)));
                    }
                }
            } catch (IOException e) {
                throw new IllegalStateException("会话来源数据损坏", e);
            }
            List<MessageView> messages = new ArrayList<>();
            for (MessageRow row : rows) {
                messages.add(new MessageView(row.id(), row.role(), row.mode(), row.content(), row.sources(),
                        row.ordinal(), row.createdAt(), loadSteps(connection, row.id()), row.elapsedMs(), row.enableWebSearch()));
            }
            return Optional.of(new ConversationDetail(summary, List.copyOf(messages)));
        } catch (SQLException e) {
            throw storageError(e);
        }
    }

    /** 读取助手消息关联的回答路径步骤；结构化 details 用于历史会话还原折叠思考过程。 */
    private static List<Map<String, Object>> loadSteps(Connection connection, String messageId) {
        if (messageId == null || messageId.isBlank()) return List.of();
        try (var statement = connection.prepareStatement("""
                SELECT id, seq, step_type, name, title, status, input_summary, output_summary, duration_ms, details_json
                FROM policy_corpus.t_qa_run_step
                WHERE message_id = ?
                ORDER BY seq ASC, created_at ASC
                """)) {
            statement.setObject(1, UUID.fromString(messageId));
            List<Map<String, Object>> steps = new ArrayList<>();
            try (var rs = statement.executeQuery()) {
                while (rs.next()) {
                    Map<String, Object> row = new java.util.LinkedHashMap<>();
                    row.put("id", rs.getObject("id", UUID.class).toString());
                    row.put("seq", rs.getInt("seq"));
                    row.put("type", rs.getString("step_type"));
                    row.put("name", rs.getString("name"));
                    row.put("title", rs.getString("title"));
                    row.put("status", rs.getString("status"));
                    row.put("inputSummary", rs.getString("input_summary"));
                    row.put("outputSummary", rs.getString("output_summary"));
                    row.put("durationMs", rs.getLong("duration_ms"));
                    String detailsRaw = rs.getString("details_json");
                    if (detailsRaw != null && !detailsRaw.isBlank()) {
                        try {
                            Map<String, Object> details = CorpusFiles.JSON.readValue(detailsRaw,
                                    new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() { });
                            if (details != null && !details.isEmpty()) row.put("details", details);
                        } catch (Exception ignored) { }
                    }
                    steps.add(row);
                }
            }
            return List.copyOf(steps);
        } catch (Exception e) {
            return List.of();
        }
    }

    public SavedTurn saveTurn(UUID userId, String conversationId, String mode, String userContent,
                              String assistantContent, JsonNode sources, List<UUID> quickAnswerKbIds) {
        return saveTurn(userId, conversationId, mode, userContent, assistantContent, sources, quickAnswerKbIds, null);
    }

    public SavedTurn saveTurn(UUID userId, String conversationId, String mode, String userContent,
                              String assistantContent, JsonNode sources, List<UUID> quickAnswerKbIds,
                              Integer elapsedMs) {
        return saveTurn(userId, conversationId, mode, userContent, assistantContent, sources, quickAnswerKbIds, elapsedMs, null);
    }

    public SavedTurn saveTurn(UUID userId, String conversationId, String mode, String userContent,
                              String assistantContent, JsonNode sources, List<UUID> quickAnswerKbIds,
                              Integer elapsedMs, Boolean enableWebSearch) {
        ensureSchema();
        String title = titleOf(userContent);
        String sourcesJson = sources == null ? "[]" : sources.toString();
        try (Connection connection = connections.open()) {
            connection.setAutoCommit(false);
            try {
                try (var statement = connection.prepareStatement("""
                        INSERT INTO policy_chat.t_conversation(user_id,id,title,mode) VALUES(?,?,?,?)
                        ON CONFLICT(user_id,id) DO UPDATE SET updated_at=clock_timestamp(), mode=EXCLUDED.mode
                        """)) {
                    statement.setObject(1, userId);
                    statement.setString(2, conversationId);
                    statement.setString(3, title);
                    statement.setString(4, mode);
                    statement.executeUpdate();
                }
                try (var lock = connection.prepareStatement(
                        "SELECT title FROM policy_chat.t_conversation WHERE user_id=? AND id=? FOR UPDATE")) {
                    lock.setObject(1, userId);
                    lock.setString(2, conversationId);
                    try (var rs = lock.executeQuery()) {
                        if (rs.next()) title = rs.getString(1);
                    }
                }
                int nextOrdinal;
                try (var statement = connection.prepareStatement(
                        "SELECT COALESCE(MAX(ordinal), -1) + 1 FROM policy_chat.t_message WHERE user_id=? AND conversation_id=?")) {
                    statement.setObject(1, userId);
                    statement.setString(2, conversationId);
                    try (var rs = statement.executeQuery()) {
                        rs.next();
                        nextOrdinal = rs.getInt(1);
                    }
                }
                UUID userMessageId = UUID.randomUUID();
                UUID assistantMessageId = UUID.randomUUID();
                try (var statement = connection.prepareStatement("""
                        INSERT INTO policy_chat.t_message(id,user_id,conversation_id,role,mode,content,sources,ordinal,quick_answer_kb_ids,elapsed_ms,enable_web_search)
                        VALUES(?,?,?,?,?,?,?::jsonb,?,?,?,?)
                        """)) {
                    statement.setObject(1, userMessageId);
                    statement.setObject(2, userId);
                    statement.setString(3, conversationId);
                    statement.setString(4, "USER");
                    statement.setString(5, mode);
                    statement.setString(6, userContent == null ? "" : userContent);
                    statement.setString(7, "[]");
                    statement.setInt(8, nextOrdinal);
                    statement.setArray(9, quickAnswerKbIds == null ? null : connection.createArrayOf("uuid",
                            quickAnswerKbIds.stream().sorted().toArray(UUID[]::new)));
                    statement.setNull(10, java.sql.Types.INTEGER);
                    statement.setObject(11, enableWebSearch, java.sql.Types.BOOLEAN);
                    statement.executeUpdate();
                    statement.setObject(1, assistantMessageId);
                    statement.setString(4, "ASSISTANT");
                    statement.setString(6, assistantContent == null ? "" : assistantContent);
                    statement.setString(7, sourcesJson);
                    statement.setInt(8, nextOrdinal + 1);
                    if (elapsedMs == null) statement.setNull(10, java.sql.Types.INTEGER);
                    else statement.setInt(10, Math.max(0, elapsedMs));
                    statement.executeUpdate();
                }
                connection.commit();
                return new SavedTurn(conversationId, title, userMessageId.toString(), assistantMessageId.toString());
            } catch (SQLException | RuntimeException e) {
                connection.rollback();
                throw e;
            }
        } catch (SQLException e) {
            throw storageError(e);
        }
    }

    public boolean renameConversation(UUID userId, String conversationId, String title) {
        ensureSchema();
        String clean = title == null ? "" : title.trim();
        if (clean.isEmpty() || clean.length() > 100) throw new IllegalArgumentException("会话标题需为 1-100 个字符");
        try (Connection connection = connections.open();
             var statement = connection.prepareStatement(
                     "UPDATE policy_chat.t_conversation SET title=?, updated_at=clock_timestamp() WHERE user_id=? AND id=?")) {
            statement.setString(1, clean);
            statement.setObject(2, userId);
            statement.setString(3, conversationId);
            return statement.executeUpdate() > 0;
        } catch (SQLException e) {
            throw storageError(e);
        }
    }

    public boolean deleteConversation(UUID userId, String conversationId) {
        ensureSchema();
        try (Connection connection = connections.open()) {
            connection.setAutoCommit(false);
            try {
                try (var statement = connection.prepareStatement("DELETE FROM policy_chat.t_feedback WHERE user_id=? AND conversation_id=?")) {
                    statement.setObject(1, userId); statement.setString(2, conversationId); statement.executeUpdate();
                }
                try (var statement = connection.prepareStatement("DELETE FROM policy_chat.t_message WHERE user_id=? AND conversation_id=?")) {
                    statement.setObject(1, userId); statement.setString(2, conversationId); statement.executeUpdate();
                }
                int deleted;
                try (var statement = connection.prepareStatement("DELETE FROM policy_chat.t_conversation WHERE user_id=? AND id=?")) {
                    statement.setObject(1, userId); statement.setString(2, conversationId);
                    deleted = statement.executeUpdate();
                }
                connection.commit();
                return deleted > 0;
            } catch (SQLException | RuntimeException e) {
                connection.rollback();
                throw e;
            }
        } catch (SQLException e) {
            throw storageError(e);
        }
    }

    public List<ChatMessageRow> recentMessages(UUID userId, String conversationId, int limit) {
        ensureSchema();
        int safeLimit = Math.max(1, Math.min(limit, 100));
        try (Connection connection = connections.open();
             var statement = connection.prepareStatement("""
                     SELECT role,content FROM (
                       SELECT role,content,ordinal FROM policy_chat.t_message
                       WHERE user_id=? AND conversation_id=? ORDER BY ordinal DESC LIMIT ?
                     ) recent ORDER BY ordinal ASC
                     """)) {
            statement.setObject(1, userId);
            statement.setString(2, conversationId);
            statement.setInt(3, safeLimit);
            List<ChatMessageRow> rows = new ArrayList<>();
            try (var rs = statement.executeQuery()) {
                while (rs.next()) rows.add(new ChatMessageRow(rs.getString(1), rs.getString(2)));
            }
            return rows;
        } catch (SQLException e) {
            throw storageError(e);
        }
    }

    public List<ChatMessageRow> recentQuickAnswerMessages(UUID userId, String conversationId, List<UUID> kbIds) {
        ensureSchema();
        try (Connection connection = connections.open();
             var statement = connection.prepareStatement("""
                     SELECT u.content,a.content FROM policy_chat.t_message a
                     JOIN policy_chat.t_message u ON u.user_id=a.user_id AND u.conversation_id=a.conversation_id
                       AND u.ordinal=a.ordinal-1 AND u.role='USER' AND u.mode='qa'
                     WHERE a.user_id=? AND a.conversation_id=? AND a.role='ASSISTANT' AND a.mode='qa'
                       AND a.quick_answer_kb_ids=? AND u.quick_answer_kb_ids=a.quick_answer_kb_ids
                     ORDER BY a.ordinal DESC LIMIT ?
                     """)) {
            statement.setObject(1, userId);
            statement.setString(2, conversationId);
            statement.setArray(3, connection.createArrayOf("uuid", kbIds.stream().sorted().toArray(UUID[]::new)));
            statement.setInt(4, QuickAnswerHistory.HISTORY_LOAD_ROUNDS);
            List<ChatMessageRow> rows = new ArrayList<>();
            try (var rs = statement.executeQuery()) {
                while (rs.next()) {
                    rows.add(new ChatMessageRow("ASSISTANT", rs.getString(2)));
                    rows.add(new ChatMessageRow("USER", rs.getString(1)));
                }
            }
            return List.copyOf(rows.reversed());
        } catch (SQLException e) {
            throw storageError(e);
        }
    }

    public FavoriteDetail createFavorite(UUID userId, String conversationId, String requestedTitle,
                                         List<UUID> requestedMessageIds) {
        ensureSchema();
        if (conversationId == null || conversationId.isBlank() || conversationId.length() > 128)
            throw new IllegalArgumentException("会话编号无效");
        if (requestedMessageIds == null || requestedMessageIds.isEmpty())
            throw new IllegalArgumentException("请至少选择一条消息");
        LinkedHashSet<UUID> unique = new LinkedHashSet<>();
        for (UUID id : requestedMessageIds) {
            if (id == null) throw new IllegalArgumentException("消息编号不能为空");
            unique.add(id);
        }
        if (unique.size() > 100) throw new IllegalArgumentException("单次最多收藏 100 条消息");
        try (Connection connection = connections.open()) {
            connection.setAutoCommit(false);
            try {
                List<FavoriteMessage> selected = new ArrayList<>();
                try (var statement = connection.prepareStatement("""
                        SELECT id,role,mode,content,sources,ordinal FROM policy_chat.t_message
                        WHERE user_id=? AND conversation_id=? AND id = ANY (?)
                        ORDER BY ordinal, id
                        """)) {
                    statement.setObject(1, userId);
                    statement.setString(2, conversationId);
                    statement.setArray(3, connection.createArrayOf("uuid", unique.toArray()));
                    try (var rs = statement.executeQuery()) {
                        while (rs.next()) {
                            String messageId = rs.getObject("id", UUID.class).toString();
                            selected.add(new FavoriteMessage(messageId, messageId,
                                    rs.getString("role"), rs.getString("mode"), rs.getString("content"),
                                    CorpusFiles.JSON.readTree(rs.getString("sources")),
                                    selected.size()));
                        }
                    }
                }
                if (selected.size() != unique.size())
                    throw new IllegalArgumentException("部分所选消息不存在或不属于当前会话");
                String title = requestedTitle == null ? "" : requestedTitle.trim();
                if (title.isEmpty()) title = defaultFavoriteTitle(selected);
                if (title.length() > 100) throw new IllegalArgumentException("收藏标题不能超过 100 字");
                UUID favoriteId = UUID.randomUUID();
                try (var statement = connection.prepareStatement("""
                        INSERT INTO policy_chat.t_favorite_collection(id,user_id,conversation_id,title,mode)
                        VALUES(?,?,?,?,?)
                        """)) {
                    statement.setObject(1, favoriteId);
                    statement.setObject(2, userId);
                    statement.setString(3, conversationId);
                    statement.setString(4, title);
                    statement.setString(5, selected.getFirst().mode());
                    statement.executeUpdate();
                }
                try (var statement = connection.prepareStatement("""
                        INSERT INTO policy_chat.t_favorite_item(id,favorite_id,user_id,message_id,role,mode,content,sources,ordinal)
                        VALUES(?,?,?,?,?,?,?,?::jsonb,?)
                        """)) {
                    for (int i = 0; i < selected.size(); i++) {
                        FavoriteMessage item = selected.get(i);
                        statement.setObject(1, UUID.randomUUID());
                        statement.setObject(2, favoriteId);
                        statement.setObject(3, userId);
                        statement.setObject(4, UUID.fromString(item.messageId()));
                        statement.setString(5, item.role());
                        statement.setString(6, item.mode());
                        statement.setString(7, item.content());
                        statement.setString(8, item.sources() == null ? "[]" : item.sources().toString());
                        statement.setInt(9, i);
                        statement.executeUpdate();
                    }
                }
                connection.commit();
                return findFavoriteDetail(userId, favoriteId)
                        .orElseThrow(() -> new IllegalStateException("收藏创建后读取失败"));
            } catch (SQLException | RuntimeException e) {
                connection.rollback();
                throw e;
            } catch (IOException e) {
                connection.rollback();
                throw new IllegalStateException("收藏来源数据读取失败", e);
            }
        } catch (SQLException e) {
            throw storageError(e);
        }
    }

    public List<FavoriteSummary> listFavoriteSummaries(UUID userId) {
        ensureSchema();
        try (Connection connection = connections.open();
             var statement = connection.prepareStatement("""
                     SELECT c.id,c.title,c.mode,c.conversation_id,c.created_at,
                            COALESCE((SELECT LEFT(BTRIM(i.content), 160) FROM policy_chat.t_favorite_item i
                                      WHERE i.favorite_id=c.id ORDER BY i.ordinal LIMIT 1), '') AS preview,
                            (SELECT COUNT(*) FROM policy_chat.t_favorite_item i WHERE i.favorite_id=c.id) AS message_count
                     FROM policy_chat.t_favorite_collection c
                     WHERE c.user_id=? ORDER BY c.created_at DESC, c.id LIMIT 200
                     """)) {
            statement.setObject(1, userId);
            List<FavoriteSummary> result = new ArrayList<>();
            try (var rs = statement.executeQuery()) {
                while (rs.next()) result.add(favoriteSummary(rs));
            }
            return result;
        } catch (SQLException e) {
            throw storageError(e);
        }
    }

    public Optional<FavoriteDetail> findFavoriteDetail(UUID userId, UUID favoriteId) {
        ensureSchema();
        try (Connection connection = connections.open()) {
            FavoriteSummary summary = null;
            try (var statement = connection.prepareStatement("""
                    SELECT c.id,c.title,c.mode,c.conversation_id,c.created_at,
                           COALESCE((SELECT LEFT(BTRIM(i.content), 160) FROM policy_chat.t_favorite_item i
                                     WHERE i.favorite_id=c.id ORDER BY i.ordinal LIMIT 1), '') AS preview,
                           (SELECT COUNT(*) FROM policy_chat.t_favorite_item i WHERE i.favorite_id=c.id) AS message_count
                    FROM policy_chat.t_favorite_collection c WHERE c.user_id=? AND c.id=?
                    """)) {
                statement.setObject(1, userId);
                statement.setObject(2, favoriteId);
                try (var rs = statement.executeQuery()) {
                    if (rs.next()) summary = favoriteSummary(rs);
                }
            }
            if (summary == null) return Optional.empty();
            List<FavoriteMessage> messages = new ArrayList<>();
            try (var statement = connection.prepareStatement("""
                    SELECT id,message_id,role,mode,content,sources,ordinal
                    FROM policy_chat.t_favorite_item WHERE favorite_id=? AND user_id=? ORDER BY ordinal, id
                    """)) {
                statement.setObject(1, favoriteId);
                statement.setObject(2, userId);
                try (var rs = statement.executeQuery()) {
                    while (rs.next()) {
                        UUID messageId = rs.getObject("message_id", UUID.class);
                        messages.add(new FavoriteMessage(
                                rs.getObject("id", UUID.class).toString(),
                                messageId == null ? null : messageId.toString(),
                                rs.getString("role"), rs.getString("mode"), rs.getString("content"),
                                CorpusFiles.JSON.readTree(rs.getString("sources")),
                                rs.getInt("ordinal")));
                    }
                }
            } catch (IOException e) {
                throw new IllegalStateException("收藏来源数据读取失败", e);
            }
            return Optional.of(new FavoriteDetail(summary, List.copyOf(messages)));
        } catch (SQLException e) {
            throw storageError(e);
        }
    }

    public Optional<FavoriteSummary> renameFavorite(UUID userId, UUID favoriteId, String title) {
        ensureSchema();
        String clean = title == null ? "" : title.trim();
        if (clean.isEmpty() || clean.length() > 100) throw new IllegalArgumentException("收藏标题需为 1-100 个字符");
        try (Connection connection = connections.open();
             var statement = connection.prepareStatement(
                     "UPDATE policy_chat.t_favorite_collection SET title=?, updated_at=clock_timestamp() WHERE user_id=? AND id=?")) {
            statement.setString(1, clean);
            statement.setObject(2, userId);
            statement.setObject(3, favoriteId);
            if (statement.executeUpdate() == 0) return Optional.empty();
        } catch (SQLException e) {
            throw storageError(e);
        }
        return findFavoriteDetail(userId, favoriteId).map(FavoriteDetail::summary);
    }

    public int deleteFavorites(UUID userId, List<UUID> favoriteIds) {
        ensureSchema();
        if (favoriteIds == null || favoriteIds.isEmpty()) return 0;
        Object[] ids = favoriteIds.stream().filter(Objects::nonNull).distinct().toArray();
        if (ids.length == 0) return 0;
        try (Connection connection = connections.open();
             var statement = connection.prepareStatement(
                     "DELETE FROM policy_chat.t_favorite_collection WHERE user_id=? AND id = ANY (?)")) {
            statement.setObject(1, userId);
            statement.setArray(2, connection.createArrayOf("uuid", ids));
            return statement.executeUpdate();
        } catch (SQLException e) {
            throw storageError(e);
        }
    }

    public FeedbackView upsertFeedback(UUID userId, UUID messageId, int rating, String comment) {
        ensureSchema();
        if (rating != 1 && rating != -1) throw new IllegalArgumentException("反馈类型只能为有用或无用的");
        String cleanComment = comment == null ? null : comment.trim();
        if (cleanComment != null && cleanComment.length() > 500) throw new IllegalArgumentException("反馈说明不能超过 500 字");
        if (cleanComment != null && cleanComment.isEmpty()) cleanComment = null;
        try (Connection connection = connections.open()) {
            connection.setAutoCommit(false);
            try {
                String conversationId;
                try (var statement = connection.prepareStatement(
                        "SELECT conversation_id FROM policy_chat.t_message WHERE user_id=? AND id=? AND role='ASSISTANT'")) {
                    statement.setObject(1, userId);
                    statement.setObject(2, messageId);
                    try (var rs = statement.executeQuery()) {
                        if (!rs.next()) throw new IllegalArgumentException("回答消息不存在或尚未保存");
                        conversationId = rs.getString(1);
                    }
                }
                try (var statement = connection.prepareStatement("""
                        INSERT INTO policy_chat.t_feedback(id,user_id,message_id,conversation_id,rating,comment)
                        VALUES(?,?,?,?,?,?)
                        ON CONFLICT(user_id,message_id) DO UPDATE SET
                          rating=EXCLUDED.rating, comment=EXCLUDED.comment, updated_at=clock_timestamp()
                        """)) {
                    statement.setObject(1, UUID.randomUUID());
                    statement.setObject(2, userId);
                    statement.setObject(3, messageId);
                    statement.setString(4, conversationId);
                    statement.setInt(5, rating);
                    statement.setString(6, cleanComment);
                    statement.executeUpdate();
                }
                FeedbackView view;
                try (var statement = connection.prepareStatement("""
                        SELECT id,message_id,conversation_id,rating,comment,created_at,updated_at
                        FROM policy_chat.t_feedback WHERE user_id=? AND message_id=?
                        """)) {
                    statement.setObject(1, userId);
                    statement.setObject(2, messageId);
                    try (var rs = statement.executeQuery()) {
                        rs.next();
                        view = feedbackView(rs);
                    }
                }
                connection.commit();
                return view;
            } catch (SQLException | RuntimeException e) {
                connection.rollback();
                throw e;
            }
        } catch (SQLException e) {
            throw storageError(e);
        }
    }

    public List<FeedbackView> listFeedback(UUID userId) {
        ensureSchema();
        try (Connection connection = connections.open();
             var statement = connection.prepareStatement("""
                     SELECT id,message_id,conversation_id,rating,comment,created_at,updated_at
                     FROM policy_chat.t_feedback WHERE user_id=? ORDER BY updated_at DESC, id LIMIT 500
                     """)) {
            statement.setObject(1, userId);
            List<FeedbackView> result = new ArrayList<>();
            try (var rs = statement.executeQuery()) {
                while (rs.next()) result.add(feedbackView(rs));
            }
            return result;
        } catch (SQLException e) {
            throw storageError(e);
        }
    }

    private static ConversationSummary summary(ResultSet rs) throws SQLException {
        return new ConversationSummary(rs.getString("id"), rs.getString("title"), rs.getString("mode"),
                instant(rs, "created_at"), instant(rs, "updated_at"));
    }

    private static FavoriteSummary favoriteSummary(ResultSet rs) throws SQLException {
        String preview = rs.getString("preview");
        preview = preview == null ? "" : preview.replaceAll("\\s+", " ").trim();
        return new FavoriteSummary(rs.getObject("id", UUID.class).toString(), rs.getString("title"),
                rs.getString("mode"), rs.getString("conversation_id"), preview,
                rs.getInt("message_count"), instant(rs, "created_at"));
    }

    private static String defaultFavoriteTitle(List<FavoriteMessage> messages) {
        String title = "";
        for (FavoriteMessage message : messages) {
            if ("USER".equals(message.role()) && message.content() != null && !message.content().isBlank()) {
                title = message.content();
                break;
            }
        }
        if (title.isBlank() && !messages.isEmpty()) title = messages.getFirst().content();
        title = title == null ? "" : title.replaceAll("\\s+", " ").trim();
        if (title.isEmpty()) title = "收藏对话";
        return title.length() > 40 ? title.substring(0, 40) : title;
    }

    private static FeedbackView feedbackView(ResultSet rs) throws SQLException {
        return new FeedbackView(rs.getObject("id", UUID.class).toString(),
                rs.getObject("message_id", UUID.class).toString(),
                rs.getString("conversation_id"), rs.getInt("rating"), rs.getString("comment"),
                instant(rs, "created_at"), instant(rs, "updated_at"));
    }

    private static String instant(ResultSet rs, String column) throws SQLException {
        java.sql.Timestamp value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant().toString();
    }

    private static String titleOf(String content) {
        String clean = content == null ? "" : content.replaceAll("\\s+", " ").trim();
        if (clean.isEmpty()) return "新对话";
        return clean.length() > 60 ? clean.substring(0, 60) : clean;
    }

    private static AuthFailure storageError(SQLException e) {
        return new AuthFailure(503, "CHAT_STORAGE_UNAVAILABLE", "会话存储暂时不可用，请稍后再试");
    }

    private static void execute(Connection connection, String sql) throws SQLException {
        try (var statement = connection.createStatement()) { statement.execute(sql); }
    }
}
