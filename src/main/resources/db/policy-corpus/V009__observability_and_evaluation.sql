-- 问答运行指标与知识库评测中心。
CREATE TABLE IF NOT EXISTS policy_corpus.t_qa_run_metric (
    id UUID PRIMARY KEY,
    user_id UUID,
    conversation_id VARCHAR(128) NOT NULL DEFAULT '',
    mode VARCHAR(16) NOT NULL DEFAULT 'qa',
    model VARCHAR(64) NOT NULL DEFAULT '',
    kb_ids JSONB NOT NULL DEFAULT '[]'::jsonb CHECK (jsonb_typeof(kb_ids) = 'array'),
    question_chars INTEGER NOT NULL DEFAULT 0,
    retrieval_ms BIGINT NOT NULL DEFAULT 0,
    generation_ms BIGINT NOT NULL DEFAULT 0,
    total_ms BIGINT NOT NULL DEFAULT 0,
    source_count INTEGER NOT NULL DEFAULT 0,
    citation_count INTEGER NOT NULL DEFAULT 0,
    estimated_input_tokens INTEGER NOT NULL DEFAULT 0,
    estimated_output_tokens INTEGER NOT NULL DEFAULT 0,
    diagnostics JSONB NOT NULL DEFAULT '{}'::jsonb CHECK (jsonb_typeof(diagnostics) = 'object'),
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp()
);
CREATE INDEX IF NOT EXISTS idx_qa_run_metric_created ON policy_corpus.t_qa_run_metric(created_at DESC);
CREATE INDEX IF NOT EXISTS idx_qa_run_metric_kb ON policy_corpus.t_qa_run_metric USING gin(kb_ids);

CREATE TABLE IF NOT EXISTS policy_corpus.t_kb_evaluation_run (
    id UUID PRIMARY KEY,
    kb_id UUID NOT NULL REFERENCES policy_corpus.t_knowledge_base(id),
    dataset_id VARCHAR(128) NOT NULL,
    model VARCHAR(64) NOT NULL DEFAULT '',
    as_of DATE,
    status VARCHAR(16) NOT NULL DEFAULT 'PENDING'
        CHECK (status IN ('PENDING', 'RUNNING', 'COMPLETED', 'FAILED')),
    total_cases INTEGER NOT NULL DEFAULT 0,
    completed_cases INTEGER NOT NULL DEFAULT 0,
    passed_cases INTEGER NOT NULL DEFAULT 0,
    metrics JSONB NOT NULL DEFAULT '{}'::jsonb CHECK (jsonb_typeof(metrics) = 'object'),
    report JSONB NOT NULL DEFAULT '[]'::jsonb CHECK (jsonb_typeof(report) = 'array'),
    error_message TEXT NOT NULL DEFAULT '',
    created_by UUID,
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    started_at TIMESTAMPTZ,
    finished_at TIMESTAMPTZ,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp()
);
CREATE INDEX IF NOT EXISTS idx_kb_evaluation_kb_created ON policy_corpus.t_kb_evaluation_run(kb_id, created_at DESC);
CREATE INDEX IF NOT EXISTS idx_kb_evaluation_status ON policy_corpus.t_kb_evaluation_run(status, created_at);

COMMENT ON TABLE policy_corpus.t_qa_run_metric IS '单次问答运行指标与检索诊断（Token 为字符估算值）';
COMMENT ON TABLE policy_corpus.t_kb_evaluation_run IS '知识库异步评测任务与报告';
