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

- **画布即 DSL**：Vue 3 画布拖拽 12 类节点（LLM / 工具 / 检索 / 条件 / 循环 / 人工审批 / 子工作流等），画布与 DSL 双向同步；后端做编译、环检测、变量引用与孤儿节点校验。
- **事件溯源执行**：PG append-only 事件流是唯一真相，MySQL 的 execution / node_execution 只是查询投影；崩溃恢复重放、checkpoint、租约与重试、human_gate 挂起/裁决都由事件折叠出状态。
- **副作用治理**：`operationId = executionId/nodeKey`（agent 节点的工具调用再追加 step 与调用序号）+ `fingerprint = sha256(connector, tool, params)` 组成幂等键；外部调用前先落 `SideEffectIntended`，结果未知时按工具能力谱系选择复用 / 安全重放 / 先查后做 / 转人工，不盲目重放。
- **租户与数据边界**：会话记忆的 `session_key` 带 `spaceId`，LLM 语义缓存按 `spaceId + model` 命名空间隔离；检索片段在拼入提示词时包进 `<untrusted source="…">` 并转义，工具返回值仅在 agent 节点回灌模型时做同样包裹（普通 tool 节点的结构化输出不额外包标签）；工具参数在调用前按 `parametersSchema` 做 jsonschema 校验。
- **成本与观测**：发出 Command 前在 Redis 预占 token 并钳制剩余额度、结算追扣；JSON 结构化日志带 `traceId`，慢请求与失败请求单行可查。

## 数字（2026-12-17 本机实测，机器与方法见 [docs/perf.md](docs/perf.md)）

| 指标 | 数值 | 口径 |
|---|---|---|
| Python 单测 / 覆盖率 | 441 passed；覆盖率 81.12%（行 + 分支） | 离线单测，`--cov-fail-under=75`；CI 另有分模块分支覆盖门禁（整体 73%，各模块 61%–88%） |
| Java 单测 / 行覆盖率 | 429 passed；行覆盖 59.53% | `mvn -o test` 五模块；门禁 0.35–0.70（gateway 0.70 / connector 0.60 / workflow 0.55 / common 0.42 / audit 0.35） |
| 离线评测基线 | 10 个工作流语义场景与基线一致 | `python -m app.eval --check-baseline`，无网络无密钥 |
| 热路径组件耗时（中位数） | DSL 校验 0.17 ms · 20 块上下文拼装 0.14 ms · RRF 融合 0.05 ms · JSON 日志 0.005 ms | 各 300 次采样，`engine-api/benchmarks/bench_core_ops.py` |

> **这个项目不是什么**：不是让模型动态规划整张 DAG 的通用自主 Agent 框架。节点与边由 DSL 静态定义；但 `agent` 节点内部确实是 8–32 步（可配置）的模型自主选工具循环。流程拓扑由工作流设计者编排，模型不能增删 DAG 节点。副作用语义按外部系统能力分谱系，不笼统承诺 at-least-once 或恰好一次（见 [已知限制](docs/known-limitations.md) 与 [副作用语义与恢复取舍](docs/02-design/side-effect-semantics.md)）。MCP 支持 tools / resources / prompts 三层能力与 sampling 反向调用（默认关、硬上限兜底）。

![画布](docs/images/canvas.png)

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

- **审计投递默认路径**：默认是 workflow-service 的 outbox 直写，RocketMQ relay 需显式开启；上图的 MQ 链路是开启后的部署形态，不是本地零配置启动的默认依赖。
- **事件即唯一真相**：MySQL 的 execution / node_execution 只是 PG 事件流的查询投影（Projector 轮询 + 游标）。
- **幂等与恢复**：`operationId = executionId/nodeKey`、`fingerprint = sha256(canonical_json(connector, tool, params))` 构成稳定幂等键，与 attempt 无关；`callId` 仅为 attempt 级**诊断标识**，不再作为去重键。外部调用前先落 `SideEffectIntended`（意图先行），结果以 PG 事件账本为真相折叠；恢复决策 `REUSE_RESULT / SAFE_REPLAY / QUERY_FIRST / HALT`，`UNKNOWN` 不会盲目重放。工具按 `IDEMPOTENT / KEY_BASED / QUERYABLE / NONE` 声明能力：天然幂等或支持幂等键的在限定范围内效果只发生一次，支持查询的可对账收敛误判窗口，两者都不支持的在结果未知时**诚实保留未知、转人工**。Redis 租约只做冲突降级，不做正确性保证（详见 [副作用语义与恢复取舍](docs/02-design/side-effect-semantics.md) 与已知限制）。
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

> 演示账号口令不再固定：start-dev 未显式设置 `AF_DEMO_PASSWORD` 时生成随机口令，
> 启动结束打印（admin@agentflow.dev 等；宿主机缺 Python/bcrypt 的全容器模式回退
> 静态种子默认口令并提示）。跑 e2e 时需携带同一 `AF_DEMO_PASSWORD`
> 与 `AF_INTERNAL_TOKEN`（conftest 不再内置默认凭据）。直接注入静态 seed-demo.sql
> 的本地演示仍是 agentflow123。登录页只显示演示账号名（不再回显口令），
> 现场口令以启动输出、管理员告知或自行输入为准。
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
| 画布编排 | Vue Flow，12 类节点、分支连线、子图 4 层下钻、DSL 双向同步、模板与自动布局 |
| 执行引擎 | 拓扑调度、并行上限、重试、超时、取消、checkpoint、崩溃恢复重放 |
| 版本治理 | 草稿 / 发布冻结（不可变 + checksum）/ 回滚 / 灰度分桶 |
| 人工审批 | human_gate 挂起 / 恢复 / 超时裁决；审批人 ROLE / USERS / 受限表达式 |
| 触发器 | Webhook（HMAC + 幂等键 + 限流）与定时（5/6 段 cron 支持秒级，补跑策略有界补偿） |
| 连接器 | AES-256-GCM 凭据、OAuth2、出网沙箱、MCP tools/resources/prompts/sampling |
| 知识库与检索 | 建库 / 导入（纯文本 JSON + PDF/Office 上传解析）/ 切片；lexical BM25 / vector pgvector / hybrid RRF 三模式 + 可选 rerank 精排（`AF_RERANK_*`，见已知限制 9） |
| 成本中心 | 预算账本投影、月度额度、按工作流 / 按天 / 按模型分解、试跑份额 |
| 评测 | 数据集 / 用例 / 四种断言 / A/B 双版本对比；nightly 真模型冒烟 + LLM judge |
| 可观测 | SSE 实时节点状态、OTel + LangFuse（可选）、Prometheus 指标（引擎 + 各 Java 服务 `/actuator/prometheus`）、审计只追加 |

## 真实模型评测

`eval-nightly` 每日以真实 OpenAI 兼容端点跑 LLM 节点冒烟并由 LLM judge 打分（均分 ≥ 0.8 门禁）。
2026-12-17 本机实测（DashScope `qwen-plus`）：`--live` 11 用例中确定性判分子集 7/8 = 0.875
（gate 0.85 通过），judge 子集 3/3（均分 0.9667），token 1289；50 题 agent 工具选择基准
选择 / 参数 / 成功率均 96.0%，平均 1.9 步、1233 tokens，延迟 P50 2534 ms / P95 4560 ms
（详见 [docs/perf.md](docs/perf.md)）。离线侧另有确定性回归 harness 与 OpenAPI 契约漂移门禁。
检索默认词法 BM25；配置 `AF_EMBEDDING_*` 后启用 pgvector 语义与 RRF 混合（懒索引、租户/模型谓词隔离）。

## 技术栈

Vue 3 + Vue Flow + TypeScript / Spring Boot 3.5 多模块（gateway / workflow / connector / audit）/
FastAPI 事件溯源引擎 / PostgreSQL event_log / MySQL 投影 / Redis 租约与预算 / RocketMQ 审计与裁决 /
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

## 许可证

[MIT](LICENSE)
