package io.github.heartfire.policytong.policy.kb;

import io.github.heartfire.policytong.policy.ingestion.IngestTaskRepository.Connections;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** 知识库与成员持久层；只操作 policy_corpus 中知识库相关表与文档归属字段。 */
public class KnowledgeBaseRepository {
    public record Member(UUID kbId, UUID userId, KnowledgeBase.Role role, OffsetDateTime createdAt) { }

    public record Stats(long documentCount, long chunkCount) { }

    private final Connections connections;

    public KnowledgeBaseRepository(Connections connections) {
        this.connections = connections;
    }

    public List<KnowledgeBase> listNotDeleted() throws SQLException {
        try (Connection connection = connections.open(); PreparedStatement statement = connection.prepareStatement("""
                SELECT id,name,description,visibility,status,is_default,created_by,created_at,updated_at,deleted_at
                FROM policy_corpus.t_knowledge_base WHERE deleted_at IS NULL
                ORDER BY is_default DESC, created_at ASC, id ASC
                """)) {
            List<KnowledgeBase> list = new ArrayList<>();
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) list.add(map(result));
            }
            return List.copyOf(list);
        }
    }

    public Optional<KnowledgeBase> findById(UUID kbId) throws SQLException {
        try (Connection connection = connections.open(); PreparedStatement statement = connection.prepareStatement("""
                SELECT id,name,description,visibility,status,is_default,created_by,created_at,updated_at,deleted_at
                FROM policy_corpus.t_knowledge_base WHERE id=?
                """)) {
            statement.setObject(1, kbId);
            try (ResultSet result = statement.executeQuery()) {
                return result.next() ? Optional.of(map(result)) : Optional.empty();
            }
        }
    }

    public Map<UUID, KnowledgeBase.Role> memberRoles(UUID userId) throws SQLException {
        if (userId == null) return Map.of();
        try (Connection connection = connections.open(); PreparedStatement statement = connection.prepareStatement(
                "SELECT kb_id, role FROM policy_corpus.t_knowledge_base_member WHERE user_id=?")) {
            statement.setObject(1, userId);
            Map<UUID, KnowledgeBase.Role> roles = new LinkedHashMap<>();
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) {
                    KnowledgeBase.Role role = KnowledgeBase.Role.parse(result.getString(2));
                    if (role != null) roles.put(result.getObject(1, UUID.class), role);
                }
            }
            return Map.copyOf(roles);
        }
    }

    public Optional<KnowledgeBase.Role> memberRole(UUID kbId, UUID userId) throws SQLException {
        if (userId == null) return Optional.empty();
        try (Connection connection = connections.open(); PreparedStatement statement = connection.prepareStatement(
                "SELECT role FROM policy_corpus.t_knowledge_base_member WHERE kb_id=? AND user_id=?")) {
            statement.setObject(1, kbId);
            statement.setObject(2, userId);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) return Optional.empty();
                return Optional.ofNullable(KnowledgeBase.Role.parse(result.getString(1)));
            }
        }
    }

    public List<Member> listMembers(UUID kbId) throws SQLException {
        try (Connection connection = connections.open(); PreparedStatement statement = connection.prepareStatement(
                "SELECT kb_id,user_id,role,created_at FROM policy_corpus.t_knowledge_base_member WHERE kb_id=? ORDER BY created_at, user_id")) {
            statement.setObject(1, kbId);
            List<Member> list = new ArrayList<>();
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) {
                    KnowledgeBase.Role role = KnowledgeBase.Role.parse(result.getString(3));
                    if (role != null) list.add(new Member(result.getObject(1, UUID.class), result.getObject(2, UUID.class),
                            role, result.getObject(4, OffsetDateTime.class)));
                }
            }
            return List.copyOf(list);
        }
    }

    public KnowledgeBase create(UUID kbId, String name, String description, KnowledgeBase.Visibility visibility,
                                UUID createdBy) throws SQLException {
        try (Connection connection = connections.open()) {
            connection.setAutoCommit(false);
            try {
                try (PreparedStatement insert = connection.prepareStatement("""
                        INSERT INTO policy_corpus.t_knowledge_base
                            (id,name,description,visibility,status,is_default,created_by)
                        VALUES (?,?,?,?, 'ACTIVE', FALSE, ?)
                        """)) {
                    insert.setObject(1, kbId);
                    insert.setString(2, name);
                    insert.setString(3, description);
                    insert.setString(4, visibility.name());
                    if (createdBy == null) insert.setNull(5, Types.OTHER);
                    else insert.setObject(5, createdBy);
                    insert.executeUpdate();
                }
                if (createdBy != null) {
                    try (PreparedStatement member = connection.prepareStatement("""
                            INSERT INTO policy_corpus.t_knowledge_base_member(kb_id,user_id,role)
                            VALUES (?,?,'OWNER') ON CONFLICT (kb_id,user_id) DO UPDATE SET role='OWNER'
                            """)) {
                        member.setObject(1, kbId);
                        member.setObject(2, createdBy);
                        member.executeUpdate();
                    }
                }
                connection.commit();
                return findById(kbId).orElseThrow(() -> new IllegalStateException("知识库创建后未找到"));
            } catch (SQLException | RuntimeException e) {
                connection.rollback();
                throw e;
            }
        }
    }

    public void update(UUID kbId, String name, String description, KnowledgeBase.Visibility visibility) throws SQLException {
        try (Connection connection = connections.open(); PreparedStatement statement = connection.prepareStatement("""
                UPDATE policy_corpus.t_knowledge_base
                SET name=?, description=?, visibility=?, updated_at=clock_timestamp()
                WHERE id=? AND deleted_at IS NULL AND status='ACTIVE'
                """)) {
            statement.setString(1, name);
            statement.setString(2, description);
            statement.setString(3, visibility.name());
            statement.setObject(4, kbId);
            if (statement.executeUpdate() != 1) throw KbException.notFound("知识库不存在");
        }
    }

    public void upsertMember(UUID kbId, UUID userId, KnowledgeBase.Role role) throws SQLException {
        try (Connection connection = connections.open(); PreparedStatement statement = connection.prepareStatement("""
                INSERT INTO policy_corpus.t_knowledge_base_member(kb_id,user_id,role)
                VALUES (?,?,?)
                ON CONFLICT (kb_id,user_id) DO UPDATE SET role=EXCLUDED.role
                """)) {
            statement.setObject(1, kbId);
            statement.setObject(2, userId);
            statement.setString(3, role.name());
            statement.executeUpdate();
        }
    }

    public void removeMember(UUID kbId, UUID userId) throws SQLException {
        try (Connection connection = connections.open(); PreparedStatement statement = connection.prepareStatement(
                "DELETE FROM policy_corpus.t_knowledge_base_member WHERE kb_id=? AND user_id=?")) {
            statement.setObject(1, kbId);
            statement.setObject(2, userId);
            statement.executeUpdate();
        }
    }

    /** 先标记 DELETING，使问答与列表立刻不可见；清理失败时保留状态便于人工/后续重试。 */
    public void markDeleting(UUID kbId) throws SQLException {
        try (Connection connection = connections.open(); PreparedStatement statement = connection.prepareStatement("""
                UPDATE policy_corpus.t_knowledge_base
                SET status='DELETING', deleted_at=COALESCE(deleted_at, clock_timestamp()), updated_at=clock_timestamp()
                WHERE id=? AND is_default=FALSE
                """)) {
            statement.setObject(1, kbId);
            if (statement.executeUpdate() != 1) throw KbException.forbidden("默认知识库或不存在");
        }
    }

    /** 物理清理该库文档索引、附件关联、向量、分块、快照、版本与成员，最后删除知识库行。 */
    public void purge(UUID kbId) throws SQLException {
        try (Connection connection = connections.open()) {
            connection.setAutoCommit(false);
            try {
                try (PreparedStatement lock = connection.prepareStatement(
                        "SELECT is_default FROM policy_corpus.t_knowledge_base WHERE id=? FOR UPDATE")) {
                    lock.setObject(1, kbId);
                    try (ResultSet result = lock.executeQuery()) {
                        if (!result.next()) { connection.rollback(); return; }
                        if (result.getBoolean(1)) throw KbException.forbidden("默认知识库不可删除");
                    }
                }
                String docs = "SELECT id FROM policy_corpus.t_policy_document WHERE kb_id=?";
                String versions = "SELECT v.id FROM policy_corpus.t_policy_version v JOIN policy_corpus.t_policy_document d ON d.id=v.document_id WHERE d.kb_id=?";
                run(connection, "UPDATE policy_corpus.t_source_capture SET version_id=NULL WHERE version_id IN (" + versions + ")", kbId);
                run(connection, "DELETE FROM policy_corpus.t_document_index WHERE document_id IN (" + docs + ")", kbId);
                run(connection, "DELETE FROM policy_corpus.t_policy_attachment WHERE parent_document_id IN (" + docs + ") OR document_id IN (" + docs + ")", kbId, kbId);
                run(connection, "DELETE FROM policy_corpus.t_policy_embedding WHERE version_id IN (" + versions + ")", kbId);
                // 分块修订记录通过 kb_id 引用知识库，需先于知识库与分块清理，避免删除知识库时外键冲突。
                run(connection, "DELETE FROM policy_corpus.t_policy_chunk_revision WHERE kb_id=? OR document_id IN (" + docs + ")", kbId, kbId);
                run(connection, "DELETE FROM policy_corpus.t_policy_chunk WHERE version_id IN (" + versions + ")", kbId);
                run(connection, "DELETE FROM policy_corpus.t_policy_metadata_snapshot WHERE document_id IN (" + docs + ")", kbId);
                run(connection, "DELETE FROM policy_corpus.t_policy_version WHERE document_id IN (" + docs + ")", kbId);
                run(connection, "DELETE FROM policy_corpus.t_kb_document_task WHERE kb_id=? OR document_id IN (" + docs + ")", kbId, kbId);
                run(connection, "DELETE FROM policy_corpus.t_policy_document WHERE kb_id=?", kbId);
                run(connection, "DELETE FROM policy_corpus.t_knowledge_base_member WHERE kb_id=?", kbId);
                run(connection, "DELETE FROM policy_corpus.t_knowledge_base WHERE id=? AND is_default=FALSE", kbId);
                connection.commit();
            } catch (SQLException | RuntimeException e) {
                connection.rollback();
                throw e;
            }
        }
    }

    private static void run(Connection connection, String sql, UUID... ids) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            for (int i = 0; i < ids.length; i++) statement.setObject(i + 1, ids[i]);
            statement.executeUpdate();
        }
    }

    public Map<UUID, Stats> stats(List<UUID> kbIds) throws SQLException {
        if (kbIds.isEmpty()) return Map.of();
        try (Connection connection = connections.open(); PreparedStatement statement = connection.prepareStatement("""
                SELECT d.kb_id, count(*) AS documents,
                       COALESCE(sum((SELECT count(*) FROM policy_corpus.t_policy_chunk c
                                     WHERE c.version_id = i.version_id)), 0)::bigint AS chunks
                FROM policy_corpus.t_policy_document d
                LEFT JOIN LATERAL (
                    SELECT version_id FROM policy_corpus.t_document_index idx
                    WHERE idx.document_id = d.id ORDER BY idx.observed_at DESC LIMIT 1
                ) i ON TRUE
                WHERE d.kb_id = ANY(?::uuid[]) AND d.status <> 'DELETING'
                GROUP BY d.kb_id
                """)) {
            statement.setArray(1, connection.createArrayOf("uuid", kbIds.toArray(UUID[]::new)));
            Map<UUID, Stats> stats = new LinkedHashMap<>();
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) {
                    stats.put(result.getObject(1, UUID.class),
                            new Stats(result.getLong(2), result.getLong(3)));
                }
            }
            return stats;
        }
    }

    public Stats stat(UUID kbId) throws SQLException {
        return stats(List.of(kbId)).getOrDefault(kbId, new Stats(0, 0));
    }

    public Map<String, Object> documents(UUID kbId, String query, String sort, int page, int size) throws SQLException {
        return documents(kbId, query, sort, page, size, null, null, null, null, null, null);
    }

    /** 知识库文档分页列表：包含待处理/失败文档，支持搜索、类型/状态/来源/时效/日期筛选。 */
    public Map<String, Object> documents(UUID kbId, String query, String sort, int page, int size,
                                         String type, String status, String origin, String validity,
                                         String from, String to) throws SQLException {
        String keyword = query == null ? "" : query.trim();
        if (keyword.length() > 100) throw KbException.badRequest("INVALID_QUERY", "搜索词不能超过 100 个字符");
        if (page < 1 || page > 10000) throw KbException.badRequest("INVALID_PAGE", "页码超出范围");
        if (size < 1 || size > 60) throw KbException.badRequest("INVALID_PAGE_SIZE", "每页条数需为 1 至 60");
        String fileType = lower(blankToNull(type));
        String docStatus = upper(blankToNull(status));
        String originFilter = lower(blankToNull(origin));
        String validityFilter = upper(blankToNull(validity));
        if (fileType != null && !Set.of("pdf", "doc", "xls", "ppt", "md", "txt", "html", "other").contains(fileType))
            throw KbException.badRequest("INVALID_FILTER", "文件类型筛选值无效");
        if (docStatus != null && !Set.of("PENDING", "PROCESSING", "COMPLETED", "FAILED", "CANCELLED").contains(docStatus))
            throw KbException.badRequest("INVALID_FILTER", "文档状态筛选值无效");
        if (originFilter != null && !Set.of("upload", "collected").contains(originFilter))
            throw KbException.badRequest("INVALID_FILTER", "来源筛选值无效");
        if (validityFilter != null && !Set.of("VALID", "INVALID", "UNKNOWN").contains(validityFilter))
            throw KbException.badRequest("INVALID_FILTER", "时效筛选值无效");
        LocalDate dateFrom = parseDate(from, "开始日期格式需为 YYYY-MM-DD");
        LocalDate dateTo = parseDate(to, "结束日期格式需为 YYYY-MM-DD");
        String order = switch (sort == null ? "" : sort) {
            case "title" -> "title ASC, document_id ASC";
            case "date" -> "publish_date DESC NULLS LAST, observed_at DESC, document_id ASC";
            case "chunks" -> "chunks DESC, observed_at DESC, document_id ASC";
            default -> "observed_at DESC, title ASC, document_id ASC";
        };
        String baseCte = """
                WITH base AS (
                    SELECT d.id AS document_id, i.version_id,
                           COALESCE(NULLIF(d.title,''), v.title, NULLIF(d.file_name,''), '未命名文档') AS title,
                           COALESCE(s.manifest_entry->>'final_url', s.url,
                               CASE WHEN d.source_id='user-upload' THEN 'upload://' || COALESCE(d.file_name,'') ELSE NULL END) AS url,
                           COALESCE(m.document_no,'') AS document_no,
                           COALESCE(m.region,'') AS region,
                           COALESCE(m.category,'') AS category,
                           m.issuing_organs::text AS issuing_organs,
                           m.publish_date::text AS publish_date,
                           m.implementation_date::text AS implementation_date,
                           COALESCE(m.validity_status,'UNKNOWN') AS validity_status,
                           COALESCE(i.observed_at, d.updated_at, d.created_at) AS observed_at,
                           COALESCE((SELECT count(*) FROM policy_corpus.t_policy_chunk c WHERE c.version_id=i.version_id), 0) AS chunks,
                           COALESCE((SELECT left(regexp_replace(c.text, '[[:space:]]+', ' ', 'g'), 120)
                                     FROM policy_corpus.t_policy_chunk c
                                     WHERE c.version_id=i.version_id ORDER BY c.ordinal LIMIT 1), '') AS snippet,
                           d.status, d.error_message, d.source_id, COALESCE(d.file_name,'') AS file_name,
                           CASE WHEN d.source_id='user-upload' THEN 'upload' ELSE 'collected' END AS origin,
                           CASE
                             WHEN lower(COALESCE(COALESCE(s.manifest_entry->>'final_url', s.url), d.file_name, '')) ~* '\\.pdf($|\\?)' THEN 'pdf'
                             WHEN lower(COALESCE(COALESCE(s.manifest_entry->>'final_url', s.url), d.file_name, '')) ~* '\\.docx?($|\\?)' THEN 'doc'
                             WHEN lower(COALESCE(COALESCE(s.manifest_entry->>'final_url', s.url), d.file_name, '')) ~* '\\.(xlsx?|csv)($|\\?)' THEN 'xls'
                             WHEN lower(COALESCE(COALESCE(s.manifest_entry->>'final_url', s.url), d.file_name, '')) ~* '\\.(pptx?)($|\\?)' THEN 'ppt'
                             WHEN lower(COALESCE(COALESCE(s.manifest_entry->>'final_url', s.url), d.file_name, '')) ~* '\\.md($|\\?)' THEN 'md'
                             WHEN lower(COALESCE(COALESCE(s.manifest_entry->>'final_url', s.url), d.file_name, '')) ~* '\\.txt($|\\?)' THEN 'txt'
                             WHEN lower(COALESCE(COALESCE(s.manifest_entry->>'final_url', s.url), '')) ~ '^https?://' THEN 'html'
                             ELSE 'other'
                           END AS file_type,
                           t.id AS task_id, t.status AS task_status, t.attempts,
                           COALESCE(NULLIF(d.error_message,''), t.error_message, '') AS task_error
                    FROM policy_corpus.t_policy_document d
                    LEFT JOIN LATERAL (
                        SELECT idx.version_id, idx.metadata_id, idx.capture_id, idx.observed_at
                        FROM policy_corpus.t_document_index idx
                        WHERE idx.document_id = d.id ORDER BY idx.observed_at DESC LIMIT 1
                    ) i ON TRUE
                    LEFT JOIN policy_corpus.t_policy_version v ON v.id=i.version_id
                    LEFT JOIN policy_corpus.t_policy_metadata_snapshot m ON m.id=i.metadata_id
                    LEFT JOIN policy_corpus.t_source_capture s ON s.id=i.capture_id
                    LEFT JOIN LATERAL (
                        SELECT t.id, t.status, t.attempts, t.error_message
                        FROM policy_corpus.t_kb_document_task t
                        WHERE t.document_id = d.id ORDER BY t.created_at DESC LIMIT 1
                    ) t ON TRUE
                    WHERE d.kb_id=? AND d.status <> 'DELETING'
                )
                """;
        StringBuilder where = new StringBuilder(" WHERE 1=1");
        List<Object> params = new ArrayList<>();
        params.add(kbId);
        if (!keyword.isEmpty()) {
            String like = "%" + keyword + "%";
            where.append(" AND (title ILIKE ? OR document_no ILIKE ? OR region ILIKE ? OR category ILIKE ? OR file_name ILIKE ?)");
            for (int i = 0; i < 5; i++) params.add(like);
        }
        if (fileType != null) { where.append(" AND file_type=?"); params.add(fileType); }
        if (docStatus != null) { where.append(" AND status=?"); params.add(docStatus); }
        if (originFilter != null) { where.append(" AND origin=?"); params.add(originFilter); }
        if (validityFilter != null) { where.append(" AND validity_status=?"); params.add(validityFilter); }
        if (dateFrom != null) { where.append(" AND observed_at::date >= ?::date"); params.add(dateFrom); }
        if (dateTo != null) { where.append(" AND observed_at::date <= ?::date"); params.add(dateTo); }
        try (Connection connection = connections.open()) {
            long total;
            try (PreparedStatement count = connection.prepareStatement(baseCte + "SELECT count(*) FROM base" + where)) {
                bind(count, params);
                try (ResultSet result = count.executeQuery()) { result.next(); total = result.getLong(1); }
            }
            List<Map<String, Object>> items = new ArrayList<>();
            try (PreparedStatement statement = connection.prepareStatement(baseCte
                    + "SELECT * FROM base" + where + " ORDER BY " + order + " LIMIT ? OFFSET ?")) {
                int index = bind(statement, params);
                statement.setInt(index++, size);
                statement.setInt(index, (page - 1) * size);
                try (ResultSet result = statement.executeQuery()) {
                    while (result.next()) {
                        UUID versionId = result.getObject("version_id", UUID.class);
                        Map<String, Object> item = new LinkedHashMap<>();
                        item.put("documentId", result.getObject("document_id", UUID.class).toString());
                        item.put("versionId", versionId == null ? null : versionId.toString());
                        item.put("title", result.getString("title"));
                        item.put("url", result.getString("url"));
                        item.put("documentNo", result.getString("document_no"));
                        item.put("region", result.getString("region"));
                        item.put("category", result.getString("category"));
                        item.put("issuingOrgans", result.getString("issuing_organs"));
                        item.put("publishDate", result.getString("publish_date"));
                        item.put("implementationDate", result.getString("implementation_date"));
                        item.put("validityStatus", result.getString("validity_status"));
                        item.put("observedAt", String.valueOf(result.getObject("observed_at", OffsetDateTime.class)));
                        item.put("chunks", result.getLong("chunks"));
                        item.put("snippet", cleanSnippet(result.getString("snippet")));
                        String statusValue = result.getString("status");
                        item.put("status", statusValue);
                        item.put("errorMessage", "FAILED".equals(statusValue) ? result.getString("task_error") : "");
                        item.put("taskStatus", result.getString("task_status"));
                        item.put("attempts", result.getInt("attempts"));
                        item.put("fileName", result.getString("file_name"));
                        item.put("origin", result.getString("origin"));
                        item.put("fileType", result.getString("file_type"));
                        item.put("editable", "user-upload".equals(result.getString("source_id")));
                        item.put("taskId", result.getObject("task_id", UUID.class) == null
                                ? null : result.getObject("task_id", UUID.class).toString());
                        items.add(item);
                    }
                }
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("items", items);
            out.put("total", total);
            out.put("page", page);
            out.put("size", size);
            out.put("pages", total == 0 ? 0 : (total + size - 1) / size);
            return out;
        }
    }

    private static int bind(PreparedStatement statement, List<Object> params) throws SQLException {
        int index = 1;
        for (Object value : params) statement.setObject(index++, value);
        return index;
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static String lower(String value) {
        return value == null ? null : value.toLowerCase(java.util.Locale.ROOT);
    }

    private static String upper(String value) {
        return value == null ? null : value.toUpperCase(java.util.Locale.ROOT);
    }

    private static LocalDate parseDate(String value, String message) {
        if (value == null || value.isBlank()) return null;
        try { return LocalDate.parse(value.trim()); }
        catch (RuntimeException e) { throw KbException.badRequest("INVALID_DATE", message); }
    }

    /** 过滤附件解析产生的纯符号乱码摘要，避免污染文档卡片可读性。 */
    private static String cleanSnippet(String snippet) {
        if (snippet == null) return "";
        String text = snippet.strip();
        if (text.isEmpty()) return "";
        int meaningful = 0;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (Character.isLetterOrDigit(ch) || Character.UnicodeScript.of(ch) == Character.UnicodeScript.HAN) meaningful++;
        }
        return meaningful == 0 || meaningful * 2 < text.length() ? "" : text;
    }

    private static KnowledgeBase map(ResultSet result) throws SQLException {
        OffsetDateTime deletedAt = result.getObject(10, OffsetDateTime.class);
        return new KnowledgeBase(result.getObject(1, UUID.class), result.getString(2), result.getString(3),
                KnowledgeBase.Visibility.valueOf(result.getString(4)), KnowledgeBase.Status.valueOf(result.getString(5)),
                result.getBoolean(6), result.getObject(7, UUID.class),
                result.getObject(8, OffsetDateTime.class).toInstant(), result.getObject(9, OffsetDateTime.class).toInstant(),
                deletedAt == null ? null : deletedAt.toInstant());
    }
}
