ALTER TABLE policy_chat.t_message
    ADD COLUMN IF NOT EXISTS quick_answer_kb_ids UUID[];

COMMENT ON COLUMN policy_chat.t_message.quick_answer_kb_ids
    IS '快答本轮授权知识库集合，按 UUID 排序，旧消息保持 NULL';
