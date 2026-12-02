# Product

<!-- impeccable:product-schema 1 -->

## Platform

web

## Users

- **产品内目标用户**：编排 LLM Agent 工作流的开发者 / 技术运营。画布、连接器、预算、审批、评测等界面按技术角色的任务流设计（Operate 场景为主）。
- **仓库真实读者**：AI 智能体应用开发岗的面试官。作者为大三学生，本仓库是三仓库面试作品集之一（AgentFlow / DocQA / AgentWorkbench，构成 Vue→React、Java→Python、工作流→单智能体→多智能体的能力曲线）。
- 双重定位由用户于 2026-11-30 确认：产品按真实技术用户设计，同时仓库与界面必须经得起面试官审视。

## Product Purpose

可视化 Agent 工作流编排平台：Vue3 画布拖拽编排 DAG（LLM / 工具 / 检索 / 条件 / 循环 / 人工审批），事件溯源执行引擎（崩溃可恢复、副作用按 callId 幂等），全链路治理（租户隔离、预算硬停止、PII 双层脱敏、审计只追加）。

成功 = 面试中可逐层辩护的工程深度展示 + 完整、无毛坯感的产品体验；不是真实商用部署。

## Positioning

机制性主张（邻近 demo 无法真实复制的部分）：

- **事件即唯一真相**：PostgreSQL append-only event_log 是唯一事实源，MySQL execution / node_execution 只是查询投影（Projector 轮询 + 游标）。
- **确定性幂等与崩溃恢复**：`callId = executionId/nodeKey/attempt`；Command 与结果成对落事件；Redis 租约冲突降级；崩溃后重放恢复。
- **预算硬停止**：发 Command 前 Redis 预占并把 maxTokens 钳到剩余额度，结算超支追扣。
- **MCP 三层能力**：tools / resources / prompts + sampling 反向调用（默认关、硬上限兜底）。

## Operating Context

- 本地运行：Docker Desktop 全容器一条命令（`scripts/start-dev.sh` / `start-dev.ps1 -Containers`）或宿主机开发模式；网关 :8080、前端 :8081。开发前置 JDK 17 / Node 22 / Python 3.13。
- 真实模型：注入 `AF_LLM_BASE_URL` / `AF_LLM_API_KEY` / `AF_LLM_MODEL`（OpenAI 兼容端点），或在连接器页建模型连接；未配置时 LLM 节点明确报 `LLM-NOT_CONFIGURED-001`，不静默回落示例文本。
- 检索默认词法 BM25（中文单字 + 二元组）；语义向量 / hybrid RRF / rerank 需显式配置 `AF_EMBEDDING_*` / `AF_RERANK_*`。
- 公开仓库 `ybw0405-study/AgentFlow`，MIT 许可。文档、注释、报告一律中文；代码标识符英文。
- 真实用户 / 真实部署演练由用户自行进行，不属于 agent 工作范围。

## Capabilities and Constraints

- 前端 14 个视图：登录、工作流列表、画布编辑器、版本、执行列表 / 详情、审批、连接器、知识库、触发器、评测、用量、管理、404。
- 能力面（详见 README 功能矩阵）：画布编排（12 类节点、子图 4 层下钻、DSL 双向同步、模板与自动布局）、执行引擎（拓扑调度 / 重试 / 超时 / 取消 / checkpoint）、版本治理（发布冻结 + checksum / 回滚 / 灰度分桶）、人工审批、Webhook 与 cron 触发器、连接器（AES-256-GCM 凭据 / OAuth2 / 出网沙箱）、知识库与三模式检索、成本中心、评测（A/B 对比 + LLM judge）、可观测（SSE / OTel / Prometheus / 审计只追加）。
- **已知限制 15 条**（`docs/known-limitations.md`）是能力边界的权威声明，读功能矩阵前必读。未来任何对外表述不得超出它：检索默认非语义；预算并发钳制为尽力而为、不承诺数学恒定上界；外部副作用整体 at-least-once。
- 公开仓库卫生是用户验收门槛的一部分：无 AI 生成痕迹、无内部代号 / 个人用户名泄漏到公开文件；GitHub 治理（分支保护、CI 门禁、契约漂移检查）需保持企业级标准。

## Brand Commitments

- 名称：**AgentFlow**。
- 视觉体系（2026-11-30 用户经 impeccable 方向轮选定，绑定约束）：**「模块即章节 / Acetate Tab Manual」**——奶油底 `#F7F3E8`；模块全饱和色卡：铬黄 `#F5C400` 工作流 / 氧化橙 `#E8622C` 执行 / 群青 `#2456C4` 治理审批 / 青 `#0E8F8B` 连接器 / 紫 `#7A4FBF` 评测 / 赭 `#9C5A3C` 用量；墨 `#1A1A1A`。奶白醋酸页（内容浮于模块分隔卡之上）+ 打孔选中标记 + 硬 1px 投影 + 右侧阶梯标签轨；子图下钻=页层(ply)。字体：Roboto Condensed 浓缩标题 / Source Serif 4 衬线正文 / JetBrains Mono 数据。动效=90ms `steps(2)` 两帧铰接，全局无缓动。**无绿**（旧「瑞士精密仪器」世界及其禁绿令已于本次替换解除；新世界本身避绿）。
- 色值唯一来源：`frontend/src/design/tokens.css`；其余文件只引用变量。
- 用户的全局「暗物质」UI 哲学**不适用本仓库**（约束 AgentWorkbench 等其他仓库）；本仓库以上述 Acetate Tab Manual 体系为准。
- 旧世界「瑞士精密仪器」（暖纸底 + 克莱因蓝 + 发丝线网格）作为反参照保留于 git 历史，不再沿用。

## Evidence on Hand

- 真实界面截图：`docs/images/`（canvas.png、execution.png、approvals.png、model-connect.png、model-connect-error.png、model-picker.png）。
- 真实模型评测：eval-nightly 2026-11-24 以 `deepseek-chat` 跑 3 用例均分 1.0，门禁通过（GitHub Actions run 的 `eval-live-report` artifact）。
- CI 徽章：java-ci / python-ci / frontend-ci / contract-drift / e2e / eval-nightly。
- OpenAPI 契约基线：`docs/openapi/`；产品指南 `docs/product-guide.md`；架构文档 `docs/architecture.md`。
- **缺失、不得虚构**：真实客户、生产部署案例、用户量、性能基准、 testimonials、商业定价。

## Product Principles

1. **诚实的能力边界**：对外表述永不超出 known-limitations；宁可明确报错，不静默回落造假象。
2. **可辩护的机制深度**：面试能逐层追问的机制解释（事件溯源、幂等、预算）优先于功能堆叠。
3. **双重读者一致**：产品按技术运营的真实任务设计，仓库同时经得起面试官对代码、git、GitHub 卫生的审视。
4. **完整度优先**：项目要有企业级完成感（不要毛坯），但深度与可辩护性优先于企业广度。
