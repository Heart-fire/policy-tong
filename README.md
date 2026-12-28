<p align="center">
  <img src="assets/logo.svg" width="96" alt="PolicyTong logo" />
</p>

<h1 align="center">政策通 · PolicyTong</h1>

<p align="center">面向政务政策资料的智能问答与公文写作助手</p>

<p align="center">
  <a href="https://github.com/Heart-fire/policy-tong/actions/workflows/ci.yml"><img src="https://github.com/Heart-fire/policy-tong/actions/workflows/ci.yml/badge.svg" alt="CI" /></a>
  <img src="https://img.shields.io/badge/Java-21-ED8B00?logo=openjdk&logoColor=white" alt="Java 21" />
  <img src="https://img.shields.io/badge/Spring%20Boot-3.4-6DB33F?logo=springboot&logoColor=white" alt="Spring Boot 3.4" />
  <img src="https://img.shields.io/badge/Vue-3-4FC08D?logo=vue.js&logoColor=white" alt="Vue 3" />
  <img src="https://img.shields.io/badge/License-MIT-blue.svg" alt="License: MIT" />
</p>

> 采集政策网页与附件 → 解析与版本化入库 → 混合检索与证据编号 → 带引用的流式回答 / 公文写作
>
> 回答只依据可核对的公开政策资料，尽量附原文依据；资料没写明的直接说明缺口，不自行推测。

## 📸 界面预览

**用户端 · 政策问答与引用溯源**（深度思考与补贴标准表 / 彩色流程图与引用原文高亮 / 收藏夹 / 知识库文档）

![政策通用户端亮点：深度思考回答与补贴标准表、Mermaid 彩色流程图与引用原文高亮、收藏夹、知识库文档列表](assets/screenshots/home.png)

**管理后台 · 数据概览与采集全链路**（概览与库容量 / 入库快照 / 站点三阶段进度 / 附件解析）

![政策通管理后台亮点：数据概览与库容量、入库快照、站点详情三阶段进度、附件解析列表](assets/screenshots/admin.png)

## 📚 文档目录

| 分类 | 文档 |
| --- | --- |
| **快速开始** | [01 产品介绍](frontend/user/public/docs-guide/01-产品介绍.md) · [02 安装部署与快速开始](frontend/user/public/docs-guide/02-安装部署与快速开始.md) |
| **架构与流程** | [03 总体架构](frontend/user/public/docs-guide/03-总体架构.md) · [04 文档入库与检索问答](frontend/user/public/docs-guide/04-文档入库与检索问答.md) · [05 知识库与权限管理](frontend/user/public/docs-guide/05-知识库与权限管理.md) · [06 异步任务与运行治理](frontend/user/public/docs-guide/06-异步任务与运行治理.md) · [09 知识库文档生命周期](frontend/user/public/docs-guide/09-知识库文档生命周期.md) · [10 文档详情与分块管理](frontend/user/public/docs-guide/10-文档详情与分块管理.md) · [11 检索诊断与知识库评测](frontend/user/public/docs-guide/11-检索诊断与知识库评测.md) · [12 快速问答性能优化](frontend/user/public/docs-guide/12-快速问答性能优化.md) · [13 提示词与工具调用](frontend/user/public/docs-guide/13-提示词与工具调用.md) · [14 深度思考 Agent 全流程](frontend/user/public/docs-guide/14-深度思考Agent流程.md) · [15 限流、有界排队与超时治理](frontend/user/public/docs-guide/15-限流排队与超时治理.md) |
| **评测与参考** | [07 评测与验证](frontend/user/public/docs-guide/07-评测与验证.md) · [08 API 参考](frontend/user/public/docs-guide/08-API参考.md) |
| **文档说明** | [docs-guide 目录说明](frontend/user/public/docs-guide/README.md) |

## ✨ 核心亮点

- **带引用的政策问答**：回答逐条标注 `[1]` 引用，点击即可打开原文并高亮对应段落；无证据时直接返回资料缺口，不调用模型硬答。
- **资格初核与材料清单**：内置问答流程，逐项判断申请条件、列出所需材料并标注依据。
- **公文写作**：通知、请示、报告、函、会议纪要、讲话稿等；事实只来自用户素材，缺失项标 `【待补】`。
- **采集 / 解析 / 向量三阶段解耦**：`policy-crawler` 抓取 → `attachment-parser` 解析 → 主应用分块向量化并发布；后台可手动启停、可续跑。
- **可追溯的版本化入库**：原件按内容寻址存 MinIO；HTML 与附件解析（含 MinerU OCR 回落）；版本、片段、向量短事务切换，重复导入幂等。
- **混合检索与时效**：pgvector 余弦 + 关键词 + 三路 RRF；支持基准日标注、废止关联与条款扩展。
- **外部 MCP 工具接入与按需懒加载**：管理后台接入 Streamable HTTP / SSE 外部 MCP 服务（目录同步、工具启停/审批门禁、调用记录）；深度思考默认只暴露 `mcp_load_tools` 网关，按需加载工具定义，外部工具结果与政策引用 `[E#]` 隔离。
- **管理后台与评测**：站点/批次/附件/快照/存储/用户管理；固定评测集 + 引用支持度评审，CI 运行确定性检查。

## 🏗 系统架构

```mermaid
flowchart LR
    SRC["政策网站与附件"] --> CRAWL["policy-crawler :8124<br/>站点配置 / 限速抓取 / 原件下载"]
    CRAWL --> RAW[(MinIO<br/>raw 原件与附件)]
    CRAWL --> CRAWLDB[(PostgreSQL policy_crawl<br/>站点 / 批次 / Capture Manifest)]

    CRAWLDB --> PARSE["主应用管线任务 PARSE"]
    RAW --> PARSE
    PARSE --> PARSER["attachment-parser<br/>附件解析 worker"]
    PARSER --> PARSED[(policy_corpus<br/>PARSED 版本与片段)]

    PARSED --> VECTOR["主应用管线任务 VECTOR<br/>PolicyChunker 分块 + Embedding"]
    VECTOR --> CORPUS[(PostgreSQL + pgvector<br/>版本 / 片段 / 向量 / 发布指针)]

    USER["用户端 :5173<br/>Vue 3"] --> RET["混合检索<br/>pgvector + 关键词 + RRF<br/>证据编号 E1..En"]
    CORPUS --> RET
    RET --> LLM["DeepSeek / 通义千问"]
    LLM --> USER

    ADMIN["管理后台 :5175 /admin/<br/>Art Design Pro"] --> API["PolicyTong API :8123/api"]
    API --> CRAWL
    API --> PARSE
    API --> VECTOR
```

| 模块 | 端口 | 职责 |
| --- | --- | --- |
| 主应用（Spring Boot） | `8123`（`/api`） | 问答、写作、检索、账号与后台 API、PARSE / VECTOR 管线任务、向量发布 |
| `policy-crawler` | `8124` | 站点抓取、调度、附件下载、Capture Manifest 落库 |
| `attachment-parser` | 无 HTTP 端口 | 定时领取附件解析任务，写入 `PARSED` 版本与片段，不做向量化 |
| `frontend/user` | `5173` | 用户端问答与公文写作 |
| `frontend/admin` | `5175`（`/admin/`） | 管理后台（Art Design Pro） |

## 🛠 技术栈

Java 21 · Spring Boot 3.4 · Spring AI 1.1 · MCP Java SDK 0.17.1 · PostgreSQL 16 + pgvector · Redis 7 · MinIO · Vue 3 + Vite + Element Plus · Art Design Pro

## 🚀 快速开始

### Docker Compose（推荐）

前置：Docker + Docker Compose v2；模型 Key `DASHSCOPE_API_KEY`（Embedding/通义）、`DEEPSEEK_API_KEY`（默认回答）。

```bash
git clone https://github.com/Heart-fire/policy-tong.git
cd policy-tong
cp .env.example .env   # 填入模型 Key、POLICY_INTERNAL_TOKEN、管理员引导账号
docker compose -f deploy/docker-compose.yml up -d --build
```

| 入口 | 地址 |
| --- | --- |
| 用户端 | http://localhost:5173/ |
| 管理后台 | http://localhost:5173/admin/ |
| MinIO 控制台 | http://localhost:9001/（`policy_minio` / `policy_minio_dev`） |

- 首次启动自动初始化表结构并创建 `policy_crawl` 库；数据保存在 `postgres-data` / `redis-data` / `minio-data` 卷，`down -v` 才会清空。
- Compose 会把容器内 DB / Redis / MinIO 地址覆盖为内置容器，不受 `.env` 中本机/远程地址影响。
- 默认不开启定时抓取与批量向量化，空库启动不会产生 Embedding 费用；问答时按需调用模型/Embedding。
- 常用：`docker compose -f deploy/docker-compose.yml logs -f app` / `down`。

<details>
<summary>本地开发（不用 Docker 跑应用）</summary>

需要 JDK 21、Node.js 20+；Docker 仅用于启动依赖（PostgreSQL 55432 / Redis 56379 / MinIO 9000、控制台 9001）。

```bash
docker compose -f deploy/compose.policy-local.yml up -d
docker exec bo-policy-local-postgres-1 psql -U policy_dev -d postgres -c "CREATE DATABASE policy_crawl"
cp .env.example .env

# 主应用 8123
set -a; . ./.env; set +a
./mvnw -q -Dmaven.test.skip=true spring-boot:run -Dspring-boot.run.profiles=local,policy-local

# 抓取服务 8124 / 附件解析 worker（另开终端，同样加载 .env）
./mvnw -q -f policy-crawler/pom.xml spring-boot:run
./mvnw -q -f attachment-parser/pom.xml spring-boot:run

# 前端：用户端 5173 / 管理后台 5175
cd frontend/user && npm install && npm run dev -- --host 0.0.0.0 --port 5173 --strictPort
cd frontend/admin && npm install && npm run dev -- --host 127.0.0.1 --port 5175 --strictPort
```

`local,policy-local` profile 默认连接 `compose.policy-local.yml` 暴露的本机端口，无需在 `.env` 填 `DB_URL` / `REDIS_HOST`。

</details>

**采集演示**：管理后台 → 数据采集 → 站点 `bjpolicy` → 开始抓取 → 开始解析 → 开始向量导入 → 回首页提问查看引用原文。脚本方式：`node evaluation/scripts/demo-vector-update.mjs --limit 10`（需加载 `.env`）。

## 🔧 配置

敏感配置只通过 `.env` 注入，模板见 `.env.example`。常用：`DASHSCOPE_API_KEY`、`DEEPSEEK_API_KEY`、`POLICY_INTERNAL_TOKEN`、`POLICY_AUTH_DEFAULT_ADMIN_USERNAME/PASSWORD`、`MINERU_API_TOKEN`（可选 OCR）、`MINIO_*`、`DB_*`、`REDIS_*`。

运行治理配置（可选）：`POLICY_ACCESS_MODE=public|internal`（公网频率限流开关，默认 internal）、`POLICY_TRUSTED_PROXIES`、`POLICY_MAX_CONCURRENT_RUNS=10`、`POLICY_MAX_QUEUED_RUNS=20`、`POLICY_MAX_QUEUE_WAIT_SECONDS=120`、`POLICY_RESEARCH_SEARCH_TIMEOUT_MS=20000`、`POLICY_RETRIEVAL_QUERY_TIMEOUT_SECONDS=15`、`POLICY_RETRIEVAL_EMBEDDING_TIMEOUT_MS=6000`、`POLICY_MODEL_QUOTA_ENABLED=true`、`POLICY_MODEL_QUOTA_COOLDOWN_SECONDS=300`、`POLICY_MODEL_RATE_LIMIT_RETRY_AFTER_SECONDS=5`。流程图与详细说明见 `docs/guide/15-限流排队与超时治理.md`。

## 🧪 测试与评测

```bash
./mvnw -q -Ppolicy-checks test              # 后端
./mvnw -q -f policy-crawler/pom.xml test    # 抓取
cd frontend/user && npm run build && cd ../admin && npx vite build

node evaluation/scripts/policy-eval.mjs --model deepseek-flash      # 需后端已启动
node evaluation/scripts/judge-citations.mjs --report evaluation/reports/<report>.json
```

CI（`.github/workflows/ci.yml`）只跑确定性检查：后端 `policy-checks`、抓取单测、脚本单测、前端测试与构建；真实模型评测手动执行。当前基线（2026-12-17，`deepseek-flash`）：43 题通过 41/43；引用支持度 `supportedRate=96.9%`（旧基线 Rubric v1）。

## 📁 项目结构

```text
src/                 主应用（问答 / 检索 / 入库 / 认证 / 后台 API）
policy-crawler/      抓取服务（站点抓取、调度、Capture Manifest）
attachment-parser/   附件解析 worker（仅解析入库）
frontend/user/       用户端（Vue 3 + Vite）
frontend/admin/      管理后台（Art Design Pro）
holiday-mcp/         本地自建节假日 MCP 服务（Streamable HTTP，供管理后台 MCP 工具接入）
evaluation/          评测题集与脚本
deploy/              Dockerfile、nginx、docker-compose
assets/              README 截图与 logo
```

## 🗺 Roadmap & 边界

- 待办：更多城市/站点适配与地区强过滤、历史元数据回填、真实模型评测门禁、多租户 / RBAC / 监控与 token 成本统计。
- 当前语料以北京及区级政策为主；游客对话记忆仅存于单实例内存（重启丢失）；历史办事准备模块仅保留后端接口。
- 第三方公文写作行业包不随仓库分发，商用请自行确认许可。

## 🙏 致谢 & License

项目起步参考了鱼皮的 [yu-ai-agent](https://github.com/liyupi/yu-ai-agent)；管理后台基于 [Art Design Pro](https://github.com/Daymychen/art-design-pro)（MIT）改造；分块策略参考 [WeKnora](https://github.com/Tencent/WeKnora)。本项目基于 [MIT License](LICENSE) 开源。
