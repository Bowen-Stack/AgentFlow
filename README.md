# AgentFlow · 可视化 Agent 工作流编排平台

[![java-ci](https://github.com/Bowen-Stack/AgentFlow/actions/workflows/java-ci.yml/badge.svg)](https://github.com/Bowen-Stack/AgentFlow/actions/workflows/java-ci.yml)
[![python-ci](https://github.com/Bowen-Stack/AgentFlow/actions/workflows/python-ci.yml/badge.svg)](https://github.com/Bowen-Stack/AgentFlow/actions/workflows/python-ci.yml)
[![frontend-ci](https://github.com/Bowen-Stack/AgentFlow/actions/workflows/frontend-ci.yml/badge.svg)](https://github.com/Bowen-Stack/AgentFlow/actions/workflows/frontend-ci.yml)
[![contract-drift](https://github.com/Bowen-Stack/AgentFlow/actions/workflows/contract-drift.yml/badge.svg)](https://github.com/Bowen-Stack/AgentFlow/actions/workflows/contract-drift.yml)
[![e2e](https://github.com/Bowen-Stack/AgentFlow/actions/workflows/e2e.yml/badge.svg)](https://github.com/Bowen-Stack/AgentFlow/actions/workflows/e2e.yml)
[![eval-nightly](https://github.com/Bowen-Stack/AgentFlow/actions/workflows/eval-nightly.yml/badge.svg)](https://github.com/Bowen-Stack/AgentFlow/actions/workflows/eval-nightly.yml)
[![license](https://img.shields.io/badge/license-MIT-green.svg)](LICENSE)

## 问题

工作流编排工具常把「模型决定下一步」和「执行引擎记住做到哪」混在一起：一次 LLM 超时或进程重启，节点要重跑、外部副作用可能重复发生。AgentFlow 把两件事拆开——**编排由人用 DAG 定义，执行由可恢复的事件溯源引擎负责**，并让每次外部副作用都有稳定幂等键可对账。

## 做法

- **画布即 DSL**：Vue 3 画布编排 13 类节点（LLM / 工具 / MCP / 检索 / Agent / 条件 / 变换 / 循环 / 并行 / 人工审批 / 子工作流等，支持点击添加或拖到画布指定位置），画布与 DSL 双向同步；支持撤销/重做（50 步）、连线端点重接、多选与批量删除/移动、多节点复制粘贴（含连线）、小地图与大图视口裁剪、可点击定位的校验问题列表，以及提示词引用选择器。后端做编译、环检测、变量引用与孤儿节点校验。
- **事件溯源执行**：PG append-only 事件流是唯一真相，MySQL 的 execution / node_execution 只是查询投影；崩溃恢复重放、checkpoint、租约与重试、human_gate 挂起/裁决都由事件折叠出状态。
- **副作用治理**：`operationId = executionId/nodeKey`（agent 节点的工具调用为 `executionId/{nodeKey}:agent:{tool}:s{step}:t{index}`）+ `fingerprint = sha256(connector, tool, params)` 组成幂等键；外部调用前先落 `SideEffectIntended`，结果未知时按工具能力谱系选择复用 / 安全重放 / 先查后做 / 转人工，不盲目重放。
- **租户与数据边界**：会话记忆的 `session_key` 带 `spaceId`，LLM 语义缓存按 `spaceId + model` 命名空间隔离；检索片段在拼入提示词时包进 `<untrusted source="…">` 并转义，工具返回值仅在 agent 节点回灌模型时做同样包裹（普通 tool 节点的结构化输出不额外包标签）；agent 工具调用参数在外部调用前按 `parametersSchema` 做 jsonschema 校验（schema 非法时默认 fail-closed 拒绝）。
- **成本与观测**：发出 Command 前在 Redis 预占 token 并钳制剩余额度、结算追扣；月度调用数按完成的节点计，MCP sampling 只计 token、不重复计次；JSON 结构化日志带 `traceId`，慢请求与失败请求单行可查。

## 数字（2026-12-18 至 2026-12-20 本机实测，命令与原始记录见 [VERIFY.md](VERIFY.md)）

> 测试数量统一引用 `VERIFY.md` 最近一次实测（引擎 / Java 为 2026-12-18，前端为 2026-12-20 本轮更新）；评测数字引用 [docs/perf.md](docs/perf.md) 2026-12-17 的同一次真实模型实测。不同批次的数字分开标注，不在本文混写。

| 指标 | 数值 | 口径 |
|---|---|---|
| 引擎单元测试 | 477 passed（25.1s） | `pytest tests/unit`，离线，`--no-cov` |
| 引擎集成测试 | 20 passed（13.0s） | `pytest tests/integration`，testcontainers 拉起真 pgvector / Redis |
| Java 全量测试（5 模块） | 472 tests，0 failures / 0 errors / 0 skipped | `mvn -o test` |
| 前端单元测试 / 覆盖率 | 60 个文件 / 503 tests passed；行 75.39%、语句 73.38%、分支 71.54%、函数 64.58% | `npm run test` / `npm run test:coverage`（V8）；阈值 lines/statements ≥ 60%、branches ≥ 60%、functions ≥ 45% |
| 前端 E2E | 3 passed | `npx playwright test`（Chromium，含 axe 扫描） |
| 离线评测基线 | 10 个工作流语义场景与基线一致 | `python -m app.eval --check-baseline`，无网络无密钥 |
| 真实模型评测（2026-12-17，DashScope `qwen-plus`） | live 11 用例：确定性判分子集 7/8 = 0.875（gate 0.85 通过），judge 子集 3/3（均分 0.9667）；50 题 agent 工具选择基准选择/参数/成功率均 96.0%（48/50），平均 1.9 步 / 1233.4 tokens，延迟 P50 2534 ms / P95 4560 ms | `python -m app.eval --live` 与 `app/eval/agent_bench.py`，见 [docs/perf.md](docs/perf.md) |
| 热路径组件耗时（中位数） | DSL 校验 0.174 ms · 20 块上下文拼装 0.136 ms · RRF 融合 0.054 ms · JSON 日志 0.005 ms | 各 300 次采样，`engine-api/benchmarks/bench_core_ops.py` |

覆盖率详细报告由 CI 上传（Python 为行+分支覆盖率，门禁 `--cov-fail-under=75` 且分模块基线见 `ops/check_module_coverage.py`；Java 为 JaCoCo 模块行覆盖门禁 0.35–0.70；前端为 V8 覆盖率门禁）。历史覆盖率快照见 [docs/perf.md](docs/perf.md) §1。

> **这个项目不是什么**：不是让模型动态规划整张 DAG 的通用自主 Agent 框架。节点与边由 DSL 静态定义；但 `agent` 节点内部确实是 8–32 步（可配置）的模型自主选工具循环。流程拓扑由工作流设计者编排，模型不能增删 DAG 节点。副作用语义按外部系统能力分谱系，不笼统承诺 at-least-once 或恰好一次（见 [已知限制](docs/known-limitations.md) 与 [副作用语义与恢复取舍](docs/02-design/side-effect-semantics.md)）。MCP 支持 tools / resources / prompts 三层能力与 sampling 反向调用（默认关、硬上限兜底）。

![画布](docs/images/canvas.png)

> 截图说明：截图对应 2026-12-22 的当前界面版本（蓝图主题，示例工作流「客户工单分诊」），运行环境为本地演示栈。

## 架构

```mermaid
flowchart LR
    FE[Vue3 + Vue Flow 前端] --> GW[agent-gateway :8080<br/>认证·限流·KillSwitch·超时降级]
    GW --> WF[workflow-service :8084<br/>工作流/版本/执行索引/投影/SSE]
    GW --> AUD[audit-service :8086<br/>MQ 消费 + 审计查询]
    GW --> CONN[connector-service :8085<br/>连接器/凭据加密/出网沙箱]
    WF -->|/engine/** 唯一入口| GW
    GW -->|X-Internal-Token| ENG[engine-api :8000<br/>DSL 编译·拓扑调度·事件溯源·重放]
    ENG -->|/internal/connectors 工具调用| GW
    ENG --> PG[(PostgreSQL event_log<br/>append-only)]
    ENG --> RD[(Redis 租约/预算/事件频道)]
    WF --> MY[(MySQL 业务库<br/>含 audit_outbox)]
    AUD --> MY
    WF -->|relay af-audit-event| MQ[[RocketMQ]]
    MQ -->|审计落库| AUD
    RD -->|pub/sub 事件流| WF
```

- **审计投递路径**：事件与业务写同库同事务落 `audit_outbox`，由 workflow-service 的 relay 投递。本地 `scripts/start-dev.*` 与 `ops/docker-compose.app.yml` 默认开启 RocketMQ（`AF_MQ_ENABLED=true`），relay 发到 `af-audit-event` 由 audit-service 消费落库；脱离启动脚本按服务默认配置单独运行（`AF_MQ_ENABLED=false`），或 MQ 连续失败达到 `AF_AUDIT_DEGRADE_AFTER_ATTEMPTS` 后，relay 改为直写 `audit_event`。两条路径都经过 outbox；连续失败达到 `AF_AUDIT_DEAD_AFTER_ATTEMPTS` 或载荷无法解析时进入 `DEAD` 隔离区，可由管理端列出并重放（见[已知限制](docs/known-limitations.md)第 1 条）。
- **事件即唯一真相**：MySQL 的 execution / node_execution 只是 PG 事件流的查询投影（Projector 轮询 + 游标）。
- **幂等与恢复**：`operationId = executionId/nodeKey`、`fingerprint = sha256(canonical_json(connector, tool, params))` 构成稳定幂等键，与 attempt 无关；`callId` 仅为 attempt 级**诊断标识**，不再作为去重键。外部调用前先落 `SideEffectIntended`（意图先行），结果以 PG 事件账本为真相折叠；恢复决策 `REUSE_RESULT / SAFE_REPLAY / QUERY_FIRST / HALT`，`UNKNOWN` 不会盲目重放。工具按 `IDEMPOTENT / KEY_BASED / QUERYABLE / NONE` 声明能力：天然幂等或支持幂等键的在限定范围内效果只发生一次，支持查询的可对账收敛误判窗口，两者都不支持的在结果未知时**诚实保留未知、转人工**。幂等键按租户 + 工作流隔离，同一幂等键换参数再次触发会返回 409 `WF-IDEMPOTENCY_CONFLICT-001`，不会回放旧执行。Redis 租约只做冲突降级，不做正确性保证（详见 [副作用语义与恢复取舍](docs/02-design/side-effect-semantics.md) 与已知限制）。
- **预算硬停止**：发出 Command 前 Redis 预占并把 maxTokens 钳到剩余额度；结算超支追扣；并发分支下为尽力钳制，不承诺数学恒定上界。

## 快速开始

前置：Docker Desktop（`docker info` 可用）；开发模式另需 JDK 17、Maven 3.9+、Node 22、Python 3.13。

> 生产配置守护默认启用（Java 与 Python 引擎语义一致：未声明环境时按生产处理）。
> 手工启动本地服务时请设置 `AF_ENV=dev`（单元测试可用 `test`）；下面的 start-dev 脚本与
> 开发 compose 已自动注入。显式 `AF_ENV=dev/local/test/development` 才会关闭守护，
> 而 `AF_PRODUCTION=true` 优先级高于 `AF_ENV`；生产模式会拒绝 dev 默认密钥、PG/Redis
> 连接串中的弱口令或默认地址，以及 Embedding/Rerank 的弱凭据。生产部署应使用 `prod`
> profile 并显式注入所有必填环境变量。

宿主机开发模式首次检出后，先准备 Maven、Python 虚拟环境和前端依赖（全容器模式不需要这些本机工具）：

```bash
python -m venv engine-api/.venv
engine-api/.venv/bin/python -m pip install -e "./engine-api[dev]"
cd frontend && npm ci && cd ..
mvn -version  # 确认 Maven 3.9+ 使用 JDK 17
```

Windows PowerShell 使用 `python -m venv engine-api/.venv`，随后执行
`.\engine-api\.venv\Scripts\python.exe -m pip install -e ".\engine-api[dev]"` 与
`cd frontend; npm ci; cd ..`。完整说明见 [CONTRIBUTING 环境章节](CONTRIBUTING.md#环境)。

```bash
# 全容器一条命令（中间件 + 5 服务 + 前端；镜像不在本地时自动从源码构建，无需本机 JDK/Maven）
AF_CONTAINERS=1 scripts/start-dev.sh
# 网关 http://127.0.0.1:8080 / 前端 http://127.0.0.1:8081

# 开发模式（宿主机进程，改代码热迭代）
scripts/start-dev.sh
```

Windows PowerShell 对应命令：

```powershell
.\scripts\start-dev.ps1 -Containers   # 全容器模式
.\scripts\start-dev.ps1               # 开发模式
```

生产部署在 `infra + app` 编排之上叠加 `ops/docker-compose.prod.yml`：必填凭据/端点必须由
环境显式传入（缺一即配置校验失败），应用镜像版本通过 `AF_IMAGE_TAG` 固定，Cookie 默认
Secure，各服务带资源上限与日志轮转。必填变量清单见 `ops/env/prod.env.example`。

> 演示账号口令：`scripts/start-dev.sh` 未显式设置 `AF_DEMO_PASSWORD` 时生成随机口令并在
> 启动结束打印（admin@agentflow.dev 等）；`scripts/start-dev.ps1`（Windows）默认固定为
> `agentflow123`，可用 `AF_DEMO_PASSWORD` 覆盖；两者在未显式设置口令且宿主机缺少
> Python/bcrypt 时回退静态种子默认口令 `agentflow123` 并提示。直接注入静态 seed-demo.sql 的本地演示仍是
> `agentflow123`。跑 e2e 需携带 `AF_INTERNAL_TOKEN`（conftest 不再内置默认令牌）；若
> `start-dev.sh` 生成了随机口令，还需导出同一 `AF_DEMO_PASSWORD`（未设置时 conftest 默认用
> `agentflow123`）。登录页只显示演示账号名（不再回显口令），现场口令以启动输出、管理员
> 告知或自行输入为准。
>
> **获取账号**：除上述演示账号外，新用户使用**邀请码注册**——平台管理员或目标空间的
> OWNER/ADMIN 在「管理 → 邀请码」生成邀请码（指定目标空间、角色、可用次数与有效期），
> 新用户在登录页点「使用邀请码注册」填写邮箱、密码、显示名与邀请码，成功后自动加入目标
> 空间并获得指定角色。邀请码只在生成时返回一次明文，库中仅保存 SHA-256 摘要。
> 可用 `AF_INVITE_REGISTRATION_ENABLED=false` 关闭注册入口。

真实模型：注入 `AF_LLM_BASE_URL` / `AF_LLM_API_KEY` / `AF_LLM_MODEL`（OpenAI 兼容端点），
或在「连接器」页建模型连接后在画布点「模型」接入；未配置时 LLM 节点明确报
`LLM-NOT_CONFIGURED-001`，不静默回落到示例文本。

## 核心能力

| 能力 | 说明 |
|---|---|
| 画布编排 | Vue Flow，13 类节点（点击添加或拖拽落位）、分支连线与连线端点重接、撤销/重做、Shift 框选 / Ctrl 多选与批量删除、多节点复制粘贴（含节点间连线）、小地图与大图视口裁剪、子图 4 层下钻、DSL 双向同步、节点引用选择器、结构化并行分支与 Agent 工具编辑、模板与自动布局、草稿并发保存冲突检测（`If-Match`，冲突时可重新加载服务端版本或另存为新工作流） |
| 画布校验与引导 | 校验问题列表（点击定位并选中节点/连线）、节点卡片错误标记、运行前阻塞问题拦截、提示词疑似密钥警告、首次进入画布的三步引导、窄屏只读预览；只读成员界面禁用编辑/发布/运行等操作（服务端仍为最终判据） |
| 失败恢复与调试辅助 | 执行失败后「重试」（沿用相同版本/入参与策略）与「从失败的节点开始调试」；单节点试跑对起点/收口/循环/并行/审批/子图内/上游含上述结构的节点禁用并说明原因 |
| 账户与数据治理 | 用户菜单「账户」支持导出我的数据（JSON）与二次确认注销账号（409 显示唯一平台管理员/唯一空间管理员/资源无管理员接收等具体原因）；管理端支持编辑租户月度调用/token 限额、查看并处置外部调用记录（进行中/结果未知可标记结果未知或删除）、查看并重试知识库向量清理任务、手动触发保留期归档 |
| 实时连接保护 | 每个用户 SSE 实时连接数有上限（`AF_SSE_MAX_CONNECTIONS_PER_USER`，默认 5）；超限返回 429 时界面明确提示并停止自动重连，可手动重新连接；心跳间隔默认 1s（`AF_SSE_HEARTBEAT_INTERVAL_MS`），断开后 1–2 秒内释放名额 |
| 执行引擎 | 拓扑调度、并行上限、重试、超时、取消、checkpoint、崩溃恢复重放 |
| 版本治理 | 草稿 / 发布冻结（不可变 + checksum）/ 回滚 / 灰度分桶 |
| 人工审批 | human_gate 挂起 / 恢复 / 超时裁决（挂起等待时间不计入执行 deadline）；审批人 ROLE / USERS / 受限表达式 |
| 触发器 | Webhook（HMAC + 幂等键 + 限流）与定时（5/6 段 cron 支持秒级，补跑策略有界补偿） |
| 连接器 | AES-256-GCM 凭据、OAuth2、出网沙箱、MCP tools/resources/prompts/sampling |
| 知识库与检索 | 建库 / 导入（纯文本 JSON 提交、`.txt`/`.md` 读取、PDF/Office 上传解析）/ 切片；lexical BM25 / vector pgvector / hybrid RRF 三模式 + 可选 rerank 精排（`AF_RERANK_*`，见已知限制 9） |
| 成本中心 | 预算账本投影、月度额度（调用数按完成的节点计，MCP sampling 不另计次）、按工作流 / 按天 / 按模型分解、试跑份额 |
| 评测 | 数据集 / 用例 / 四种断言 / A/B 双版本对比；nightly 真模型冒烟 + LLM judge |
| 可观测 | SSE 实时节点状态（断线按 `afterSeq` 补发并退避重连）、OTel + LangFuse（可选）、Prometheus 指标（引擎 `/internal/metrics` + 各 Java 服务 `/actuator/prometheus`）、审计只追加 |

## 真实模型评测

`eval-nightly` 每日以真实 OpenAI 兼容端点跑 LLM 节点冒烟并由 LLM judge 打分（均分 ≥ 0.8 门禁）。
2026-12-17 本机实测（DashScope `qwen-plus`）：`--live` 11 用例中确定性判分子集 7/8 = 0.875
（gate 0.85 通过），judge 子集 3/3（均分 0.9667），token 1289；50 题 agent 工具选择基准
选择 / 参数 / 成功率均 96.0%，平均 1.9 步、1233 tokens，延迟 P50 2534 ms / P95 4560 ms
（详见 [docs/perf.md](docs/perf.md)）。离线侧另有确定性回归 harness 与 OpenAPI 契约漂移门禁。
检索默认词法 BM25；配置 `AF_EMBEDDING_*` 后启用 pgvector 语义与 RRF 混合（懒索引、租户/模型谓词隔离）。

## 技术栈

Vue 3 + Vue Flow + TypeScript / Spring Boot 3.5 多模块（gateway / workflow / connector / audit）/
FastAPI 事件溯源引擎 / PostgreSQL event_log / MySQL 投影 / Redis 租约与预算 / RocketMQ 审计事件投递 /
MCP Streamable HTTP / OpenTelemetry + Prometheus + LangFuse（可选）/ Docker 多阶段 + GHCR /
GitHub Actions 全链路门禁。

## 已知限制

17 条能力边界与有意取舍的逐条说明见 [docs/known-limitations.md](docs/known-limitations.md)。
阅读功能矩阵前请先读它。

## 文档

- [产品与界面完整指南](docs/product-guide.md)（功能矩阵、画布交互、模型清单、用量页）
- [文档索引](docs/README.md)（分册导航与路径约定）
- [架构设计](docs/architecture.md)（一页总览、关键链路与设计原则）
- [OpenAPI 契约基线](docs/openapi/)
- [贡献指南](CONTRIBUTING.md) / [安全策略](SECURITY.md) / [变更日志](CHANGELOG.md)

## 本地一键验证

```powershell
cd engine-api
.venv\Scripts\python.exe -m pytest tests\unit -q --no-cov   # 预期：477 passed
cd ..
mvn -q -pl workflow-service -am -DskipTests compile
mvn -q -pl workflow-service -am -Dtest=EventProjectorTraceTest -Dsurefire.failIfNoSpecifiedTests=false test
```

记录时间、环境与未执行项见 [VERIFY.md](VERIFY.md)。

## 生产部署、备份与恢复

- **生产编排**：在 `ops/docker-compose.infra.yml` + `ops/docker-compose.app.yml` 之上叠加 [`ops/docker-compose.prod.yml`](ops/docker-compose.prod.yml)。所有必填变量没有默认值，缺失或为空时 `docker compose config/up` 直接失败；完整变量清单与说明见 [`ops/env/prod.env.example`](ops/env/prod.env.example)。应用镜像版本由 `AF_IMAGE_TAG` 固定（写不可变版本 tag 或 `版本@sha256:<digest>`），长期运行服务自动重启并带 CPU/内存上限与日志轮转，安全 Cookie 默认 `AF_COOKIE_SECURE=true`。

  ```bash
  cp ops/env/prod.env.example ops/env/prod.env   # 填入真实值，文件已 gitignore
  docker compose --env-file ops/env/prod.env \
    -f ops/docker-compose.infra.yml -f ops/docker-compose.app.yml \
    -f ops/docker-compose.prod.yml up -d
  ```

- **前端安全响应头与字体**：`frontend/nginx.conf` 统一设置 `Content-Security-Policy`（脚本仅同源，字体仅同源）、`X-Content-Type-Options: nosniff`、`Referrer-Policy`、`X-Frame-Options: DENY`、`Permissions-Policy` 与 `Cross-Origin-Opener-Policy`；字体文件随前端自托管在 `frontend/public/fonts/`（拉丁字符子集，`src/design/fonts.css`），不再请求 Google Fonts 等外部字体服务；中文回落到系统字体。
- **备份与恢复**：需要持久化备份的是 **MySQL 业务库**（工作流、版本、执行投影、连接器/凭据密文、知识库、触发器等）、**PostgreSQL 事件库**（事件日志与执行快照，唯一真相），以及部署环境里的密钥（尤其是 `AF_CRED_MASTER_KEY`，丢失后已保存的连接器凭据无法解密）。Redis 只保存租约、预算与缓存，丢失后可重建；RocketMQ 的审计投递有 outbox/降级直写兜底。仓库现提供可直接执行的逻辑备份 / 恢复脚本与计划任务示例：[`ops/backup/`](ops/backup/)（`mysql-backup.sh` / `mysql-restore.sh` / `postgres-backup.sh` / `postgres-restore.sh`、cron 与 systemd timer 示例），完整说明、变量清单、演练步骤与诚实边界见 [`docs/03-operations/backup-restore.md`](docs/03-operations/backup-restore.md)。备份文件需放到受控磁盘或对象存储并自行配置加密与异地保留（脚本不会上传外部存储）；版本回滚步骤见 [`ops/rollback-runbook.md`](ops/rollback-runbook.md)。
- **监控告警、升级与数据保留**：Prometheus / Alertmanager 最小部署、基于真实指标的规则及覆盖边界见 [`ops/monitoring/README.md`](ops/monitoring/README.md)；启动监控栈使用 `docker compose -f ops/monitoring/docker-compose.monitoring.yml up -d`。存量库升级与 Flyway checksum 校验步骤见 [`docs/03-operations/upgrade.md`](docs/03-operations/upgrade.md)。执行 / 节点索引归档、审计保留期、环境变量与管理端手动触发说明见 [`docs/03-operations/retention.md`](docs/03-operations/retention.md)。

## 常见问题（FAQ）

- **第一次启动 / 账号从哪里来？** 本地全容器启动用 `AF_CONTAINERS=1 scripts/start-dev.sh`（Windows 用 `.\scripts\start-dev.ps1 -Containers`），打开 `http://127.0.0.1:8081`；`scripts/start-dev.sh` 未显式设置 `AF_DEMO_PASSWORD` 时会生成随机演示口令并打印在启动输出中，`scripts/start-dev.ps1` 默认固定为 `agentflow123`（均可用 `AF_DEMO_PASSWORD` 覆盖；未显式设置口令且缺少 Python/bcrypt 时回退静态种子口令 `agentflow123`；直接导入 `seed-demo.sql` 的静态演示口令也是 `agentflow123`）。新用户需要在登录页点「使用邀请码注册」，邀请码由平台管理员或目标空间的 OWNER/ADMIN 在「管理 → 邀请码」生成；口令丢失请找管理员重新生成邀请码注册新账号。首次进入空白画布会看到三步引导，可一键打开可直接运行的示例模板。
- **运行报 `LLM-NOT-CONFIGURED-001`？** 引擎进程没有配置 `AF_LLM_BASE_URL` / `AF_LLM_API_KEY` / `AF_LLM_MODEL`，且节点没有选择模型连接。两种解决方式：启动前注入这三个环境变量，或在「连接器」页新建「模型接入（OpenAI 兼容）」并在画布点节点上的「模型」接入；Agent 节点在配置抽屉里同样可以选择「模型来源」。
- **前后端不同源时跨域失败？** 默认推荐同源部署：前端容器 `nginx.conf` 把 `/api/` 反代到网关，Vite 开发服务也代理 `/api`，不需要跨域。若必须前后端分域，在网关配置 `AF_CORS_ALLOWED_ORIGINS`（逗号分隔前端来源，生产用 HTTPS 正式域名）并开启凭据；网关的 CORS 允许头已包含 `Authorization`、`Content-Type`、`X-Space-Id`、`If-Match`、`X-AF-Signature`、`X-AF-Timestamp`、`X-AF-Nonce`、`X-AF-Idempotency-Key` 与追踪头。注意分域部署时刷新 Cookie 的 `SameSite` 与 `Secure` 策略需要与域名匹配，通常仍建议通过同源反代访问。
- **Webhook 触发器返回 401/403 或提示需要签名？** 新建触发器默认 `requireSignature=true`：请求必须带 `X-AF-Signature: sha256=HMAC_SHA256(secret, timestamp + "." + nonce + "." + rawBody)`、`X-AF-Timestamp`（Unix 秒，偏差超过 300 秒拒绝）和 `X-AF-Nonce`（8–128 位 `[A-Za-z0-9._~-]`，验签通过后 600 秒内不可复用），可带 `X-AF-Idempotency-Key` 防止重复执行（同一触发器作用域幂等）。只有显式关闭「必须签名」的触发器或第一轮修复之前创建的存量触发器才允许无签名调用；一旦携带签名就会完整验签。列表对编辑（EDITOR）及以上成员返回完整入口令牌，只读成员只看到打码值；签名密钥只在创建/轮换时返回一次明文。触发执行的是**已发布版本**，未发布会返回 409。
- **点「运行」被拦住 / 校验问题列表是什么？** 运行前会在本地校验是否存在阻塞问题（例如条件/审批节点缺少分支出边、llm 节点没有模型、引用未声明变量、存在环等），有阻塞问题时运行弹窗会列出问题并禁用「触发执行」。顶部「N 处校验问题」可以点开完整列表，点击任意一条会进入对应子图层并选中节点或连线；节点卡片上也会显示错误标记。
- **为什么「试跑」按钮是灰的？** 单节点试跑会把目标节点和它的上游裁成小图执行；起点和收口节点没有可裁剪的上游/结果，循环节点、并行节点、人工审批节点、子图内的节点，以及上游包含这些结构的节点无法保持原有语义，因此按钮被禁用并在提示里说明原因，请改用「运行」跑完整流程。普通节点试跑会真实调用模型/检索/连接器并计入用量，同时受月度预算校验和每用户试跑限流（`AF_PREVIEW_RATE_LIMIT_PER_MINUTE`，默认 20 次/分钟）约束。
- **画布在窗口变窄后为什么不能编辑？** 画布编辑器面向桌面端；窗口宽度小于 900px 时自动切换为只读预览，避免面板挤压错位，编辑、试跑、运行与发布请在更宽的屏幕上操作。
- **截图是什么时间的界面？** 文档中的截图于 2026-12-22 在本地演示栈按当前界面版本（蓝图主题）重新采集；功能以当前代码与本文档文字说明为准。

## 许可证

[MIT](LICENSE)
