-- 知识库文档异步处理：文档状态与任务表；历史文档默认为 COMPLETED。
ALTER TABLE policy_corpus.t_policy_document
    ADD COLUMN IF NOT EXISTS title TEXT NOT NULL DEFAULT '',
    ADD COLUMN IF NOT EXISTS file_name TEXT NOT NULL DEFAULT '',
    ADD COLUMN IF NOT EXISTS status VARCHAR(16) NOT NULL DEFAULT 'COMPLETED',
    ADD COLUMN IF NOT EXISTS error_message TEXT NOT NULL DEFAULT '',
    ADD COLUMN IF NOT EXISTS updated_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp();

DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'ck_policy_document_status') THEN
        ALTER TABLE policy_corpus.t_policy_document
            ADD CONSTRAINT ck_policy_document_status
            CHECK (status IN ('PENDING', 'PROCESSING', 'COMPLETED', 'FAILED', 'CANCELLED', 'DELETING'));
    END IF;
END $$;

CREATE TABLE IF NOT EXISTS policy_corpus.t_kb_document_task (
    id UUID PRIMARY KEY,
    kb_id UUID NOT NULL REFERENCES policy_corpus.t_knowledge_base(id),
    document_id UUID NOT NULL REFERENCES policy_corpus.t_policy_document(id),
    task_type VARCHAR(16) NOT NULL CHECK (task_type IN ('UPLOAD', 'REPARSE')),
    status VARCHAR(16) NOT NULL DEFAULT 'PENDING'
        CHECK (status IN ('PENDING', 'RUNNING', 'COMPLETED', 'FAILED', 'CANCELLED')),
    payload JSONB NOT NULL DEFAULT '{}'::jsonb CHECK (jsonb_typeof(payload) = 'object'),
    attempts INTEGER NOT NULL DEFAULT 0 CHECK (attempts >= 0),
    max_attempts INTEGER NOT NULL DEFAULT 3 CHECK (max_attempts BETWEEN 1 AND 10),
    lease_owner TEXT NOT NULL DEFAULT '',
    lease_until TIMESTAMPTZ,
    error_message TEXT NOT NULL DEFAULT '',
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    finished_at TIMESTAMPTZ
);

CREATE INDEX IF NOT EXISTS idx_kb_document_task_claim
    ON policy_corpus.t_kb_document_task(status, created_at);
CREATE INDEX IF NOT EXISTS idx_kb_document_task_document
    ON policy_corpus.t_kb_document_task(document_id, created_at DESC);
CREATE UNIQUE INDEX IF NOT EXISTS uq_kb_document_active_task
    ON policy_corpus.t_kb_document_task(document_id)
    WHERE status IN ('PENDING', 'RUNNING');

COMMENT ON TABLE policy_corpus.t_kb_document_task IS '知识库文档上传/重解析异步任务：租约、重试与终态';
COMMENT ON COLUMN policy_corpus.t_policy_document.status IS '文档处理状态：PENDING/PROCESSING/COMPLETED/FAILED/CANCELLED/DELETING';
