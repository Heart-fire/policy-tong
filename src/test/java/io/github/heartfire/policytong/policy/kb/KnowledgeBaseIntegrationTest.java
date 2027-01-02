package io.github.heartfire.policytong.policy.kb;

import io.github.heartfire.policytong.policy.document.PolicyCorpusRepository;
import io.github.heartfire.policytong.policy.ingestion.IngestTaskRepository;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.ai.document.Document;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** 真实 PostgreSQL 验证 V006 迁移、按库检索过滤与库删除清理，使用合成数据。 */
@EnabledIfEnvironmentVariable(named = "POLICY_INGEST_TEST_DB", matches = "true")
class KnowledgeBaseIntegrationTest {
    private static final PolicyCorpusRepository.Profile PROFILE = new PolicyCorpusRepository.Profile(
            "kb-synthetic-3d-v1", "test", "fixed-vector", "test-v1", 3, "title-text-v1");
    private static IngestTaskRepository.Connections connections;
    private static PolicyCorpusRepository corpus;
    private static KnowledgeBaseRepository kbRepository;
    private static final UUID PRIVATE_ID = UUID.fromString("22222222-2222-2222-2222-222222222222");
    private static final UUID DEFAULT_DOC = UUID.fromString("33333333-3333-3333-3333-333333333333");
    private static final UUID PRIVATE_DOC = UUID.fromString("44444444-4444-4444-4444-444444444444");

    @BeforeAll
    static void initialize() throws Exception {
        String port = System.getenv().getOrDefault("POLICY_INGEST_DB_PORT", "55432");
        if (!port.matches("[0-9]{1,5}")) throw new IllegalArgumentException("本机测试端口无效");
        connections = () -> DriverManager.getConnection("jdbc:postgresql://127.0.0.1:" + port + "/policy_agent_local_test",
                "policy_dev", System.getenv().getOrDefault("POLICY_INGEST_DB_PASSWORD", "policy_local_dev"));
        corpus = new PolicyCorpusRepository(connections);
        corpus.initializeSchema();
        kbRepository = new KnowledgeBaseRepository(connections);
    }

    @BeforeEach
    void reset() throws Exception {
        try (Connection connection = connections.open(); Statement statement = connection.createStatement()) {
            statement.execute("TRUNCATE policy_corpus.t_kb_document_task,policy_corpus.t_policy_chunk_revision,policy_corpus.t_policy_attachment,policy_corpus.t_document_index,"
                    + "policy_corpus.t_policy_embedding,policy_corpus.t_policy_chunk,"
                    + "policy_corpus.t_source_capture,policy_corpus.t_policy_version,"
                    + "policy_corpus.t_policy_document,policy_corpus.t_policy_metadata_snapshot,"
                    + "policy_corpus.t_embedding_profile");
            statement.execute("DELETE FROM policy_corpus.t_knowledge_base_member");
            statement.execute("DELETE FROM policy_corpus.t_knowledge_base WHERE is_default=FALSE");
        }
        corpus.ensureProfile(PROFILE);
    }

    @Test
    void migrationBackfillsDefaultKnowledgeBaseAndExistingDocuments() throws Exception {
        try (Connection connection = connections.open();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT name, visibility, is_default FROM policy_corpus.t_knowledge_base WHERE id=?")) {
            statement.setObject(1, KnowledgeBase.DEFAULT_ID);
            try (ResultSet result = statement.executeQuery()) {
                assertTrue(result.next());
                assertEquals("北京政策库", result.getString(1));
                assertEquals("PUBLIC", result.getString(2));
                assertTrue(result.getBoolean(3));
            }
        }
        insertDocument(KnowledgeBase.DEFAULT_ID, DEFAULT_DOC, "默认政策", "专属默认条款");
        try (Connection connection = connections.open();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT kb_id FROM policy_corpus.t_policy_document WHERE id=?")) {
            statement.setObject(1, DEFAULT_DOC);
            try (ResultSet result = statement.executeQuery()) {
                assertTrue(result.next());
                assertEquals(KnowledgeBase.DEFAULT_ID, result.getObject(1, UUID.class));
            }
        }
    }

    @Test
    void vectorAndKeywordSearchOnlyReturnDocumentsFromScopedKnowledgeBases() throws Exception {
        insertDocument(KnowledgeBase.DEFAULT_ID, DEFAULT_DOC, "默认政策", "专属默认条款");
        kbRepository.create(PRIVATE_ID, "私有库", "仅成员", KnowledgeBase.Visibility.PRIVATE, null);
        insertDocument(PRIVATE_ID, PRIVATE_DOC, "团队资料", "专属私有条款");

        List<Document> defaultOnly = corpus.search(PROFILE, new float[]{1, 0, 0}, 10, 0.0, KbScope.defaultPolicy());
        assertEquals(List.of(DEFAULT_DOC.toString()), documentIds(defaultOnly));

        List<Document> privateOnly = corpus.search(PROFILE, new float[]{1, 0, 0}, 10, 0.0, new KbScope(List.of(PRIVATE_ID)));
        assertEquals(List.of(PRIVATE_DOC.toString()), documentIds(privateOnly));

        List<Document> both = corpus.search(PROFILE, new float[]{1, 0, 0}, 10, 0.0,
                new KbScope(List.of(KnowledgeBase.DEFAULT_ID, PRIVATE_ID)));
        assertEquals(2, both.size());

        List<Document> keywordDefault = corpus.searchKeywords(PROFILE, new String[]{"专属"}, 10, new KbScope(List.of(PRIVATE_ID)));
        assertEquals(List.of(PRIVATE_DOC.toString()), documentIds(keywordDefault));
        assertEquals(List.of(DEFAULT_DOC.toString()),
                documentIds(corpus.searchKeywords(PROFILE, new String[]{"专属"}, 10, KbScope.defaultPolicy())));
    }

    @Test
    void purgeRemovesOnlyTargetKnowledgeBaseDocumentsAndVectors() throws Exception {
        insertDocument(KnowledgeBase.DEFAULT_ID, DEFAULT_DOC, "默认政策", "专属默认条款");
        kbRepository.create(PRIVATE_ID, "待删除库", "", KnowledgeBase.Visibility.PRIVATE, null);
        insertDocument(PRIVATE_ID, PRIVATE_DOC, "团队资料", "专属私有条款");
        insertChunkRevision(DEFAULT_DOC, "默认政策旧稿");
        insertChunkRevision(PRIVATE_DOC, "团队资料旧稿");

        kbRepository.markDeleting(PRIVATE_ID);
        kbRepository.purge(PRIVATE_ID);

        assertTrue(kbRepository.findById(PRIVATE_ID).isEmpty());
        assertEquals(1, count("SELECT count(*) FROM policy_corpus.t_policy_document"));
        assertEquals(1, count("SELECT count(*) FROM policy_corpus.t_policy_chunk"));
        assertEquals(1, count("SELECT count(*) FROM policy_corpus.t_policy_embedding"));
        assertEquals(1, count("SELECT count(*) FROM policy_corpus.t_document_index"));
        // 分块修订记录随目标库一起清理，默认库修订记录保留。
        assertEquals(0, count("SELECT count(*) FROM policy_corpus.t_policy_chunk_revision WHERE kb_id='" + PRIVATE_ID + "'"));
        assertEquals(1, count("SELECT count(*) FROM policy_corpus.t_policy_chunk_revision WHERE document_id='" + DEFAULT_DOC + "'"));
        assertThrows(KbException.class, () -> {
            kbRepository.markDeleting(KnowledgeBase.DEFAULT_ID);
        });
    }

    private static List<String> documentIds(List<Document> documents) {
        return documents.stream().map(document -> String.valueOf(document.getMetadata().get("document_id"))).toList();
    }

    private static long count(String sql) throws Exception {
        try (Connection connection = connections.open(); Statement statement = connection.createStatement();
             ResultSet result = statement.executeQuery(sql)) {
            result.next();
            return result.getLong(1);
        }
    }

    private static String hash(String value) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    }

    private static void insertDocument(UUID kbId, UUID docId, String title, String text) throws Exception {
        UUID captureId = UUID.randomUUID();
        UUID versionId = UUID.randomUUID();
        UUID metadataId = UUID.randomUUID();
        UUID chunkId = UUID.randomUUID();
        OffsetDateTime now = OffsetDateTime.now();
        try (Connection connection = connections.open()) {
            connection.setAutoCommit(false);
            try {
                exec(connection, "INSERT INTO policy_corpus.t_policy_document(id,source_id,identity_key,identity_basis,kb_id) VALUES(?,?,?,?,?)",
                        docId, "synthetic", "key-" + docId, "EXTERNAL_ID", kbId);
                // version.origin_capture_id 为延迟外键，先写版本再写 capture；capture.version_id 依赖版本已存在。
                exec(connection, "INSERT INTO policy_corpus.t_policy_version(id,document_id,normalized_sha256,parser_recipe,origin_capture_id,title,blocks,validity_status,region) VALUES(?,?,?,?,?,?,?::jsonb,'UNKNOWN','北京市')",
                        versionId, docId, hash("version-" + docId), "test-recipe", captureId, title,
                        "[{\"id\":\"b1\",\"kind\":\"PARAGRAPH\",\"location\":\"body\",\"text\":\"正文\"}]");
                exec(connection, "INSERT INTO policy_corpus.t_source_capture(id,source_id,batch_id,url,observed_at,dataset_root,manifest_entry,entry_hash,status,version_id) VALUES(?,?,?,?,?,?,?::jsonb,?,?,?)",
                        captureId, "synthetic", "batch", "https://example.test/" + docId, now, "memory",
                        "{\"final_url\":\"https://example.test/\",\"raw_path\":\"raw/page.html\",\"raw_sha256\":\"0000000000000000000000000000000000000000000000000000000000000000\"}", hash("capture-" + docId), "INDEXED", versionId);
                exec(connection, "INSERT INTO policy_corpus.t_policy_chunk(id,version_id,ordinal,block_id,kind,location,text,embedding_text) VALUES(?,?,?,?,?,?,?,?)",
                        chunkId, versionId, 0, "b1", "PARAGRAPH", "body", text, title + "\n" + text);
                exec(connection, "INSERT INTO policy_corpus.t_policy_embedding(chunk_id,version_id,profile_id,dimensions,embedding) VALUES(?,?,?,?,?::vector)",
                        chunkId, versionId, PROFILE.id(), PROFILE.dimensions(), "[1,0,0]");
                exec(connection, "INSERT INTO policy_corpus.t_policy_metadata_snapshot(id,document_id,source_id,metadata_sha256,origin_capture_id) VALUES(?,?,?,?,?)",
                        metadataId, docId, "synthetic", hash("meta-" + docId), captureId);
                exec(connection, "INSERT INTO policy_corpus.t_document_index(document_id,profile_id,version_id,capture_id,observed_at,metadata_id) VALUES(?,?,?,?,?,?)",
                        docId, PROFILE.id(), versionId, captureId, now, metadataId);
                connection.commit();
            } catch (Exception e) {
                connection.rollback();
                throw e;
            }
        }
    }

    private static void insertChunkRevision(UUID documentId, String text) throws Exception {
        try (Connection connection = connections.open();
             PreparedStatement statement = connection.prepareStatement(
                     "INSERT INTO policy_corpus.t_policy_chunk_revision"
                             + "(id,chunk_id,version_id,document_id,kb_id,revision,text,context_header,is_enabled,editor_id,edit_note) "
                             + "SELECT ?,c.id,c.version_id,d.id,d.kb_id,0,?,'',TRUE,'test','测试修订' "
                             + "FROM policy_corpus.t_policy_chunk c "
                             + "JOIN policy_corpus.t_policy_version v ON v.id=c.version_id "
                             + "JOIN policy_corpus.t_policy_document d ON d.id=v.document_id "
                             + "WHERE d.id=? LIMIT 1")) {
            statement.setObject(1, UUID.randomUUID());
            statement.setString(2, text);
            statement.setObject(3, documentId);
            assertEquals(1, statement.executeUpdate());
        }
    }

    private static void exec(Connection connection, String sql, Object... args) throws Exception {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            for (int i = 0; i < args.length; i++) statement.setObject(i + 1, args[i]);
            statement.executeUpdate();
        }
    }
}
