-- 文档详情与分块管理：分块可启用/禁用、修订版本、索引同步状态与回滚。
ALTER TABLE policy_corpus.t_policy_chunk
    ADD COLUMN IF NOT EXISTS is_enabled BOOLEAN NOT NULL DEFAULT TRUE,
    ADD COLUMN IF NOT EXISTS content_revision INTEGER NOT NULL DEFAULT 0,
    ADD COLUMN IF NOT EXISTS index_status VARCHAR(16) NOT NULL DEFAULT 'READY',
    ADD COLUMN IF NOT EXISTS source_text TEXT NOT NULL DEFAULT '',
    ADD COLUMN IF NOT EXISTS last_editor_id VARCHAR(64) NOT NULL DEFAULT '',
    ADD COLUMN IF NOT EXISTS updated_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp();

DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'ck_policy_chunk_index_status') THEN
        ALTER TABLE policy_corpus.t_policy_chunk
            ADD CONSTRAINT ck_policy_chunk_index_status
            CHECK (index_status IN ('READY', 'PROCESSING', 'FAILED'));
    END IF;
END $$;

CREATE TABLE IF NOT EXISTS policy_corpus.t_policy_chunk_revision (
    id UUID PRIMARY KEY,
    chunk_id UUID NOT NULL,
    version_id UUID NOT NULL,
    document_id UUID NOT NULL,
    kb_id UUID NOT NULL REFERENCES policy_corpus.t_knowledge_base(id),
    revision INTEGER NOT NULL CHECK (revision >= 0),
    text TEXT NOT NULL,
    context_header TEXT NOT NULL DEFAULT '',
    is_enabled BOOLEAN NOT NULL DEFAULT TRUE,
    editor_id VARCHAR(64) NOT NULL DEFAULT '',
    edit_note TEXT NOT NULL DEFAULT '',
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    UNIQUE (chunk_id, revision)
);

CREATE INDEX IF NOT EXISTS idx_policy_chunk_revision_chunk
    ON policy_corpus.t_policy_chunk_revision(chunk_id, revision DESC);
CREATE INDEX IF NOT EXISTS idx_policy_chunk_enabled
    ON policy_corpus.t_policy_chunk(version_id, is_enabled);

COMMENT ON TABLE policy_corpus.t_policy_chunk_revision IS '分块历史修订快照：每次编辑/禁用/回滚保存旧版本，可回滚';
COMMENT ON COLUMN policy_corpus.t_policy_chunk.index_status IS '分块内容对应的向量索引状态：READY/PROCESSING/FAILED';
