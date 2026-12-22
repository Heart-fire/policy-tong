# read_document_chunk

用途：根据证据编号、分块 ID 或文档版本读取指定原文片段及相邻条款，用于核对引用是否准确、条件是否跨段。

## 参数

- chunkId：string，可选。分块 ID，优先使用检索结果中的 chunkId。
- documentId：string，可选。文档 ID；未提供 chunkId 时可按文档读取片段。
- location：string，可选。章节或条款位置，例如“第五条”。
- includeNeighbors：boolean，可选，默认 false。为 true 时返回相邻条款，适用于“上述人员”“前款”等引用条款核对。

## 调用约束

- 只读已发布且当前用户有权访问的文档版本。
- 不得用读取结果覆盖已有证据编号；新读取的片段作为补充证据标注新的 [E#]。
- 返回原文不足时说明缺口，不得根据常识补全条款内容。
