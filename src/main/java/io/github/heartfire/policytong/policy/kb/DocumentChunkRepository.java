package io.github.heartfire.policytong.policy.kb;

import io.github.heartfire.policytong.policy.document.CorpusFiles;
import io.github.heartfire.policytong.policy.document.PolicyCorpusRepository;
import io.github.heartfire.policytong.policy.ingestion.IngestTaskRepository.Connections;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/** 文档详情与分块管理持久层：分块查询、编辑、修订快照、回滚与向量索引状态。 */
public class DocumentChunkRepository {
    public record ChunkRow(UUID id, UUID versionId, UUID documentId, UUID kbId, int ordinal, String blockId,
                           String kind, String location, String text, String contextHeader, boolean enabled,
                           int revision, String indexStatus, String lastEditorId, String title, String sourceId) {
        Map<String, Object> view() {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", id.toString());
            item.put("ordinal", ordinal);
            item.put("blockId", blockId);
            item.put("kind", kind);
            item.put("location", location);
            item.put("text", text);
            item.put("contextHeader", contextHeader);
            item.put("isEnabled", enabled);
            item.put("contentRevision", revision);
            item.put("indexStatus", indexStatus);
            item.put("lastEditorId", lastEditorId);
            return item;
        }
    }

    public record RevisionRow(UUID id, int revision, String text, String contextHeader, boolean enabled,
                              String editorId, String editNote, String createdAt) { }

    private final Connections connections;

    public DocumentChunkRepository(Connections connections) {
        this.connections = connections;
    }

    public Map<String, Object> documentDetail(UUID kbId, UUID documentId) throws SQLException {
        try (Connection connection = connections.open(); PreparedStatement statement = connection.prepareStatement("""
                SELECT d.id, d.kb_id,
                       COALESCE(NULLIF(d.title,''), v.title, NULLIF(d.file_name,''), '未命名文档') AS title,
                       COALESCE(d.file_name,'') AS file_name, d.source_id, d.status, COALESCE(d.error_message,'') AS error_message,
                       d.created_at, d.updated_at, i.version_id, i.observed_at,
                       COALESCE(m.document_no,'') AS document_no, COALESCE(m.region,'') AS region,
                       COALESCE(m.category,'') AS category, m.issuing_organs::text AS issuing_organs,
                       m.publish_date::text AS publish_date, m.implementation_date::text AS implementation_date,
                       COALESCE(m.validity_status,'UNKNOWN') AS validity_status,
                       COALESCE(s.manifest_entry->>'final_url', s.url,
                           CASE WHEN d.source_id='user-upload' THEN 'upload://' || COALESCE(d.file_name,'') ELSE NULL END) AS url,
                       COALESCE((SELECT count(*) FROM policy_corpus.t_policy_chunk c WHERE c.version_id=i.version_id), 0) AS chunks,
                       COALESCE((SELECT count(*) FROM policy_corpus.t_policy_chunk c WHERE c.version_id=i.version_id AND c.is_enabled), 0) AS enabled_chunks,
                       t.id AS task_id, t.status AS task_status, t.attempts, t.error_message AS task_error
                FROM policy_corpus.t_policy_document d
                LEFT JOIN LATERAL (
                    SELECT version_id, metadata_id, capture_id, observed_at
                    FROM policy_corpus.t_document_index idx
                    WHERE idx.document_id = d.id ORDER BY idx.observed_at DESC LIMIT 1
                ) i ON TRUE
                LEFT JOIN policy_corpus.t_policy_version v ON v.id=i.version_id
                LEFT JOIN policy_corpus.t_policy_metadata_snapshot m ON m.id=i.metadata_id
                LEFT JOIN policy_corpus.t_source_capture s ON s.id=i.capture_id
                LEFT JOIN LATERAL (
                    SELECT id, status, attempts, error_message FROM policy_corpus.t_kb_document_task t
                    WHERE t.document_id=d.id ORDER BY t.created_at DESC LIMIT 1
                ) t ON TRUE
                WHERE d.id=? AND d.kb_id=? AND d.status <> 'DELETING'
                """)) {
            statement.setObject(1, documentId);
            statement.setObject(2, kbId);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) return null;
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("documentId", result.getObject("id", UUID.class).toString());
                out.put("kbId", result.getObject("kb_id", UUID.class).toString());
                out.put("title", result.getString("title"));
                out.put("fileName", result.getString("file_name"));
                String sourceId = result.getString("source_id");
                out.put("origin", "user-upload".equals(sourceId) ? "upload" : "collected");
                out.put("editable", "user-upload".equals(sourceId));
                out.put("status", result.getString("status"));
                out.put("errorMessage", result.getString("error_message"));
                out.put("createdAt", time(result.getObject("created_at", OffsetDateTime.class)));
                out.put("updatedAt", time(result.getObject("updated_at", OffsetDateTime.class)));
                UUID versionId = result.getObject("version_id", UUID.class);
                out.put("versionId", versionId == null ? null : versionId.toString());
                out.put("observedAt", time(result.getObject("observed_at", OffsetDateTime.class)));
                out.put("url", result.getString("url"));
                out.put("documentNo", result.getString("document_no"));
                out.put("region", result.getString("region"));
                out.put("category", result.getString("category"));
                out.put("issuingOrgans", result.getString("issuing_organs"));
                out.put("publishDate", result.getString("publish_date"));
                out.put("implementationDate", result.getString("implementation_date"));
                out.put("validityStatus", result.getString("validity_status"));
                out.put("chunkCount", result.getLong("chunks"));
                out.put("enabledChunkCount", result.getLong("enabled_chunks"));
                UUID taskId = result.getObject("task_id", UUID.class);
                out.put("taskId", taskId == null ? null : taskId.toString());
                out.put("taskStatus", result.getString("task_status"));
                out.put("attempts", result.getInt("attempts"));
                out.put("taskError", result.getString("task_error"));
                return out;
            }
        }
    }

    private static String time(OffsetDateTime value) { return value == null ? null : value.toString(); }

    public Map<String, Object> listChunks(UUID kbId, UUID documentId, int page, int size) throws SQLException {
        if (page < 1 || page > 10000) throw KbException.badRequest("INVALID_PAGE", "页码超出范围");
        if (size < 1 || size > 100) throw KbException.badRequest("INVALID_PAGE_SIZE", "每页条数需为 1 至 100");
        try (Connection connection = connections.open()) {
            UUID versionId = currentVersion(connection, kbId, documentId);
            Map<String, Object> out = new LinkedHashMap<>();
            if (versionId == null) {
                out.put("items", List.of());
                out.put("total", 0L);
                out.put("page", page);
                out.put("size", size);
                out.put("pages", 0);
                return out;
            }
            long total;
            try (PreparedStatement count = connection.prepareStatement(
                    "SELECT count(*) FROM policy_corpus.t_policy_chunk WHERE version_id=?")) {
                count.setObject(1, versionId);
                try (ResultSet result = count.executeQuery()) { result.next(); total = result.getLong(1); }
            }
            List<Map<String, Object>> items = new ArrayList<>();
            try (PreparedStatement statement = connection.prepareStatement("""
                    SELECT id, ordinal, block_id, kind, location, text, context_header, is_enabled,
                           content_revision, index_status, last_editor_id
                    FROM policy_corpus.t_policy_chunk
                    WHERE version_id=?
                    ORDER BY ordinal ASC
                    LIMIT ? OFFSET ?
                    """)) {
                statement.setObject(1, versionId);
                statement.setInt(2, size);
                statement.setInt(3, (page - 1) * size);
                try (ResultSet result = statement.executeQuery()) {
                    while (result.next()) {
                        Map<String, Object> item = new LinkedHashMap<>();
                        item.put("id", result.getObject("id", UUID.class).toString());
                        item.put("ordinal", result.getInt("ordinal"));
                        item.put("blockId", result.getString("block_id"));
                        item.put("kind", result.getString("kind"));
                        item.put("location", result.getString("location"));
                        item.put("text", result.getString("text"));
                        item.put("contextHeader", result.getString("context_header"));
                        item.put("isEnabled", result.getBoolean("is_enabled"));
                        item.put("contentRevision", result.getInt("content_revision"));
                        item.put("indexStatus", result.getString("index_status"));
                        item.put("lastEditorId", result.getString("last_editor_id"));
                        items.add(item);
                    }
                }
            }
            out.put("items", items);
            out.put("total", total);
            out.put("page", page);
            out.put("size", size);
            out.put("pages", total == 0 ? 0 : (total + size - 1) / size);
            return out;
        }
    }

    private static UUID currentVersion(Connection connection, UUID kbId, UUID documentId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT i.version_id FROM policy_corpus.t_policy_document d
                JOIN LATERAL (
                    SELECT version_id FROM policy_corpus.t_document_index idx
                    WHERE idx.document_id=d.id ORDER BY idx.observed_at DESC LIMIT 1
                ) i ON TRUE
                WHERE d.id=? AND d.kb_id=? AND d.status <> 'DELETING'
                """)) {
            statement.setObject(1, documentId);
            statement.setObject(2, kbId);
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? result.getObject(1, UUID.class) : null;
            }
        }
    }

    public Optional<ChunkRow> findChunk(UUID kbId, UUID documentId, UUID chunkId) throws SQLException {
        try (Connection connection = connections.open(); PreparedStatement statement = connection.prepareStatement("""
                SELECT c.id, c.version_id, d.id AS document_id, d.kb_id, c.ordinal, c.block_id, c.kind, c.location,
                       c.text, c.context_header, c.is_enabled, c.content_revision, c.index_status, c.last_editor_id,
                       COALESCE(NULLIF(d.title,''), v.title, d.file_name, '未命名文档') AS title, d.source_id
                FROM policy_corpus.t_policy_chunk c
                JOIN policy_corpus.t_policy_version v ON v.id=c.version_id
                JOIN policy_corpus.t_policy_document d ON d.id=v.document_id
                WHERE c.id=? AND d.id=? AND d.kb_id=?
                  AND EXISTS (SELECT 1 FROM policy_corpus.t_document_index i
                              WHERE i.document_id=d.id AND i.version_id=c.version_id)
                LIMIT 1
                """)) {
            statement.setObject(1, chunkId);
            statement.setObject(2, documentId);
            statement.setObject(3, kbId);
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? Optional.of(mapChunk(result)) : Optional.empty();
            }
        }
    }

    /** 保存分块编辑/禁用：先写修订快照，再更新分块并标记索引 PROCESSING；调用方随后重建向量。 */
    public ChunkRow updateChunk(UUID kbId, UUID documentId, UUID chunkId, String text, Boolean isEnabled,
                                Integer expectedRevision, String editorId, String note) throws SQLException {
        try (Connection connection = connections.open()) {
            connection.setAutoCommit(false);
            try {
                exec(connection, "SELECT pg_advisory_xact_lock(?)", chunkId.getMostSignificantBits());
                ChunkRow current;
                try (PreparedStatement select = connection.prepareStatement("""
                        SELECT c.id, c.version_id, d.id AS document_id, d.kb_id, c.ordinal, c.block_id, c.kind, c.location,
                               c.text, c.context_header, c.is_enabled, c.content_revision, c.index_status, c.last_editor_id,
                               COALESCE(NULLIF(d.title,''), v.title, d.file_name, '未命名文档') AS title, d.source_id
                        FROM policy_corpus.t_policy_chunk c
                        JOIN policy_corpus.t_policy_version v ON v.id=c.version_id
                        JOIN policy_corpus.t_policy_document d ON d.id=v.document_id
                        WHERE c.id=? AND d.id=? AND d.kb_id=?
                          AND EXISTS (SELECT 1 FROM policy_corpus.t_document_index i
                                      WHERE i.document_id=d.id AND i.version_id=c.version_id)
                        FOR UPDATE OF c
                        """)) {
                    select.setObject(1, chunkId);
                    select.setObject(2, documentId);
                    select.setObject(3, kbId);
                    try (ResultSet result = select.executeQuery()) {
                        if (!result.next()) throw KbException.notFound("分块不存在");
                        current = mapChunk(result);
                    }
                }
                if (!"user-upload".equals(current.sourceId())) {
                    throw KbException.badRequest("DOC_NOT_EDITABLE", "采集入库文档的分块不支持编辑，请通过采集/后台维护");
                }
                if (expectedRevision != null && expectedRevision != current.revision()) {
                    throw KbException.conflict("CHUNK_REVISION_CONFLICT", "分块已被其他操作修改，请刷新后重试");
                }
                String newText = text == null ? current.text() : text.strip();
                if (newText.isEmpty()) throw KbException.badRequest("EMPTY_CHUNK", "分块内容不能为空");
                if (newText.length() > 20000) throw KbException.badRequest("CHUNK_TOO_LONG", "分块内容不能超过 20000 字符");
                boolean newEnabled = isEnabled == null ? current.enabled() : isEnabled;
                if (newText.equals(current.text()) && newEnabled == current.enabled()) {
                    connection.rollback();
                    return current;
                }
                try (PreparedStatement revision = connection.prepareStatement("""
                        INSERT INTO policy_corpus.t_policy_chunk_revision
                          (id, chunk_id, version_id, document_id, kb_id, revision, text, context_header,
                           is_enabled, editor_id, edit_note)
                        VALUES (?,?,?,?,?,?,?,?,?,?,?)
                        ON CONFLICT (chunk_id, revision) DO NOTHING
                        """)) {
                    revision.setObject(1, UUID.randomUUID());
                    revision.setObject(2, current.id());
                    revision.setObject(3, current.versionId());
                    revision.setObject(4, current.documentId());
                    revision.setObject(5, current.kbId());
                    revision.setInt(6, current.revision());
                    revision.setString(7, current.text());
                    revision.setString(8, current.contextHeader());
                    revision.setBoolean(9, current.enabled());
                    revision.setString(10, editorId == null ? "" : editorId);
                    revision.setString(11, note == null ? "" : note);
                    revision.executeUpdate();
                }
                String embeddingText = PolicyCorpusRepository.embeddingText(current.title(), current.contextHeader(), newText);
                try (PreparedStatement update = connection.prepareStatement("""
                        UPDATE policy_corpus.t_policy_chunk
                        SET text=?, embedding_text=?, is_enabled=?, content_revision=content_revision+1,
                            index_status='PROCESSING',
                            source_text=CASE WHEN source_text='' THEN ? ELSE source_text END,
                            last_editor_id=?, updated_at=clock_timestamp()
                        WHERE id=?
                        """)) {
                    update.setString(1, newText);
                    update.setString(2, embeddingText);
                    update.setBoolean(3, newEnabled);
                    update.setString(4, current.text());
                    update.setString(5, editorId == null ? "" : editorId);
                    update.setObject(6, chunkId);
                    update.executeUpdate();
                }
                connection.commit();
                return new ChunkRow(current.id(), current.versionId(), current.documentId(), current.kbId(),
                        current.ordinal(), current.blockId(), current.kind(), current.location(), newText,
                        current.contextHeader(), newEnabled, current.revision() + 1, "PROCESSING",
                        editorId == null ? "" : editorId, current.title(), current.sourceId());
            } catch (SQLException | RuntimeException e) {
                connection.rollback();
                throw e;
            }
        }
    }

    public void updateEmbeddingAndReady(ChunkRow chunk, float[] vector, PolicyCorpusRepository.Profile profile)
            throws SQLException {
        String literal = PolicyCorpusRepository.vectorLiteral(vector, profile.dimensions());
        try (Connection connection = connections.open()) {
            connection.setAutoCommit(false);
            try {
                exec(connection, """
                        INSERT INTO policy_corpus.t_policy_embedding(chunk_id, version_id, profile_id, dimensions, embedding)
                        VALUES (?,?,?,?,?::vector)
                        ON CONFLICT (chunk_id, profile_id) DO UPDATE SET
                          version_id=EXCLUDED.version_id, dimensions=EXCLUDED.dimensions, embedding=EXCLUDED.embedding
                        """, chunk.id(), chunk.versionId(), profile.id(), profile.dimensions(), literal);
                exec(connection, """
                        UPDATE policy_corpus.t_policy_chunk
                        SET index_status='READY', updated_at=clock_timestamp()
                        WHERE id=? AND content_revision=?
                        """, chunk.id(), chunk.revision());
                connection.commit();
            } catch (SQLException | RuntimeException e) {
                connection.rollback();
                throw e;
            }
        }
    }

    public void markIndexStatus(UUID chunkId, int revision, String status) throws SQLException {
        try (Connection connection = connections.open(); PreparedStatement statement = connection.prepareStatement("""
                UPDATE policy_corpus.t_policy_chunk
                SET index_status=?, updated_at=clock_timestamp()
                WHERE id=? AND content_revision=?
                """)) {
            statement.setString(1, status);
            statement.setObject(2, chunkId);
            statement.setInt(3, revision);
            statement.executeUpdate();
        }
    }

    public List<RevisionRow> revisions(UUID kbId, UUID documentId, UUID chunkId) throws SQLException {
        requireChunk(connections, kbId, documentId, chunkId);
        try (Connection connection = connections.open(); PreparedStatement statement = connection.prepareStatement("""
                SELECT id, revision, text, context_header, is_enabled, editor_id, edit_note, created_at
                FROM policy_corpus.t_policy_chunk_revision
                WHERE chunk_id=? ORDER BY revision DESC
                """)) {
            statement.setObject(1, chunkId);
            List<RevisionRow> list = new ArrayList<>();
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) {
                    list.add(new RevisionRow(result.getObject(1, UUID.class), result.getInt(2),
                            result.getString(3), result.getString(4), result.getBoolean(5),
                            result.getString(6), result.getString(7),
                            time(result.getObject(8, OffsetDateTime.class))));
                }
            }
            return list;
        }
    }

    public RevisionRow findRevision(UUID kbId, UUID documentId, UUID chunkId, int revision) throws SQLException {
        requireChunk(connections, kbId, documentId, chunkId);
        try (Connection connection = connections.open(); PreparedStatement statement = connection.prepareStatement("""
                SELECT id, revision, text, context_header, is_enabled, editor_id, edit_note, created_at
                FROM policy_corpus.t_policy_chunk_revision
                WHERE chunk_id=? AND revision=?
                """)) {
            statement.setObject(1, chunkId);
            statement.setInt(2, revision);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) throw KbException.notFound("历史版本不存在");
                return new RevisionRow(result.getObject(1, UUID.class), result.getInt(2),
                        result.getString(3), result.getString(4), result.getBoolean(5),
                        result.getString(6), result.getString(7),
                        time(result.getObject(8, OffsetDateTime.class)));
            }
        }
    }

    private static void requireChunk(Connections connections, UUID kbId, UUID documentId, UUID chunkId) throws SQLException {
        try (Connection connection = connections.open(); PreparedStatement statement = connection.prepareStatement("""
                SELECT 1 FROM policy_corpus.t_policy_chunk c
                JOIN policy_corpus.t_policy_version v ON v.id=c.version_id
                JOIN policy_corpus.t_policy_document d ON d.id=v.document_id
                WHERE c.id=? AND d.id=? AND d.kb_id=?
                """)) {
            statement.setObject(1, chunkId);
            statement.setObject(2, documentId);
            statement.setObject(3, kbId);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) throw KbException.notFound("分块不存在");
            }
        }
    }

    private static ChunkRow mapChunk(ResultSet result) throws SQLException {
        return new ChunkRow(result.getObject("id", UUID.class), result.getObject("version_id", UUID.class),
                result.getObject("document_id", UUID.class), result.getObject("kb_id", UUID.class),
                result.getInt("ordinal"), result.getString("block_id"), result.getString("kind"),
                result.getString("location"), result.getString("text"), result.getString("context_header"),
                result.getBoolean("is_enabled"), result.getInt("content_revision"),
                result.getString("index_status"), result.getString("last_editor_id"),
                result.getString("title"), result.getString("source_id"));
    }

    private static void exec(Connection connection, String sql, Object... args) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) {
                if (args[i] == null) statement.setNull(i + 1, Types.NULL);
                else statement.setObject(i + 1, args[i]);
            }
            statement.execute();
        }
    }
}
