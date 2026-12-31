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

> 采集政策网页与附件 → 解析与版本化入库（含扫描件 OCR）→ 混合检索与证据编号 → 快速回答 / 深度思考（ReAct + MCP）/ 公文写作
>
> 每条结论附可点击引用，点开即可在原文中定位并高亮；资料没写明的直接说明缺口，不自行推测。

## 📸 界面预览

**用户端**：政策问答与引用溯源（深度思考与补贴标准表 / 彩色流程图与引用原文高亮 / 收藏夹 / 知识库文档）

![政策通用户端：深度思考回答与补贴标准表、Mermaid 彩色流程图与引用原文高亮、收藏夹、知识库文档列表](assets/screenshots/home.png)

**管理后台**：数据概览与采集全链路（概览与库容量 / 入库快照 / 站点三阶段进度 / 附件解析）

![政策通管理后台：数据概览与库容量、入库快照、站点详情三阶段进度、附件解析列表](assets/screenshots/admin.png)

详细文档见 [docs-guide](frontend/user/public/docs-guide/README.md)：[产品介绍](frontend/user/public/docs-guide/01-产品介绍.md) · [安装部署](frontend/user/public/docs-guide/02-安装部署与快速开始.md) · [总体架构](frontend/user/public/docs-guide/03-总体架构.md) · [深度思考 Agent](frontend/user/public/docs-guide/14-深度思考Agent流程.md) · [API 参考](frontend/user/public/docs-guide/08-API参考.md)

## ✨ 核心亮点

- **带引用的政策问答**：回答逐条标注 `[1]` 引用，点击即可打开原文并高亮对应段落；无证据时直接说明资料缺口，不调用模型。
- **多模式问答与写作**：默认快速回答，深度思考使用受控 ReAct。两种问答由用户独立开启联网搜索，公文写作从侧栏进入。
- **三阶段采集入库**：`policy-crawler` 抓取 → `attachment-parser` 解析（网页 / PDF / Word / 扫描件 OCR）→ 主应用分块向量化并发布；后台可启停、可续跑。
- **混合检索与时效**：pgvector 余弦 + 关键词 + RRF，结合地域过滤、基准日时效判断与条款扩展。
- **知识库与权限**：检索按知识库范围过滤，原文预览校验读权限；支持会话历史、收藏与反馈。
- **管理后台与运行治理**：站点 / 批次 / 附件 / 快照 / 存储 / 用户 / MCP 工具 / 运行状态管理；公网限流、并发排队、超时治理、模型额度保护；固定评测集 + 引用评审 + CI 确定性检查。

## 🏗 系统架构

![政策通系统架构](assets/architecture.svg)

| 模块                  | 端口                | 职责                                        |
| ------------------- | ----------------- | ----------------------------------------- |
| 主应用（Spring Boot）    | `8123`（`/api`）    | 问答、写作、检索、账号与后台 API、PARSE / VECTOR 任务、向量发布 |
| `policy-crawler`    | `8124`            | 站点抓取、调度、附件下载、抓取清单落库                       |
| `attachment-parser` | 无 HTTP 端口         | 定时领取附件解析任务，写入解析版本与片段，不做向量化                |
| `frontend/user`     | `5173`            | 用户端问答与公文写作                                |
| `frontend/admin`    | `5175`（`/admin/`） | 管理后台（Art Design Pro）                      |

## 🛠 技术栈

Java 21 · Spring Boot 3.4 · Spring AI 1.1 · MCP Java SDK 0.17.1 · PostgreSQL 16 + pgvector · Redis 7 · MinIO · Vue 3 + Vite + Element Plus · Art Design Pro

## 🚀 快速开始

### Docker Compose（推荐）

前置：Docker + Docker Compose v2；模型 Key：`DASHSCOPE_API_KEY`（Embedding/通义）、`DEEPSEEK_API_KEY`（默认回答）。

```bash
git clone https://github.com/Heart-fire/policy-tong.git
cd policy-tong
cp .env.example .env   # 填入模型 Key、POSTGRES_PASSWORD、MINIO_ROOT_USER/MINIO_ROOT_PASSWORD、POLICY_INTERNAL_TOKEN、管理员引导账号
docker compose --env-file .env -f deploy/docker-compose.yml up -d --build
```

| 入口 | 地址 |
| --- | --- |
| 用户端 | http://localhost:5173/ |
| 管理后台 | http://localhost:5173/admin/ |
| MinIO 控制台 | http://localhost:9001/ |

- 首次启动自动初始化表结构并创建 `policy_crawl` 库；数据保存在 `postgres-data` / `redis-data` / `minio-data` 卷，`down -v` 才会清空。
- Compose 会把容器内 DB / Redis / MinIO 地址覆盖为内置容器；默认不开启定时抓取与批量向量化，空库启动不产生 Embedding 费用。
- 数据库与 MinIO 凭据只从 `.env` 读取（`POSTGRES_PASSWORD`、`MINIO_ROOT_USER`、`MINIO_ROOT_PASSWORD`），不设默认密码，缺少时 Compose 会直接报错。
- 常用：`docker compose --env-file .env -f deploy/docker-compose.yml logs -f app` / `down`。

本地开发（JDK 21 + Node.js 20+，Docker 仅启动依赖）步骤见 [02 安装部署与快速开始](frontend/user/public/docs-guide/02-安装部署与快速开始.md)。

**采集演示**：管理后台 → 数据采集 → 站点 `bjpolicy` → 开始抓取 → 开始解析 → 开始向量导入 → 回首页提问查看引用原文。脚本方式：`node evaluation/scripts/demo-vector-update.mjs --limit 10`（需加载 `.env`）。

## 🔧 配置

本地模型密钥配置在未跟踪的 `.env` 或进程环境，模板见 [.env.example](.env.example)。Windows 可运行 `./ops/start-local.ps1`，本地模式在连接前校验数据库、Redis 与 MinIO 使用环回地址。正式依赖由部署环境配置。运行治理参数见 [15 限流排队与超时治理](frontend/user/public/docs-guide/15-限流排队与超时治理.md)。

## 🧪 测试与评测

```bash
./mvnw -q -Ppolicy-checks test              # 后端
./mvnw -q -f policy-crawler/pom.xml test    # 抓取
cd frontend/user && npm run build && cd ../admin && npx vite build

node evaluation/scripts/policy-eval.mjs --model deepseek-flash      # 需后端已启动
node evaluation/scripts/judge-citations.mjs --report evaluation/reports/<report>.json
```

CI（`.github/workflows/ci.yml`）只跑确定性检查：后端 `policy-checks`、抓取单测、脚本单测、前端测试与构建；真实模型评测手动执行。当前基线（2026-12-17，`deepseek-flash`）：43 题通过 41/43，引用支持度 `supportedRate=96.9%`（旧 Rubric v1）。

## 📁 项目结构

```text
src/                 主应用（问答 / 检索 / 入库 / 认证 / 后台 API）
policy-crawler/      抓取服务（站点抓取、调度、抓取清单）
attachment-parser/   附件解析 worker（仅解析入库）
frontend/user/       用户端（Vue 3 + Vite）
frontend/admin/      管理后台（Art Design Pro）
holiday-mcp/         本地自建节假日 MCP 服务（Streamable HTTP）
evaluation/          评测题集与脚本
deploy/              Dockerfile、nginx、docker-compose
assets/              README 截图与 logo
```

## 🗺 Roadmap & 边界

- 待办：更多城市 / 站点适配与地区强过滤、历史元数据回填、真实模型评测门禁、多租户 / RBAC / 监控与 token 成本统计。
- 当前语料以北京及区级政策为主；游客对话记忆仅存于单实例内存（重启丢失）；第三方公文写作行业包不随仓库分发，商用请自行确认许可。

## 🙏 致谢 & License

项目起步参考了鱼皮的 [yu-ai-agent](https://github.com/liyupi/yu-ai-agent)；管理后台基于 [Art Design Pro](https://github.com/Daymychen/art-design-pro)（MIT）改造；分块策略参考 [WeKnora](https://github.com/Tencent/WeKnora)。本项目基于 [MIT License](LICENSE) 开源。
