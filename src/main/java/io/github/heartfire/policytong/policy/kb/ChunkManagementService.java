package io.github.heartfire.policytong.policy.kb;

import io.github.heartfire.policytong.policy.document.PolicyCorpusRepository;
import org.springframework.ai.embedding.EmbeddingModel;

import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** 文档详情与 Chunk 管理：查看分块、编辑/禁用、重建向量索引、修订历史与回滚。 */
public class ChunkManagementService {
    private final KbAccessService access;
    private final DocumentChunkRepository chunks;
    private final PolicyCorpusRepository.Profile profile;
    private final EmbeddingModel embeddingModel;

    public ChunkManagementService(KbAccessService access, DocumentChunkRepository chunks,
                                  PolicyCorpusRepository.Profile profile, EmbeddingModel embeddingModel) {
        this.access = access;
        this.chunks = chunks;
        this.profile = profile;
        this.embeddingModel = embeddingModel;
    }

    public Map<String, Object> documentDetail(KbAccessService.Caller caller, UUID kbId, UUID documentId) throws SQLException {
        access.requireReadable(caller, kbId);
        Map<String, Object> detail = chunks.documentDetail(kbId, documentId);
        if (detail == null) throw KbException.notFound("文档不存在");
        return detail;
    }

    public Map<String, Object> listChunks(KbAccessService.Caller caller, UUID kbId, UUID documentId,
                                          int page, int size) throws SQLException {
        access.requireReadable(caller, kbId);
        if (chunks.documentDetail(kbId, documentId) == null) throw KbException.notFound("文档不存在");
        return chunks.listChunks(kbId, documentId, page, size);
    }

    public Map<String, Object> updateChunk(KbAccessService.Caller caller, UUID kbId, UUID documentId, UUID chunkId,
                                           String text, Boolean isEnabled, Integer expectedRevision, String note) throws SQLException {
        access.requireRole(caller, kbId, KnowledgeBase.Role.EDITOR);
        var updated = chunks.updateChunk(kbId, documentId, chunkId, text, isEnabled, expectedRevision,
                caller.userId() == null ? "" : caller.userId().toString(), note);
        return reindex(updated);
    }

    public List<DocumentChunkRepository.RevisionRow> revisions(KbAccessService.Caller caller, UUID kbId,
                                                               UUID documentId, UUID chunkId) throws SQLException {
        access.requireReadable(caller, kbId);
        return chunks.revisions(kbId, documentId, chunkId);
    }

    public Map<String, Object> revertChunk(KbAccessService.Caller caller, UUID kbId, UUID documentId, UUID chunkId,
                                           int revision, Integer expectedRevision) throws SQLException {
        access.requireRole(caller, kbId, KnowledgeBase.Role.EDITOR);
        var target = chunks.findRevision(kbId, documentId, chunkId, revision);
        var updated = chunks.updateChunk(kbId, documentId, chunkId, target.text(), target.enabled(),
                expectedRevision, caller.userId() == null ? "" : caller.userId().toString(), "回滚到版本 r" + revision);
        return reindex(updated);
    }

    private Map<String, Object> reindex(DocumentChunkRepository.ChunkRow row) throws SQLException {
        if (!row.enabled()) {
            chunks.markIndexStatus(row.id(), row.revision(), "READY");
            return view(row, "READY");
        }
        if (row.indexStatus().equals("FAILED")) {
            // 调用方显式再次提交相同内容时允许重试索引
        }
        if (profile == null || embeddingModel == null) {
            chunks.markIndexStatus(row.id(), row.revision(), "FAILED");
            throw new KbException(503, "INDEX_UNAVAILABLE", "分块内容已保存，但当前环境未启用嵌入模型，索引状态为 FAILED");
        }
        try {
            String embeddingText = PolicyCorpusRepository.embeddingText(row.title(), row.contextHeader(), row.text());
            List<float[]> vectors = embeddingModel.embed(List.of(embeddingText));
            if (vectors == null || vectors.size() != 1 || vectors.getFirst() == null
                    || vectors.getFirst().length != profile.dimensions()) {
                throw new IllegalStateException("embedding dimension mismatch");
            }
            chunks.updateEmbeddingAndReady(row, vectors.getFirst(), profile);
            return view(row, "READY");
        } catch (RuntimeException e) {
            chunks.markIndexStatus(row.id(), row.revision(), "FAILED");
            throw new KbException(502, "CHUNK_INDEX_FAILED", "分块内容已保存，但重建向量索引失败，请稍后重试");
        }
    }

    private static Map<String, Object> view(DocumentChunkRepository.ChunkRow row, String indexStatus) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", row.id().toString());
        item.put("ordinal", row.ordinal());
        item.put("blockId", row.blockId());
        item.put("kind", row.kind());
        item.put("location", row.location());
        item.put("text", row.text());
        item.put("contextHeader", row.contextHeader());
        item.put("isEnabled", row.enabled());
        item.put("contentRevision", row.revision());
        item.put("indexStatus", indexStatus);
        item.put("lastEditorId", row.lastEditorId());
        return item;
    }
}
