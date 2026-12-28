-- 1024 维向量近似最近邻索引：避免问答向量召回全表扫描大体积向量表。
-- 使用表达式 + 部分索引，兼容通用 vector 列与其他维度资料（不匹配的行不进索引）。
CREATE INDEX IF NOT EXISTS idx_policy_embedding_hnsw_1024
    ON policy_corpus.t_policy_embedding USING hnsw ((embedding::vector(1024)) vector_cosine_ops)
    WITH (m = 16, ef_construction = 64)
    WHERE dimensions = 1024;
