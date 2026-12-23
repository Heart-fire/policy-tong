-- 深度思考回答路径：结构化工具输出详情与消息关联，用于历史会话还原折叠思考过程。
ALTER TABLE policy_corpus.t_qa_run_step
    ADD COLUMN IF NOT EXISTS details_json JSONB NOT NULL DEFAULT '{}'::jsonb;
ALTER TABLE policy_corpus.t_qa_run_step
    ADD COLUMN IF NOT EXISTS message_id UUID;
CREATE INDEX IF NOT EXISTS idx_qa_run_step_message
    ON policy_corpus.t_qa_run_step(message_id, seq, created_at);
COMMENT ON COLUMN policy_corpus.t_qa_run_step.details_json IS '结构化步骤详情（工具结果条目/日期/链接/摘要等，供前端渲染）';
COMMENT ON COLUMN policy_corpus.t_qa_run_step.message_id IS '助手消息 ID，用于历史会话回放回答路径';
