-- 知识库上传任务：租约 fencing 证明、发布来源、重试退避时间。
ALTER TABLE policy_corpus.t_kb_document_task
    ADD COLUMN IF NOT EXISTS next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    ADD COLUMN IF NOT EXISTS published_version_id UUID,
    ADD COLUMN IF NOT EXISTS published_attempt INTEGER,
    ADD COLUMN IF NOT EXISTS published_at TIMESTAMPTZ;

CREATE INDEX IF NOT EXISTS idx_kb_document_task_due
    ON policy_corpus.t_kb_document_task(status, next_attempt_at, created_at);

ALTER TABLE policy_corpus.t_document_index
    ADD COLUMN IF NOT EXISTS published_task_id UUID,
    ADD COLUMN IF NOT EXISTS published_attempt INTEGER,
    ADD COLUMN IF NOT EXISTS published_at TIMESTAMPTZ;

COMMENT ON COLUMN policy_corpus.t_kb_document_task.next_attempt_at IS '下次允许领取时间（重试退避/Retry-After）';
COMMENT ON COLUMN policy_corpus.t_kb_document_task.published_version_id IS '本次任务发布成功的索引版本';
COMMENT ON COLUMN policy_corpus.t_kb_document_task.published_attempt IS '发布该版本的执行尝试序号';
COMMENT ON COLUMN policy_corpus.t_document_index.published_task_id IS '当前索引发布指针的发布任务；旧数据为空';
COMMENT ON COLUMN policy_corpus.t_document_index.published_attempt IS '当前索引发布指针的发布尝试序号';
