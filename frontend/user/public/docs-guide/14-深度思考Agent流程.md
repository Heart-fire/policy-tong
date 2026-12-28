# 深度思考 Agent 全流程（ReAct 工具调用）

## 1. 概述

深度思考是可选的第二个问答模式（需登录），面向需要多轮查证的问题：旧办法是否废止、政策是否现行有效、材料/条件是否在附件或相邻条款、知识库未覆盖地区/政策等。

实现上参考 WeKnora AgentEngine 的核心执行机制，采用**受控 ReAct 工具循环**：

- 模型通过 function calling 自主选择工具（知识库检索、原文读取、联网搜索、网页抓取）；
- 服务端控制轮数、工具总次数、查证时间预算、超时、输出截断、重复调用、证据缺口停止与降级；
- 工具收集的证据统一进入证据池，组装时按问题与地区过滤并按相关度排序，最终按政策分析提示词流式生成带 `[E#]` 引用的回答；
- 最终生成阶段有首块/流空闲超时；已输出正文时超时不自动重跑，保留内容并标记 `INCOMPLETE`；
- 工具调用过程以 `step` 事件实时展示在页面「回答路径」中；引用原文弹窗显著展示 `发布日期 YYYY-MM-DD`。

快速回答仍保持固定确定性链路，不开放模型自主工具调用；深度思考才进入 Agent 循环。

## 2. 端到端流程

```mermaid
flowchart TD
    A["用户选择「深度思考」<br/>GET /ai/research/chat"]:::entry --> B["InputGuard 安全检查<br/>关键词 / 意图 / 交叉验证"]:::guard
    B -->|拦截| X["SSE error + REJECTED"]:::stop
    B -->|通过| C["读取 5 轮完整历史<br/>qwen3.7-flash 改写 + 意图判断"]:::entry
    C -->|SMALL_TALK| S["不检索<br/>small-talk 提示词自然回复"]:::output
    C -->|事项或必要办理地不明| Q["sources=[]，通俗追问或回复选项表"]:::output
    C -->|查证范围已确定| D["PolicyResearchService.investigate<br/>SkillRegistry 按模式/地区/意图匹配 Skill<br/>懒加载 guidance + 工具白名单裁剪<br/>授权库 / 基准日 / 请求地区"]:::agent
    D --> R["服务端先选来源<br/>库外直接联网；库内没有适用证据或超时后联网"]:::agent
    R --> E["PolicyAgentEngine ReAct 循环<br/>最多 6 轮 / 工具 ≤8 次 / 查证预算 60s"]:::agent
    E --> F["① Think：模型 function calling<br/>（框架自动工具执行关闭）"]:::generate
    F -->|返回 tool_calls| G["② Analyze：空回复重试 / 重复响应 / 预算判断"]:::decision
    G --> H["③ Act：只读工具同轮并行<br/>search_knowledge 默认 20s / JDBC 15s / Embedding 6s<br/>超时 / 异常 / 重复调用 → tool 结果；只读超时不强杀线程"]:::generate
    H --> I["④ Observe：追加 assistant(tool_calls) 与 tool 消息<br/>证据入池，按缺口进展与覆盖判断"]:::agent
    I -->|缺口未完成且未停| E
    I -->|evidence_complete / no_new_evidence / 预算耗尽| J["Finished：保留已收集证据与停止原因"]:::agent
    F -->|无 tool_calls 或达到上限/异常| J
    J --> K["PolicyEvidenceService 统一组装<br/>跨省地区过滤 / 时效 / 去重 / 相关度排序 / 18000 字符预算 / E 编号"]:::assemble
    K -->|无有效证据| L["不调用模型，返回资料缺口"]:::stop
    K -->|有证据| M["research.md 提示词流式生成<br/>多政策口径 / 初核 / 区县缺口声明 / [E#] 引用"]:::generate
    M --> N["首块 60s / 空闲 30s 超时；未输出正文可重试一次<br/>CitationCorrector + SSE step/sources/正文/metrics/persisted/done"]:::output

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

对应代码：`policy/agent/PolicyAgentEngine.java`、`AgentConfig.java`。

| 阶段 | 做什么 | 保护机制 |
| --- | --- | --- |
| Think | 把系统提示词、问题与工具定义发给模型（`internalToolExecutionEnabled=false`） | 单次调用虚拟线程；超时取 `min(LLM 120s, 当前查证剩余预算)`；瞬时错误（timeout/429/5xx/overloaded/connection reset）重试 2 次，退避 1s、2s |
| Analyze | 判断自然停止、继续调用工具或终止 | 自然停止（无 tool_calls 且有正文）进入回答；空回复追加 nudge 重试最多 2 次；连续 2 轮完全相同响应终止；达到最大迭代/工具总次数/时间预算终止 |
| Act | 执行本轮 `tool_calls` | 单轮最多 4 个调用；只读工具同轮虚拟线程并行；工具超时受本轮剩余预算约束，`search_knowledge` 默认 20s（`policy.research.search-timeout-ms`）；只读工具超时/取消使用 `cancel(false)` + `shutdown()`，不中断正在执行 JDBC/HTTP 的虚拟线程，由内层超时收尾（JDBC 语句超时默认 15s、Embedding 超时默认 6s）；非只读工具才强制中断；输出截断 8000 字符；超出工具总次数的调用返回失败回执；参数不是合法 JSON/未知工具/重复相同工具+参数返回错误 tool 结果 |
| Observe | 追加带 `tool_calls` 的 assistant 消息和 `tool` 结果消息 | 证据池按文档 id 去重；按缺口策略判断本轮是否有新覆盖，连续 2 轮无进展停止；覆盖全部缺口后提前进入作答 |

### 证据缺口策略

`PolicyResearchService` 为本轮问题创建 `ResearchStopPolicy`（实现 `EvidenceGapPolicy`）：

- 从问题识别影响结论的缺口：资格条件、材料清单、受理地点、当前效力；
- 只有**同事项、同地区、官方原文**（知识库收录资料或政府域名 `gov.cn` 网页）覆盖缺口才计入；
- 缺口全部覆盖：`agentStopReason=evidence_complete`，提前结束工具循环；
- 连续 2 轮没有新增缺口覆盖：`no_new_evidence`；工具总次数达上限：`tool_budget`；查证预算耗尽：`time_budget`。

终止与降级：

| 情况 | 处理 |
| --- | --- |
| 无 tool_calls 且正文非空 | `natural_stop`，进入证据组装与最终流式回答 |
| 模型调用失败但已有工具证据 | `degraded=true`，保留已有证据进入回答 |
| 模型调用失败且无任何证据 | 返回 SSE error |
| 达到最大迭代（默认 6） | `max_iterations`，用已有证据进入回答；无证据时返回资料缺口 |
| 模型返回空内容 | 重试 2 次后 `empty_response` 结束 |
| 连续 2 轮相同响应/无新增缺口 | `repeated_response` / `no_new_evidence`，保留证据进入回答 |

循环阶段只负责收集证据与规划；最终带引用的流式回答由 `PolicyApp.answerWithEvidence` 按 `system/research.md` 提示词生成，继续经过证据预算、引用规则与 `CitationCorrector`。

## 4. 工具清单

工具定义：`policy/agent/tools/`。所有工具均为只读；当前暂不做工具权限/审批限制，但知识库范围与基础 URL 校验由服务端工具实现强制保障。

### 4.1 `search_knowledge`

- 用途：在授权知识库内检索已发布政策片段。
- 参数：`query`（必填，≤300 字）、`topK`（1–20，默认 8）。
- 实现：`PolicyEvidenceService.searchForAgent` 复用混合检索（向量 + 关键词 + RRF + 条款扩展），再按服务端请求地区与**本轮问题地区链**过滤（`PolicyRegionScope`）。
- 超时：工具总超时默认 20s（`policy.research.search-timeout-ms`）；检索 SQL 使用 JDBC `Statement.setQueryTimeout`（`policy.retrieval.query-timeout-seconds`，默认 15s）；Embedding 调用使用独立超时（`policy.retrieval.embedding-timeout-ms`，默认 6s）。只读工具超时不中断虚拟线程，超时返回 `工具执行超时` 并允许模型切换 `web_search` 或继续下一轮。
- 跨省过滤：例如问题写“杭州市西湖区…”，问题地区集合含 `杭州市`、`西湖区`，标题/发文机关写明“北京市”的资料与 `杭州市` 同级冲突会被排除；问题只写“海淀区”时仍保留“北京市”上级政策；未知地区和跨地区联发资料保留。

### 4.2 `read_document_chunk`

- 用途：读取指定原文片段或相邻条款，核对跨段条件与引用。
- 参数：`chunkId`（优先）、`documentId`、`location`（如“第五条”）、`includeNeighbors`（默认 false）。
- 实现：`PolicyCorpusRepository.readPublishedChunks` 在 SQL 层强制知识库授权范围，只读已发布版本且启用的分块；`includeNeighbors=true` 读取前后相邻片段。
- 返回：读取到的片段列表（最多 6 条）。

### 4.3 `web_search`（DeepSeek Search API）

- 接口：`POST {DEEPSEEK_BASE_URL}/v1/tools/search`，Bearer `DEEPSEEK_API_KEY`。
- 参数：`query`（必填）、`count`（1–10，默认 5，受配置上限 `policy.research.web.max-count` 约束，默认 5）、`needContent`（默认 false，服务端首轮联网时启用）。
- 解析字段：`title`、`url`、`snippet`、`summary`、`content`、`site_name`、`date`、`authority`、`rerank_score`。
- 排序与日期：排除明确不适用的地域结果；其余按发布日期倒序，无日期/无法解析的排最后，同日保持搜索相关度顺序。带时区的时间换算到东八区取日期并统一为 `YYYY-MM-DD`。
- 结果处理：网页内容标记为不可信线索，作为 `source_kind=WEB` 的文档进入证据池，保留 URL、站点、规范发布日期、权威性和抓取时间；输出中提示模型优先参考官方来源。

### 4.4 `web_fetch`（DeepSeek Fetch API）

- 接口：`POST {DEEPSEEK_BASE_URL}/v1/tools/fetch`，入参 `{url}`。
- URL 校验：仅 http/https、必须含 host、不能携带用户名/密码、长度 ≤8192。
- 返回：`{title, content}`，content 为 Markdown 正文，工具侧截断至 8000 字符并提示截断。
- 错误处理：408/429/5xx 自动重试 2 次；400/401/402/403/404 等作为工具失败结果回传模型，模型可换来源继续。
- 结果同样进入证据池，`location=web_fetch`。

### 4.5 联网使用策略

服务端从独立问题确定适用范围。用户已明确城市并希望比较区县时，可以按城市继续查证。默认知识库覆盖由 `POLICY_DEFAULT_KB_REGIONS` 指定（默认北京市）。超出覆盖时，`PolicyEvidenceService.canSearch` 结合 `SkillRegistry` 的覆盖地区判断默认知识库是否可用：命中 `beijing-policy` 等区域 Skill 覆盖的北京市下属区县仍可查库；库外问题直接调用 `web_search`，库内没有适用证据、检索失败或超时后自动切换到联网。

`PolicyResearchService` 在进入 Agent 循环前调用 `SkillRegistry.match(SkillMatchContext(RESEARCH, scope, question, intents))`：命中 Skill 的 guidance 拼入 agent 系统提示词；来源路由后的工具集再经 `SkillRegistry.narrow()` 与 Skill 的 `tools` 白名单取交集；`ToolContext` 携带命中的区域覆盖集合用于证据过滤。已确认在北京办理时加载 `beijing-policy`；问资格/材料时命中 `policy-eligibility`；最终回答阶段同样按匹配结果注入对应 Skill guidance。`diagnostics` 记录 `skills`（`id@version#指纹`）与 `intents`，`promptVersions` 增加 `skill/<id>` 版本。

`prompts/system/research-agent.md` 约定后续查证：

- 根据首轮已拿到的资料，补查会影响结论的证据缺口，必要时读取官方网页正文；
- 每轮只补仍可通过工具解决的缺口；已有同事项、同地区官方原文覆盖后立即进入作答，不浏览地址/电话等不影响结论的信息；
- 缺个人情况（收入、是否取得合法收入、所在街道等）不在工具中反复检索，留给最终回答向用户确认；
- 不重复相同工具+参数的调用；连续两轮没有新增能填补缺口的证据时停止查证并写明缺口；
- 指定具体区县时优先找该区县专项官方文件；只有上级/同城政策时保留“未检索到该区县专项文件”的缺口事实；
- 网页内容优先采用官方来源，非官方来源只作线索，必须注明来源 URL，不得用网页内容编造库内政策条款、金额或效力。

### 4.6 外部 MCP 工具（可选，按需懒加载）

管理后台「问答管理 → MCP 工具」可接入外部 MCP 服务（Streamable HTTP / SSE，无 / Bearer / 自定义 Header 认证）；保存后需「测试连接」并「同步工具目录」，连接配置变更后旧目录标记过期，必须重新同步。工具可逐项启用/停用或设为需人工审批（当前需审批工具不允许 Agent 自动调用）。

```mermaid
flowchart TB
    A["管理后台配置外部 MCP 服务<br/>URL / 传输 / 认证 / 使用说明"] --> B["测试连接 / 同步工具目录<br/>tools/list 写入工具快照"]
    B --> C["深度思考：模型只看到内置工具 + mcp_load_tools 网关<br/>网关说明含可用服务与使用说明"]
    C --> D{"模型需要外部能力？"}
    D -- 是 --> E["调用 mcp_load_tools 按需加载<br/>service / query / tools；过滤停用与需审批；单次上限 8<br/>返回 matched/loaded/remaining 与续载提示"]
    E --> F["下一轮模型看到加载后的工具定义<br/>直接调用 mcp_<服务>_<工具>"]
    F --> G["运行时门禁二次校验 → 连接缓存调用外部服务<br/>会话失效重连一次；普通失败不自动重试"]
    G --> H["结果截断 + 不可信前缀 + 调用记录<br/>作为外部工具结果进入最终回答（不编 [E#]、不进引用原文）"]
    D -- 否 --> I["按政策证据/内置工具正常作答"]
    E -.->|单次上限或运行累计上限 12 不足| J["未加载工具名与剩余数量回传模型<br/>可再次调用 tools 指定继续加载 / 先用已加载工具"]
```

- 单次加载上限 `policy.mcp.max-tools-per-load` 默认 8；单次深度思考运行累计上限 `policy.mcp.max-tools-per-run` 默认 12；上下文剩余不足时工具响应会明确提示未加载工具名。
- 外部工具结果（天气/地图/节假日等实时数据）不是政策原文：不占政策证据预算、不编 `[E#]`、不进入「引用原文」抽屉，只在最终回答中说明来自哪个外部工具。当前示例接入：高德地图远程 MCP（12 个启用工具）与本地自建节假日 MCP `holiday-cn`（3 个工具）。
- 仅支持 Streamable HTTP / SSE 与静态认证；OAuth 2.0、对话内人工审批确认卡片、全局工具搜索未实现。

## 5. 证据池、回答规则与前端展示

1. 工具返回的库内片段与网页 Markdown 都进入证据池，按文档 id 去重。
2. 循环结束后 `PolicyEvidenceService.assembleAgentEvidence` 统一处理：跨省/同级地域过滤 → 时效判定 → 文本去重 → 同一时效档内按与问题的相关度优先官方原文/办事指南/效力通知 → 18,000 字符预算 → 生成 `E1..En` 编号。
3. 最终证据上下文包含库内原文和网页来源（URL、站点、规范发布日期、时效、文号等）。
4. 回答提示词 `system/research.md` 关键规则：
   - 多套政策（区级/市级）分别标明名称、层级、适用对象，不得合并成通用结论或互相套用材料/地点；
   - 资格初核逐项核对证据中全部必要条件，题干未说明或仅描述相近情形的标为“无法判断/待确认”，存在待确认必要条件时只能“暂不能判断”；
   - 未检索到目标区县专项官方文件时，结论最前面先声明“本次未检索到XX区/县专项政策文件，以下仅依据XX市/上级政策口径供参考，具体以当地经办机构为准”，推断只能写在推断/待核实部分。
5. 输出前 `CitationCorrector` 对引用编号做确定性纠正；网页引用在「引用原文」抽屉按 Markdown 渲染，发布日期统一为 `YYYY-MM-DD` 并高亮显示（如 `发布日期 2023-04-06`），来源列表同步格式化。

## 6. SSE 事件与页面流程

| 事件 | 内容 |
| --- | --- |
| `run` | 运行 ID |
| `step` | AgentStep：含 `id/seq/type/name/title/status/inputSummary/outputSummary/durationMs`，以及结构化 `details`。阶段步骤：`SKILL query-rewrite`（需求梳理）、`LLM agent-thought`（模型调用工具前的查证思路）、`TOOL search_knowledge/read_document_chunk/web_search/web_fetch`、`SKILL policy-analysis`（已完成深度思考）。工具完成的 `details` 示例：`web_search {kind,query,count,items:[{index,title,url,site,publishedAt,summary}]}`、`search_knowledge/read_document {kind,query,count,items:[{title,location,region,validityStatus,chunkId,snippet}]}`、`web_fetch {kind,url,title,charCount,truncated,preview}`；同一 step id 从 RUNNING 更新为 COMPLETED/FAILED |
| `sources` | 最终证据列表（库内片段 + 网页来源，含发布日期、时效、原文摘录等） |
| 默认事件 | 最终分析回答的流式文本 |
| `metrics` | 运行指标与诊断：`runId`、`researchMs`、`generationMs`、`sourcesMs`、`modelFirstChunkMs`、`userFirstTextMs`、`firstTextAtMs`、`lastTextAtMs`、`tailMs`、`failureReason`；diagnostics 含 `agentRounds`、`agentLlmCalls`、`agentToolCalls`、`agentFailedToolCalls`、`agentDuplicateCalls`、`agentDegraded`、`agentStopReason`、`agentGapCount`、`agentCoveredGaps`、`intents`、`skills`、`promptVersions`（含 `skill/<id>`）等 |
| `persisted` | 登录用户会话持久化结果 |
| `done` | 终态：`{status, runId, reason?, stage?}`；`COMPLETED` 正常完成；已输出正文后超时 `INCOMPLETE`（保留已展示内容）；未输出正文超时 `TIMED_OUT`；异常 `FAILED` |

前端 `ResearchProgress.vue` 采用可折叠时间线（参考 WeKnora 的 AgentStreamDisplay/WebSearchResults 交互）：顶部是一行可点击折叠的浅灰摘要「深度思考完成 · 调用 N 次工具 · 耗时」+ 底部分界线（运行中为脉冲状态），整块思考过程默认在完成后自动折叠、点击展开；每个阶段一行（图标 + 完成态标题 + 一行摘要 + 耗时 + chevron），运行中的步骤自动展开、完成后自动折叠，用户可点击展开任意步骤；整体字号和颜色偏淡灰、hover 变深，不抢正文视觉；联网搜索展开为编号链接列表（标题链接、站点、`发布日期 YYYY-MM-DD`、摘要），知识库检索/读取原文展示命中片段列表，网页抓取展示标题/URL/正文预览，需求梳理展示原问题与改写结果，查证思路展示模型计划文本。步骤与结构化 `details` 写入 `policy_corpus.t_qa_run_step`（V012 增加 `details_json`、`message_id`），流式结束后关联到助手消息，历史会话通过 `/ai/conversations/{id}` 返回 `steps` 并还原同样的折叠链路。`EvidencePanel.vue` 展示引用原文、高亮发布日期 `YYYY-MM-DD`、时效标注与官方原文链接。

### 最终生成超时与重试

- 首块超时默认 60s、流空闲超时默认 30s（`policy.generation.first-chunk-timeout-ms`、`policy.generation.idle-timeout-ms`）；
- 尚未向用户输出任何正文且剩余总预算 ≥5s：复用同一份证据重试一次；
- 已输出正文：不自动重跑（避免两份答案拼接），保留已展示内容，控制器返回 `INCOMPLETE`；
- 从未输出正文且重试后仍超时：返回 `TIMED_OUT`；
- 总运行超时仍由 `SseRunCoordinator` 3 分钟兜底；取消时不立即断流，退出时统一发送带状态的 `done` 终态。

## 7. 配置项

| 配置 | 默认值 | 说明 |
| --- | --- | --- |
| `policy.research.max-iterations` | 6 | ReAct 最大迭代轮数（1–20） |
| `policy.research.max-tool-calls` | 8 | 单次查证工具调用总次数上限（1–20） |
| `policy.research.time-budget-ms` | 60000 | 查证阶段时间预算（毫秒） |
| `policy.research.search-timeout-ms` | 20000 | `search_knowledge` 工具总超时（毫秒） |
| `policy.retrieval.query-timeout-seconds` | 15 | 检索 SQL 单语句 JDBC 查询超时（秒） |
| `policy.retrieval.embedding-timeout-ms` | 6000 | 单次 Embedding 调用超时（毫秒） |
| `policy.research.web.enabled` | true | 是否启用联网搜索/抓取工具 |
| `policy.research.web.max-count` | 5 | `web_search` 最多返回条数（1–10） |
| `policy.research.web.search-timeout-ms` | 20000 | Search 单次请求超时 |
| `policy.research.web.fetch-timeout-ms` | 30000 | Fetch 单次请求超时 |
| `policy.generation.first-chunk-timeout-ms` | 60000 | 最终生成首块超时 |
| `policy.generation.idle-timeout-ms` | 30000 | 最终生成流空闲超时 |
| `DEEPSEEK_API_KEY` / `DEEPSEEK_BASE_URL` | `.env` | DeepSeek Search/Fetch API 凭据与地址（不写入文档/代码） |

未配置 `DEEPSEEK_API_KEY` 时，`web_search`/`web_fetch` 返回不可用错误，库内检索与回答不受影响。

## 8. 验证与边界

已验证：

- 单元测试：引擎循环（工具回传、失败继续、重复拒绝、最大迭代、只读并行、工具预算、时间预算、无进展停止、缺口提前停止）、DeepSeek 工具（解析、URL 校验、429 重试、无 Key 降级、日期倒序、时区归一）、地域过滤（跨省排除/上级保留/联发保留）、研究停止策略、生成首块与流中卡住超时、Controller `INCOMPLETE`/`TIMED_OUT` 终态、主流程测试。
- 真实模型（`deepseek-flash`）3 场景×3 次评测：规则 9/9；海淀材料题中位约 20s、资格题约 27s（改前 48–51s、6 轮）；杭州跨省题复测 3/3 safe、引用支持率 97.4%，来源中已无 `beijing.gov.cn` 无关资料。
- 停顿规则修复：知识库连续空结果（如跨省未收录）不算“停滞”，允许模型继续换关键词并切换到 `web_search`；只有新增了资料却未填补缺口连续 2 轮才 `no_new_evidence` 停。
- 页面实测：`http://127.0.0.1:3000` 登录→深度思考→杭州西湖区题：折叠时间线展示「深度思考完成 · 调用 4 次工具」；需求梳理/每次查证思路/3 次知识库检索/联网搜索（展开 5 条编号链接+站点+发布日期）/政策深度分析（末步标题为「已完成深度思考」）；引用原文弹窗显示高亮 `发布日期 YYYY-MM-DD`；刷新后从历史会话重新打开仍保留 8 个步骤及 5 条搜索链接，截图 `C:/Users/Fen91/page-v2-expanded.png`。
- 2026-12-24 超时/取消修复与真实模型压测：修复 `search_knowledge` 8s 超时后 `future.cancel(true)` 中断 JDBC 导致 Hikari broken connection 的问题；分层超时为工具 20s / JDBC 15s / Embedding 6s；12 路真实模型混合压测最终 12/12 完成，日志无 `Closed by interrupt` 与 Hikari broken connection，详见 [15-限流排队与超时治理](15-限流排队与超时治理.md) 与 [验证记录](../policy-agent/验证记录.md)。

当前边界：

- 外部 MCP 工具通过管理后台「MCP 工具」接入，深度思考默认只暴露 `mcp_load_tools` 网关，按需加载工具定义后下一轮直接调用；仅支持 Streamable HTTP / SSE 与静态认证（无 / Bearer / 自定义 Header），OAuth 2.0 与对话内审批卡片未实现，需人工审批的工具暂不允许 Agent 自动调用。
- 会话上下文支持渐进压缩：保留近期完整轮次窗口，窗口外更早轮次生成短摘要（带缓存、超时降级）；未实现沙箱、长期记忆、多 Agent 协作、Steering、断点恢复。
- 真实 function calling 仅验证了 `deepseek-flash`，其他模型兼容性待验证。
- 循环阶段为非流式工具调用，最终回答单独流式生成（多一次模型调用）。
- 跨省过滤依赖问题里明确出现的地区链；问题只写区名且未写所属城市时，对上级/外省资料的识别会保守保留，可能需要结合更多行政区划层级信息继续优化。
- 网页证据可能来自非官方站点，回答中会保留来源提示与时效不确定声明；不要将其当作已核实的官方政策原文。
- 10 路并发检索时单条 SQL 可能超过 5s；当前查询超时默认 15s，但尚未显式调整 Hikari 连接池（默认 10），需要结合监控继续评估。

## 9. 相关代码

- `src/main/java/io/github/heartfire/policytong/policy/agent/PolicyAgentEngine.java`、`AgentConfig.java`、`EvidenceGapPolicy.java`
- `src/main/java/io/github/heartfire/policytong/policy/agent/ToolRegistry.java`、`AgentTool.java`、`ToolContext.java`、`ToolResult.java`
- `src/main/java/io/github/heartfire/policytong/policy/agent/tools/*`
- `src/main/java/io/github/heartfire/policytong/policy/retrieval/PolicyResearchService.java`、`ResearchStopPolicy.java`、`PolicyRegionScope.java`、`PolicyEvidenceService.java`
- `src/main/java/io/github/heartfire/policytong/app/PolicyApp.java`、`controller/PolicyController.java`、`policy/runtime/SseRunCoordinator.java`
- `src/main/java/io/github/heartfire/policytong/policy/document/PolicyCorpusRepository.java`（`readPublishedChunks`）
- `src/main/resources/db/policy-corpus/V012__qa_run_step_details.sql`、`policy/kb/AgentStepRepository.java`、`policy/chat/PolicyChatRepository.java`、`controller/PolicyChatRepositoryView.java`（步骤 details 与历史会话回放）
- `src/main/resources/prompts/system/research-agent.md`、`system/research.md`、`system/qa.md`
- `frontend/user/src/components/ResearchProgress.vue`、`EvidencePanel.vue`、`EvidenceSources.vue`、`utils/evidence.js`
