-- 关键词检索加速：pg_trgm GIN 索引支撑 lower(text) LIKE '%词%' 候选召回。
CREATE EXTENSION IF NOT EXISTS pg_trgm;
CREATE INDEX IF NOT EXISTS idx_policy_chunk_text_trgm
    ON policy_corpus.t_policy_chunk USING gin (lower(text) gin_trgm_ops);
