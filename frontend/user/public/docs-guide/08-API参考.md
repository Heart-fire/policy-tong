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
