ALTER TABLE policy_chat.t_message
    ADD COLUMN IF NOT EXISTS elapsed_ms INTEGER;

COMMENT ON COLUMN policy_chat.t_message.elapsed_ms
    IS '助手回答总耗时（毫秒），用于历史回放展示耗时；旧消息保持 NULL';
