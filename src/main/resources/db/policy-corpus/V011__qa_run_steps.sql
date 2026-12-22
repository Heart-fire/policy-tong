-- 问答/深度思考回答路径步骤：Skill、工具调用、检索等步骤的时间线与审计。
CREATE TABLE IF NOT EXISTS policy_corpus.t_qa_run_step (
    id UUID PRIMARY KEY,
    run_id VARCHAR(128) NOT NULL DEFAULT '',
    conversation_id VARCHAR(128) NOT NULL DEFAULT '',
    user_id UUID,
    mode VARCHAR(16) NOT NULL DEFAULT 'qa',
    seq INTEGER NOT NULL DEFAULT 0,
    step_type VARCHAR(16) NOT NULL
        CHECK (step_type IN ('SKILL', 'TOOL', 'RETRIEVAL', 'LLM')),
    name VARCHAR(128) NOT NULL DEFAULT '',
    title VARCHAR(255) NOT NULL DEFAULT '',
    status VARCHAR(16) NOT NULL DEFAULT 'COMPLETED'
        CHECK (status IN ('RUNNING', 'COMPLETED', 'FAILED')),
    input_summary TEXT NOT NULL DEFAULT '',
    output_summary TEXT NOT NULL DEFAULT '',
    duration_ms BIGINT NOT NULL DEFAULT 0,
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp()
);
CREATE INDEX IF NOT EXISTS idx_qa_run_step_run ON policy_corpus.t_qa_run_step(run_id, seq, created_at);
CREATE INDEX IF NOT EXISTS idx_qa_run_step_created ON policy_corpus.t_qa_run_step(created_at DESC);

COMMENT ON TABLE policy_corpus.t_qa_run_step IS '问答与深度思考回答路径步骤（技能/工具/检索时间线）';
