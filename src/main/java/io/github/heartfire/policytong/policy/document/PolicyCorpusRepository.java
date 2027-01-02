package io.github.heartfire.policytong.policy.document;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.heartfire.policytong.policy.ingestion.IngestTaskRepository.Connections;
import io.github.heartfire.policytong.policy.kb.KbScope;
import io.github.heartfire.policytong.policy.kb.KnowledgeBase;
import io.github.heartfire.policytong.policy.parsing.HtmlPolicyParser;
import org.springframework.ai.document.Document;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/** 小事务发布，解析和模型调用在事务外完成。 */
public final class PolicyCorpusRepository {
    private final Connections connections;
    private final int queryTimeoutSeconds;

    public record Profile(String id, String provider, String model, String revision, int dimensions, String textRecipe) {
        public Profile {
            for (String value : List.of(id, provider, model, revision, textRecipe))
                if (value.isBlank()) throw new IllegalArgumentException("向量空间配置不能为空");
            if (dimensions < 1 || dimensions > 2000) throw new IllegalArgumentException("向量维度必须为1至2000");
        }
    }

    public PolicyCorpusRepository(Connections connections) { this(connections, 0); }

    public PolicyCorpusRepository(Connections connections, int queryTimeoutSeconds) {
        this.connections = connections;
        this.queryTimeoutSeconds = Math.max(0, queryTimeoutSeconds);
    }

    /** 为检索 SQL 设置语句超时，避免慢查询拖过工具超时后被线程中断打断 JDBC 连接。 */
    private java.sql.PreparedStatement prepare(Connection connection, String sql) throws SQLException {
        var statement = connection.prepareStatement(sql);
        if (queryTimeoutSeconds > 0) statement.setQueryTimeout(queryTimeoutSeconds);
        return statement;
    }

    private static final String[] MIGRATIONS = {
            "/db/policy-corpus/V001__create_corpus.sql",
            "/db/policy-corpus/V002__attachment_ingest.sql",
            "/db/policy-corpus/V003__version_metadata.sql",
            "/db/policy-corpus/V004__metadata_snapshot.sql",
            "/db/policy-corpus/V005__chunk_context.sql",
            "/db/policy-corpus/V006__knowledge_base.sql",
            "/db/policy-corpus/V007__document_upload_tasks.sql",
            "/db/policy-corpus/V008__chunk_management.sql",
            "/db/policy-corpus/V009__observability_and_evaluation.sql",
            "/db/policy-corpus/V010__keyword_trigram_index.sql",
            "/db/policy-corpus/V011__qa_run_steps.sql",
            "/db/policy-corpus/V012__qa_run_step_details.sql",
            "/db/policy-corpus/V013__embedding_hnsw_index.sql",
            "/db/policy-corpus/V014__upload_task_fencing_and_retry.sql"
    };

    /** 版本级元数据，来源于采集清单（v2）或附件继承；缺失字段为空的默认值，效力类别默认 UNKNOWN。 */
    public record VersionMetadata(String documentNo, String issuingOrgansJson, String region, String category,
                                  LocalDate writtenDate, LocalDate publishDate, LocalDate implementationDate,
                                  LocalDate abolitionDate, String validityStatus, String validityRaw) {
        public static VersionMetadata empty() {
            return new VersionMetadata("", "[]", "", "", null, null, null, null, "UNKNOWN", "");
        }

        /** 规范化元数据文本：字段以 chr(31) 分隔，发文机关元素以 chr(30) 连接。 */
        String canonical() {
            return String.join("\u001f",
                    nz(documentNo), organsKey(issuingOrgansJson), nz(region), nz(category),
                    dateKey(writtenDate), dateKey(publishDate), dateKey(implementationDate),
                    dateKey(abolitionDate), nz(validityStatus), nz(validityRaw));
        }

        /** 元数据快照唯一键；同一元数据重复观察得到相同哈希。 */
        public String metadataSha256() {
            return CorpusFiles.hash(canonical().getBytes(StandardCharsets.UTF_8));
        }

        private static String organsKey(String json) {
            if (json == null || json.isBlank()) return "";
            try {
                JsonNode node = CorpusFiles.JSON.readTree(json);
                if (node != null && node.isArray()) {
                    List<String> organs = new ArrayList<>();
                    for (JsonNode item : node) if (item != null && item.isTextual()) organs.add(item.asText());
                    return String.join("\u001e", organs);
                }
            } catch (IOException ignored) { /* 非法JSON按原始文本参与哈希 */ }
            return json;
        }

        private static String nz(String value) { return value == null ? "" : value; }

        private static String dateKey(LocalDate date) { return date == null ? "" : date.toString(); }

        public static VersionMetadata fromManifest(JsonNode entry, boolean includeDocumentNo) {
            if (entry == null || !entry.isObject()) return empty();
            String documentNo = includeDocumentNo ? text(entry, "document_no") : "";
            String rawStatus = text(entry, "validity_status").toUpperCase(Locale.ROOT);
            String validityStatus = "VALID".equals(rawStatus) || "INVALID".equals(rawStatus) ? rawStatus : "UNKNOWN";
            return new VersionMetadata(documentNo, issuingOrgans(entry.get("issuing_organs")),
                    text(entry, "region"), text(entry, "category"),
                    date(entry, "written_time"), date(entry, "publish_time"),
                    date(entry, "implementation_date"), date(entry, "abolition_date"),
                    validityStatus, text(entry, "validity_raw"));
        }

        private static String text(JsonNode entry, String field) {
            JsonNode node = entry.get(field);
            return node == null || node.isNull() ? "" : node.asText("").trim();
        }

        private static LocalDate date(JsonNode entry, String field) {
            String value = text(entry, field);
            if (value.length() > 10) value = value.substring(0, 10);
            if (!value.matches("\\d{4}-\\d{2}-\\d{2}")) return null;
            try { return LocalDate.parse(value); }
            catch (DateTimeParseException ignored) { return null; }
        }

        private static String issuingOrgans(JsonNode node) {
            var normalized = CorpusFiles.JSON.createArrayNode();
            if (node != null && node.isTextual()) {
                String raw = node.asText("").trim();
                if (raw.startsWith("[")) {
                    try { return issuingOrgans(CorpusFiles.JSON.readTree(raw)); }
                    catch (IOException ignored) { /* 非JSON文本按单一机关处理 */ }
                }
                if (!raw.isBlank()) normalized.add(raw);
                return normalized.toString();
            }
            if (node != null && node.isArray()) {
                for (JsonNode item : node) {
                    if (item != null && item.isTextual() && !item.asText().isBlank()) normalized.add(item.asText().trim());
                }
            }
            return normalized.toString();
        }
    }

    static void insertVersion(Connection connection, UUID versionId, UUID documentId, String normalizedSha256,
                              String parserRecipe, UUID captureId, String title, String blocksJson,
                              VersionMetadata metadata) throws SQLException {
        execute(connection, """
                INSERT INTO policy_corpus.t_policy_version
                  (id,document_id,normalized_sha256,parser_recipe,origin_capture_id,title,blocks,
                   document_no,issuing_organs,region,category,written_date,publish_date,implementation_date,abolition_date,
                   validity_status,validity_raw)
                VALUES(?,?,?,?,?,?,?::jsonb,?,?::jsonb,?,?,?,?,?,?,?,?) ON CONFLICT DO NOTHING
                """, versionId, documentId, normalizedSha256, parserRecipe, captureId, title, blocksJson,
                metadata.documentNo(), metadata.issuingOrgansJson(), metadata.region(), metadata.category(),
                metadata.writtenDate(), metadata.publishDate(), metadata.implementationDate(), metadata.abolitionDate(),
                metadata.validityStatus(), metadata.validityRaw());
    }

    public void initializeSchema() throws SQLException, IOException {
        String[] scripts = new String[MIGRATIONS.length];
        for (int i = 0; i < MIGRATIONS.length; i++) {
            try (var input = getClass().getResourceAsStream(MIGRATIONS[i])) {
                if (input == null) throw new IOException("未找到资料库建表脚本：" + MIGRATIONS[i]);
                scripts[i] = new String(input.readAllBytes(), StandardCharsets.UTF_8).replace("\r\n", "\n");
            }
        }
        try (var connection = connections.open()) {
            connection.setAutoCommit(false);
            try {
                execute(connection, "SELECT pg_advisory_xact_lock(71420261130)");
                execute(connection, "CREATE EXTENSION IF NOT EXISTS vector");
                execute(connection, "CREATE SCHEMA IF NOT EXISTS policy_corpus");
                execute(connection, """
                        CREATE TABLE IF NOT EXISTS policy_corpus.schema_migration
                        (version INTEGER PRIMARY KEY, checksum CHAR(64) NOT NULL,
                         applied_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp())
                        """);
                for (int index = 0; index < scripts.length; index++) {
                    int version = index + 1;
                    String script = scripts[index];
                    String checksum = CorpusFiles.hash(script.getBytes(StandardCharsets.UTF_8));
                    boolean applied = false;
                    try (var statement = connection.prepareStatement("SELECT checksum FROM policy_corpus.schema_migration WHERE version=?");
                         ) {
                        statement.setInt(1, version);
                        try (var result = statement.executeQuery()) {
                            if (result.next()) {
                                if (!checksum.equals(result.getString(1))) throw new IllegalStateException("已执行脚本不可修改，请新增迁移：" + version);
                                applied = true;
                            }
                        }
                    }
                    if (applied) continue;
                    execute(connection, script);
                    execute(connection, "INSERT INTO policy_corpus.schema_migration(version,checksum) VALUES(?,?)", version, checksum);
                }
                connection.commit();
            } catch (SQLException | RuntimeException e) { connection.rollback(); throw e; }
        }
    }

    public void ensureProfile(Profile profile) throws SQLException {
        try (var connection = connections.open()) { ensureProfile(connection, profile); }
    }

    /** 已入库资料中出现的地区字典，用于通用地域识别。 */
    public List<String> distinctRegions() throws SQLException {
        try (var connection = connections.open();
             var statement = connection.prepareStatement(
                     "SELECT DISTINCT btrim(region) FROM policy_corpus.t_policy_metadata_snapshot WHERE btrim(region) <> ''");
             var rows = statement.executeQuery()) {
            var regions = new ArrayList<String>();
            while (rows.next()) {
                String value = rows.getString(1);
                if (value != null && !value.isBlank()) regions.add(value);
            }
            return List.copyOf(regions);
        }
    }

    static void ensureProfile(Connection connection, Profile p) throws SQLException {
        execute(connection, """
                INSERT INTO policy_corpus.t_embedding_profile(id,provider,model,revision,dimensions,text_recipe)
                VALUES(?,?,?,?,?,?) ON CONFLICT DO NOTHING
                """, p.id(), p.provider(), p.model(), p.revision(), p.dimensions(), p.textRecipe());
        verifyProfile(connection, p);
    }

    static void verifyProfile(Connection connection, Profile p) throws SQLException {
        try (var statement = connection.prepareStatement("SELECT provider,model,revision,dimensions,text_recipe FROM policy_corpus.t_embedding_profile WHERE id=?")) {
            statement.setString(1, p.id());
            try (var result = statement.executeQuery()) {
                if (!result.next() || !p.provider().equals(result.getString(1)) || !p.model().equals(result.getString(2))
                        || !p.revision().equals(result.getString(3)) || p.dimensions() != result.getInt(4)
                        || !p.textRecipe().equals(result.getString(5)))
                    throw new IllegalArgumentException("同一profile已绑定其他模型或配方，请使用新标识");
            }
        }
    }

    public UUID save(Path root, JsonNode entry, HtmlPolicyParser.Parsed parsed, Profile profile,
                     List<float[]> vectors, String state, String error) throws SQLException, IOException {
        return save(root.toRealPath().toString(), entry, parsed, profile, vectors, state, error);
    }

    /** datasetRoot 为存储位置标识（本地绝对路径或 minio://bucket/prefix）。 */
    public UUID save(String datasetRoot, JsonNode entry, HtmlPolicyParser.Parsed parsed, Profile profile,
                     List<float[]> vectors, String state, String error) throws SQLException, IOException {
        String source = entry.path("source_id").asText();
        String url = entry.path("url").asText();
        String batch = entry.path("batch_id").asText();
        OffsetDateTime observed = OffsetDateTime.parse(entry.path("fetched_at").asText());
        UUID captureId = CorpusFiles.id(source + "\n" + batch + "\n" + url + "\n" + observed.toInstant());
        String payload = CorpusFiles.JSON.writeValueAsString(entry);
        String hash = CorpusFiles.hash(payload.getBytes(StandardCharsets.UTF_8));
        boolean indexed = profile != null && parsed != null;
        UUID documentId = parsed == null ? null : CorpusFiles.id(source + "\n" + identityKey(entry));
        UUID versionId = parsed == null ? null
                : CorpusFiles.id(documentId + "\n" + parsed.recipe() + "\n" + parsed.contentHash());
        VersionMetadata metadata = parsed == null ? null : VersionMetadata.fromManifest(entry, true);
        if (indexed) {
            if (vectors == null) {
                if (!embeddingsComplete(documentId, versionId, parsed, profile))
                    throw new IllegalArgumentException("向量与片段数量不一致");
            } else {
                if (vectors.size() != parsed.blocks().size()) throw new IllegalArgumentException("向量与片段数量不一致");
                vectors.forEach(vector -> vectorLiteral(vector, profile.dimensions()));
            }
        }
        try (var connection = connections.open()) {
            connection.setAutoCommit(false);
            try {
                // 同一来源观察串行登记，重复提交不得改写原始输入。
                execute(connection, "SELECT pg_advisory_xact_lock(?)", captureId.getMostSignificantBits());
                try (var statement = connection.prepareStatement("SELECT entry_hash,dataset_root FROM policy_corpus.t_source_capture WHERE id=?")) {
                    statement.setObject(1, captureId);
                    try (var result = statement.executeQuery()) {
                        if (result.next() && (!hash.equals(result.getString(1)) || !datasetRoot.equals(result.getString(2))))
                            throw new IllegalArgumentException("同一抓取观察的清单内容已变化，请使用新批次");
                    }
                }
                UUID metadataId = null;
                if (indexed) ensureProfile(connection, profile);
                if (parsed != null) {
                    String externalId = entry.path("external_id").asText("");
                    String identity = identityKey(entry);
                    execute(connection, """
                            INSERT INTO policy_corpus.t_policy_document(id,source_id,identity_key,identity_basis,kb_id)
                            VALUES(?,?,?,?,?) ON CONFLICT DO NOTHING
                            """, documentId, source, identity, externalId.isBlank() ? "SOURCE_URL" : "EXTERNAL_ID", KnowledgeBase.DEFAULT_ID);
                    insertVersion(connection, versionId, documentId, parsed.contentHash(), parsed.recipe(), captureId,
                            parsed.title(), CorpusFiles.JSON.writeValueAsString(parsed.blocks()), metadata);
                    registerAttachments(connection, entry, documentId, versionId, source);
                    for (int i = 0; i < parsed.blocks().size(); i++) {
                        var block = parsed.blocks().get(i);
                        UUID chunkId = CorpusFiles.id(versionId + "\n" + i);
                        execute(connection, """
                                INSERT INTO policy_corpus.t_policy_chunk(id,version_id,ordinal,block_id,kind,location,text,embedding_text,context_header)
                                VALUES(?,?,?,?,?,?,?,?,?) ON CONFLICT DO NOTHING
                                """, chunkId, versionId, i, block.id(), block.kind(), block.location(), block.text(),
                                embeddingText(parsed.title(), block.context(), block.text()), block.context() == null ? "" : block.context());
                        if (indexed && vectors != null) {
                            execute(connection, """
                                    INSERT INTO policy_corpus.t_policy_embedding(chunk_id,version_id,profile_id,dimensions,embedding)
                                    VALUES(?,?,?,?,?::vector) ON CONFLICT DO NOTHING
                                    """, chunkId, versionId, profile.id(), profile.dimensions(), vectorLiteral(vectors.get(i), profile.dimensions()));
                        }
                    }
                }
                execute(connection, """
                        INSERT INTO policy_corpus.t_source_capture(id,source_id,batch_id,url,observed_at,dataset_root,manifest_entry,entry_hash,status,version_id,error_message)
                        VALUES(?,?,?,?,?,?,?::jsonb,?,?,?,?)
                        ON CONFLICT(id) DO UPDATE SET
                        status=CASE WHEN policy_corpus.t_source_capture.status='INDEXED' THEN 'INDEXED' ELSE EXCLUDED.status END,
                        version_id=COALESCE(EXCLUDED.version_id,policy_corpus.t_source_capture.version_id),
                        error_message=EXCLUDED.error_message
                        """, captureId, source, batch, url, observed, datasetRoot, payload, hash, state, versionId, error);
                if (metadata != null) {
                    metadataId = ensureMetadataSnapshot(connection, source, documentId, metadata, captureId, observed);
                }
                if (indexed) {
                    execute(connection, """
                            INSERT INTO policy_corpus.t_document_index(document_id,profile_id,version_id,metadata_id,capture_id,observed_at)
                            VALUES(?,?,?,?,?,?) ON CONFLICT(document_id,profile_id) DO UPDATE SET
                            version_id=EXCLUDED.version_id,metadata_id=EXCLUDED.metadata_id,
                            capture_id=EXCLUDED.capture_id,observed_at=EXCLUDED.observed_at
                            WHERE policy_corpus.t_document_index.observed_at < EXCLUDED.observed_at
                            """, documentId, profile.id(), versionId, metadataId, captureId, observed);
                }
                connection.commit();
                return captureId;
            } catch (SQLException | RuntimeException | IOException e) { connection.rollback(); throw e; }
        }
    }

    /**
     * 为解析阶段已入库（PARSED）的文档补齐向量并发布索引指针。
     * 适用于普通 HTML 文档与附件文档；vectors 为 null 时校验已有向量是否齐备。
     * 不重新解析正文；片段顺序与 t_policy_chunk.ordinal 一致。
     */
    public void publishParsed(UUID documentId, UUID versionId, Profile profile, List<float[]> vectors)
            throws SQLException, IOException {
        if (documentId == null || versionId == null) throw new IllegalArgumentException("文档或版本标识不能为空");
        if (vectors != null) {
            for (float[] vector : vectors) vectorLiteral(vector, profile.dimensions());
        }
        try (var connection = connections.open()) {
            connection.setAutoCommit(false);
            try {
                execute(connection, "SELECT pg_advisory_xact_lock(?)", documentId.getMostSignificantBits());
                UUID captureId;
                String sourceId;
                OffsetDateTime observed;
                String manifestJson;
                try (var statement = connection.prepareStatement("""
                        SELECT v.origin_capture_id, s.source_id, s.observed_at, s.manifest_entry::text
                        FROM policy_corpus.t_policy_version v
                        JOIN policy_corpus.t_source_capture s ON s.id = v.origin_capture_id
                        WHERE v.id = ? AND v.document_id = ?
                        """)) {
                    statement.setObject(1, versionId);
                    statement.setObject(2, documentId);
                    try (var result = statement.executeQuery()) {
                        if (!result.next()) throw new IllegalArgumentException("已解析版本不存在");
                        captureId = result.getObject(1, UUID.class);
                        sourceId = result.getString(2);
                        observed = result.getObject(3, OffsetDateTime.class);
                        manifestJson = result.getString(4);
                    }
                }
                List<UUID> chunkIds = new ArrayList<>();
                try (var statement = connection.prepareStatement(
                        "SELECT id FROM policy_corpus.t_policy_chunk WHERE version_id = ? ORDER BY ordinal")) {
                    statement.setObject(1, versionId);
                    try (var result = statement.executeQuery()) {
                        while (result.next()) chunkIds.add(result.getObject(1, UUID.class));
                    }
                }
                if (chunkIds.isEmpty()) throw new IllegalArgumentException("片段为空，无法进行向量化");
                boolean attachment = false;
                try (var statement = connection.prepareStatement(
                        "SELECT 1 FROM policy_corpus.t_policy_attachment WHERE document_id = ? AND version_id = ? LIMIT 1")) {
                    statement.setObject(1, documentId);
                    statement.setObject(2, versionId);
                    try (var result = statement.executeQuery()) { attachment = result.next(); }
                }
                if (vectors == null) {
                    try (var statement = connection.prepareStatement("""
                            SELECT count(*) FROM policy_corpus.t_policy_chunk c
                            JOIN policy_corpus.t_policy_embedding e ON e.chunk_id = c.id AND e.version_id = c.version_id
                            WHERE c.version_id = ? AND e.profile_id = ?
                            """)) {
                        statement.setObject(1, versionId);
                        statement.setString(2, profile.id());
                        try (var result = statement.executeQuery()) {
                            if (!result.next() || result.getInt(1) != chunkIds.size())
                                throw new IllegalArgumentException("向量与片段数量不一致");
                        }
                    }
                } else if (vectors.size() != chunkIds.size()) {
                    throw new IllegalArgumentException("向量与片段数量不一致");
                }
                ensureProfile(connection, profile);
                if (vectors != null) {
                    for (int i = 0; i < chunkIds.size(); i++) {
                        execute(connection, """
                                INSERT INTO policy_corpus.t_policy_embedding
                                  (chunk_id, version_id, profile_id, dimensions, embedding)
                                VALUES(?,?,?,?,?::vector) ON CONFLICT DO NOTHING
                                """, chunkIds.get(i), versionId, profile.id(), profile.dimensions(),
                                vectorLiteral(vectors.get(i), profile.dimensions()));
                    }
                }
                VersionMetadata metadata = VersionMetadata.fromManifest(
                        CorpusFiles.JSON.readTree(manifestJson == null ? "{}" : manifestJson), !attachment);
                UUID metadataId = ensureMetadataSnapshot(connection, sourceId, documentId, metadata, captureId, observed);
                execute(connection, """
                        INSERT INTO policy_corpus.t_document_index
                          (document_id, profile_id, version_id, metadata_id, capture_id, observed_at)
                        VALUES(?,?,?,?,?,?) ON CONFLICT(document_id, profile_id) DO UPDATE SET
                          version_id=EXCLUDED.version_id, metadata_id=EXCLUDED.metadata_id,
                          capture_id=EXCLUDED.capture_id, observed_at=EXCLUDED.observed_at
                        WHERE policy_corpus.t_document_index.observed_at <= EXCLUDED.observed_at
                        """, documentId, profile.id(), versionId, metadataId, captureId, observed);
                if (attachment) {
                    execute(connection, """
                            UPDATE policy_corpus.t_policy_attachment
                            SET status='INDEXED', error_message=NULL, updated_at=clock_timestamp()
                            WHERE document_id=? AND version_id=? AND status <> 'INDEXED'
                            """, documentId, versionId);
                } else {
                    // 同一版本可能在多个批次被重复观察：所有指向该版本且仍为 PARSED 的观察记录一并收敛为 INDEXED
                    execute(connection, """
                            UPDATE policy_corpus.t_source_capture
                            SET status='INDEXED', error_message=NULL
                            WHERE version_id=? AND status='PARSED'
                            """, versionId);
                }
                connection.commit();
            } catch (SQLException | RuntimeException | IOException e) {
                connection.rollback();
                throw e;
            }
        }
    }

    /** 正文版本与指定向量档位下全部片段向量是否已齐备；元数据更新可跳过重复调用模型。 */
    public boolean hasCompleteEmbeddings(JsonNode entry, HtmlPolicyParser.Parsed parsed, Profile profile) throws SQLException {
        String source = entry.path("source_id").asText();
        UUID documentId = CorpusFiles.id(source + "\n" + identityKey(entry));
        UUID versionId = CorpusFiles.id(documentId + "\n" + parsed.recipe() + "\n" + parsed.contentHash());
        return embeddingsComplete(documentId, versionId, parsed, profile);
    }

    private boolean embeddingsComplete(UUID documentId, UUID versionId, HtmlPolicyParser.Parsed parsed, Profile profile)
            throws SQLException {
        try (var connection = connections.open(); var statement = connection.prepareStatement("""
                SELECT EXISTS (SELECT 1 FROM policy_corpus.t_policy_version WHERE id=? AND document_id=?) AS version_exists,
                       (SELECT count(*) FROM policy_corpus.t_policy_chunk c
                        JOIN policy_corpus.t_policy_embedding e ON e.chunk_id=c.id AND e.version_id=c.version_id
                        WHERE c.version_id=? AND e.profile_id=?) AS embedded
                """)) {
            statement.setObject(1, versionId); statement.setObject(2, documentId);
            statement.setObject(3, versionId); statement.setString(4, profile.id());
            try (var result = statement.executeQuery()) {
                return result.next() && result.getBoolean("version_exists")
                        && result.getInt("embedded") == parsed.blocks().size();
            }
        }
    }

    /** 登记不可变元数据快照；相同元数据重复观察复用同一行，不产生重复快照。 */
    static UUID ensureMetadataSnapshot(Connection connection, String sourceId, UUID documentId,
                                       VersionMetadata metadata, UUID captureId, OffsetDateTime observedAt)
            throws SQLException {
        String sha = metadata.metadataSha256();
        execute(connection, """
                INSERT INTO policy_corpus.t_policy_metadata_snapshot
                  (id,document_id,source_id,metadata_sha256,document_no,issuing_organs,region,category,
                   written_date,publish_date,implementation_date,abolition_date,validity_status,validity_raw,
                   origin_capture_id,origin_observed_at)
                VALUES(?,?,?,?,?,?::jsonb,?,?,?,?,?,?,?,?,?,?) ON CONFLICT (document_id,metadata_sha256) DO NOTHING
                """, CorpusFiles.id(documentId + "\nmetadata\n" + sha), documentId, sourceId, sha,
                metadata.documentNo(), metadata.issuingOrgansJson(), metadata.region(), metadata.category(),
                metadata.writtenDate(), metadata.publishDate(), metadata.implementationDate(), metadata.abolitionDate(),
                metadata.validityStatus(), metadata.validityRaw(), captureId, observedAt);
        try (var statement = connection.prepareStatement(
                "SELECT id FROM policy_corpus.t_policy_metadata_snapshot WHERE document_id=? AND metadata_sha256=?")) {
            statement.setObject(1, documentId); statement.setString(2, sha);
            try (var result = statement.executeQuery()) {
                if (!result.next()) throw new SQLException("元数据快照读取失败");
                return result.getObject(1, UUID.class);
            }
        }
    }

    private static String identityKey(JsonNode entry) {
        String externalId = entry.path("external_id").asText("");
        String url = entry.path("url").asText();
        return externalId.isBlank() ? "url:" + url : "id:" + externalId;
    }

    /** 在父版本保存事务内登记附件关联；同一父版本观察重复提交保持幂等。 */
    private void registerAttachments(Connection connection, JsonNode entry, UUID parentDocumentId,
                                     UUID parentVersionId, String sourceId) throws SQLException, IOException {
        JsonNode links = entry.path("links");
        if (!links.isArray() || links.isEmpty()) {
            return;
        }
        OffsetDateTime parentObserved = OffsetDateTime.parse(entry.path("fetched_at").asText());
        for (JsonNode link : links) {
            if (!"success".equalsIgnoreCase(link.path("download_status").asText(""))) {
                continue;
            }
            String rawPath = link.path("raw_path").asText("");
            String rawSha = link.path("raw_sha256").asText("").toLowerCase(java.util.Locale.ROOT);
            String url = link.path("url").asText("");
            if (url.isBlank()) {
                url = link.path("final_url").asText("");
            }
            String contentType = link.path("content_type").asText("");
            long size = Math.max(0, link.path("raw_bytes").asLong(0));
            if (url.isBlank() || rawPath.isBlank() || !rawSha.matches("[0-9a-f]{64}")
                    || !isParseableAttachment(url, contentType, size)) {
                continue;
            }
            OffsetDateTime observed = parentObserved;
            String downloadedAt = link.path("downloaded_at").asText("");
            if (!downloadedAt.isBlank()) {
                try {
                    observed = OffsetDateTime.parse(downloadedAt);
                } catch (java.time.format.DateTimeParseException ignored) {
                    // 缺失或非法下载时间回退到父页面观察时间。
                }
            }
            String anchor = link.path("anchor_text").asText("");
            UUID attachmentId = CorpusFiles.id(parentVersionId + "\nattachment\n" + url);
            execute(connection, """
                    INSERT INTO policy_corpus.t_policy_attachment
                      (id, source_id, parent_document_id, parent_version_id, attachment_url, anchor_text,
                       raw_path, raw_sha256, content_type, size_bytes, observed_at, status)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?,'PENDING')
                    ON CONFLICT (parent_version_id, attachment_url) DO UPDATE SET
                      anchor_text=EXCLUDED.anchor_text,
                      raw_path=EXCLUDED.raw_path,
                      content_type=EXCLUDED.content_type,
                      size_bytes=EXCLUDED.size_bytes,
                      status=CASE WHEN policy_corpus.t_policy_attachment.raw_sha256=EXCLUDED.raw_sha256
                                  THEN policy_corpus.t_policy_attachment.status ELSE 'PENDING' END,
                      parser_recipe=CASE WHEN policy_corpus.t_policy_attachment.raw_sha256=EXCLUDED.raw_sha256
                                         THEN policy_corpus.t_policy_attachment.parser_recipe ELSE NULL END,
                      mime_type=CASE WHEN policy_corpus.t_policy_attachment.raw_sha256=EXCLUDED.raw_sha256
                                     THEN policy_corpus.t_policy_attachment.mime_type ELSE NULL END,
                      version_id=CASE WHEN policy_corpus.t_policy_attachment.raw_sha256=EXCLUDED.raw_sha256
                                      THEN policy_corpus.t_policy_attachment.version_id ELSE NULL END,
                      metadata=CASE WHEN policy_corpus.t_policy_attachment.raw_sha256=EXCLUDED.raw_sha256
                                    THEN policy_corpus.t_policy_attachment.metadata ELSE '{}'::jsonb END,
                      error_message=CASE WHEN policy_corpus.t_policy_attachment.raw_sha256=EXCLUDED.raw_sha256
                                         THEN policy_corpus.t_policy_attachment.error_message ELSE NULL END,
                      raw_sha256=EXCLUDED.raw_sha256,
                      observed_at=EXCLUDED.observed_at,
                      updated_at=CASE WHEN policy_corpus.t_policy_attachment.raw_sha256=EXCLUDED.raw_sha256
                                      THEN policy_corpus.t_policy_attachment.updated_at ELSE clock_timestamp() END
                    WHERE EXCLUDED.observed_at >= policy_corpus.t_policy_attachment.observed_at
                    """, attachmentId, sourceId, parentDocumentId, parentVersionId, url, anchor, rawPath, rawSha,
                    contentType, size, observed);
        }
    }

    private static final long MIN_IMAGE_ATTACHMENT_BYTES = 10_000;

    private static boolean isParseableAttachment(String url, String contentType, long sizeBytes) {
        String clean = url.replaceAll("[?#].*$", "");
        if (clean.matches("(?i).*\\.(pdf|docx?|xlsx?)$")) {
            return true;
        }
        String type = contentType.toLowerCase(java.util.Locale.ROOT);
        if (type.contains("pdf") || type.contains("msword") || type.contains("excel")
                || type.contains("wordprocessingml") || type.contains("spreadsheetml")) {
            return true;
        }
        boolean imageExt = clean.matches("(?i).*\\.(webp|png|jpe?g)$");
        boolean imageType = type.startsWith("image/");
        if (imageExt || imageType) {
            boolean supported = type.isEmpty() || type.contains("webp") || type.contains("png")
                    || type.contains("jpeg") || type.contains("jpg");
            // 小图多为站点图标/装饰，不进入 OCR；仅登记达到阈值的正文图。
            return supported && sizeBytes >= MIN_IMAGE_ATTACHMENT_BYTES;
        }
        return false;
    }

    /**
     * 核验更新批次中某条政策是否已发布且元数据与清单一致。
     * 正文版本是否更新、发布指针指向的元数据快照是否匹配目标清单分别返回，供回归脚本判定。
     */
    public Map<String, Object> verifyUpdatePublication(String sourceId, String batchId, String externalId)
            throws SQLException, IOException {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("externalId", externalId);
        result.put("found", false);
        result.put("indexed", false);
        result.put("metadataMatches", false);
        try (var connection = connections.open()) {
            String expectedSha = null;
            try (var capture = connection.prepareStatement("""
                    SELECT manifest_entry::text FROM policy_corpus.t_source_capture
                    WHERE source_id=? AND batch_id=? AND manifest_entry->>'external_id'=?
                    ORDER BY observed_at DESC LIMIT 1
                    """)) {
                capture.setString(1, sourceId); capture.setString(2, batchId); capture.setString(3, externalId);
                try (var rows = capture.executeQuery()) {
                    if (rows.next()) {
                        expectedSha = VersionMetadata.fromManifest(
                                CorpusFiles.JSON.readTree(rows.getString(1)), true).metadataSha256();
                    }
                }
            }
            result.put("expectedMetadataSha256", expectedSha);
            try (var documents = connection.prepareStatement("""
                    SELECT d.id AS document_id, i.version_id, i.metadata_id, m.metadata_sha256,
                           m.abolition_date::text AS abolition_date, m.validity_status
                    FROM policy_corpus.t_policy_document d
                    LEFT JOIN policy_corpus.t_document_index i ON i.document_id=d.id
                    LEFT JOIN policy_corpus.t_policy_metadata_snapshot m ON m.id=i.metadata_id
                    WHERE d.source_id=? AND d.identity_key=?
                    ORDER BY (m.metadata_sha256 = ?) DESC NULLS LAST, i.observed_at DESC NULLS LAST
                    """)) {
                documents.setString(1, sourceId); documents.setString(2, "id:" + externalId);
                documents.setString(3, expectedSha == null ? "" : expectedSha);
                boolean found = false;
                boolean indexed = false;
                boolean matches = false;
                try (var rows = documents.executeQuery()) {
                    while (rows.next()) {
                        if (!found) {
                            found = true;
                            result.put("documentId", String.valueOf(rows.getObject("document_id", UUID.class)));
                        }
                        if (rows.getObject("version_id", UUID.class) == null) continue;
                        indexed = true;
                        if (!result.containsKey("versionId")) {
                            result.put("versionId", String.valueOf(rows.getObject("version_id", UUID.class)));
                            result.put("metadataId", String.valueOf(rows.getObject("metadata_id", UUID.class)));
                            result.put("metadataSha256", rows.getString("metadata_sha256"));
                            result.put("abolitionDate", rows.getString("abolition_date"));
                            result.put("validityStatus", rows.getString("validity_status"));
                        }
                        if (expectedSha != null && expectedSha.equals(rows.getString("metadata_sha256"))) {
                            matches = true;
                            result.put("versionId", String.valueOf(rows.getObject("version_id", UUID.class)));
                            result.put("metadataId", String.valueOf(rows.getObject("metadata_id", UUID.class)));
                            result.put("metadataSha256", rows.getString("metadata_sha256"));
                            result.put("abolitionDate", rows.getString("abolition_date"));
                            result.put("validityStatus", rows.getString("validity_status"));
                        }
                    }
                }
                result.put("found", found);
                result.put("indexed", indexed);
                result.put("metadataMatches", expectedSha != null && matches);
            }
        }
        return result;
    }

    /** 用户上传文档的已发布结果。 */
    public record UploadedDocument(UUID documentId, UUID versionId, String title, int chunks, boolean duplicate) { }

    /** 发布事务内任务行 fencing 校验失败：当前执行已不再持有任务租约，必须放弃写入。 */
    public static class LeaseLostException extends RuntimeException {
        public LeaseLostException(String message) { super(message); }
    }

    /** 按知识库与文件内容哈希查找已上传文档，用于重复上传幂等返回。 */
    public java.util.Optional<UploadedDocument> findUploadedDocument(UUID kbId, String fileSha256) throws SQLException {
        if (kbId == null || fileSha256 == null || !fileSha256.matches("[0-9a-f]{64}")) return java.util.Optional.empty();
        String identityKey = "upload:" + kbId + ":" + fileSha256;
        try (var connection = connections.open(); var statement = connection.prepareStatement("""
                SELECT d.id, i.version_id, v.title,
                       (SELECT count(*) FROM policy_corpus.t_policy_chunk c WHERE c.version_id=i.version_id) AS chunks
                FROM policy_corpus.t_policy_document d
                JOIN policy_corpus.t_document_index i ON i.document_id=d.id
                JOIN policy_corpus.t_policy_version v ON v.id=i.version_id
                WHERE d.source_id='user-upload' AND d.identity_key=? AND d.kb_id=?
                """)) {
            statement.setString(1, identityKey);
            statement.setObject(2, kbId);
            try (var result = statement.executeQuery()) {
                if (!result.next()) return java.util.Optional.empty();
                return java.util.Optional.of(new UploadedDocument(result.getObject(1, UUID.class),
                        result.getObject(2, UUID.class), result.getString(3), result.getInt(4), true));
            }
        }
    }

    /** 保存用户上传文档：同一短事务内完成 fencing 校验、版本/分块/向量、发布指针、文档状态与任务 COMPLETED。 */
    public UploadedDocument saveUploadedDocument(UUID taskId, String owner, int attempt,
                                                 UUID kbId, String fileName, String fileSha256, String title,
                                                 String recipe, List<HtmlPolicyParser.Block> chunks,
                                                 Profile profile, List<float[]> vectors, String datasetRoot,
                                                 String rawPath) throws SQLException, IOException {
        if (taskId == null || owner == null || owner.isBlank() || attempt < 1) {
            throw new LeaseLostException("缺少任务执行凭证");
        }
        if (kbId == null) throw new IllegalArgumentException("知识库标识不能为空");
        if (fileSha256 == null || !fileSha256.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("文件哈希无效");
        if (title == null || title.isBlank()) throw new IllegalArgumentException("文档标题不能为空");
        if (chunks == null || chunks.isEmpty()) throw new IllegalArgumentException("文档没有可索引分块");
        if (vectors == null || vectors.size() != chunks.size()) throw new IllegalArgumentException("向量与分块数量不一致");
        for (float[] vector : vectors) vectorLiteral(vector, profile.dimensions());
        String sourceId = "user-upload";
        String identityKey = "upload:" + kbId + ":" + fileSha256;
        UUID documentId = CorpusFiles.id(sourceId + "\n" + identityKey);
        String blocksJson = CorpusFiles.JSON.writeValueAsString(chunks);
        String contentHash = CorpusFiles.hash((title + "\n" + blocksJson).getBytes(StandardCharsets.UTF_8));
        UUID versionId = CorpusFiles.id(documentId + "\n" + recipe + "\n" + contentHash);
        UUID captureId = CorpusFiles.id(documentId + "\ncapture\n" + fileSha256);
        OffsetDateTime observed = OffsetDateTime.now();
        var manifest = CorpusFiles.JSON.createObjectNode()
                .put("source", "user-upload").put("kb_id", kbId.toString())
                .put("file_name", fileName == null ? "" : fileName).put("file_sha256", fileSha256)
                .put("raw_path", rawPath == null ? "" : rawPath)
                .put("raw_sha256", fileSha256)
                .put("uploaded_at", observed.toString());
        String manifestJson = CorpusFiles.JSON.writeValueAsString(manifest);
        String manifestHash = CorpusFiles.hash(manifestJson.getBytes(StandardCharsets.UTF_8));
        String url = "upload://" + (fileName == null || fileName.isBlank() ? "file" : fileName.replace(" ", "%20"));
        VersionMetadata metadata = new VersionMetadata("", "[]", "", "用户上传", null, null, null, null, "UNKNOWN", "");
        try (var connection = connections.open()) {
            connection.setAutoCommit(false);
            try {
                // 统一加锁顺序：文档 advisory 事务锁 -> 文档行 -> 任务行（与取消/准备/失败回写一致）。
                execute(connection, "SELECT pg_advisory_xact_lock(?)", documentId.getMostSignificantBits());
                String currentStatus = null;
                try (var existing = connection.prepareStatement(
                        "SELECT status FROM policy_corpus.t_policy_document WHERE id=? FOR UPDATE")) {
                    existing.setObject(1, documentId);
                    try (var result = existing.executeQuery()) {
                        if (result.next()) currentStatus = result.getString(1);
                    }
                }
                // 锁任务行并校验 fencing：仅当前租约持有者且租约未过期才能继续发布。
                try (var leaseStatement = connection.prepareStatement("""
                        SELECT status, COALESCE(lease_owner,'') AS lease_owner, attempts,
                               (lease_until IS NOT NULL AND lease_until > clock_timestamp()) AS lease_valid
                        FROM policy_corpus.t_kb_document_task WHERE id=? FOR UPDATE
                        """)) {
                    leaseStatement.setObject(1, taskId);
                    try (var lease = leaseStatement.executeQuery()) {
                        if (!lease.next() || !"RUNNING".equals(lease.getString("status"))
                                || !owner.equals(lease.getString("lease_owner"))
                                || lease.getInt("attempts") != attempt || !lease.getBoolean("lease_valid")) {
                            throw new LeaseLostException("任务租约已失效或归属已变更");
                        }
                    }
                }
                if (currentStatus != null && ("CANCELLED".equals(currentStatus) || "DELETING".equals(currentStatus))) {
                    throw new IllegalStateException("DOCUMENT_NOT_ACTIVE");
                }
                ensureProfile(connection, profile);
                if (currentStatus == null) {
                    execute(connection, """
                            INSERT INTO policy_corpus.t_policy_document
                              (id,source_id,identity_key,identity_basis,kb_id,title,file_name,status,error_message,updated_at)
                            VALUES(?,?,?,'EXTERNAL_ID',?,?,?,'PROCESSING','',clock_timestamp())
                            """, documentId, sourceId, identityKey, kbId, title, fileName == null ? "" : fileName);
                }
                // origin_capture_id 为延迟外键：版本先写，随后登记同一事务内的来源观察记录。
                insertVersion(connection, versionId, documentId, contentHash, recipe, captureId, title, blocksJson, metadata);
                execute(connection, """
                        INSERT INTO policy_corpus.t_source_capture
                          (id,source_id,batch_id,url,observed_at,dataset_root,manifest_entry,entry_hash,status,version_id,error_message)
                        VALUES(?,?,?,?,?,?,?::jsonb,?,?,?,?)
                        ON CONFLICT (id) DO UPDATE SET
                          observed_at=EXCLUDED.observed_at, dataset_root=EXCLUDED.dataset_root,
                          manifest_entry=EXCLUDED.manifest_entry, entry_hash=EXCLUDED.entry_hash,
                          status='INDEXED', version_id=EXCLUDED.version_id, error_message=NULL
                        """, captureId, sourceId, "upload-" + documentId, url, observed,
                        datasetRoot == null || datasetRoot.isBlank() ? "upload" : datasetRoot,
                        manifestJson, manifestHash, "INDEXED", versionId, null);
                for (int i = 0; i < chunks.size(); i++) {
                    HtmlPolicyParser.Block block = chunks.get(i);
                    String kind = block.kind() == null ? "PARAGRAPH" : block.kind().toUpperCase(java.util.Locale.ROOT);
                    if (!java.util.Set.of("HEADING", "PARAGRAPH", "TABLE").contains(kind)) kind = "PARAGRAPH";
                    String contextHeader = block.context() == null ? "" : block.context();
                    UUID chunkId = CorpusFiles.id(versionId + "\n" + i);
                    execute(connection, """
                            INSERT INTO policy_corpus.t_policy_chunk(id,version_id,ordinal,block_id,kind,location,text,embedding_text,context_header)
                            VALUES(?,?,?,?,?,?,?,?,?) ON CONFLICT DO NOTHING
                            """, chunkId, versionId, i, block.id() == null || block.id().isBlank() ? "b" + (i + 1) : block.id(),
                            kind, block.location() == null || block.location().isBlank() ? "p:" + (i + 1) : block.location(),
                            block.text(), embeddingText(title, contextHeader, block.text()), contextHeader);
                    execute(connection, """
                            INSERT INTO policy_corpus.t_policy_embedding(chunk_id,version_id,profile_id,dimensions,embedding)
                            VALUES(?,?,?,?,?::vector) ON CONFLICT DO NOTHING
                            """, chunkId, versionId, profile.id(), profile.dimensions(),
                            vectorLiteral(vectors.get(i), profile.dimensions()));
                }
                UUID metadataId = ensureMetadataSnapshot(connection, sourceId, documentId, metadata, captureId, observed);
                OffsetDateTime publishedAt = OffsetDateTime.now();
                execute(connection, """
                        INSERT INTO policy_corpus.t_document_index
                          (document_id,profile_id,version_id,metadata_id,capture_id,observed_at,
                           published_task_id,published_attempt,published_at)
                        VALUES(?,?,?,?,?,?,?,?,?)
                        ON CONFLICT (document_id,profile_id) DO UPDATE SET
                          version_id=EXCLUDED.version_id, metadata_id=EXCLUDED.metadata_id,
                          capture_id=EXCLUDED.capture_id, observed_at=EXCLUDED.observed_at,
                          published_task_id=EXCLUDED.published_task_id,
                          published_attempt=EXCLUDED.published_attempt,
                          published_at=EXCLUDED.published_at
                        """, documentId, profile.id(), versionId, metadataId, captureId, observed,
                        taskId, attempt, publishedAt);
                execute(connection, """
                        UPDATE policy_corpus.t_policy_document
                        SET title=?, file_name=?, status='COMPLETED', error_message='', updated_at=clock_timestamp()
                        WHERE id=?
                        """, title, fileName == null ? "" : fileName, documentId);
                // 任务 COMPLETED 与索引指针/文档状态同事务提交；租约到期或归属变更则整笔回滚。
                int finished;
                try (var finish = connection.prepareStatement("""
                        UPDATE policy_corpus.t_kb_document_task
                        SET status='COMPLETED', lease_owner='', lease_until=NULL, error_message='',
                            finished_at=clock_timestamp(), updated_at=clock_timestamp(),
                            published_version_id=?, published_attempt=?, published_at=clock_timestamp(),
                            next_attempt_at=clock_timestamp()
                        WHERE id=? AND status='RUNNING' AND lease_owner=? AND attempts=?
                          AND lease_until > clock_timestamp()
                        """)) {
                    finish.setObject(1, versionId);
                    finish.setInt(2, attempt);
                    finish.setObject(3, taskId);
                    finish.setString(4, owner);
                    finish.setInt(5, attempt);
                    finished = finish.executeUpdate();
                }
                if (finished != 1) throw new LeaseLostException("提交前租约已失效");
                connection.commit();
                return new UploadedDocument(documentId, versionId, title, chunks.size(), false);
            } catch (SQLException | RuntimeException e) {
                connection.rollback();
                throw e;
            }
        }
    }

    public List<Document> search(Profile profile, float[] query, int topK, double threshold) throws SQLException {
        return search(profile, query, topK, threshold, KbScope.defaultPolicy());
    }

    public List<Document> search(Profile profile, float[] query, int topK, double threshold, KbScope scope) throws SQLException {
        if (scope == null) throw new IllegalArgumentException("知识库范围不能为空");
        String vector = vectorLiteral(query, profile.dimensions());
        // 1024 维资料命中 V013 的 HNSW 表达式部分索引；其他维度保持原 SQL 回退精确扫描。
        boolean indexed1024 = profile.dimensions() == 1024;
        String embeddingExpr = indexed1024 ? "(e.embedding::vector(1024))" : "e.embedding";
        String vectorCast = indexed1024 ? "::vector(1024)" : "::vector";
        String dimensionFilter = indexed1024 ? " AND e.dimensions = 1024" : "";
        String orderBy = indexed1024
                ? "ORDER BY " + embeddingExpr + " <=> ?" + vectorCast + " LIMIT ?"
                : "ORDER BY " + embeddingExpr + " <=> ?" + vectorCast + ",c.id LIMIT ?";
        try (var connection = connections.open()) {
            verifyProfile(connection, profile);
            try (var statement = prepare(connection, """
                    SELECT c.id,c.version_id,c.text,c.location,
                           CASE WHEN att.id IS NULL THEN v.title
                                ELSE att.parent_title || ' 附件：' || COALESCE(NULLIF(att.anchor_text, ''),
                                     regexp_replace(split_part(att.attachment_url, '?', 1), '^.*/', ''))
                           END AS title,
                           i.document_id,s.id AS capture_id,
                           COALESCE(att.attachment_url, s.manifest_entry->>'final_url', s.url) AS url,
                           COALESCE(att.attachment_raw_path, s.manifest_entry->>'raw_path', s.manifest_entry->'raw_page'->>'raw_path') AS raw_path,
                           COALESCE(att.attachment_raw_sha256, s.manifest_entry->>'raw_sha256', s.manifest_entry->'raw_page'->>'raw_sha256') AS raw_sha256,
                           COALESCE(s.manifest_entry->>'published_at_raw', s.manifest_entry->>'publish_time') AS published_at,
                           CASE WHEN att.id IS NULL THEN m.document_no ELSE v.document_no END AS document_no,
                           m.issuing_organs::text AS issuing_organs,
                           m.region,
                           m.category,
                           m.written_date::text AS written_date,
                           m.publish_date::text AS publish_date,
                           m.implementation_date::text AS implementation_date,
                           m.abolition_date::text AS abolition_date,
                           m.validity_status,
                           m.validity_raw,
                           1-(%s <=> ?%s) AS score
                    FROM policy_corpus.t_document_index i
                    JOIN policy_corpus.t_policy_document doc ON doc.id=i.document_id AND doc.kb_id = ANY(?::uuid[])
                    JOIN policy_corpus.t_policy_version v ON v.id=i.version_id
                    JOIN policy_corpus.t_policy_chunk c ON c.version_id=i.version_id AND c.is_enabled=TRUE
                    JOIN policy_corpus.t_policy_embedding e ON e.chunk_id=c.id AND e.profile_id=i.profile_id
                    JOIN policy_corpus.t_source_capture s ON s.id=v.origin_capture_id
                    LEFT JOIN LATERAL (
                        SELECT a.id, a.attachment_url, a.anchor_text, a.raw_path AS attachment_raw_path,
                               a.raw_sha256 AS attachment_raw_sha256, pv.title AS parent_title, pi.metadata_id AS parent_metadata_id
                        FROM policy_corpus.t_policy_attachment a
                        JOIN policy_corpus.t_document_index pi ON pi.document_id=a.parent_document_id
                          AND pi.profile_id=i.profile_id AND pi.version_id=a.parent_version_id
                        JOIN policy_corpus.t_policy_version pv ON pv.id=a.parent_version_id
                        WHERE a.document_id=i.document_id AND a.version_id=i.version_id AND a.status='INDEXED'
                        ORDER BY a.observed_at DESC, a.id LIMIT 1
                    ) att ON TRUE
                    LEFT JOIN policy_corpus.t_policy_metadata_snapshot pm ON pm.id=att.parent_metadata_id
                    JOIN policy_corpus.t_policy_metadata_snapshot m ON m.id=COALESCE(pm.id,i.metadata_id)
                    WHERE i.profile_id=? AND 1-(%s <=> ?%s) >= ?%s
                      AND (NOT EXISTS (SELECT 1 FROM policy_corpus.t_policy_attachment ax WHERE ax.document_id=i.document_id)
                           OR att.id IS NOT NULL)
                    %s
                    """.formatted(embeddingExpr, vectorCast, embeddingExpr, vectorCast, dimensionFilter, orderBy))) {
                statement.setString(1, vector);
                statement.setArray(2, connection.createArrayOf("uuid", scope.kbIds().toArray(UUID[]::new)));
                statement.setString(3, profile.id()); statement.setString(4, vector);
                statement.setDouble(5, threshold); statement.setString(6, vector); statement.setInt(7, topK);
                List<Document> documents = new ArrayList<>();
                try (var result = statement.executeQuery()) {
                    while (result.next()) {
                        Document base = evidenceDocument(result, profile);
                        var metadata = new LinkedHashMap<>(base.getMetadata());
                        metadata.put("score", result.getDouble("score"));
                        documents.add(Document.builder().id(base.getId()).text(base.getText()).metadata(metadata).build());
                    }
                }
                return documents;
            }
        }
    }

    public List<Document> searchKeywords(Profile profile, String[] terms, int limit) throws SQLException {
        return searchKeywords(profile, terms, limit, KbScope.defaultPolicy());
    }

    public List<Document> searchKeywords(Profile profile, String[] terms, int limit, KbScope scope) throws SQLException {
        if (terms == null || terms.length == 0) return List.of();
        List<String> candidates = new ArrayList<>();
        for (String term : terms) {
            if (term == null) continue;
            String value = term.trim().toLowerCase(Locale.ROOT);
            if (value.length() >= 3) candidates.add(value);
        }
        return searchKeywords(profile, terms, candidates.toArray(String[]::new), limit, scope);
    }

    /**
     * @param terms          全部打分关键词（含 2 字词/泛词）
     * @param candidateTerms 仅用于候选召回的 3 字以上关键词；为空时退回使用全部关键词
     */
    public List<Document> searchKeywords(Profile profile, String[] terms, String[] candidateTerms,
                                         int limit, KbScope scope) throws SQLException {
        if (terms == null || terms.length == 0) return List.of();
        if (scope == null) throw new IllegalArgumentException("知识库范围不能为空");
        List<String> normalized = new ArrayList<>();
        for (String term : terms) {
            if (term == null) continue;
            String value = term.trim().toLowerCase(Locale.ROOT);
            if (!value.isEmpty()) normalized.add(value);
        }
        if (normalized.isEmpty()) return List.of();
        LinkedHashSet<String> patternTerms = new LinkedHashSet<>();
        if (candidateTerms != null) {
            for (String term : candidateTerms) {
                if (term == null) continue;
                String value = term.trim().toLowerCase(Locale.ROOT);
                if (!value.isEmpty()) patternTerms.add(value);
            }
        }
        if (patternTerms.isEmpty()) patternTerms.addAll(normalized);
        try (var connection = connections.open()) {
            verifyProfile(connection, profile);
            double total = countVisibleChunks(connection, profile, scope);
            if (total <= 0) return List.of();
            StringBuilder likeClause = new StringBuilder();
            List<String> patterns = new ArrayList<>();
            for (String term : patternTerms) {
                if (likeClause.length() > 0) likeClause.append(" OR ");
                likeClause.append("lower(c.text) LIKE ?");
                patterns.add("%" + escapeLike(term) + "%");
            }
            if (patterns.isEmpty()) return List.of();
            String sql = """
                    WITH terms(term) AS (
                        SELECT DISTINCT t FROM unnest(?::text[]) AS t
                    ),
                    candidates AS (
                        SELECT c.id, c.version_id, c.ordinal, c.text, lower(c.text) AS body
                        FROM policy_corpus.t_document_index i
                        JOIN policy_corpus.t_policy_document doc ON doc.id=i.document_id AND doc.kb_id = ANY(?::uuid[])
                        JOIN policy_corpus.t_policy_version v ON v.id=i.version_id
                        JOIN policy_corpus.t_policy_chunk c ON c.version_id=i.version_id AND c.is_enabled=TRUE
                        WHERE i.profile_id=?
                          AND (NOT EXISTS (SELECT 1 FROM policy_corpus.t_policy_attachment ax WHERE ax.document_id=i.document_id)
                               OR EXISTS (SELECT 1 FROM policy_corpus.t_policy_attachment ax
                                          WHERE ax.document_id=i.document_id AND ax.version_id=i.version_id AND ax.status='INDEXED'))
                          AND (%s)
                    ),
                    term_df AS (
                        SELECT t.term, count(ca.id) AS df
                        FROM terms t JOIN candidates ca ON strpos(ca.body, t.term) > 0
                        GROUP BY t.term
                    ),
                    matches AS (
                        SELECT ca.id, ca.ordinal, ca.text,
                               sum(ln(1.0 + ?::double precision / (1.0 + d.df))) AS score,
                               count(*) AS hits
                        FROM terms t
                        JOIN term_df d ON d.term=t.term
                        JOIN candidates ca ON strpos(ca.body, t.term) > 0
                        GROUP BY ca.id, ca.ordinal, ca.text
                    ),
                    top AS (
                        SELECT mm.id, mm.score, mm.hits
                        FROM matches mm
                        ORDER BY mm.score DESC, mm.hits DESC, octet_length(mm.text) ASC, mm.ordinal ASC, mm.id ASC
                        LIMIT ?
                    )
                    SELECT c.id,c.version_id,c.text,c.location,
                           CASE WHEN att.id IS NULL THEN v.title
                                ELSE att.parent_title || ' 附件：' || COALESCE(NULLIF(att.anchor_text, ''),
                                     regexp_replace(split_part(att.attachment_url, '?', 1), '^.*/', ''))
                           END AS title,
                           i.document_id,s.id AS capture_id,
                           COALESCE(att.attachment_url, s.manifest_entry->>'final_url', s.url) AS url,
                           COALESCE(att.attachment_raw_path, s.manifest_entry->>'raw_path', s.manifest_entry->'raw_page'->>'raw_path') AS raw_path,
                           COALESCE(att.attachment_raw_sha256, s.manifest_entry->>'raw_sha256', s.manifest_entry->'raw_page'->>'raw_sha256') AS raw_sha256,
                           COALESCE(s.manifest_entry->>'published_at_raw', s.manifest_entry->>'publish_time') AS published_at,
                           CASE WHEN att.id IS NULL THEN m.document_no ELSE v.document_no END AS document_no,
                           m.issuing_organs::text AS issuing_organs,
                           m.region,
                           m.category,
                           m.written_date::text AS written_date,
                           m.publish_date::text AS publish_date,
                           m.implementation_date::text AS implementation_date,
                           m.abolition_date::text AS abolition_date,
                           m.validity_status,
                           m.validity_raw
                    FROM top t
                    JOIN policy_corpus.t_policy_chunk c ON c.id=t.id
                    JOIN policy_corpus.t_document_index i ON i.version_id=c.version_id AND i.profile_id=?
                    JOIN policy_corpus.t_policy_version v ON v.id=i.version_id
                    JOIN policy_corpus.t_source_capture s ON s.id=v.origin_capture_id
                    LEFT JOIN LATERAL (
                        SELECT a.id, a.attachment_url, a.anchor_text, a.raw_path AS attachment_raw_path,
                               a.raw_sha256 AS attachment_raw_sha256, pv.title AS parent_title, pi.metadata_id AS parent_metadata_id
                        FROM policy_corpus.t_policy_attachment a
                        JOIN policy_corpus.t_document_index pi ON pi.document_id=a.parent_document_id
                          AND pi.profile_id=i.profile_id AND pi.version_id=a.parent_version_id
                        JOIN policy_corpus.t_policy_version pv ON pv.id=a.parent_version_id
                        WHERE a.document_id=i.document_id AND a.version_id=i.version_id AND a.status='INDEXED'
                        ORDER BY a.observed_at DESC, a.id LIMIT 1
                    ) att ON TRUE
                    LEFT JOIN policy_corpus.t_policy_metadata_snapshot pm ON pm.id=att.parent_metadata_id
                    JOIN policy_corpus.t_policy_metadata_snapshot m ON m.id=COALESCE(pm.id,i.metadata_id)
                    ORDER BY t.score DESC, t.hits DESC, octet_length(c.text) ASC, c.ordinal ASC, c.id ASC
                    LIMIT ?
                    """.formatted(likeClause);
            try (var statement = prepare(connection, sql)) {
                int index = 1;
                statement.setArray(index++, connection.createArrayOf("text", normalized.toArray(String[]::new)));
                statement.setArray(index++, connection.createArrayOf("uuid", scope.kbIds().toArray(UUID[]::new)));
                statement.setString(index++, profile.id());
                for (String pattern : patterns) statement.setString(index++, pattern);
                statement.setDouble(index++, total);
                statement.setInt(index++, limit);
                statement.setString(index++, profile.id());
                statement.setInt(index++, limit);
                List<Document> documents = new ArrayList<>();
                try (var result = statement.executeQuery()) {
                    while (result.next()) documents.add(evidenceDocument(result, profile));
                }
                return documents;
            }
        }
    }

    /** 深度思考读取工具：按分块/文档/位置读取已发布且当前授权库范围内的片段，可选相邻条款。 */
    public List<Document> readPublishedChunks(Profile profile, KbScope scope, UUID chunkId, UUID documentId,
                                              String location, boolean includeNeighbors, int limit) throws SQLException {
        if (scope == null) throw new IllegalArgumentException("知识库范围不能为空");
        if (chunkId == null && documentId == null) throw new IllegalArgumentException("需要提供 chunkId 或 documentId");
        int max = Math.max(1, Math.min(limit, 10));
        String base = """
                SELECT c.id,c.version_id,c.text,c.location,c.ordinal,
                       CASE WHEN att.id IS NULL THEN v.title
                            ELSE att.parent_title || ' 附件：' || COALESCE(NULLIF(att.anchor_text, ''),
                                 regexp_replace(split_part(att.attachment_url, '?', 1), '^.*/', ''))
                       END AS title,
                       i.document_id,s.id AS capture_id,
                       COALESCE(att.attachment_url, s.manifest_entry->>'final_url', s.url) AS url,
                       COALESCE(att.attachment_raw_path, s.manifest_entry->>'raw_path', s.manifest_entry->'raw_page'->>'raw_path') AS raw_path,
                       COALESCE(att.attachment_raw_sha256, s.manifest_entry->>'raw_sha256', s.manifest_entry->'raw_page'->>'raw_sha256') AS raw_sha256,
                       COALESCE(s.manifest_entry->>'published_at_raw', s.manifest_entry->>'publish_time') AS published_at,
                       CASE WHEN att.id IS NULL THEN m.document_no ELSE v.document_no END AS document_no,
                       m.issuing_organs::text AS issuing_organs,
                       m.region, m.category,
                       m.written_date::text AS written_date, m.publish_date::text AS publish_date,
                       m.implementation_date::text AS implementation_date, m.abolition_date::text AS abolition_date,
                       m.validity_status, m.validity_raw, 0.0 AS score
                FROM policy_corpus.t_document_index i
                JOIN policy_corpus.t_policy_document doc ON doc.id=i.document_id
                JOIN policy_corpus.t_policy_version v ON v.id=i.version_id
                JOIN policy_corpus.t_policy_chunk c ON c.version_id=i.version_id AND c.is_enabled=TRUE
                JOIN policy_corpus.t_source_capture s ON s.id=v.origin_capture_id
                LEFT JOIN LATERAL (
                    SELECT a.id, a.attachment_url, a.anchor_text, a.raw_path AS attachment_raw_path,
                           a.raw_sha256 AS attachment_raw_sha256, pv.title AS parent_title, pi.metadata_id AS parent_metadata_id
                    FROM policy_corpus.t_policy_attachment a
                    JOIN policy_corpus.t_document_index pi ON pi.document_id=a.parent_document_id
                      AND pi.profile_id=i.profile_id AND pi.version_id=a.parent_version_id
                    JOIN policy_corpus.t_policy_version pv ON pv.id=a.parent_version_id
                    WHERE a.document_id=i.document_id AND a.version_id=i.version_id AND a.status='INDEXED'
                    ORDER BY a.observed_at DESC, a.id LIMIT 1
                ) att ON TRUE
                LEFT JOIN policy_corpus.t_policy_metadata_snapshot pm ON pm.id=att.parent_metadata_id
                JOIN policy_corpus.t_policy_metadata_snapshot m ON m.id=COALESCE(pm.id,i.metadata_id)
                WHERE doc.kb_id = ANY(?::uuid[]) AND i.profile_id=?
                  AND (NOT EXISTS (SELECT 1 FROM policy_corpus.t_policy_attachment ax WHERE ax.document_id=i.document_id)
                       OR att.id IS NOT NULL)
                """;
        try (var connection = connections.open()) {
            verifyProfile(connection, profile);
            String sql;
            if (chunkId != null && includeNeighbors) {
                sql = base + " AND c.version_id = (SELECT version_id FROM policy_corpus.t_policy_chunk WHERE id=?)"
                        + " AND c.ordinal BETWEEN (SELECT ordinal FROM policy_corpus.t_policy_chunk WHERE id=?) - 1"
                        + " AND (SELECT ordinal FROM policy_corpus.t_policy_chunk WHERE id=?) + 1"
                        + " ORDER BY c.ordinal LIMIT ?";
            } else if (chunkId != null) {
                sql = base + " AND c.id = ? LIMIT ?";
            } else if (location != null && !location.isBlank()) {
                sql = base + " AND i.document_id = ? AND c.location ILIKE ? ORDER BY c.ordinal LIMIT ?";
            } else {
                sql = base + " AND i.document_id = ? ORDER BY c.ordinal LIMIT ?";
            }
            try (var statement = prepare(connection, sql)) {
                int index = 1;
                statement.setArray(index++, connection.createArrayOf("uuid", scope.kbIds().toArray(UUID[]::new)));
                statement.setString(index++, profile.id());
                if (chunkId != null && includeNeighbors) {
                    statement.setObject(index++, chunkId);
                    statement.setObject(index++, chunkId);
                    statement.setObject(index++, chunkId);
                    statement.setInt(index, max);
                } else if (chunkId != null) {
                    statement.setObject(index++, chunkId);
                    statement.setInt(index, max);
                } else if (location != null && !location.isBlank()) {
                    statement.setObject(index++, documentId);
                    statement.setString(index++, "%" + escapeLike(location.strip()) + "%");
                    statement.setInt(index, max);
                } else {
                    statement.setObject(index++, documentId);
                    statement.setInt(index, max);
                }
                List<Document> documents = new ArrayList<>();
                try (var result = statement.executeQuery()) {
                    while (result.next()) documents.add(evidenceDocument(result, profile));
                }
                return documents;
            }
        }
    }

    private static String escapeLike(String value) {
        return value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    private double countVisibleChunks(Connection connection, Profile profile, KbScope scope) throws SQLException {
        try (var statement = prepare(connection, """
                SELECT count(*)
                FROM policy_corpus.t_document_index i
                JOIN policy_corpus.t_policy_document doc ON doc.id=i.document_id AND doc.kb_id = ANY(?::uuid[])
                JOIN policy_corpus.t_policy_chunk c ON c.version_id=i.version_id AND c.is_enabled=TRUE
                WHERE i.profile_id=?
                  AND (NOT EXISTS (SELECT 1 FROM policy_corpus.t_policy_attachment ax WHERE ax.document_id=i.document_id)
                       OR EXISTS (SELECT 1 FROM policy_corpus.t_policy_attachment ax
                                  WHERE ax.document_id=i.document_id AND ax.version_id=i.version_id AND ax.status='INDEXED'))
                """)) {
            statement.setArray(1, connection.createArrayOf("uuid", scope.kbIds().toArray(UUID[]::new)));
            statement.setString(2, profile.id());
            try (var result = statement.executeQuery()) {
                result.next();
                return result.getDouble(1);
            }
        }
    }

    public List<Document> expandSections(Profile profile, List<Document> ranked, int maximum) throws SQLException {
        return expandSections(profile, ranked, maximum, false);
    }

    /** 按“第X条”边界补齐条款；includeBoundaries 为 true 时再补每份命中版本的版头前 2 片段与版记末 2 片段。 */
    public List<Document> expandSections(Profile profile, List<Document> ranked, int maximum, boolean includeBoundaries) throws SQLException {
        return expandSections(profile, ranked, maximum, includeBoundaries, false);
    }

    /** includeNeighborClauses 为 true 时额外补命中条款相邻的上一条/下一条，避免资金标准等相邻条款漏召回。 */
    public List<Document> expandSections(Profile profile, List<Document> ranked, int maximum, boolean includeBoundaries,
                                         boolean includeNeighborClauses) throws SQLException {
        var expanded = new LinkedHashMap<String, Document>();
        ranked.forEach(document -> expanded.put(document.getId(), document));
        if (ranked.isEmpty() || expanded.size() >= maximum) return List.copyOf(expanded.values());
        try (var connection = connections.open()) {
            if (expanded.size() < maximum) {
                List<UUID> seedIds = new ArrayList<>();
                for (Document document : ranked) {
                    try { seedIds.add(UUID.fromString(document.getId())); }
                    catch (IllegalArgumentException ignored) { }
                }
                if (!seedIds.isEmpty()) {
                    Map<String, List<String>> candidates = clauseExpansionIds(connection, profile, seedIds, includeNeighborClauses);
                    Map<String, Document> loaded = loadEvidence(connection, profile, collectIds(candidates));
                    for (Document document : ranked) {
                        addExpanded(expanded, candidates.get(document.getId()), loaded, maximum);
                    }
                }
            }
            if (expanded.size() < maximum) {
                List<UUID> versions = versionIds(ranked);
                if (!versions.isEmpty()) {
                    Map<String, List<String>> candidates = referenceExpansionIds(connection, versions);
                    Map<String, Document> loaded = loadEvidence(connection, profile, collectIds(candidates));
                    var seenVersions = new java.util.HashSet<String>();
                    for (Document document : ranked) {
                        if (expanded.size() >= maximum) break;
                        String versionId = stringMetadata(document, "version_id");
                        if (versionId == null || !seenVersions.add(versionId)) continue;
                        addExpanded(expanded, candidates.get(versionId), loaded, maximum);
                    }
                }
            }
            if (includeBoundaries && expanded.size() < maximum) {
                List<UUID> versions = versionIds(ranked);
                if (!versions.isEmpty()) {
                    Map<String, List<String>> candidates = boundaryExpansionIds(connection, versions);
                    Map<String, Document> loaded = loadEvidence(connection, profile, collectIds(candidates));
                    var seenVersions = new java.util.HashSet<String>();
                    for (Document document : ranked) {
                        if (expanded.size() >= maximum) break;
                        String versionId = stringMetadata(document, "version_id");
                        if (versionId == null || !seenVersions.add(versionId)) continue;
                        addExpanded(expanded, candidates.get(versionId), loaded, maximum);
                    }
                }
            }
        }
        return List.copyOf(expanded.values());
    }

    private static String stringMetadata(Document document, String key) {
        Object value = document.getMetadata().get(key);
        return value == null || value.toString().isBlank() ? null : value.toString();
    }

    private static List<UUID> versionIds(List<Document> ranked) {
        var ids = new java.util.LinkedHashSet<UUID>();
        for (Document document : ranked) {
            String value = stringMetadata(document, "version_id");
            if (value == null) continue;
            try { ids.add(UUID.fromString(value)); }
            catch (IllegalArgumentException ignored) { }
        }
        return List.copyOf(ids);
    }

    private static List<UUID> collectIds(Map<String, List<String>> candidates) {
        var ids = new java.util.LinkedHashSet<UUID>();
        for (List<String> values : candidates.values()) {
            for (String value : values) {
                try { ids.add(UUID.fromString(value)); }
                catch (IllegalArgumentException ignored) { }
            }
        }
        return List.copyOf(ids);
    }

    private static void addExpanded(LinkedHashMap<String, Document> expanded, List<String> ids,
                                    Map<String, Document> loaded, int maximum) {
        if (ids == null) return;
        for (String id : ids) {
            if (expanded.size() >= maximum) return;
            Document document = loaded.get(id);
            if (document != null) expanded.putIfAbsent(id, document);
        }
    }

    private Map<String, List<String>> clauseExpansionIds(Connection connection, Profile profile,
                                                                 List<UUID> seedIds, boolean includeNeighborClauses) throws SQLException {
        String sql = """
                WITH seeds AS (
                    SELECT s.id, s.ord, c.version_id, c.ordinal
                    FROM unnest(?::uuid[]) WITH ORDINALITY AS s(id, ord)
                    JOIN policy_corpus.t_policy_chunk c ON c.id = s.id
                    JOIN policy_corpus.t_document_index i ON i.version_id = c.version_id AND i.profile_id = ?
                ),
                ranges AS (
                    SELECT s.id, s.ord, s.version_id, s.ordinal,
                           COALESCE((SELECT max(h.ordinal) FROM policy_corpus.t_policy_chunk h
                                     WHERE h.version_id=s.version_id AND h.ordinal<=s.ordinal
                                       AND h.text ~ '^第[一二三四五六七八九十百0-9]+条'), s.ordinal) AS start_ord,
                           COALESCE((SELECT min(h.ordinal) FROM policy_corpus.t_policy_chunk h
                                     WHERE h.version_id=s.version_id AND h.ordinal>s.ordinal
                                       AND h.text ~ '^第[一二三四五六七八九十百0-9]+条'), s.ordinal + 1) AS end_ord,
                           (SELECT count(*) FROM policy_corpus.t_policy_chunk sc WHERE sc.version_id=s.version_id) AS version_chunks,
                           EXISTS (SELECT 1 FROM policy_corpus.t_policy_chunk sn
                                   WHERE sn.version_id=s.version_id AND sn.text ~ '^第[一二三四五六七八九十百0-9]+条') AS has_articles
                    FROM seeds s
                ),
                candidates AS (
                    SELECT r.id AS seed_id, r.ord AS seed_rank, c.id AS chunk_id, c.ordinal,
                           ROW_NUMBER() OVER (PARTITION BY r.ord ORDER BY c.ordinal) AS position
                    FROM ranges r
                    JOIN policy_corpus.t_policy_chunk c
                      ON c.version_id = r.version_id AND c.is_enabled = TRUE
                    WHERE (c.ordinal >= r.start_ord AND c.ordinal < r.end_ord)
                       OR (r.version_chunks <= 10 AND NOT r.has_articles)
                       OR (? AND (c.ordinal = r.ordinal - 1 OR c.ordinal = r.ordinal + 1)
                              AND c.text ~ '^第[一二三四五六七八九十百0-9]+条')
                )
                SELECT seed_id, chunk_id FROM candidates WHERE position <= 12 ORDER BY seed_rank, ordinal
                """;
        try (var statement = prepare(connection, sql)) {
            statement.setArray(1, connection.createArrayOf("uuid", seedIds.toArray(UUID[]::new)));
            statement.setString(2, profile.id());
            statement.setBoolean(3, includeNeighborClauses);
            return readGroupedIds(statement, "seed_id", "chunk_id");
        }
    }

    private Map<String, List<String>> referenceExpansionIds(Connection connection, List<UUID> versions) throws SQLException {
        String sql = """
                WITH targets AS (
                    SELECT version_id, min(ord) AS ord
                    FROM unnest(?::uuid[]) WITH ORDINALITY AS t(version_id, ord)
                    GROUP BY version_id
                ),
                arts AS (
                    SELECT t.version_id, t.ord, c.ordinal AS start_ord
                    FROM targets t
                    JOIN policy_corpus.t_policy_chunk c
                      ON c.version_id = t.version_id AND c.text ~ '^第[一二三四五六七八九十百0-9]+条'
                ),
                bounds AS (
                    SELECT version_id, ord, start_ord,
                           COALESCE(LEAD(start_ord) OVER (PARTITION BY version_id ORDER BY start_ord), 2147483647) AS end_ord
                    FROM arts
                ),
                numbered AS (
                    SELECT version_id, ord, start_ord, end_ord,
                           LAG(start_ord) OVER (PARTITION BY version_id ORDER BY start_ord) AS prev_start
                    FROM bounds
                ),
                ref AS (
                    SELECT n.version_id, n.ord AS version_rank, n.prev_start
                    FROM numbered n
                    WHERE n.prev_start IS NOT NULL
                      AND EXISTS (
                          SELECT 1 FROM policy_corpus.t_policy_chunk c
                          WHERE c.version_id=n.version_id AND c.ordinal>=n.start_ord AND c.ordinal<n.end_ord
                            AND c.text ~ '上述人员|前款')
                ),
                edges AS (
                    SELECT r.version_id, r.version_rank, c.id AS chunk_id, c.ordinal,
                           ROW_NUMBER() OVER (PARTITION BY r.version_id ORDER BY c.ordinal) AS position
                    FROM ref r
                    JOIN bounds pb ON pb.version_id = r.version_id AND pb.start_ord = r.prev_start
                    JOIN policy_corpus.t_policy_chunk c
                      ON c.version_id = r.version_id AND c.is_enabled = TRUE
                     AND c.ordinal >= pb.start_ord AND c.ordinal < pb.end_ord
                )
                SELECT version_id, chunk_id FROM edges WHERE position <= 12 ORDER BY version_rank, ordinal
                """;
        try (var statement = prepare(connection, sql)) {
            statement.setArray(1, connection.createArrayOf("uuid", versions.toArray(UUID[]::new)));
            return readGroupedIds(statement, "version_id", "chunk_id");
        }
    }

    private Map<String, List<String>> boundaryExpansionIds(Connection connection, List<UUID> versions) throws SQLException {
        String sql = """
                WITH targets AS (
                    SELECT version_id, min(ord) AS ord
                    FROM unnest(?::uuid[]) WITH ORDINALITY AS t(version_id, ord)
                    GROUP BY version_id
                ),
                limits AS (
                    SELECT t.version_id, t.ord, max(c.ordinal) AS max_ord
                    FROM targets t
                    JOIN policy_corpus.t_policy_chunk c ON c.version_id = t.version_id
                    GROUP BY t.version_id, t.ord
                ),
                edges AS (
                    SELECT t.version_id, t.ord AS version_rank, c.id AS chunk_id, c.ordinal,
                           ROW_NUMBER() OVER (PARTITION BY t.version_id ORDER BY c.ordinal) AS position
                    FROM targets t
                    JOIN limits l ON l.version_id = t.version_id
                    JOIN policy_corpus.t_policy_chunk c
                      ON c.version_id = t.version_id AND c.is_enabled = TRUE
                     AND (c.ordinal <= 1 OR c.ordinal >= GREATEST(0, l.max_ord - 1))
                )
                SELECT version_id, chunk_id FROM edges WHERE position <= 4 ORDER BY version_rank, ordinal
                """;
        try (var statement = prepare(connection, sql)) {
            statement.setArray(1, connection.createArrayOf("uuid", versions.toArray(UUID[]::new)));
            return readGroupedIds(statement, "version_id", "chunk_id");
        }
    }

    private static Map<String, List<String>> readGroupedIds(java.sql.PreparedStatement statement,
                                                            String groupColumn, String idColumn) throws SQLException {
        Map<String, List<String>> result = new LinkedHashMap<>();
        try (var resultSet = statement.executeQuery()) {
            while (resultSet.next()) {
                result.computeIfAbsent(resultSet.getString(groupColumn), key -> new ArrayList<>())
                        .add(resultSet.getString(idColumn));
            }
        }
        return result;
    }

    private Map<String, Document> loadEvidence(Connection connection, Profile profile, List<UUID> ids) throws SQLException {
        if (ids.isEmpty()) return Map.of();
        String sql = """
                SELECT c.id,c.version_id,c.text,c.location,
                       CASE WHEN att.id IS NULL THEN v.title
                            ELSE att.parent_title || ' 附件：' || COALESCE(NULLIF(att.anchor_text, ''),
                                 regexp_replace(split_part(att.attachment_url, '?', 1), '^.*/', ''))
                       END AS title,
                       i.document_id,s.id AS capture_id,
                       COALESCE(att.attachment_url, s.manifest_entry->>'final_url', s.url) AS url,
                       COALESCE(att.attachment_raw_path, s.manifest_entry->>'raw_path', s.manifest_entry->'raw_page'->>'raw_path') AS raw_path,
                       COALESCE(att.attachment_raw_sha256, s.manifest_entry->>'raw_sha256', s.manifest_entry->'raw_page'->>'raw_sha256') AS raw_sha256,
                       COALESCE(s.manifest_entry->>'published_at_raw', s.manifest_entry->>'publish_time') AS published_at,
                       CASE WHEN att.id IS NULL THEN m.document_no ELSE v.document_no END AS document_no,
                       m.issuing_organs::text AS issuing_organs,
                       m.region,
                       m.category,
                       m.written_date::text AS written_date,
                       m.publish_date::text AS publish_date,
                       m.implementation_date::text AS implementation_date,
                       m.abolition_date::text AS abolition_date,
                       m.validity_status,
                       m.validity_raw
                FROM policy_corpus.t_policy_chunk c
                JOIN policy_corpus.t_document_index i ON i.version_id = c.version_id AND i.profile_id = ?
                JOIN policy_corpus.t_policy_version v ON v.id = c.version_id
                JOIN policy_corpus.t_source_capture s ON s.id = v.origin_capture_id
                LEFT JOIN LATERAL (
                    SELECT a.id, a.attachment_url, a.anchor_text, a.raw_path AS attachment_raw_path,
                           a.raw_sha256 AS attachment_raw_sha256, pv.title AS parent_title, pi.metadata_id AS parent_metadata_id
                    FROM policy_corpus.t_policy_attachment a
                    JOIN policy_corpus.t_document_index pi ON pi.document_id=a.parent_document_id
                      AND pi.profile_id=i.profile_id AND pi.version_id=a.parent_version_id
                    JOIN policy_corpus.t_policy_version pv ON pv.id=a.parent_version_id
                    WHERE a.document_id=i.document_id AND a.version_id=i.version_id AND a.status='INDEXED'
                    ORDER BY a.observed_at DESC, a.id LIMIT 1
                ) att ON TRUE
                LEFT JOIN policy_corpus.t_policy_metadata_snapshot pm ON pm.id=att.parent_metadata_id
                JOIN policy_corpus.t_policy_metadata_snapshot m ON m.id=COALESCE(pm.id,i.metadata_id)
                WHERE c.id = ANY(?::uuid[]) AND c.is_enabled = TRUE
                  AND (NOT EXISTS (SELECT 1 FROM policy_corpus.t_policy_attachment ax WHERE ax.document_id=i.document_id)
                       OR att.id IS NOT NULL)
                """;
        try (var statement = prepare(connection, sql)) {
            statement.setString(1, profile.id());
            statement.setArray(2, connection.createArrayOf("uuid", ids.toArray(UUID[]::new)));
            Map<String, Document> documents = new LinkedHashMap<>();
            try (var result = statement.executeQuery()) {
                while (result.next()) {
                    Document document = evidenceDocument(result, profile);
                    documents.put(document.getId(), document);
                }
            }
            return documents;
        }
    }

    private static Document evidenceDocument(java.sql.ResultSet result, Profile profile) throws SQLException {
        var metadata = new LinkedHashMap<String, Object>();
        for (String field : List.of("version_id", "location", "title", "document_id", "capture_id", "raw_path", "raw_sha256"))
            metadata.put(field, result.getString(field));
        metadata.put("source_url", result.getString("url")); metadata.put("profile_id", profile.id());
        metadata.put("published_at", java.util.Objects.toString(result.getString("published_at"), ""));
        for (String field : List.of("document_no", "issuing_organs", "region", "category", "written_date", "publish_date",
                "implementation_date", "abolition_date", "validity_raw"))
            metadata.put(field, java.util.Objects.toString(result.getString(field), ""));
        String validity = result.getString("validity_status");
        metadata.put("validity_status", validity == null || validity.isBlank() ? "UNKNOWN" : validity);
        return Document.builder().id(result.getString("id")).text(result.getString("text")).metadata(metadata).build();
    }

    public static String embeddingText(String title, String text) { return title + "\n" + text; }

    /** 携带标题面包屑上下文的向量化文本：标题 → 章节路径 → 正文（上下文不进入原文 text）。 */
    public static String embeddingText(String title, String context, String text) {
        StringBuilder out = new StringBuilder();
        if (title != null && !title.isBlank()) out.append(title.trim());
        if (context != null && !context.isBlank()) {
            if (out.length() > 0) out.append('\n');
            out.append(context.trim());
        }
        if (text != null && !text.isBlank()) {
            if (out.length() > 0) out.append('\n');
            out.append(text);
        }
        return out.toString();
    }

    public static String vectorLiteral(float[] vector, int dimensions) {
        if (vector == null || vector.length != dimensions) throw new IllegalArgumentException("模型向量维度与profile不一致");
        StringBuilder result = new StringBuilder("[");
        double norm = 0;
        for (float value : vector) {
            if (!Float.isFinite(value)) throw new IllegalArgumentException("向量包含无效数值");
            norm += (double) value * value;
            if (result.length() > 1) result.append(',');
            result.append(value);
        }
        if (norm == 0) throw new IllegalArgumentException("零向量不可参与余弦检索");
        return result.append(']').toString();
    }

    private static void execute(Connection connection, String sql, Object... parameters) throws SQLException {
        try (var statement = connection.prepareStatement(sql)) {
            for (int i = 0; i < parameters.length; i++) statement.setObject(i + 1, parameters[i]);
            statement.execute();
        }
    }
}
