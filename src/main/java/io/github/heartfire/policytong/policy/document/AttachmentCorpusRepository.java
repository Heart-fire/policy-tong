package io.github.heartfire.policytong.policy.document;

import io.github.heartfire.policytong.policy.ingestion.IngestTask;
import io.github.heartfire.policytong.policy.kb.KnowledgeBase;
import io.github.heartfire.policytong.policy.ingestion.IngestTaskRepository.Connections;
import io.github.heartfire.policytong.policy.parsing.HtmlPolicyParser;
import io.github.heartfire.policytong.policy.parsing.ParsedAttachment;

import java.io.IOException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * 附件解析任务的事务发布边界。解析与向量计算都在事务外完成，
 * 这里只在短事务内完成租约校验、附件发布指针更新与任务终态提交。
 */
public final class AttachmentCorpusRepository {
    public enum FinalizeOutcome { PUBLISHED, PARSED, OUTCOME_RECORDED, LEASE_LOST, ATTACHMENT_CHANGED }

    public record AttachmentRecord(UUID id, String sourceId, UUID parentDocumentId, UUID parentVersionId,
                                   String attachmentUrl, String anchorText, String rawPath, String rawSha256,
                                   String contentType, long sizeBytes, OffsetDateTime observedAt, String status,
                                   String parserRecipe, String mimeType, UUID documentId, UUID versionId,
                                   String metadata, String errorMessage, UUID parentCaptureId,
                                   String parentTitle, String datasetRoot) {
    }

    private final Connections connections;

    public AttachmentCorpusRepository(Connections connections) {
        this.connections = connections;
    }

    public Optional<AttachmentRecord> find(UUID id) throws SQLException {
        try (Connection connection = connections.open(); var statement = connection.prepareStatement(selectSql() + " WHERE a.id = ?")) {
            statement.setObject(1, id);
            try (var result = statement.executeQuery()) {
                return result.next() ? Optional.of(map(result)) : Optional.empty();
            }
        }
    }

    public List<AttachmentRecord> listByCapture(UUID captureId) throws SQLException {
        List<AttachmentRecord> list = new ArrayList<>();
        try (Connection connection = connections.open(); var statement = connection.prepareStatement(
                selectSql() + " WHERE pv.origin_capture_id = ? ORDER BY a.created_at, a.id")) {
            statement.setObject(1, captureId);
            try (var result = statement.executeQuery()) {
                while (result.next()) {
                    list.add(map(result));
                }
            }
        }
        return List.copyOf(list);
    }

    /** 供 Spring 后台调度扫描可入队附件：待解析或仅解析未向量发布。 */
    public List<AttachmentRecord> listForEnqueue(int limit) throws SQLException {
        if (limit < 1 || limit > 1_000) {
            throw new IllegalArgumentException("附件扫描条数必须为 1 至 1000");
        }
        List<AttachmentRecord> list = new ArrayList<>();
        try (Connection connection = connections.open(); var statement = connection.prepareStatement(
                selectSql() + " WHERE a.status IN ('PENDING', 'PARSED') ORDER BY a.updated_at, a.id LIMIT ?")) {
            statement.setInt(1, limit);
            try (var result = statement.executeQuery()) {
                while (result.next()) {
                    list.add(map(result));
                }
            }
        }
        return List.copyOf(list);
    }

    private static String selectSql() {
        return """
                SELECT a.id, a.source_id, a.parent_document_id, a.parent_version_id, a.attachment_url, a.anchor_text,
                       a.raw_path, a.raw_sha256, a.content_type, a.size_bytes, a.observed_at, a.status,
                       a.parser_recipe, a.mime_type, a.document_id, a.version_id, a.metadata::text AS metadata,
                       a.error_message, pv.origin_capture_id, pv.title AS parent_title, s.dataset_root
                FROM policy_corpus.t_policy_attachment a
                JOIN policy_corpus.t_policy_version pv ON pv.id = a.parent_version_id
                JOIN policy_corpus.t_source_capture s ON s.id = pv.origin_capture_id
                """;
    }

    private static AttachmentRecord map(java.sql.ResultSet result) throws SQLException {
        return new AttachmentRecord(
                result.getObject("id", UUID.class), result.getString("source_id"),
                result.getObject("parent_document_id", UUID.class), result.getObject("parent_version_id", UUID.class),
                result.getString("attachment_url"), result.getString("anchor_text"),
                result.getString("raw_path"), result.getString("raw_sha256").strip(),
                result.getString("content_type"), result.getLong("size_bytes"),
                result.getObject("observed_at", OffsetDateTime.class), result.getString("status"),
                result.getString("parser_recipe"), result.getString("mime_type"),
                result.getObject("document_id", UUID.class), result.getObject("version_id", UUID.class),
                result.getString("metadata"), result.getString("error_message"),
                result.getObject("origin_capture_id", UUID.class), result.getString("parent_title"),
                result.getString("dataset_root"));
    }

    /** 解析成功后带向量发布：校验租约、校验附件原件未变化，原子写入版本/片段/向量/发布指针并完成任务。 */
    public FinalizeOutcome publish(IngestTask task, AttachmentRecord record, PolicyCorpusRepository.Profile profile,
                                   ParsedAttachment parsed, List<float[]> vectors, String metadataJson,
                                   String markdownKey, String markdownSha256) throws SQLException, IOException {
        if (vectors == null || vectors.size() != parsed.blocks().size()) {
            throw new IllegalArgumentException("向量与片段数量不一致");
        }
        for (float[] vector : vectors) {
            PolicyCorpusRepository.vectorLiteral(vector, profile.dimensions());
        }
        UUID documentId = attachmentDocumentId(record);
        String identityKey = "attachment:" + record.attachmentUrl();
        try (Connection connection = connections.open()) {
            connection.setAutoCommit(false);
            try {
                // 同一附件文档的并发发布按文档串行，避免发布指针互相覆盖。
                execute(connection, "SELECT pg_advisory_xact_lock(?)", documentId.getMostSignificantBits());
                if (!lockLease(connection, task)) {
                    connection.rollback();
                    return FinalizeOutcome.LEASE_LOST;
                }
                if (!lockAttachmentMatches(connection, record)) {
                    rejectTask(connection, task, "ATTACHMENT_CHANGED");
                    connection.commit();
                    return FinalizeOutcome.ATTACHMENT_CHANGED;
                }
                PolicyCorpusRepository.ensureProfile(connection, profile);
                execute(connection, """
                        INSERT INTO policy_corpus.t_policy_document(id, source_id, identity_key, identity_basis, kb_id)
                        VALUES(?,?,?, 'SOURCE_URL', ?) ON CONFLICT DO NOTHING
                        """, documentId, record.sourceId(), identityKey, parentKbId(connection, record.parentDocumentId()));
                UUID versionId = writeVersionAndChunks(connection, documentId, record, parsed, profile,
                        vectors, identityKey).versionId();
                UUID metadataId = PolicyCorpusRepository.ensureMetadataSnapshot(connection, record.sourceId(),
                        documentId, inheritedMetadata(connection, record.parentCaptureId()), record.parentCaptureId(),
                        record.observedAt());
                execute(connection, """
                        UPDATE policy_corpus.t_policy_attachment
                        SET status='INDEXED', parser_recipe=?, mime_type=?, document_id=?, version_id=?,
                            metadata=?::jsonb, error_message=NULL, updated_at=clock_timestamp()
                        WHERE id=? AND raw_sha256=?
                        """, parsed.recipe(), stringMetadata(parsed.metadata(), "mimeType"), documentId, versionId,
                        metadataJson, record.id(), record.rawSha256());
                execute(connection, """
                        INSERT INTO policy_corpus.t_document_index(document_id, profile_id, version_id, metadata_id, capture_id, observed_at)
                        VALUES(?,?,?,?,?,?) ON CONFLICT(document_id, profile_id) DO UPDATE SET
                            version_id=EXCLUDED.version_id, metadata_id=EXCLUDED.metadata_id,
                            capture_id=EXCLUDED.capture_id, observed_at=EXCLUDED.observed_at
                        WHERE policy_corpus.t_document_index.observed_at <= EXCLUDED.observed_at
                        """, documentId, profile.id(), versionId, metadataId, record.parentCaptureId(), record.observedAt());
                Map<String, Object> result = new LinkedHashMap<>();
                result.put("attachmentId", record.id().toString());
                result.put("status", "INDEXED");
                result.put("documentId", documentId.toString());
                result.put("versionId", versionId.toString());
                result.put("chunkCount", parsed.blocks().size());
                result.put("recipe", parsed.recipe());
                result.put("markdownKey", markdownKey);
                result.put("markdownSha256", markdownSha256);
                finishTask(connection, task, "SUCCEEDED", CorpusFiles.JSON.writeValueAsString(result), null);
                connection.commit();
                return FinalizeOutcome.PUBLISHED;
            } catch (SQLException | RuntimeException | IOException e) {
                connection.rollback();
                throw e;
            }
        }
    }

    /** 仅解析入库（未配置向量模型）：保存版本与片段，不写发布指针，检索不可见。 */
    public FinalizeOutcome parseOnly(IngestTask task, AttachmentRecord record, ParsedAttachment parsed,
                                     String metadataJson, String markdownKey, String markdownSha256)
            throws SQLException, IOException {
        UUID documentId = attachmentDocumentId(record);
        String identityKey = "attachment:" + record.attachmentUrl();
        try (Connection connection = connections.open()) {
            connection.setAutoCommit(false);
            try {
                if (!lockLease(connection, task)) {
                    connection.rollback();
                    return FinalizeOutcome.LEASE_LOST;
                }
                if (!lockAttachmentMatches(connection, record)) {
                    rejectTask(connection, task, "ATTACHMENT_CHANGED");
                    connection.commit();
                    return FinalizeOutcome.ATTACHMENT_CHANGED;
                }
                execute(connection, """
                        INSERT INTO policy_corpus.t_policy_document(id, source_id, identity_key, identity_basis, kb_id)
                        VALUES(?,?,?, 'SOURCE_URL', ?) ON CONFLICT DO NOTHING
                        """, documentId, record.sourceId(), identityKey, parentKbId(connection, record.parentDocumentId()));
                UUID versionId = writeVersionAndChunks(connection, documentId, record, parsed, null, null, identityKey).versionId();
                execute(connection, """
                        UPDATE policy_corpus.t_policy_attachment
                        SET status=CASE WHEN status='INDEXED' THEN 'INDEXED' ELSE 'PARSED' END,
                            parser_recipe=?, mime_type=?, document_id=?,
                            version_id=CASE WHEN status='INDEXED' THEN version_id ELSE ? END,
                            metadata=?::jsonb, error_message=NULL, updated_at=clock_timestamp()
                        WHERE id=? AND raw_sha256=?
                        """, parsed.recipe(), stringMetadata(parsed.metadata(), "mimeType"), documentId, versionId,
                        metadataJson, record.id(), record.rawSha256());
                Map<String, Object> result = new LinkedHashMap<>();
                result.put("attachmentId", record.id().toString());
                result.put("status", "PARSED");
                result.put("documentId", documentId.toString());
                result.put("versionId", versionId.toString());
                result.put("chunkCount", parsed.blocks().size());
                result.put("recipe", parsed.recipe());
                result.put("markdownKey", markdownKey);
                result.put("markdownSha256", markdownSha256);
                finishTask(connection, task, "SUCCEEDED", CorpusFiles.JSON.writeValueAsString(result), null);
                connection.commit();
                return FinalizeOutcome.PARSED;
            } catch (SQLException | RuntimeException | IOException e) {
                connection.rollback();
                throw e;
            }
        }
    }

    /** 记录非发布结论：NEEDS_EXTERNAL_PARSE 任务成功；REJECTED 任务标记拒绝；均校验租约与原件哈希。 */
    public FinalizeOutcome recordOutcome(IngestTask task, AttachmentRecord record, String attachmentStatus,
                                         String mimeType, String recipe, String metadataJson,
                                         String errorMessage, String taskStatus, String errorCode)
            throws SQLException, IOException {
        if (!List.of("NEEDS_EXTERNAL_PARSE", "REJECTED", "FAILED").contains(attachmentStatus)) {
            throw new IllegalArgumentException("非法的附件终态：" + attachmentStatus);
        }
        if (!List.of("SUCCEEDED", "REJECTED", "FAILED").contains(taskStatus)) {
            throw new IllegalArgumentException("非法的任务终态：" + taskStatus);
        }
        try (Connection connection = connections.open()) {
            connection.setAutoCommit(false);
            try {
                if (!lockLease(connection, task)) {
                    connection.rollback();
                    return FinalizeOutcome.LEASE_LOST;
                }
                if (!lockAttachmentMatches(connection, record)) {
                    rejectTask(connection, task, "ATTACHMENT_CHANGED");
                    connection.commit();
                    return FinalizeOutcome.ATTACHMENT_CHANGED;
                }
                execute(connection, """
                        UPDATE policy_corpus.t_policy_attachment
                        SET status=?, parser_recipe=?, mime_type=?, metadata=?::jsonb, error_message=?, updated_at=clock_timestamp()
                        WHERE id=? AND raw_sha256=?
                        """, attachmentStatus, recipe, mimeType, metadataJson, errorMessage, record.id(), record.rawSha256());
                Map<String, Object> result = new LinkedHashMap<>();
                result.put("attachmentId", record.id().toString());
                result.put("status", attachmentStatus);
                result.put("mimeType", mimeType == null ? "" : mimeType);
                result.put("recipe", recipe == null ? "" : recipe);
                result.put("error", errorMessage == null ? "" : errorMessage);
                finishTask(connection, task, taskStatus, CorpusFiles.JSON.writeValueAsString(result), errorCode);
                connection.commit();
                return FinalizeOutcome.OUTCOME_RECORDED;
            } catch (SQLException | RuntimeException | IOException e) {
                connection.rollback();
                throw e;
            }
        }
    }

    /** 持久化 MinerU 批次号后再上传，租约过期或附件换原件时拒绝写入，避免旧任务续跑。 */
    public boolean recordMineruBatch(IngestTask task, AttachmentRecord record, String batchId, String fileName)
            throws SQLException {
        try (Connection connection = connections.open()) {
            connection.setAutoCommit(false);
            try {
                if (!lockLease(connection, task)) {
                    connection.rollback();
                    return false;
                }
                if (!lockAttachmentMatches(connection, record)) {
                    rejectTask(connection, task, "ATTACHMENT_CHANGED");
                    connection.commit();
                    return false;
                }
                execute(connection, """
                        UPDATE policy_corpus.t_policy_attachment
                        SET metadata = COALESCE(metadata, '{}'::jsonb)
                              || jsonb_build_object('mineruBatchId', ?::text, 'mineruFileName', ?::text),
                            updated_at = clock_timestamp()
                        WHERE id=? AND raw_sha256=?
                        """, batchId, fileName, record.id(), record.rawSha256());
                connection.commit();
                return true;
            } catch (SQLException | RuntimeException e) {
                connection.rollback();
                throw e;
            }
        }
    }

    /** 外部解析失败后清除批次号，下一次重试重新提交。 */
    public void clearMineruBatch(IngestTask task, AttachmentRecord record) throws SQLException {
        try (Connection connection = connections.open()) {
            connection.setAutoCommit(false);
            try {
                if (!lockLease(connection, task) || !lockAttachmentMatches(connection, record)) {
                    connection.rollback();
                    return;
                }
                execute(connection, """
                        UPDATE policy_corpus.t_policy_attachment
                        SET metadata = (COALESCE(metadata, '{}'::jsonb) - 'mineruBatchId' - 'mineruFileName'),
                            updated_at = clock_timestamp()
                        WHERE id=? AND raw_sha256=?
                        """, record.id(), record.rawSha256());
                connection.commit();
            } catch (SQLException | RuntimeException e) {
                connection.rollback();
                throw e;
            }
        }
    }

    /** 基础设施失败重试；达到最大次数时任务与附件收敛为 FAILED。 */
    public boolean retryOrFail(IngestTask task, Duration delay, String errorCode, AttachmentRecord record)
            throws SQLException {
        if (delay.isNegative()) {
            throw new IllegalArgumentException("重试间隔不能为负数");
        }
        try (Connection connection = connections.open()) {
            connection.setAutoCommit(false);
            try {
                if (!lockLease(connection, task)) {
                    connection.rollback();
                    return false;
                }
                boolean terminal = task.attempts() >= task.maxAttempts();
                execute(connection, """
                        UPDATE policy_ingestion.t_policy_ingest_task
                        SET status=?, next_attempt_at=clock_timestamp() + (? * interval '1 millisecond'),
                            last_error_code=?, lease_token=NULL, lease_expires_at=NULL, updated_at=clock_timestamp()
                        WHERE id=? AND status='RUNNING' AND lease_token=?
                        """, terminal ? "FAILED" : "RETRY_WAIT", delay.toMillis(), errorCode, task.id(), task.leaseToken());
                if (terminal && record != null) {
                    execute(connection, """
                            UPDATE policy_corpus.t_policy_attachment
                            SET status='FAILED', error_message=?, updated_at=clock_timestamp()
                            WHERE id=? AND raw_sha256=? AND status <> 'INDEXED'
                            """, errorCode, record.id(), record.rawSha256());
                }
                connection.commit();
                return true;
            } catch (SQLException | RuntimeException e) {
                connection.rollback();
                throw e;
            }
        }
    }

    /** 附件文档继承父文档所在知识库，避免跨库检索边界漂移。 */
    private static UUID parentKbId(Connection connection, UUID parentDocumentId) throws SQLException {
        if (parentDocumentId != null) {
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT kb_id FROM policy_corpus.t_policy_document WHERE id=?")) {
                statement.setObject(1, parentDocumentId);
                try (var result = statement.executeQuery()) {
                    if (result.next()) {
                        UUID kbId = result.getObject(1, UUID.class);
                        if (kbId != null) return kbId;
                    }
                }
            }
        }
        return KnowledgeBase.DEFAULT_ID;
    }

    private record WrittenVersion(UUID versionId, UUID metadataId) { }

    private WrittenVersion writeVersionAndChunks(Connection connection, UUID documentId, AttachmentRecord record,
                                                 ParsedAttachment parsed, PolicyCorpusRepository.Profile profile,
                                                 List<float[]> vectors, String identityKey) throws SQLException, IOException {
        UUID versionId = CorpusFiles.id(documentId + "\n" + parsed.recipe() + "\n" + parsed.contentHash());
        var metadata = inheritedMetadata(connection, record.parentCaptureId());
        PolicyCorpusRepository.insertVersion(connection, versionId, documentId, parsed.contentHash(), parsed.recipe(),
                record.parentCaptureId(), parsed.title(), CorpusFiles.JSON.writeValueAsString(parsed.blocks()), metadata);
        UUID metadataId = PolicyCorpusRepository.ensureMetadataSnapshot(connection, record.sourceId(), documentId,
                metadata, record.parentCaptureId(), record.observedAt());
        for (int i = 0; i < parsed.blocks().size(); i++) {
            HtmlPolicyParser.Block block = parsed.blocks().get(i);
            UUID chunkId = CorpusFiles.id(versionId + "\n" + i);
            execute(connection, """
                    INSERT INTO policy_corpus.t_policy_chunk(id,version_id,ordinal,block_id,kind,location,text,embedding_text)
                    VALUES(?,?,?,?,?,?,?,?) ON CONFLICT DO NOTHING
                    """, chunkId, versionId, i, block.id(), block.kind(), block.location(), block.text(),
                    PolicyCorpusRepository.embeddingText(parsed.title(), block.text()));
            if (profile != null) {
                execute(connection, """
                        INSERT INTO policy_corpus.t_policy_embedding(chunk_id,version_id,profile_id,dimensions,embedding)
                        VALUES(?,?,?,?,?::vector) ON CONFLICT DO NOTHING
                        """, chunkId, versionId, profile.id(), profile.dimensions(),
                        PolicyCorpusRepository.vectorLiteral(vectors.get(i), profile.dimensions()));
            }
        }
        return new WrittenVersion(versionId, metadataId);
    }

    private static PolicyCorpusRepository.VersionMetadata inheritedMetadata(Connection connection, UUID captureId)
            throws SQLException, IOException {
        if (captureId == null) return PolicyCorpusRepository.VersionMetadata.empty();
        try (var statement = connection.prepareStatement(
                "SELECT manifest_entry::text FROM policy_corpus.t_source_capture WHERE id=?")) {
            statement.setObject(1, captureId);
            try (var result = statement.executeQuery()) {
                if (!result.next()) return PolicyCorpusRepository.VersionMetadata.empty();
                return PolicyCorpusRepository.VersionMetadata.fromManifest(
                        CorpusFiles.JSON.readTree(result.getString(1)), false);
            }
        }
    }

    private static boolean lockLease(Connection connection, IngestTask task) throws SQLException {
        try (var statement = connection.prepareStatement("""
                SELECT status, lease_token, (lease_expires_at > clock_timestamp()) AS lease_valid
                FROM policy_ingestion.t_policy_ingest_task WHERE id = ? FOR UPDATE
                """)) {
            statement.setObject(1, task.id());
            try (var result = statement.executeQuery()) {
                if (!result.next()) {
                    return false;
                }
                return "RUNNING".equals(result.getString("status"))
                        && task.leaseToken() != null
                        && task.leaseToken().equals(result.getObject("lease_token", UUID.class))
                        && result.getBoolean("lease_valid");
            }
        }
    }

    /** 行锁并校验当前关联仍指向任务读取的原件哈希，防止旧任务覆盖新附件。 */
    private static boolean lockAttachmentMatches(Connection connection, AttachmentRecord record) throws SQLException {
        try (var statement = connection.prepareStatement(
                "SELECT raw_sha256 FROM policy_corpus.t_policy_attachment WHERE id = ? FOR UPDATE")) {
            statement.setObject(1, record.id());
            try (var result = statement.executeQuery()) {
                return result.next() && record.rawSha256().equals(result.getString(1).strip());
            }
        }
    }

    private static void rejectTask(Connection connection, IngestTask task, String errorCode) throws SQLException {
        execute(connection, """
                UPDATE policy_ingestion.t_policy_ingest_task
                SET status='REJECTED', last_error_code=?, lease_token=NULL, lease_expires_at=NULL,
                    updated_at=clock_timestamp()
                WHERE id=? AND status='RUNNING' AND lease_token=?
                """, errorCode, task.id(), task.leaseToken());
    }

    private static void finishTask(Connection connection, IngestTask task, String status, String result, String errorCode)
            throws SQLException {
        execute(connection, """
                UPDATE policy_ingestion.t_policy_ingest_task
                SET status=?, result=?::jsonb, last_error_code=?, lease_token=NULL, lease_expires_at=NULL,
                    updated_at=clock_timestamp()
                WHERE id=? AND status='RUNNING' AND lease_token=?
                """, status, result, errorCode, task.id(), task.leaseToken());
    }

    private static UUID attachmentDocumentId(AttachmentRecord record) {
        return CorpusFiles.id(record.sourceId() + "\nattachment:" + record.attachmentUrl());
    }

    private static String stringMetadata(Map<String, Object> metadata, String key) {
        Object value = metadata == null ? null : metadata.get(key);
        return value == null ? null : value.toString();
    }

    private static void execute(Connection connection, String sql, Object... parameters) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            for (int i = 0; i < parameters.length; i++) {
                statement.setObject(i + 1, parameters[i]);
            }
            statement.execute();
        }
    }
}
