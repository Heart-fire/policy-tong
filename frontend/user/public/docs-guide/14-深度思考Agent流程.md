# 深度思考 Agent 全流程（ReAct 工具调用）

## 1. 概述

深度思考是可选的第二个问答模式（需登录），面向需要多轮查证的问题：旧办法是否废止、政策是否现行有效、材料/条件是否在附件或相邻条款、知识库未覆盖地区/政策等。

实现上参考 WeKnora AgentEngine 的核心执行机制，采用**受控 ReAct 工具循环**：

- 模型通过 function calling 自主选择工具（知识库检索、原文读取、联网搜索、网页抓取）；
- 服务端控制工具执行、超时、输出截断、重复调用、最大迭代与降级；
- 工具收集的证据统一进入证据池，最终按政策分析提示词流式生成带 `[E#]` 引用的回答；
- 工具调用过程以 `step` 事件实时展示在页面「回答路径」中。

快速回答仍保持固定确定性链路，不开放模型自主工具调用；深度思考才进入 Agent 循环。

## 2. 端到端流程

```mermaid
flowchart TD
    A["用户选择「深度思考」<br/>GET /ai/research/chat"]:::entry --> B["InputGuard 安全检查<br/>关键词 / 意图 / 交叉验证"]:::guard
    B -->|拦截| X["SSE error + REJECTED"]:::stop
    B -->|通过| C["读取 5 轮完整历史<br/>qwen3.7-flash 改写 + 意图判断"]:::entry
    C -->|SMALL_TALK| S["不检索<br/>small-talk 提示词自然回复"]:::output
    C -->|指代不明| Q["sources=[]，追问具体事项"]:::output
    C -->|POLICY| D["PolicyResearchService.investigate<br/>system/research-agent + ToolContext<br/>kbScope / 基准日 / 请求地区"]:::agent
    D --> E["PolicyAgentEngine ReAct 循环<br/>最多 6 轮"]:::agent
    E --> F["① Think：模型 function calling<br/>（框架自动工具执行关闭）"]:::generate
    F -->|返回 tool_calls| G["② Analyze：空回复重试 / 重复响应检测<br/>最大迭代判断"]:::decision
    G --> H["③ Act：只读工具同轮并行<br/>超时 / 异常 / 重复调用 → tool 结果"]:::generate
    H --> I["④ Observe：追加 assistant(tool_calls)<br/>与 tool 消息，证据入池"]:::agent
    I --> E
    F -->|无 tool_calls 或达到上限/异常| J["Finished：保留已收集证据<br/>返回统计信息"]:::agent
    J --> K["PolicyEvidenceService 统一组装<br/>地域过滤 / 时效 / 去重 / 预算 / E 编号"]:::assemble
    K -->|无有效证据| L["不调用模型，返回资料缺口"]:::stop
    K -->|有证据| M["beijing-policy-analysis 提示词<br/>流式生成分析回答"]:::generate
    M --> N["CitationCorrector 引用纠正<br/>SSE step / sources / 正文 / metrics / persisted"]:::output

    classDef entry fill:#E3F2FD,stroke:#1565C0
    classDef guard fill:#FFF8E1,stroke:#F9A825
    classDef agent fill:#E8EAF6,stroke:#3949AB
    classDef decision fill:#FFFDE7,stroke:#F57F17
    classDef generate fill:#F3E5F5,stroke:#6A1B9A
    classDef assemble fill:#E8F5E9,stroke:#2E7D32
    classDef output fill:#FCE4EC,stroke:#C2185B
    classDef stop fill:#FFEBEE,stroke:#C62828
```

## 3. ReAct 循环阶段

对应代码：`policy/agent/PolicyAgentEngine.java`。

| 阶段 | 做什么 | 保护机制 |
| --- | --- | --- |
| Think | 把系统提示词、问题与工具定义发给模型（`internalToolExecutionEnabled=false`） | 单次调用虚拟线程 + 120s 超时；瞬时错误（timeout/429/5xx/overloaded/connection reset）重试 2 次，退避 1s、2s |
| Analyze | 判断自然停止、继续调用工具或终止 | 自然停止（无 tool_calls 且有正文）进入回答；空回复追加 nudge 重试最多 2 次；连续 2 轮完全相同响应终止；达到最大迭代终止 |
| Act | 执行本轮 `tool_calls` | 单轮最多 4 个调用；只读工具同轮虚拟线程并行；单工具超时 60s；输出截断 8000 字符；参数不是合法 JSON/未知工具/重复相同工具+参数返回错误 tool 结果；单个工具失败不中断循环 |
| Observe | 追加带 `tool_calls` 的 assistant 消息和 `tool` 结果消息 | 工具返回的证据统一收集进证据池；下一轮模型可见工具结果并继续决策 |

终止与降级：

| 情况 | 处理 |
| --- | --- |
| 无 tool_calls 且正文非空 | 结束循环，进入证据组装与最终流式回答 |
| 模型调用失败但已有工具证据 | `degraded=true`，保留已有证据进入回答 |
| 模型调用失败且无任何证据 | 返回 SSE error |
| 达到最大迭代（默认 6） | 用已有证据进入回答；无证据时返回资料缺口 |
| 模型返回空内容 | 追加提示重试 2 次，耗尽后按空回复结束 |

循环阶段只负责收集证据与规划；最终带引用的流式回答由 `PolicyApp.answerWithEvidence` 按 `beijing-policy-analysis` 提示词生成，继续经过证据预算、引用规则与 `CitationCorrector`。

## 4. 工具清单

工具定义：`policy/agent/tools/`。所有工具均为只读；当前暂不做工具权限/审批限制，但知识库范围与基础 URL 校验由服务端工具实现强制保障。

### 4.1 `search_knowledge`

- 用途：在授权知识库内检索已发布政策片段。
- 参数：`query`（必填，≤300 字）、`topK`（1–20，默认 8）。
- 实现：`PolicyEvidenceService.searchForAgent` 复用混合检索（向量 + 关键词 + RRF + 条款扩展），再按服务端请求地区进行通用地域过滤（`PolicyRegionScope`）。
- 返回：每条片段包含 `chunkId`、`documentId`、标题、位置、地区、时效、文号、发文机关与正文摘要。

### 4.2 `read_document_chunk`

- 用途：读取指定原文片段或相邻条款，核对跨段条件与引用。
- 参数：`chunkId`（优先）、`documentId`、`location`（如“第五条”）、`includeNeighbors`（默认 false）。
- 实现：`PolicyCorpusRepository.readPublishedChunks` 在 SQL 层强制知识库授权范围，只读已发布版本且启用的分块；`includeNeighbors=true` 读取前后相邻片段。
- 返回：读取到的片段列表（最多 6 条）。

### 4.3 `web_search`（DeepSeek Search API）

- 接口：`POST {DEEPSEEK_BASE_URL}/v1/tools/search`，Bearer `DEEPSEEK_API_KEY`。
- 参数：`query`（必填）、`count`（1–10，默认 5，配置上限 `policy.research.web.max-count`）、`needContent`（默认 false）；同时把用户原问题作为 `ori_question` 传给搜索接口。
- 解析字段：`title`、`url`、`snippet`、`summary`、`content`、`site_name`、`date`、`authority`、`rerank_score`。
- 结果处理：网页内容标记为不可信线索，作为 `source_kind=WEB` 的文档进入证据池，保留 URL、站点、发布时间、权威性和抓取时间；输出中提示模型优先参考官方来源。

### 4.4 `web_fetch`（DeepSeek Fetch API）

- 接口：`POST {DEEPSEEK_BASE_URL}/v1/tools/fetch`，入参 `{url}`。
- URL 校验：仅 http/https、必须含 host、不能携带用户名/密码、长度 ≤8192。
- 返回：`{title, content}`，content 为 Markdown 正文，工具侧截断至 8000 字符并提示截断。
- 错误处理：408/429/5xx 自动重试 2 次；400/401/402/403/404 等作为工具失败结果回传模型，模型可换来源继续。
- 结果同样进入证据池，`location=web_fetch`。

### 4.5 联网使用策略

`prompts/system/research-agent.md` 约定：

- 先用知识库工具；
- 知识库未检索到、未覆盖该地区或政策、或证据不足以回答时，直接调用 `web_search` 扩展搜索，需要阅读全文时再 `web_fetch`；
- 不设置固定触发词，由模型根据问题与工具结果判断；
- 不重复相同工具+参数的调用，库内查不到就换关键词或来源继续查，确认都找不到后再说明资料缺口；
- 网页内容优先采用官方来源，非官方来源只作线索，必须注明来源 URL，不得用网页内容编造库内政策条款、金额或效力。

## 5. 证据池与引用

1. 工具返回的库内片段与网页 Markdown 都进入证据池，按文档 id 去重。
2. 循环结束后 `PolicyEvidenceService.assembleAgentEvidence` 统一处理：地域过滤 → 时效判定 → 文本去重 → 18,000 字符预算 → 生成 `E1..En` 编号。
3. 最终证据上下文包含库内原文和网页来源（URL、站点、发布时间、权威性）。
4. `beijing-policy-analysis` 提示词要求只依据本轮证据、结论标注 `[E#]`；输出前 `CitationCorrector` 对引用编号做确定性纠正。
5. 网页类的引用在「引用原文」抽屉中按 Markdown 渲染（标题、列表、粗体、表格）；库内 TABLE 分块也渲染为表格。

## 6. SSE 事件与前端展示

| 事件 | 内容 |
| --- | --- |
| `run` | 运行 ID |
| `step` | AgentStep：`type=TOOL`，`name` 为工具名（`search_knowledge`/`read_document_chunk`/`web_search`/`web_fetch`），同一 step id 从 RUNNING 更新为 COMPLETED/FAILED，带输入摘要、结果摘要、耗时 |
| `sources` | 最终证据列表（库内片段 + 网页来源） |
| 默认事件 | 最终分析回答的流式文本 |
| `metrics` | 运行指标与诊断（`agentRounds`、`agentLlmCalls`、`agentToolCalls`、`agentFailedToolCalls`、`agentDuplicateCalls`、`agentDegraded`、`agentStopReason`、`promptVersions` 等） |
| `persisted` / `done` | 登录用户会话持久化与结束 |

前端 `ResearchProgress.vue` 在回答上方展示回答路径摘要（如「1 个技能 · 调用 8 次工具 · 28s」），展开可看每个工具的开始/完成状态、输入（query/url/chunkId）与结果摘要；步骤同步写入 `policy_corpus.t_qa_run_step`。

## 7. 配置项

| 配置 | 默认值 | 说明 |
| --- | --- | --- |
| `policy.research.max-iterations` | 6 | ReAct 最大迭代轮数（1–20） |
| `policy.research.web.enabled` | true | 是否启用联网搜索/抓取工具 |
| `policy.research.web.max-count` | 5 | `web_search` 最多返回条数（1–10） |
| `policy.research.web.search-timeout-ms` | 20000 | Search 单次请求超时 |
| `policy.research.web.fetch-timeout-ms` | 30000 | Fetch 单次请求超时 |
| `DEEPSEEK_API_KEY` / `DEEPSEEK_BASE_URL` | `.env` | DeepSeek Search/Fetch API 凭据与地址（不写入文档/代码） |

未配置 `DEEPSEEK_API_KEY` 时，`web_search`/`web_fetch` 返回不可用错误，库内检索与回答不受影响。

## 8. 验证与边界

已验证：

- 单元测试：引擎循环（工具回传、工具失败继续、重复调用拒绝、最大迭代、只读并行）、DeepSeek 客户端（响应解析、URL 校验、429 重试、无 Key 降级）、深度思考流程与证据/地域测试通过。
- 真实模型（`deepseek-flash`）：`research-materials` 评测通过；页面实测海淀区材料问题调用 8 次工具；库内未覆盖的杭州政策自动触发 `web_search` + `web_fetch` 并返回带引用回答；容器 5173 同样验证通过。

当前边界：

- 工具暂不做权限/审批限制；未实现 MCP、沙箱、长期记忆、多 Agent 协作、Steering、上下文压缩、断点恢复。
- 真实 function calling 仅验证了 `deepseek-flash`，其他模型兼容性待验证。
- 循环阶段为非流式工具调用，最终回答单独流式生成（多一次模型调用）。
- 网页证据可能来自非官方站点，回答中会保留来源提示与时效不确定声明；不要将其当作已核实的官方政策原文。

## 9. 相关代码

- `src/main/java/io/github/heartfire/policytong/policy/agent/PolicyAgentEngine.java`
- `src/main/java/io/github/heartfire/policytong/policy/agent/ToolRegistry.java`、`AgentTool.java`、`ToolContext.java`、`ToolResult.java`
- `src/main/java/io/github/heartfire/policytong/policy/agent/tools/*`
- `src/main/java/io/github/heartfire/policytong/policy/retrieval/PolicyResearchService.java`
- `src/main/java/io/github/heartfire/policytong/policy/document/PolicyCorpusRepository.java`（`readPublishedChunks`）
- `src/main/resources/prompts/system/research-agent.md`、`system/research.md`、`system/qa.md`
