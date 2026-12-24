# API 参考

基础路径：`http://127.0.0.1:8123/api`。除登录/问答等公开接口外，需要会话 Cookie；写操作需要请求头 `X-Policy-Request: 1`（CSRF 确认）。

## 1. 认证

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| POST | `/ai/auth/register` | 注册 |
| POST | `/ai/auth/login` | 登录，写入会话 Cookie |
| POST | `/ai/auth/logout` | 退出 |
| GET | `/ai/auth/me` | 当前登录身份 |

## 2. 问答（SSE）

| 方法 | 路径 | 参数 | 说明 |
| --- | --- | --- | --- |
| GET | `/ai/policy_app/chat/sse` | `message` `chatId` `model` `asOf` `kbIds` | 快速回答，游客可用 |
| GET | `/ai/research/chat` | 同上 | 深度思考，需登录 |
| GET | `/ai/writing/chat/sse` | `message` `chatId` `model` `writingType` | 公文写作 |

`kbIds`：逗号分隔的知识库 UUID，可省略；省略时默认检索公开“北京政策库”。一次最多 10 个；包含无权访问/不存在/已删除库时返回 401/403/404。

### 2.1 SSE 事件

| 事件 | 数据 | 说明 |
| --- | --- | --- |
| `queue` | `{type:"QUEUED", ahead, position, waitLimitSeconds}` | 进入排队或前方等待人数变化；`ahead` 为前方等待请求数，不含正在运行任务 |
| `run` | `{runId, type:"RUNNING"}` | 已领取全局名额并开始运行 |
| `sources` | 证据列表 JSON | 证据编号与来源 |
| `step` / `research_step` | Agent 步骤 / 研究轮次 | 深度思考过程 |
| `metrics` | 耗时、token 估算与诊断 | 运行指标 |
| `persisted` | 保存后的消息 ID | 登录用户会话持久化 |
| 默认 `message` | 文本增量 | 模型回答内容；错误时为 `{type:"error", code, message, ...}` |
| `done` | `{status, runId, elapsedMs, reason?, stage?}` | 终态：`COMPLETED` / `INCOMPLETE` / `TIMED_OUT` / `CANCELLED` / `FAILED` 等 |
| 默认 `message` | `[DONE]` | 流结束标记 |

### 2.2 SSE 错误码

| 错误码 | 场景 | 附加字段 |
| --- | --- | --- |
| `RATE_LIMITED` | 公网模式超过 60s 滑动窗口频率上限 | `retryAfterSeconds` |
| `QUEUE_FULL` | 全局名额已满且等待队列达到上限（默认 20） | - |
| `QUEUE_TIMEOUT` | 排队超过最长等待时间（默认 120s） | - |
| `QUEUE_EXPIRED` | 排队项心跳过期或会话锁失效 | - |
| `CONVERSATION_BUSY` | 同一会话已有请求在排队或运行 | - |
| `CAPACITY_REACHED` | 本地线程池拒绝（常为线程池配置小于全局并发） | - |
| `RUNTIME_UNAVAILABLE` | Redis 或运行控制不可用 | - |
| `MODEL_QUOTA_EXHAUSTED` | 模型共享额度确认耗尽/冷却中，请求不会调用上游模型 | `retryAfterSeconds`（冷却剩余秒数） |
| `MODEL_RATE_LIMITED` | 上游短期限流（429 非额度标记） | `retryAfterSeconds`（优先取 Retry-After） |
| `MODEL_AUTH_FAILED` | 上游 API Key/权限/配置异常 | - |

运行治理配置与完整流程图见 [15 限流、有界排队与超时治理](15-限流排队与超时治理.md)。

## 3. 知识库（P0）

| 方法 | 路径 | 权限 | 请求体 |
| --- | --- | --- | --- |
| GET | `/ai/kbs` | 游客/登录 | - |
| POST | `/ai/kbs` | 登录 | `{name, description, visibility}` |
| GET | `/ai/kbs/{id}` | 可读 | - |
| PATCH | `/ai/kbs/{id}` | OWNER/ADMIN | `{name?, description?, visibility?}` |
| DELETE | `/ai/kbs/{id}` | OWNER/ADMIN，非默认库 | - |
| GET | `/ai/kbs/{id}/documents` | 可读 | `query` `sort` `type` `status` `origin` `validity` `from` `to` `page` `size` 分页筛选文档 |
| POST | `/ai/kbs/{id}/documents` | OWNER/EDITOR/ADMIN | multipart：`file`（txt/md/docx/pdf，≤20MB）、可选 `title`；异步受理返回 202（重复/已在队列返回 200） |
| POST | `/ai/kbs/{id}/documents/{documentId}/reparse` | OWNER/EDITOR/ADMIN | 重新解析上传文档并重新发布 |
| POST | `/ai/kbs/{id}/documents/{documentId}/cancel` | OWNER/EDITOR/ADMIN | 取消 PENDING/PROCESSING 文档任务 |
| DELETE | `/ai/kbs/{id}/documents/{documentId}` | OWNER/EDITOR/ADMIN | 删除单个上传文档（清理分块/向量/原件） |
| POST | `/ai/kbs/{id}/documents/batch` | OWNER/EDITOR/ADMIN | `{action: delete\|reparse\|cancel, documentIds: [...]}`，最多 100 个 |
| GET | `/ai/kbs/{id}/members` | 可读 | - |
| POST | `/ai/kbs/{id}/members` | OWNER/ADMIN | `{userId, role}` |
| PUT | `/ai/kbs/{id}/members/{userId}` | OWNER/ADMIN | `{role}` |
| DELETE | `/ai/kbs/{id}/members/{userId}` | OWNER/ADMIN | - |

角色：`OWNER`、`EDITOR`、`VIEWER`；可见性：`PUBLIC`、`PRIVATE`。错误响应统一为 `{code, message}`。

## 4. 原文预览

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| GET | `/ai/documents/{versionId}/preview` | 按版本所属知识库校验读权限，返回段落块与高亮定位信息 |

## 5. 管理后台（ADMIN）

| 前缀 | 说明 |
| --- | --- |
| `/ai/admin/overview`、`/dashboard`、`/capacity` | 总览、仪表盘、容量 |
| `/ai/admin/sources/**`、`/runs/**` | 采集源、批次、流水线任务 |
| `/ai/admin/documents`、`/documents/{versionId}/chunks` | 文档与分块只读查看 |
| `/ai/admin/users`、`/auth-events` | 用户与认证审计 |
| `/ai/admin/attachments/**`、`/snapshots/**`、`/storage/**` | 附件、快照与存储 |
