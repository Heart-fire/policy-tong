package io.github.heartfire.policytong.policy.kb;

import io.github.heartfire.policytong.policy.document.CorpusFiles;
import io.github.heartfire.policytong.policy.ingestion.IngestTaskRepository.Connections;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** 知识库文档异步任务：受理、租约领取、重试/终态、取消、重解析与删除清理。 */
public class DocumentTaskRepository {
    public record Task(UUID id, UUID kbId, UUID documentId, String taskType, String status,
                       String payloadJson, int attempts, int maxAttempts) {
        public TaskPayload payload() { return TaskPayload.parse(payloadJson); }
    }

    public record TaskPayload(String fileName, String titleHint, String rawPath, String sha256, String datasetRoot) {
        static TaskPayload parse(String json) {
            try {
                var node = CorpusFiles.JSON.readTree(json == null ? "{}" : json);
                return new TaskPayload(node.path("fileName").asText(""), node.path("titleHint").asText(""),
                        node.path("rawPath").asText(""), node.path("sha256").asText(""),
                        node.path("datasetRoot").asText(""));
            } catch (Exception e) {
                throw new IllegalArgumentException("任务参数损坏", e);
            }
        }

        String toJson() {
            var node = CorpusFiles.JSON.createObjectNode()
                    .put("fileName", fileName == null ? "" : fileName)
                    .put("titleHint", titleHint == null ? "" : titleHint)
                    .put("rawPath", rawPath == null ? "" : rawPath)
                    .put("sha256", sha256 == null ? "" : sha256)
                    .put("datasetRoot", datasetRoot == null ? "" : datasetRoot);
            return node.toString();
        }
    }

    public record QueuedResult(boolean duplicate, UUID documentId, UUID taskId, String status, String title) { }

    private final Connections connections;

    public DocumentTaskRepository(Connections connections) {
        this.connections = connections;
    }

    /** 上传受理：保存待处理文档并创建 UPLOAD 任务；同知识库同文件哈希幂等复用。 */
    public QueuedResult enqueueUpload(UUID kbId, String fileName, String titleHint, String sha256,
                                       String rawPath, String datasetRoot) throws SQLException {
        String identityKey = "upload:" + kbId + ":" + sha256;
        UUID documentId = CorpusFiles.id("user-upload\n" + identityKey);
        String payload = new TaskPayload(fileName, titleHint, rawPath, sha256, datasetRoot).toJson();
        try (Connection connection = connections.open()) {
            connection.setAutoCommit(false);
            try {
                lockDocument(connection, documentId);
                Existing existing = findDocument(connection, kbId, identityKey);
                if (existing != null) {
                    if ("COMPLETED".equals(existing.status())) {
                        connection.rollback();
                        return new QueuedResult(true, existing.id(), null, "COMPLETED", existing.title());
                    }
                    if ("PENDING".equals(existing.status()) || "PROCESSING".equals(existing.status())) {
                        UUID activeTask = activeTask(connection, existing.id());
                        connection.rollback();
                        return new QueuedResult(true, existing.id(), activeTask, existing.status(), existing.title());
                    }
                    // FAILED / CANCELLED：复用同一文档重新入队
                    updateDocumentPending(connection, existing.id(), fileName, titleHint);
                    UUID taskId = insertTask(connection, kbId, existing.id(), "UPLOAD", payload);
                    connection.commit();
                    return new QueuedResult(false, existing.id(), taskId, "PENDING", existing.title());
                }
                String initialTitle = titleHint == null || titleHint.isBlank()
                        ? stripExtension(fileName) : titleHint.strip();
                try (PreparedStatement insert = connection.prepareStatement("""
                        INSERT INTO policy_corpus.t_policy_document
                          (id,source_id,identity_key,identity_basis,kb_id,title,file_name,status,error_message,updated_at)
                        VALUES (?,?,?,'EXTERNAL_ID',?,?,?,'PENDING','',clock_timestamp())
                        """)) {
                    insert.setObject(1, documentId);
                    insert.setString(2, "user-upload");
                    insert.setString(3, identityKey);
                    insert.setObject(4, kbId);
                    insert.setString(5, initialTitle);
                    insert.setString(6, fileName == null ? "" : fileName);
                    insert.executeUpdate();
                }
                UUID taskId = insertTask(connection, kbId, documentId, "UPLOAD", payload);
                connection.commit();
                return new QueuedResult(false, documentId, taskId, "PENDING", initialTitle);
            } catch (SQLException | RuntimeException e) {
                connection.rollback();
                throw e;
            }
        }
    }

    /** 重新解析已完成/失败/取消的上传文档：复用原任务参数入队 REPARSE 任务。 */
    public QueuedResult enqueueReparse(UUID kbId, UUID documentId) throws SQLException {
        try (Connection connection = connections.open()) {
            connection.setAutoCommit(false);
            try {
                lockDocument(connection, documentId);
                DocumentRow doc = requireEditableDocument(connection, kbId, documentId);
                UUID active = activeTask(connection, documentId);
                if (active != null) {
                    connection.rollback();
                    return new QueuedResult(true, documentId, active, doc.status(), doc.title());
                }
                String payload = latestPayload(connection, documentId);
                if (payload == null) {
                    throw KbException.conflict("NO_SOURCE_FILE", "未找到原始文件记录，无法重新解析");
                }
                TaskPayload parsed = TaskPayload.parse(payload);
                String titleHint = doc.title() == null || doc.title().isBlank() ? parsed.titleHint() : doc.title();
                String nextPayload = new TaskPayload(parsed.fileName(), titleHint, parsed.rawPath(),
                        parsed.sha256(), parsed.datasetRoot()).toJson();
                try (PreparedStatement update = connection.prepareStatement("""
                        UPDATE policy_corpus.t_policy_document
                        SET status='PENDING', error_message='', updated_at=clock_timestamp()
                        WHERE id=?
                        """)) {
                    update.setObject(1, documentId);
                    update.executeUpdate();
                }
                UUID taskId = insertTask(connection, kbId, documentId, "REPARSE", nextPayload);
                connection.commit();
                return new QueuedResult(false, documentId, taskId, "PENDING", doc.title());
            } catch (SQLException | RuntimeException e) {
                connection.rollback();
                throw e;
            }
        }
    }

    /** 取消待处理/处理中的文档任务；任务终态后不能取消。 */
    public boolean cancel(UUID kbId, UUID documentId) throws SQLException {
        try (Connection connection = connections.open()) {
            connection.setAutoCommit(false);
            try {
                lockDocument(connection, documentId);
                DocumentRow doc = requireEditableDocument(connection, kbId, documentId);
                if (!"PENDING".equals(doc.status()) && !"PROCESSING".equals(doc.status())) {
                    connection.rollback();
                    return false;
                }
                try (PreparedStatement task = connection.prepareStatement("""
                        UPDATE policy_corpus.t_kb_document_task
                        SET status='CANCELLED', lease_owner='', lease_until=NULL,
                            error_message='用户取消', finished_at=clock_timestamp(), updated_at=clock_timestamp()
                        WHERE document_id=? AND status IN ('PENDING','RUNNING')
                        """)) {
                    task.setObject(1, documentId);
                    task.executeUpdate();
                }
                try (PreparedStatement docStmt = connection.prepareStatement("""
                        UPDATE policy_corpus.t_policy_document
                        SET status='CANCELLED', error_message='', updated_at=clock_timestamp()
                        WHERE id=?
                        """)) {
                    docStmt.setObject(1, documentId);
                    docStmt.executeUpdate();
                }
                connection.commit();
                return true;
            } catch (SQLException | RuntimeException e) {
                connection.rollback();
                throw e;
            }
        }
    }

    /** 删除单个上传文档的索引、分块、向量、版本、任务与文档行，返回待删除的原始对象路径。 */
    public List<String> deleteDocument(UUID kbId, UUID documentId) throws SQLException {
        try (Connection connection = connections.open()) {
            connection.setAutoCommit(false);
            try {
                lockDocument(connection, documentId);
                DocumentRow doc = requireEditableDocument(connection, kbId, documentId);
                if ("DELETING".equals(doc.status())) {
                    connection.rollback();
                    return List.of();
                }
                Set<String> rawPaths = rawPaths(connection, documentId);
                List<UUID> captureIds = new ArrayList<>();
                try (PreparedStatement stmt = connection.prepareStatement(
                        "SELECT id FROM policy_corpus.t_source_capture WHERE source_id='user-upload' AND version_id IN "
                                + "(SELECT id FROM policy_corpus.t_policy_version WHERE document_id=?)")) {
                    stmt.setObject(1, documentId);
                    try (ResultSet result = stmt.executeQuery()) {
                        while (result.next()) captureIds.add(result.getObject(1, UUID.class));
                    }
                }
                exec(connection, "UPDATE policy_corpus.t_source_capture SET version_id=NULL WHERE version_id IN (SELECT id FROM policy_corpus.t_policy_version WHERE document_id=?)", documentId);
                exec(connection, "DELETE FROM policy_corpus.t_document_index WHERE document_id=?", documentId);
                exec(connection, "DELETE FROM policy_corpus.t_policy_attachment WHERE parent_document_id=? OR document_id=?", documentId, documentId);
                exec(connection, "DELETE FROM policy_corpus.t_policy_embedding WHERE version_id IN (SELECT id FROM policy_corpus.t_policy_version WHERE document_id=?)", documentId);
                exec(connection, "DELETE FROM policy_corpus.t_policy_chunk WHERE version_id IN (SELECT id FROM policy_corpus.t_policy_version WHERE document_id=?)", documentId);
                exec(connection, "DELETE FROM policy_corpus.t_policy_metadata_snapshot WHERE document_id=?", documentId);
                exec(connection, "DELETE FROM policy_corpus.t_policy_version WHERE document_id=?", documentId);
                for (UUID captureId : captureIds) exec(connection, "DELETE FROM policy_corpus.t_source_capture WHERE id=?", captureId);
                exec(connection, "DELETE FROM policy_corpus.t_kb_document_task WHERE document_id=?", documentId);
                exec(connection, "DELETE FROM policy_corpus.t_policy_document WHERE id=?", documentId);
                connection.commit();
                return List.copyOf(rawPaths);
            } catch (SQLException | RuntimeException e) {
                connection.rollback();
                throw e;
            }
        }
    }

    /** 领取一个可执行任务；过期且达到重试上限的租约先收敛为 FAILED。 */
    public Optional<Task> claimNext(String owner, Duration lease) throws SQLException {
        long leaseMillis = Math.max(1000, lease.toMillis());
        try (Connection connection = connections.open()) {
            connection.setAutoCommit(false);
            try {
                List<UUID> exhaustedDocs = new ArrayList<>();
                try (PreparedStatement expire = connection.prepareStatement("""
                        UPDATE policy_corpus.t_kb_document_task
                        SET status='FAILED', error_message='任务执行超时', lease_owner='', lease_until=NULL,
                            finished_at=clock_timestamp(), updated_at=clock_timestamp()
                        WHERE status='RUNNING' AND lease_until < clock_timestamp() AND attempts >= max_attempts
                        RETURNING document_id
                        """); ResultSet result = expire.executeQuery()) {
                    while (result.next()) exhaustedDocs.add(result.getObject(1, UUID.class));
                }
                for (UUID docId : exhaustedDocs) {
                    try (PreparedStatement failDoc = connection.prepareStatement("""
                            UPDATE policy_corpus.t_policy_document
                            SET status='FAILED', error_message='任务执行超时', updated_at=clock_timestamp()
                            WHERE id=? AND status='PROCESSING'
                            """)) {
                        failDoc.setObject(1, docId);
                        failDoc.executeUpdate();
                    }
                }
                Task task = null;
                try (PreparedStatement claim = connection.prepareStatement("""
                        WITH candidate AS (
                            SELECT id FROM policy_corpus.t_kb_document_task
                            WHERE attempts < max_attempts
                              AND (status='PENDING' OR (status='RUNNING' AND lease_until < clock_timestamp()))
                            ORDER BY created_at ASC
                            LIMIT 1 FOR UPDATE SKIP LOCKED
                        )
                        UPDATE policy_corpus.t_kb_document_task t
                        SET status='RUNNING', attempts=t.attempts+1, lease_owner=?,
                            lease_until=clock_timestamp() + (? * interval '1 millisecond'),
                            updated_at=clock_timestamp()
                        FROM candidate WHERE t.id=candidate.id
                        RETURNING t.id,t.kb_id,t.document_id,t.task_type,t.status,t.payload::text,t.attempts,t.max_attempts
                        """)) {
                    claim.setString(1, owner);
                    claim.setLong(2, leaseMillis);
                    try (ResultSet result = claim.executeQuery()) {
                        if (result.next()) {
                            task = new Task(result.getObject(1, UUID.class), result.getObject(2, UUID.class),
                                    result.getObject(3, UUID.class), result.getString(4), result.getString(5),
                                    result.getString(6), result.getInt(7), result.getInt(8));
                        }
                    }
                }
                connection.commit();
                return Optional.ofNullable(task);
            } catch (SQLException | RuntimeException e) {
                connection.rollback();
                throw e;
            }
        }
    }

    public boolean markProcessing(UUID documentId) throws SQLException {
        try (Connection connection = connections.open(); PreparedStatement statement = connection.prepareStatement("""
                UPDATE policy_corpus.t_policy_document
                SET status='PROCESSING', error_message='', updated_at=clock_timestamp()
                WHERE id=? AND status IN ('PENDING','PROCESSING')
                """)) {
            statement.setObject(1, documentId);
            return statement.executeUpdate() == 1;
        }
    }

    public boolean renewLease(UUID taskId, String owner, Duration lease) throws SQLException {
        try (Connection connection = connections.open(); PreparedStatement statement = connection.prepareStatement("""
                UPDATE policy_corpus.t_kb_document_task
                SET lease_until=clock_timestamp() + (? * interval '1 millisecond'), updated_at=clock_timestamp()
                WHERE id=? AND status='RUNNING' AND lease_owner=?
                """)) {
            statement.setLong(1, Math.max(1000, lease.toMillis()));
            statement.setObject(2, taskId);
            statement.setString(3, owner);
            return statement.executeUpdate() == 1;
        }
    }

    public boolean isRunning(UUID taskId, UUID documentId) throws SQLException {
        try (Connection connection = connections.open(); PreparedStatement statement = connection.prepareStatement("""
                SELECT 1 FROM policy_corpus.t_kb_document_task t
                JOIN policy_corpus.t_policy_document d ON d.id=t.document_id
                WHERE t.id=? AND t.document_id=? AND t.status='RUNNING' AND d.status='PROCESSING'
                """)) {
            statement.setObject(1, taskId);
            statement.setObject(2, documentId);
            try (ResultSet result = statement.executeQuery()) {
                return result.next();
            }
        }
    }

    public void completeTask(UUID taskId, UUID documentId) throws SQLException {
        try (Connection connection = connections.open()) {
            connection.setAutoCommit(false);
            try {
                exec(connection, """
                        UPDATE policy_corpus.t_kb_document_task
                        SET status='COMPLETED', lease_owner='', lease_until=NULL, error_message='',
                            finished_at=clock_timestamp(), updated_at=clock_timestamp()
                        WHERE id=?
                        """, taskId);
                exec(connection, """
                        UPDATE policy_corpus.t_policy_document
                        SET status='COMPLETED', error_message='', updated_at=clock_timestamp()
                        WHERE id=? AND status <> 'CANCELLED'
                        """, documentId);
                connection.commit();
            } catch (SQLException | RuntimeException e) {
                connection.rollback();
                throw e;
            }
        }
    }

    /** 记录任务失败：可重试且未超上限回到 PENDING，否则任务与文档进入 FAILED。 */
    public void failTask(Task task, String error, boolean retryable) throws SQLException {
        String message = error == null || error.isBlank() ? "文档处理失败" : error;
        if (message.length() > 1000) message = message.substring(0, 1000);
        boolean willRetry = retryable && task.attempts() < task.maxAttempts();
        try (Connection connection = connections.open()) {
            connection.setAutoCommit(false);
            try {
                if (willRetry) {
                    exec(connection, """
                            UPDATE policy_corpus.t_kb_document_task
                            SET status='PENDING', lease_owner='', lease_until=NULL, error_message=?,
                                updated_at=clock_timestamp()
                            WHERE id=? AND status='RUNNING'
                            """, message, task.id());
                    exec(connection, """
                            UPDATE policy_corpus.t_policy_document
                            SET status='PENDING', error_message='', updated_at=clock_timestamp()
                            WHERE id=? AND status='PROCESSING'
                            """, task.documentId());
                } else {
                    exec(connection, """
                            UPDATE policy_corpus.t_kb_document_task
                            SET status='FAILED', lease_owner='', lease_until=NULL, error_message=?,
                                finished_at=clock_timestamp(), updated_at=clock_timestamp()
                            WHERE id=?
                            """, message, task.id());
                    exec(connection, """
                            UPDATE policy_corpus.t_policy_document
                            SET status='FAILED', error_message=?, updated_at=clock_timestamp()
                            WHERE id=? AND status IN ('PENDING','PROCESSING')
                            """, message, task.documentId());
                }
                connection.commit();
            } catch (SQLException | RuntimeException e) {
                connection.rollback();
                throw e;
            }
        }
    }

    private record Existing(UUID id, String status, String title) { }

    private record DocumentRow(UUID id, UUID kbId, String sourceId, String status, String title, String fileName) { }

    private static void lockDocument(Connection connection, UUID documentId) throws SQLException {
        exec(connection, "SELECT pg_advisory_xact_lock(?)", documentId.getMostSignificantBits());
    }

    private static Existing findDocument(Connection connection, UUID kbId, String identityKey) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT d.id, d.status,
                       COALESCE(NULLIF(d.title,''),
                           (SELECT v.title FROM policy_corpus.t_document_index i
                            JOIN policy_corpus.t_policy_version v ON v.id=i.version_id
                            WHERE i.document_id=d.id ORDER BY i.observed_at DESC LIMIT 1),
                           d.file_name, '未命名文档')
                FROM policy_corpus.t_policy_document d
                WHERE d.source_id='user-upload' AND d.identity_key=? AND d.kb_id=?
                """)) {
            statement.setString(1, identityKey);
            statement.setObject(2, kbId);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) return null;
                return new Existing(result.getObject(1, UUID.class), result.getString(2), result.getString(3));
            }
        }
    }

    private static DocumentRow requireEditableDocument(Connection connection, UUID kbId, UUID documentId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT id,kb_id,source_id,status,title,file_name
                FROM policy_corpus.t_policy_document WHERE id=? FOR UPDATE
                """)) {
            statement.setObject(1, documentId);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) throw KbException.notFound("文档不存在");
                DocumentRow row = new DocumentRow(result.getObject(1, UUID.class), result.getObject(2, UUID.class),
                        result.getString(3), result.getString(4), result.getString(5), result.getString(6));
                if (!kbId.equals(row.kbId())) throw KbException.notFound("文档不存在");
                if (!"user-upload".equals(row.sourceId())) {
                    throw KbException.badRequest("DOC_NOT_EDITABLE", "采集入库文档请通过采集与后台管理维护，不支持在知识库中删除或重解析");
                }
                return row;
            }
        }
    }

    private static UUID activeTask(Connection connection, UUID documentId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT id FROM policy_corpus.t_kb_document_task
                WHERE document_id=? AND status IN ('PENDING','RUNNING') LIMIT 1
                """)) {
            statement.setObject(1, documentId);
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? result.getObject(1, UUID.class) : null;
            }
        }
    }

    private static String latestPayload(Connection connection, UUID documentId) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT payload::text FROM policy_corpus.t_kb_document_task
                WHERE document_id=? ORDER BY created_at DESC LIMIT 1
                """)) {
            statement.setObject(1, documentId);
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? result.getString(1) : null;
            }
        }
    }

    private static Set<String> rawPaths(Connection connection, UUID documentId) throws SQLException {
        Set<String> paths = new LinkedHashSet<>();
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT payload::text FROM policy_corpus.t_kb_document_task WHERE document_id=?
                """)) {
            statement.setObject(1, documentId);
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) {
                    String rawPath = TaskPayload.parse(result.getString(1)).rawPath();
                    if (rawPath != null && !rawPath.isBlank()) paths.add(rawPath);
                }
            }
        }
        return paths;
    }

    private static UUID insertTask(Connection connection, UUID kbId, UUID documentId, String taskType, String payload)
            throws SQLException {
        UUID taskId = UUID.randomUUID();
        try (PreparedStatement insert = connection.prepareStatement("""
                INSERT INTO policy_corpus.t_kb_document_task
                  (id,kb_id,document_id,task_type,status,payload,max_attempts)
                VALUES (?,?,?,?,'PENDING',?::jsonb,3)
                """)) {
            insert.setObject(1, taskId);
            insert.setObject(2, kbId);
            insert.setObject(3, documentId);
            insert.setString(4, taskType);
            insert.setString(5, payload);
            insert.executeUpdate();
        } catch (SQLException e) {
            if ("23505".equals(e.getSQLState())) {
                UUID active = activeTask(connection, documentId);
                if (active != null) return active;
            }
            throw e;
        }
        return taskId;
    }

    private static void updateDocumentPending(Connection connection, UUID documentId, String fileName, String titleHint)
            throws SQLException {
        try (PreparedStatement update = connection.prepareStatement("""
                UPDATE policy_corpus.t_policy_document
                SET status='PENDING', error_message='',
                    file_name=CASE WHEN ?='' THEN file_name ELSE ? END,
                    title=CASE WHEN ?='' THEN title ELSE ? END,
                    updated_at=clock_timestamp()
                WHERE id=?
                """)) {
            String name = fileName == null ? "" : fileName;
            String title = titleHint == null ? "" : titleHint.strip();
            update.setString(1, name); update.setString(2, name);
            update.setString(3, title); update.setString(4, title);
            update.setObject(5, documentId);
            update.executeUpdate();
        }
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

    @SuppressWarnings("unused")
    private static OffsetDateTime now() { return OffsetDateTime.now(); }

    private static String stripExtension(String fileName) {
        String name = fileName == null ? "" : fileName;
        int dot = name.lastIndexOf('.');
        String value = dot > 0 ? name.substring(0, dot) : name;
        value = value.strip();
        return value.isEmpty() ? "未命名文档" : (value.length() > 200 ? value.substring(0, 200) : value);
    }
}
