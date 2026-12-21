-- 知识库实体与库级成员关系；默认政策库承接历史文档，保证旧问答链路默认范围不变。
CREATE TABLE IF NOT EXISTS policy_corpus.t_knowledge_base (
    id UUID PRIMARY KEY,
    name VARCHAR(80) NOT NULL,
    description VARCHAR(500) NOT NULL DEFAULT '',
    visibility VARCHAR(16) NOT NULL CHECK (visibility IN ('PUBLIC', 'PRIVATE')),
    status VARCHAR(16) NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'DELETING')),
    is_default BOOLEAN NOT NULL DEFAULT FALSE,
    created_by UUID,
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    updated_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    deleted_at TIMESTAMPTZ
);

CREATE UNIQUE INDEX IF NOT EXISTS uq_knowledge_base_default
    ON policy_corpus.t_knowledge_base(is_default)
    WHERE is_default AND deleted_at IS NULL;

CREATE TABLE IF NOT EXISTS policy_corpus.t_knowledge_base_member (
    kb_id UUID NOT NULL REFERENCES policy_corpus.t_knowledge_base(id),
    user_id UUID NOT NULL,
    role VARCHAR(16) NOT NULL CHECK (role IN ('OWNER', 'EDITOR', 'VIEWER')),
    created_at TIMESTAMPTZ NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (kb_id, user_id)
);

CREATE INDEX IF NOT EXISTS idx_knowledge_base_member_user
    ON policy_corpus.t_knowledge_base_member(user_id);

COMMENT ON TABLE policy_corpus.t_knowledge_base IS '知识库：PUBLIC 可匿名只读，PRIVATE 仅成员可读；默认政策库不可删除';
COMMENT ON TABLE policy_corpus.t_knowledge_base_member IS '知识库成员角色：OWNER 管理成员/删除，EDITOR 可写文档，VIEWER 只读';

INSERT INTO policy_corpus.t_knowledge_base(id, name, description, visibility, status, is_default)
VALUES ('00000000-0000-0000-0000-000000000001', '北京政策库', '默认公开政策知识库', 'PUBLIC', 'ACTIVE', TRUE)
ON CONFLICT (id) DO NOTHING;

ALTER TABLE policy_corpus.t_policy_document
    ADD COLUMN IF NOT EXISTS kb_id UUID REFERENCES policy_corpus.t_knowledge_base(id);

UPDATE policy_corpus.t_policy_document
SET kb_id = '00000000-0000-0000-0000-000000000001'
WHERE kb_id IS NULL;

ALTER TABLE policy_corpus.t_policy_document
    ALTER COLUMN kb_id SET NOT NULL;

CREATE INDEX IF NOT EXISTS idx_policy_document_kb
    ON policy_corpus.t_policy_document(kb_id);
