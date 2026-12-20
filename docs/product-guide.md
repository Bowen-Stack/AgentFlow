# AgentFlow · 可视化 Agent 工作流编排平台

[![java-ci](https://github.com/Bowen-Stack/AgentFlow/actions/workflows/java-ci.yml/badge.svg)](https://github.com/Bowen-Stack/AgentFlow/actions/workflows/java-ci.yml)
[![python-ci](https://github.com/Bowen-Stack/AgentFlow/actions/workflows/python-ci.yml/badge.svg)](https://github.com/Bowen-Stack/AgentFlow/actions/workflows/python-ci.yml)
[![frontend-ci](https://github.com/Bowen-Stack/AgentFlow/actions/workflows/frontend-ci.yml/badge.svg)](https://github.com/Bowen-Stack/AgentFlow/actions/workflows/frontend-ci.yml)
[![contract-drift](https://github.com/Bowen-Stack/AgentFlow/actions/workflows/contract-drift.yml/badge.svg)](https://github.com/Bowen-Stack/AgentFlow/actions/workflows/contract-drift.yml)
[![e2e](https://github.com/Bowen-Stack/AgentFlow/actions/workflows/e2e.yml/badge.svg)](https://github.com/Bowen-Stack/AgentFlow/actions/workflows/e2e.yml)
[![release](https://img.shields.io/github/v/release/Bowen-Stack/AgentFlow)](https://github.com/Bowen-Stack/AgentFlow/releases)
[![license](https://img.shields.io/badge/license-MIT-green.svg)](LICENSE)

可视化 Agent 工作流编排：画布编排 DAG（13 类节点：LLM / 工具 / MCP / 检索 / Agent / 条件 / 变换 / 循环 / 并行 / 人工审批 / 子工作流 / 起点 / 收口；支持点击添加或拖到画布指定位置），事件溯源执行引擎（崩溃可恢复、按稳定键 `(operationId, fingerprint)` 去重并按能力谱系处理未知结果的外部副作用），全链路治理（租户隔离、预算硬停止、PII 双层脱敏、审计只追加）。定位是**持久执行的工作流引擎**：DAG 拓扑由人静态编排，模型不能动态规划节点；`agent` 节点内部则支持有步数上限的模型自主选工具循环。

> ## ⚠️ 关于「检索」节点的真实状态（必读）
>
> LLM 节点走**真实模型**（OpenAI 兼容 `/chat/completions`，需注入 `AF_LLM_BASE_URL` + `AF_LLM_API_KEY`），
> 但画布上的 **`retrieval`（检索）节点默认是本地词法 BM25（中文单字 + 二元组），不是语义向量召回**：
> 语义向量与 rerank 需显式配置（`AF_EMBEDDING_*` / `AF_RERANK_*`），且无增量索引重建（详见 [known-limitations.md](known-limitations.md) 第 9 条）。
>
> 也就是说，**「检索」的画布能力与「智能检索」的用户预期之间存在差距**——它匹配的是字面/词组重合，
> 而非语义相似。请勿把「功能矩阵里检索已实现」误读为「已具备向量语义检索能力」。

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

- **事件即唯一真相**：MySQL 的 execution/node_execution 只是 PG 事件流的查询投影（Projector 轮询 + 游标）。
- **幂等与恢复**：稳定幂等键为 `(operationId, fingerprint)`，与 attempt 无关；`callId` 仅为 attempt 级诊断标识，不再用于去重。外部调用前先落 `SideEffectIntended`，结果以 PG 事件账本折叠；恢复按 `REUSE_RESULT / SAFE_REPLAY / QUERY_FIRST / HALT` 决策，`UNKNOWN` 不盲目重放。工具按 `IDEMPOTENT / KEY_BASED / QUERYABLE / NONE` 声明能力。provider 的短期结果缓存与 connector-service 的持久化幂等表（`(operation_id, fingerprint)` 唯一约束）都只是加速/去重路径，不是正确性唯一来源；`aggregate_version` 乐观并发兜底，Redis 租约只做冲突降级。副作用语义按能力谱系表述（见 [known-limitations.md](known-limitations.md) 与 [副作用语义与恢复取舍](02-design/side-effect-semantics.md)），不笼统说 at-least-once 或恰好一次。
- **预算硬停止**：发出 Command 前 Redis 预占并把 maxTokens 钳到剩余额度；结算时**超支追扣**、中文提示词按字符加权估算，避免账本被静默低估。并发分支与上游 usage 延迟下属于尽力钳制，不承诺数学意义上的恒定上界。

## 功能矩阵

> 第二列混用了规划期优先级（P0/P1/P2/P3）与验收状态「已实现」，为避免误读特此说明：**本表所有条目当前均已落地**，P0~P3 是当初的排期优先级、不是完成度。其中「灰度发布、故障注入测试套件」有 `e2e/test_canary_release.py` 用例，但尚未做生产灰度演练。

| 能力 | 优先级 / 状态 |
|---|---|
| 工作流 CRUD / 草稿 / 版本冻结（不可变+checksum）/ 发布 / 回滚 | P0 |
| 画布编辑器（Vue Flow，13 类节点、点击添加 / 拖拽落位、分支连线与端点重接、撤销/重做、多选复制粘贴、小地图与视口裁剪、子画布下钻、DSL 双向、自动保存、可点击定位的校验问题列表） | P0 |
| 执行引擎（拓扑调度、并行上限、重试、超时、取消、checkpoint） | P0 |
| 事件溯源 + 崩溃恢复（execution_spec 自足 + 启动/周期扫描） | P0 提前实现 |
| SSE 实时节点状态 + 事件追平 | P0 |
| JWT + refresh 轮换 + 租户隔离（跨租户 404）+ RBAC | P0 |
| 健康检查（各服务 `/health`，依赖不可用返回 503） | P0 |
| 预算钳制 / 硬停止、PII 双层脱敏（pii-v2 双端同规则） | P0 |
| 审计只追加（触发器 + 最小授权 + outbox/relay，不可达时降级直写） | P0 |
| 真实模型调用（进程级 OpenAI 兼容端点 / 连接器注入凭据），密钥不落库不进日志 | P0 |
| 单节点试跑：目标节点 + 全部上游真实跑一遍，不落执行记录；循环 / 并行 / 审批 / 子图内 / 上游含这些结构的节点禁用入口并说明原因 | 已实现 |
| 失败恢复：失败执行可「重试」（沿用相同版本 / 入参 / 策略）与「从失败的节点开始调试」（回画布定位节点并打开试跑） | 已实现 |
| 账户与数据治理：账户设置导出我的数据 / 注销账号（二次确认、409 具体原因）；管理端租户月度限额编辑、外部调用记录处置（标记结果未知 / 删除）、知识库向量清理任务查看与重试、保留期归档手动触发 | 已实现 |
| 实时连接保护：每用户 SSE 连接数上限（`AF_SSE_MAX_CONNECTIONS_PER_USER`，默认 5），超限停止自动重连并提示；心跳间隔默认 1s（`AF_SSE_HEARTBEAT_INTERVAL_MS`），断开后 1-2 秒内释放名额 | 已实现 |
| 画布易用性：变量与上游输出引用选择器、连接器 / 子工作流下拉、MCP 清单与 Agent 工具结构化编辑、并行分支增删改、变量默认值与说明、节点使用说明、首次引导与示例模板、提示词疑似密钥警告、窄屏只读预览 | 已实现 |
| 运行入参表单（按变量声明渲染控件，必填前置拦截）；工作流级默认模型 `defaults.llm` | 已实现 |
| Webhook / 定时触发：令牌入口（列表打码、完整令牌只在创建/轮换时返回）、HMAC 签名（新触发器默认要求签名）、幂等键、限流、审计（V010） | 已实现 |
| 模型能力标注：推理型 / 长上下文 / 支持 JSON / 输出上限，推理型给 `maxTokens` 建议；进程端点与模型连接两条来源都带 | 已实现 |
| 用量与成本中心：执行 / 试跑分列统计、月度额度利用率、按工作流 / 按天 / 按模型分解、额度条区分试跑份额、最近试跑明细（V011 / V013） | 已实现 |
| 文档知识库：建库 / 导入 `.txt`·`.md` / 上传解析 PDF·Office / 切片 / 本地 BM25 检索（可选 vector / hybrid + rerank）/ 租户隔离（V009） | 已实现 |
| `retrieval` 节点：真实检索用户文档，`output.text` / `results` / `citations` 供下游引用 | 已实现 |
| condition / loop / parallel / transform / subworkflow 节点（画布表单配置，子图有独立画布） | P1 |
| 灰度发布、故障注入测试套件 | P1 |
| 三级租户继承（ORG → TEAM → SPACE，OWNER 降级继承） | P2 |
| connector-service：CRUD / AES-256-GCM 凭据 / OAuth2 / 出网沙箱 / MCP 工具·资源·提示来源（Streamable HTTP） | P2 |
| 成本中心：budget_ledger 投影累加、有效限额继承（标出来源）、试跑份额、跨租户按模型、预算对账 | P2 |
| human_gate 人工审批：挂起/恢复、超时自动裁决、裁决幂等；审批人 ROLE / USERS / EXPRESSION（V006） | P3 |
| 审批中心：待办收件箱、通过/驳回、审批人通知、outbox 重投；裁决经 HTTP + MQ 双通道送达引擎 | P3 |
| 评测集：数据集/用例、真实执行跑分、四种断言、轮询收口 | P3 |
| A/B 对比：同数据集双版本、通过率→耗时→token 结论口径 | P3 |

画布交互：
- **添加节点**：左侧节点面板点击添加，或直接把节点拖到画布上的指定位置（新节点落在松开鼠标的位置）；也可双击画布空白处或按 `空格` 唤起节点搜索，输入「审批」「并行」「循环」等中文名回车落位，落位前若已选中节点会自动补一条连线。13 类节点由 `NODE_TYPE_METAS` 统一维护，`start` 全局唯一。
- **选择与批量操作**：单击选中节点或连线；`Shift` 拖拽框选、`Ctrl` 多选；多选后可拖动整体移动、`Delete` 批量删除、`Ctrl+C` / `Ctrl+V` 复制粘贴多个节点及它们之间的连线（`start` 不会重复粘贴）。`Esc` 或点空白处取消选中；底部浮条显示当前选中项。
- **撤销 / 重做**：`Ctrl+Z` 撤销、`Ctrl+Shift+Z`（或 `Ctrl+Y`）重做，工具栏也有「撤销 / 重做」按钮；覆盖节点与连线的增删改、节点位置移动、配置修改与变量修改，最多保留 50 步，连续输入和拖动合并为一步。
- **连线**：从节点端口拖线；拖动已有连线的端点可改接到其他节点，仍遵守自连、`end` 出边、`start` 入边、重复连线与分支规则。从 `condition` / `human_gate` 拉出的连线必须先选择分支才能落线；选中已有分支连线可在浮条里修改分支名。
- **导航与性能**：节点数 ≥ 5 时右下角显示缩略图，点击或拖动可移动视口；节点数 ≥ 32 时开启 Vue Flow 的视口裁剪（`onlyRenderVisibleElements`），只渲染可见区域内的节点。
- **窄屏**：窗口宽度小于 900px 时画布自动切换为只读预览并禁用编辑/运行/发布按钮，避免桌面编辑器在小屏上错位；宽屏恢复编辑。
- **配置辅助**：卡片只放高频字段，点「展开完整配置」进右侧抽屉。抽屉里每个节点类型有简短使用说明；提示词/表达式字段旁有「插入引用」选择器，可从 `vars.*` 与上游节点 `nodes.<key>.output.*` 中选取并插入（模板字段自动包 `{{ }}`，表达式字段插入裸引用）；tool / mcp / subworkflow 使用下拉选择连接器、MCP 资源/提示、工作流，MCP 资源与提示清单可从连接器实时拉取；Agent 节点可选模型来源并用结构化表单编辑工具列表（名称、说明、连接器、操作、幂等能力、parametersSchema）；并行节点提供分支增删改（新增分支自动生成合法最小子图），循环节点结构化编辑 item/index、轮次、collect 与循环体节点列表；JSON 编辑保留在「高级」折叠区。
- **校验与提示**：顶部「N 处校验问题」可展开完整问题列表，点击任意一条会进入对应子图并选中节点或连线，节点卡片同时显示错误标记。运行前若存在阻塞问题（缺少分支出边、未配置模型等），运行弹窗会列出问题并阻止触发。提示词 / 系统提示词里检测到常见密钥前缀的高熵字符串时会警告并说明系统提示词不是保密位置（只提醒，不阻断保存）。
- **首次引导**：新用户第一次进入空白画布时会看到三步引导，可直接打开经过本地校验的示例模板（「模板」里另有三个常用骨架，只替换草稿，不影响已发布版本）；工具栏「新手引导」可随时重新打开。

分支连线：选中从 `condition` / `human_gate` 出发的连线，浮条里会多出 `branch` 输入框，下拉给的是该节点的 case 名（审批节点固定 `approved` / `rejected`），也可直接填。同一节点的分支名不允许重复；分支名不在 cases / elseBranch 里时，校验会提示该分支永远走不到。

子图画布：选中 `loop` / `parallel` 节点，在配置抽屉里点「在画布中编辑」进入该节点的 `body` / 某个 `branches` 分支——画布顶部出现面包屑，点根节点可退回整图。子图内是同一个编辑器：拖节点、连边、选中即配；不能放 `start`（入口由上层节点决定），也不需要 `end`（出口由上层节点收口，与引擎一致）。整图则必须留一个 `end`，删掉最后一个会被拒绝并说明原因。子图里的配置仍写回同一份 DSL，退出/刷新都不丢；「高级」里的 JSON 与表单是同一份数据的两个视图。子图内的节点不支持单节点试跑，入口会禁用并说明原因。

## 界面

画布编排（内置示例「客户工单分诊」：分诊 → 加急判定 → 并行取证 → 人工审批 → 循环润色 → 回复 → 归档回复 → 收口，另有一条驳回支路）：节点是带分类色标题栏的卡片，模型 / 表达式 / 分支 / 超时等高频参数直接写在卡片上，改完即时落进 DSL；端口按类别着色，连线是曲线。工具条提供「模板 / 搜索节点 / 整理布局 / 复制 / 粘贴 / DSL」，完整配置抽屉与 JSON 视图保留为高级模式。

![画布](images/canvas.png)

> 截图说明：本文截图对应 2026-11-20 前后的界面版本；当前画布新增了首次引导、校验问题列表与错误标记、节点拖拽落位、撤销/重做、缩略图等 2026-12 第二轮修复内容，截图尚未重新采集，以文字说明与当前代码为准。

模型不再是让人盲填 id 的裸文本框：点卡片上的「模型」会打开常见模型清单（混元 Hy4 / DeepSeek / 智谱 GLM / Kimi / 通义千问 / MiniMax / 豆包 / 硅基流动 / Step / OpenAI / 本地 Ollama），选一个即弹出端点、模型名与 API Key 的表单，「测试并连接」由服务端真实校验并通过后自动写回节点。清单里的「进程默认端点」走启动脚本注入的 `AF_LLM_*`；清单外的服务走「自定义 OpenAI 兼容端点」，原「连接器」页与完整配置抽屉全部保留。

![模型清单](images/model-picker.png)

![模型连接向导](images/model-connect.png)

知识库页：建库后粘贴文本或选择 `.txt` / `.md` 文件导入，导入即按段落切片并可立即试检索；命中片段带文档标题、片段序号与相关度。也可一键生成引用该知识库的「检索 → 作答」工作流，不必手抄 UUID 进 DSL。画布里的「检索」节点在配置抽屉勾选知识库，命中原文写进 `output.text`，下游 llm 提示词用 `{{ nodes.xxx.output.text }}` 引用即可。

审批中心：`human_gate` 挂起后进入待办收件箱，表格给出提示词、执行短号、节点、超时剩余时间与通过/驳回；审批意见统一填在上方，裁决回执会注明实际走到的分支。

![审批中心](images/approvals.png)

用量页：本月调用与 token 对着额度画进度条，区间内执行与试跑分色堆叠成每日柱状图，
按工作流列出各自花了多少，最近 10 次试跑逐条给出节点、模型与耗时——调试吃掉多少额度不再是黑箱。

执行详情：默认用**同一张画布**呈现执行态——取执行当时冻结的不可变版本 DSL，节点按状态着色
（强调=挂起/进行、中性=完成、危险=失败、灰=跳过），进行中的节点有呼吸边框；并行分支与循环轮次的
状态聚合到根层卡片，卡片上直接给出输出摘要或失败原因。点节点看输入 / 输出原文，右栏是
token / steps / traceId 与最终产出。需要逐个看子节点（如 `gather#kb#kb_hit`、`polish#0#polish_sign`）
时切到「节点列表」标签，原来的完整列表一栏不少；SSE 实时态对两个视图同时生效。

![执行详情](images/execution.png)

## 快速开始（Windows）

前置：Docker Desktop、JDK 17、Maven 3.9+、Node ≥22、Python ≥3.11。

```powershell
# 1) 安装 Python 依赖（一次）
cd engine-api; python -m venv .venv; .venv/Scripts/pip install -e ".[dev]"; cd ..
# 2) 安装前端依赖（一次）
cd frontend; npm install; cd ..
# 3) 一键启动（基础设施 + 迁移 + 种子 + 4 个 Java 服务 + 引擎 + 前端）
./scripts/start-dev.ps1
```

打开 <http://127.0.0.1:5174> ，账号（密码统一 `agentflow123`；start-dev 随机口令场景以启动输出为准）：

新用户可联系平台管理员或空间 OWNER/ADMIN，在「管理 → 邀请码」生成邀请码后，从登录页
「使用邀请码注册」自助加入指定空间；登录页不再回显演示口令。

> 前端固定监听 `127.0.0.1:5174`（IPv4），避开常被本机其他项目（如 DocQA）占用的 5173；端口与协议在 `frontend/vite.config.ts` 中以 `strictPort` 固定，若 5174 被占用会直接报错而非静默顺延。

| 账号 | 角色 | 空间 |
|---|---|---|
| admin@agentflow.dev | OWNER + 平台 ADMIN | Alpha / Beta |
| editor@agentflow.dev | EDITOR | Space Alpha |
| viewer@agentflow.dev | VIEWER（触发执行会 403） | Space Alpha |
| beta@agentflow.dev | EDITOR | Space Beta（访问 Alpha 资源一律 404） |

WSL2：把第 3 步换成 `bash scripts/start-dev.sh`（先 `./scripts/stop-dev.ps1` 停掉 Windows 侧）。

## 第一次使用：5 步跑通内置示例

不用自己画流程，种子数据里已有两条发布好的示例。按下面点一遍就能看到完整链路（条件 → 并行 → 人工审批 → 循环）：

1. **登录**：打开 `http://127.0.0.1:5174`，用 `admin@agentflow.dev` 和本次启动输出的口令（静态种子默认 `agentflow123`）登录，落在「工作流」列表。
2. **打开画布**：点「示例：客户工单分诊」的名称，或该行的「画布」。右上角是「冻结版本 / 冻结并发布 / 运行」。「运行」按画布当前草稿生成版本快照执行，自建流程改完即可运行；只有要让正式版本对外生效时才需要「冻结并发布」。内置示例已发布 v4，模型与文档检索都走真实链路，两种方式结果一致。
3. **运行**：点右上角「运行」，弹窗会按变量声明渲染表单（文本 / 数字 / 布尔勾选 / object·array 的 JSON 编辑框，右上角可切回 JSON 原文）：`ticket` 填「登录页验证码收不到，客户很急」，`urgent` 勾选为 `true`。若画布存在阻塞校验问题（例如缺少分支出边、节点未配置模型），弹窗会列出问题并禁用「触发执行」，点击问题可直接定位。填好后点「触发执行」，页面会自动跳到该次执行的详情页。
4. **审批**：流程跑到「加急审批」会停下，状态变 `SUSPENDED`。点顶部「审批」，上方输入框填审批意见（可选），在待办行点「通过」。审批人规则是表达式 `user.platformAdmin == true`，所以只有平台管理员（admin）能看到这条待办。
5. **看结果**：回到「执行」列表点开那次执行，或点待办里的执行短号。刷新后状态为 `SUCCEEDED`；左栏默认用执行图展示节点状态，切到「节点列表」能看到并行分支的 `gather#kb#kb_hit`、循环两轮的 `polish#0` / `polish#1`、被跳过的 `notify`。想看驳回支路：再运行一次，在审批中心点「驳回」。

执行详情页分三栏：**左**是执行图（可切「节点列表」，点击节点选中），**中**是该节点的输入 / 输出原文，失败时还会就地给出错误码与原因，**右**是 token / steps / traceId / 错误码与最终产出。页面通过 SSE 实时刷新（断线自动退避重连并补发遗漏事件）；未结束的执行右上角有「取消执行」（只读成员不可见）。执行失败或超时时顶部出现恢复入口：「重试」会以事件流里保存的相同版本、入参（写入事件前已做 PII 脱敏）与策略重新触发一次执行；「从失败的节点开始调试」会回到画布定位该节点并打开试跑（不支持的节点会说明禁用原因）。

常见卡点：

| 现象 | 原因与处理 |
|---|---|
| `EXEC-INPUT-001`：`variable 'urgent' expects type 'boolean'` | 运行弹窗里 `urgent` 留成了空串。填 `true` 或 `false`，不要加引号。 |
| `EXEC-INPUT-001`：`missing required variable 'ticket'` | 删掉了必填变量。把 `ticket` 补回 JSON。 |
| 运行按钮点了没反应 / 报校验错误 | 「运行」会先保存并校验当前草稿，节点配置有红字时先按提示修好；草稿本身可以直接运行，无需先发布。 |
| 运行报 `LLM-NOT_CONFIGURED-001` | 引擎没有拿到 `AF_LLM_*`。在启动脚本之前注入 `AF_LLM_BASE_URL` / `AF_LLM_API_KEY` / `AF_LLM_MODEL`，或在「连接器」页建一条模型连接并在画布上点「模型」接入。 |
| 触发执行 403 | 用的是 `viewer@agentflow.dev`，该角色不能触发；换 admin 或 editor。 |
| 审批中心是空的 | 用 `editor@agentflow.dev` 登录看不到 admin 的待办；换 admin。 |
| 首次启动没有账号 / 忘记口令 | `start-dev` 的演示口令在启动输出里（静态种子默认 `agentflow123`）；新用户由管理员或空间 OWNER/ADMIN 在「管理 → 邀请码」生成邀请码，在登录页「使用邀请码注册」。详见 README 的 FAQ。 |
| 前后端不同源跨域失败 | 推荐同源部署（前端 nginx / Vite 反代 `/api`）；分域部署需配置 `AF_CORS_ALLOWED_ORIGINS` 为前端正式来源并开启凭据；网关 CORS 已允许 `X-Space-Id`、`If-Match`、`X-AF-Signature`、`X-AF-Timestamp`、`X-AF-Nonce`、`X-AF-Idempotency-Key` 等请求头。 |
| Webhook 返回 401 / 签名校验失败 | 新触发器默认要求签名：带 `X-AF-Signature: sha256=HMAC_SHA256(secret, timestamp + "." + nonce + "." + rawBody)`、`X-AF-Timestamp`（±300 秒）与 `X-AF-Nonce`（8–128 位，600 秒内一次性），可带 `X-AF-Idempotency-Key`；列表与只读成员看不到完整令牌。 |
| 「运行」按钮可用但弹窗里「触发执行」是灰的 | 画布存在阻塞校验问题或必填入参未填；按弹窗列出的问题点击定位修复后重试。 |
| 试跑按钮是灰的 | 循环 / 并行 / 审批 / 子图内 / 上游含这些结构的节点不支持裁剪试跑，hover 可看原因；用「运行」跑完整流程。 |
| 窄屏下画布不能编辑 | 宽度小于 900px 自动进入只读预览，宽屏恢复。 |

## 接入真实模型（OpenAI 兼容）

**推荐：在画布上一步接入。** 点 llm 节点卡片上的「模型」→ 从清单里选一个（例如「混元 Hy4」）→ 弹出的表单已按该服务预填 Base URL 与模型名，只需填 API Key → 点「测试并连接」。服务端解密注入凭据后真实请求一次 `GET /models`，同时验证端点可达、Key 正确、响应符合 OpenAI 兼容格式；通过后自动创建一条模型连接，把 `connectionId` 与 `model` 写回节点，节点立即可执行。

验证不通过会就地给出可操作的原因（改 URL / 换 Key / 检查沙箱放行），并删掉刚建的临时连接，不会在列表里留下连不上的记录；上游没有 `/models` 时可在「高级选项」勾选「仍按预填模型名保存」。端点与模型名都可编辑，服务商控制台才是最终依据。

**接入后怎么确认真的生效**：引擎触发只认版本快照，所以「运行」会先保存画布当前草稿，复用或冻结一份同 checksum 的版本快照并显式带 `versionId` 触发——跑的就是刚改过的那张图，不会执行旧的已发布版本；已发布版本与灰度配置都不受影响，「冻结并发布」才会改动正式版本。内置示例、模板与新建节点默认走真实端点：模型由 `AF_LLM_*` 或模型连接提供，检索读知识库文档。若导入了旧版 DSL（llm 节点仍是已移除的 `provider: mock`），画布顶部会出现提示条，可一键把整层节点切到现有连接；不切的话执行会在该节点明确报错，不会产出示例文本。

![连接失败时的反馈](images/model-connect-error.png)

清单外的服务点「自定义 OpenAI 兼容端点」自行填写端点、模型名与 Key，走同一套校验。「管理已有连接」直达「连接器」页：**高级模式**（连接器页与配置抽屉里的「模型来源 / provider / model」）字段一个没少，仍可手动精调、拉取模型清单、换密钥。

1. 「连接器」→ 类型选「模型接入（OpenAI 兼容）」，填名称、Base URL（如 `https://api.deepseek.com/v1`）、API Key。允许域名留空会取 Base URL 的域名。
2. 「模型」一栏可以直接填自己用的模型名（逗号分隔，如 `deepseek-flash, deepseek-v4-pro`）；留空则创建时自动拉一次 `/models`。手填与拉取结果会取并集，上游不支持 `/models` 时靠手填照样能用。
3. 画布选中 llm 节点，「模型来源」选这条连接，「model」下拉列出该连接的模型，也允许直接填清单外的名字；新建 llm 节点会自动挂上第一条模型连接。执行详情里 `output.model` 是**实际下发**的模型名。

也可以不用连接、走进程级单端点（适合本地快速试）：在**启动脚本之前**设置环境变量（脚本不会覆盖它们，子进程会继承）。

   ```powershell
   $env:AF_LLM_BASE_URL = 'https://api.deepseek.com/v1'   # 或 Qwen/Ollama/OpenAI 等兼容端点
   $env:AF_LLM_API_KEY  = '<你的密钥>'
   $env:AF_LLM_MODEL    = 'deepseek-flash'
   .\scripts\start-dev.ps1
   ```

此时「模型来源」留「进程默认」，model 下拉来自 `GET /api/v1/llm/models`。两种来源都允许手填模型名；端点不通或上游不支持 `/models` 时退回手填并说明原因，不会把配置卡死。

约束与排错：

- 经连接调用时，端点与密钥**只在 connector-service 解密**并注入请求头；引擎与画布都只有连接 id。走进程级配置时同理，端点与密钥只来自环境变量，DSL 无法指定 URL。两条路径都不把密钥写进日志、错误体、事件载荷。
- 上游 `401/403` → `LLM-AUTH-001`（永久）；`429/5xx/超时` → 瞬时错误，由引擎 `RetryPolicy` 重试；`400/404/422` → `LLM-REQUEST-001`（多为模型名不对）。未配置环境变量 → `LLM-NOT_CONFIGURED-001`。
- 若上游不支持 `response_format`，设 `AF_LLM_JSON_RESPONSE_FORMAT=false`。
- 选推理型模型（`deepseek-flash` / `deepseek-v4-pro`）时，`maxTokens` 要留足思维链空间；否则思维链耗尽预算、正文为空，节点报 `LLM-RESPONSE-001`。示例、模板、新建节点与 `start-dev` 派生默认用 `deepseek-flash`（推理型，引擎会把低于 4096 的 `maxTokens` 自动抬到 4096）。以控制台 `/models` 清单为准，清单里没有的模型名会被上游拒绝。
- 模型输入框下面会带能力标签（推理型 / 长上下文 / 支持 JSON / 图像输入）与上游给的上下文长度、输出上限。标签优先取上游 `/models` 的字段；上游只回 id 时按模型名推断并标「推断」，不硬编码某家某代的能力。选到推理型而 `maxTokens` 偏小时，界面给一个「设为 4096」的一键建议。
- 走模型连接时，探测结果里的 `context_window` / `max_output_tokens` / `input_modalities` / `supported_parameters` / `effort.supported_levels` 会随模型清单一并写进连接配置（只搬这些白名单字段），画布据此标注能力、不必每次重新出网。连接建得早、库里还没有这份缓存时，界面退回按模型名推断——点一次「拉取模型」即可补齐。
- 真实模型是**外部副作用**：引擎按稳定键 `(operationId, fingerprint)` + `SideEffectIntended` 事件账本在恢复时判定，不盲目重放；provider 短期缓存与服务端去重是加速路径。语义按能力谱系表述：支持幂等键的在限定范围内效果只发生一次，结果 `UNKNOWN` 且能力为 `NONE` 时硬停转人工，**不承诺恰好一次，也不把未知结果说成成功**。生产环境 `AF_PRODUCTION=true` 时强制要求 https 端点。
- `outputMode=json` 的节点：provider 会自动加 system 提示并使用 `response_format`，返回值解析成 `parsed`。

## 追踪导出（LangFuse）

**复用 DocQA 的自托管 LangFuse v3 实例，不重复建基础设施。** 实例由 DocQA 仓库 compose 的 `langfuse` profile 提供（web 默认 `127.0.0.1:13000`，OTLP 入口 `/api/public/otel/v1/traces`）；AgentFlow 在该实例里开**独立 project**，用自己的 pk/sk 写入，与 DocQA 的数据按 project 隔离。本仓库只加配置与导出，不含任何 LangFuse 服务。

默认关闭（`AF_LANGFUSE_TRACING_ENABLED=false`），关闭时不安装任何 OTel 组件，执行管道行为不变。开启：

```powershell
$env:AF_LANGFUSE_TRACING_ENABLED = 'true'
$env:AF_LANGFUSE_PUBLIC_KEY  = '<AgentFlow project 的 pk>'
$env:AF_LANGFUSE_SECRET_KEY  = '<AgentFlow project 的 sk>'
# 可选：$env:AF_LANGFUSE_BASE_URL = 'http://127.0.0.1:13000/project/<projectId>/traces'
```

- 引擎把每次执行导出为一棵 span 树（执行根 span + 每节点 span），**traceId 与 Java/日志/前端透传的 W3C traceId 完全一致**；导出走第二个 OTLP HTTP exporter，既有事件/指标管道不受影响。
- 脱敏与日志同一红线：span 只带 id/计数/model/outcome，提示词、回答、工具入参、错误 message 原文一律不进 span（有单测断言）。
- 凭据守卫：启用但缺 pk/sk 启动即 fail-fast；endpoint 非回环地址必须显式 `AF_LANGFUSE_ALLOW_PRIVATE=true`。
- 配置 `AF_LANGFUSE_BASE_URL`（workflow-service，含 project 路径的前缀）后，执行详情「追踪」面板的 traceId 渲染为外链直达 LangFuse；留空则保持纯文本。链接地址完全由后端运行时下发，前端源码不写死。

## 文档检索（知识库）

`retrieval` 节点检索的是**你自己导入的文档**，不是固定示例语料。数据模型见 `db/mysql/migration/V009__knowledge.sql`：知识库 → 文档 → 切片三层，全部带 `tenant_id`，软删文档/知识库时同步物理清除切片，检索 SQL 因此不需要 JOIN 软删状态。

1. 顶栏「知识库」→ 新建知识库 → 粘贴正文、选择 `.txt` / `.md` 文件「导入文档」，或选择 `.pdf` / `.docx` / `.pptx` / `.xlsx` 文件「上传文档」（PDFBox/POI 提取正文后同一切片链路入库）。单文档上限 200000 字符、500 个切片；导入时按 ~420 字符窗口在句末标点处断开并保留 60 字符重叠。
2. 「检索自测」输入问题，服务端用本地 BM25 对切片打分（中文单字 + 相邻二元组，ASCII 整词小写），返回带出处的原文片段。打分纯 JDK 实现，不引入向量库 / embedding 服务，文档内容不会外送第三方，离线可跑。
3. 画布添加「检索」节点 → 配置抽屉勾选知识库 → 填 `queryTemplate`（如 `{{ vars.question }}`）、`topK`、`minScore`。命中原文写进 `output.text`，`output.results` / `output.citations` 给出片段、文档 id 与相关度；下游 llm 的 `promptTemplate` 用 `{{ nodes.retrieve.output.text }}` 引用。也可以点「用此知识库创建问答工作流」直接生成整套骨架。

信任边界：引擎只持 `tenantId` 与内部令牌，经网关 `/internal/knowledge/search` 调控制面；服务端按租户逐条复核每个 `knowledgeBaseIds`，越权 id 静默忽略，既不返回数据也不报错暴露存在性。用户侧 `/api/v1/knowledge/search` 用同样的复核逻辑，便于在画布配置前先验证召回效果。

局限：这是**词法检索**（BM25），不是语义向量召回；需要语义召回时接外部 embedding 服务，需要精排时配 `AF_RERANK_*`；无增量索引重建。导入纯文本即可用，PDF/Office 走上传接口提取正文。

## 调试与触发

### 单节点试跑

画布任意节点卡片上的「试跑」（配置抽屉里也有「试跑此节点」）会把**目标节点 + 它的全部上游**裁成一张小图交给引擎，用同一个调度器、同一批执行器、同一份预算与错误分类真的跑一遍：模型真的被调用、检索真的查库、连接器真的出网，然后把这个节点的输入、输出、token、耗时和整条上游链路的状态回给你。

| 行为 | 说明 |
|---|---|
| 执行范围 | 只跑目标节点及其上游；目标节点之后的一律不执行 |
| 执行记录 | **不产生**。试跑是草稿的调试动作，不进执行列表、不产生版本，只留一条 `NODE_PREVIEWED` 审计 |
| 入参 | 与「运行」同一个表单，按 DSL 变量声明填写，必填项缺了不给点 |
| 超时 | 单次试跑最长 120 秒，超时以 `PREVIEW-TIMEOUT-001` 结束并取消 |
| 拒绝的结构 | 上游含 `loop` / `parallel` / `human_gate` 时返回 422 `PREVIEW-STRUCTURE-001`——裁剪会改变迭代、分支聚合与挂起续跑的语义，这时请用「运行」跑完整流程 |

### 运行入参：表单而不是手写 JSON

「运行」弹窗按 `variables` 的 `type` / `required` / `default` 渲染控件：布尔给勾选框、数字给数字框、字符串给文本框、`object` / `array` 给 JSON 编辑框（解析失败就地提示，不写回）；右上角可切回「JSON 原文」整块编辑。必填项没填时「触发执行」是禁用的，不会先落一条注定失败的执行记录——引擎侧的 `EXEC-INPUT-001` 仍然兜底，前端只是不让它白跑一趟。

### 工作流默认模型

工具条「默认模型」写入 DSL 的 `defaults.llm`（`connectionId` + `model`），只用于**新建** llm 节点的继承。勾选「同时应用到现有 N 个 llm 节点」会把当前值批量写进已有节点，不勾则一个都不动——执行时始终以节点自身 `config` 为准，改默认值不会让线上跑着的流程偷偷换模型。

### Webhook 与定时触发

画布工具条「触发」进入该工作流的触发页（`/workflows/:id/triggers`）。触发跑的是**已发布版本**，与画布草稿无关；没发布就先「冻结并发布」，否则触发会以 409 结束。

```bash
# Webhook：令牌即入口凭据；新触发器默认必须带签名（requireSignature=true），
# 签名覆盖 timestamp + nonce + 原始请求体
TS=$(date +%s)
NONCE=$(openssl rand -hex 16)   # 一次性 nonce，8-128 位 [A-Za-z0-9._~-]
BODY='{"question":"退款怎么申请"}'
SIG=$(printf '%s.%s.%s' "$TS" "$NONCE" "$BODY" \
  | openssl dgst -sha256 -hmac "$SECRET" -hex | cut -d' ' -f2)
curl -X POST 'http://127.0.0.1:8080/api/v1/hooks/<token>' \
  -H 'Content-Type: application/json' \
  -H "X-AF-Signature: sha256=$SIG" \
  -H "X-AF-Timestamp: $TS" \
  -H "X-AF-Nonce: $NONCE" \
  -H 'X-AF-Idempotency-Key: order-2024-0001' \
  -d "$BODY"
```

| 项 | 语义 |
|---|---|
| `token` | 24 字节 Base64URL，写在路径里；完整令牌只在创建/轮换时返回一次，列表里是打码值，只读成员看不到完整入口地址；轮换后旧链接立即失效 |
| 签名是否必填 | 新建触发器默认 `requireSignature=true`（必须带 `X-AF-Signature`；创建/更新时显式传 `requireSignature: false` 才放开）；V026 之前的存量触发器默认可选签名，通过 `PATCH /api/v1/triggers/{triggerId}` 传 `requireSignature: true` 启用 |
| `X-AF-Signature` | `sha256=HMAC_SHA256(secret, timestamp + "." + nonce + "." + 原始请求体)`；`requireSignature=false` 时若仍携带签名也会完整校验、失败即拒；比较用常量时间；**不再接受旧的 `timestamp + "." + body` 两段规范串** |
| `X-AF-Timestamp` | 秒级时间戳；**带签名时必填**，偏差超过 ±300 秒直接拒，且参与 HMAC——剥离时间戳必然验签失败（防重放） |
| `X-AF-Nonce` | **带签名时必填**；8–128 位 `[A-Za-z0-9._~-]`；验签通过后写入 Redis 一次性记录（TTL 600 秒），窗口内重复使用直接拒（403 `nonce already used`）；无效签名不消耗 nonce；Redis 不可用时 fail-closed（`WF-STATE-001`） |
| `X-AF-Idempotency-Key` | 同一 key 在同一触发器内重复投递只执行一次，第二次回 `idempotentReplay: true` |
| 限流 | 每个触发入口 60 次/分钟（Redis 固定窗口），超限 `AGT-RATE_LIMIT-001` |
| 停用 | 触发页关掉「启用」后入口返回 409，不再执行 |
| `POST /api/v1/hooks/<token>/probe` | 入口自检：只回类型、启用状态与所属工作流，不触发执行、不回密钥 |

定时触发用 cron（5 段 `分 时 日 月 周`，也接受 6 段写法；秒位非 `0` 即秒级触发，准点精度受 30s 扫描间隔约束），时区默认 `Asia/Shanghai`。调度器每 30 秒扫一轮，判断的是**档位**而不是「现在」：从扫描游标（`last_fired_at` 与 `last_slot_at` 里较新的那个）往后找到已经到点的 cron 档位，跑的就是它。`workflow_trigger.last_slot_at` 记下这一跑代表哪一档，和 `last_fired_at` 的差就是补偿延迟，触发页直接显示「上次触发 …（09:00 档）」。触发配置里可以写固定的入参，webhook 请求体里的同名字段会覆盖它。

停机 / 故障期间错过的档位怎么处理，由触发器自己的 `misfirePolicy` 决定（补跑窗口统一为 24 小时）：

| 策略 | 行为 | 适合 |
| --- | --- | --- |
| `CATCH_UP_LATEST`（默认） | 只补最近一档，其余放弃 | 每分钟探活：停机再久也只跑一次，不会瞬间补出上百条 |
| `CATCH_UP_ALL` | 按时间顺序回放最近 20 档，更老的丢弃并记审计 | 按小时 / 按天对账：不能缺一段，但也不能无限重放 |
| `SKIP` | 一档都不补，只把游标推到最新档，记一条 `TRIGGER_SKIPPED` 审计 | 提醒类：下午补发早晨的提醒是噪音 |

`SKIP` 只推进 `last_slot_at`（以及 `last_outcome='SKIP'`），不动 `last_fired_at`——跳过不是触发，触发页会显示「上次扫描跳过 … 档（未执行）」而不是把它冒充成一次执行。三种策略共用同一段扫描，「哪一档算错过」的口径只有一份，差别只在收尾。

补跑还要服从**工作流的并发上限**（`workflow_definition.max_concurrent`，触发页可改，0 = 不限、上界 64）：一批档位逐个检查余量，跑满就停，游标停在最后一条真的跑过的档位上，剩下的档位留到下一轮继续——`PATCH /api/v1/workflows/{id}` 带 `maxConcurrent` 修改，审计记 `WORKFLOW_CONCURRENCY_UPDATED`。推迟与跳过是两件事：跳过是「不要了」（记 `skipped`），推迟是「等会儿还要」（记 `TRIGGER_DEFERRED`，带 `pending` / `limit` / `active`），所以事后能分清「为什么只跑了几档」。手动触发与 webhook 在满额时直接 `429 WF-CONCURRENCY-001`，不会先插一行再失败。

`POST /api/v1/workflows/{id}/triggers/cron-preview` 可以只解析不落库：回传归一后的 cron 与接下来 N 个触发点（触发器时区的墙钟串）。触发页在输入 cron 时就会调它，写错了当场看到「cron 表达式非法」这类原因，而不是等保存后吃 409。

多副本部署时，一轮扫描要过三层：**扫描租约**（同一时刻只让一个副本扫表，Redis 键 60 秒过期，抢不到就跳过这一轮）、**claim**（每个触发器每次扫描只有一个副本能拿到键，键精确到秒）、**幂等键** `sched-{triggerId}-{档位}`（`workflow_execution` 唯一约束兜底，秒级档位精确到秒）。前两层失效也不会重复执行——幂等键才是「这一档只跑一次」的最终保证；Redis 不可用时三层退化为 fail-open，宁可多扫一轮也不漏跑。幂等键按档位而不是按扫描时刻生成，还有一个副作用：派发成功但记账前进程被杀时，重启后重算出的还是同一档，于是走幂等回放而不是再跑一遍。

## 用量与成本

顶部导航「用量」（`/usage`）是按当前空间统计的账单视图，数据来自 `GET /api/v1/usage/summary?days=30`：

| 区块 | 口径 |
|---|---|
| 本月调用 / 本月 token | 读 `budget_ledger` 的月度账本，**执行与试跑合并计算**；调用次数统一按**完成的节点调用次数**计（正式执行按 `NodeCompleted` 计 1，试跑按实际跑过的节点数计），MCP sampling 属于节点内部的模型调用，其费用只体现在 token 上、不额外计一次调用；进度条按「有效限额」的利用率画，超额后夹在 100% 并提示「新的执行会被拒绝」 |
| 区间执行消耗 | `workflow_execution.token_used` 按租户 + 时间窗汇总 |
| 区间试跑消耗 | `preview_usage` 明细汇总，附「试跑占区间总消耗的比例」——调试吃掉多少额度，这里必须看得见 |
| 每日 token | 执行（强调色）与试跑（中性色）分色堆叠，空白日补 0，切换 7 / 30 / 90 天 |
| 按工作流 | 执行次数 / 执行 token / 试跑次数 / 试跑 token / 合计，按合计降序 |
| 最近试跑 | 时间、工作流、节点、模型、token、耗时、状态——账面数字对不上时，从这里逐条核对 |

调用次数的统一口径是**完成的节点调用次数**：正式执行由投影器在每条 `NodeCompleted` 上计 1，试跑按**实际跑过的节点数**计（`preview_usage.node_count`），不是一个请求算一次：一次试跑可能真的调了两个模型，账要如实反映。MCP sampling 是 MCP 节点内部的一次模型调用，token 由 connector-service 记入同一本账，调用次数不额外累加，避免同一节点被计两次。平台管理员看所有租户仍走 `GET /api/v1/admin/usage`：管理端「交叉表」把租户与模型两维拼成一张表（行 = 租户、列 = 模型、未标注列在最后，每格是 token 与节点调用数），行列合计由服务端给出——前端自己透视会多出一个真源，页面上两处加起来不一样时没人知道该信谁。空格子写「—」而不是 0。

## 演示脚本（P0 验收路径）

1. 登录 `editor@agentflow.dev` → 新建工作流 `demo`。
2. 画布：start → llm(draft) → end；或打开「DSL」粘贴 `docs/architecture.md` §6.4 的示例（LLM→检索→LLM）→ 应用。
3. Ctrl+S 保存（右上角状态变「已保存」）→「冻结并发布」。
4. 「运行」→ 变量 `{"question": "我的手机 13812345678 无法开机"}` → 触发。
5. 执行详情：节点树实时变亮（SSE），点节点看输入/输出原文——手机号已脱敏为 `[PHONE]`；右栏 token/steps/traceId。
6. 回到执行列表刷新：记录仍在（持久化）。
7. 登录 `beta@agentflow.dev`，用第 5 步 URL 里的 executionId 直接访问 → 404。
8. 登录 `orgadmin@agentflow.dev`（只在 Demo Org 上是 ADMIN）：进入 Space Alpha/Beta 均可读写——三级继承；跨到无关空间仍 404。
9. 「连接器」页（ADMIN）：新建 HTTP 连接器 → 填 `baseUrl`/`allowedHosts` → 授权密钥（只存密文）→ 在工作流 tool 节点引用其 id。指向内网/环回会被沙箱拒绝（`CONN-SANDBOX-001`）。

## 演示脚本（P3 验收路径）

1. 用 `editor@agentflow.dev` 建一个含 `human_gate` 的工作流：`start → transform(prep) → human_gate → (approved) ok / (rejected) no → end`，
   gate 的 `approvers` 填 `{"type":"ROLE","role":"ADMIN"}`，`promptTemplate` 写成 `确认要发布吗：{{ vars.mid }}`，
   `onTimeout` 填 `{"action":"REJECT"}`。冻结并发布 → 触发。
2. 执行详情里执行状态为 **SUSPENDED**，`gate` 节点也是 SUSPENDED（不是 RUNNING/FAILED）。
3. 用 `admin@agentflow.dev` 打开「审批中心」：看到待办（提示词、发起人、倒计时，审批人快照已冻结）→
   填评论→「通过」→ 执行续跑并走 `approved` 分支；「驳回」走 `rejected` 分支，另一分支显式 `NodeSkipped`。
4. 不裁决也能收敛：`onTimeout.action=REJECT` 时，超时后引擎按 `REJECT` 自动裁决（`resolvedBy=system:timeout`）。
5. 「评测」页：建数据集 → 加两个用例（一个能对上、一个对不上）→ 启动评测 → 结果 1 通过 1 失败；
   同一数据集对两个版本各跑一次 → 「A/B」表格给出 `winner` 与双方通过率/耗时/token。

停止：`./scripts/stop-dev.ps1`（`-Infra` 连容器一起停）。

重跑不必先手动停：`start-dev` 在构建前会先执行 `stop-dev` 并清掉残留的半成品 `*.jar.original`。
Windows 上运行中的 jar 是独占打开的，不先停就会在 `spring-boot:repackage` 改名时失败。
`stop-dev` 只停本仓库的进程（按仓库路径判定），不会影响同机其他项目的同名服务。

## 演示脚本（内置示例：审批 + 并行 + 循环）

种子数据里有两条已发布示例，`wf-demo-triage`（「示例：客户工单分诊」）在一条链路上跑齐了条件、并行、审批、循环四种结构：

1. 用 `admin@agentflow.dev` 打开「示例：客户工单分诊」→「运行」，变量填
   `{"ticket": "登录页验证码收不到，客户很急", "urgent": true}` → 触发。
2. 前四步直接跑完（分诊 llm → 加急判定 condition → 并行取证 parallel），到「加急审批」停下，
   执行状态 **SUSPENDED**。审批人规则是表达式 `user.platformAdmin == true`：平台管理员命中，
   普通 EDITOR 不命中（用 `editor@agentflow.dev` 打开审批中心看不到这条待办）。
3. 审批中心点「通过」→ 引擎续跑 `approved` 支：循环两轮润色 → 撰写回复 → 收口，`rejected` 支
   显式 `NodeSkipped`。执行详情里的节点键是 `gather#kb#kb_hit`、`polish#1#polish_sign` 这种带层级的
   形式——前缀即子图名与循环轮次。
4. 验证驳回：再触发一次，审批中心点「驳回」→ 走 `notify`（转人工复核）→ 收口。

## 健康检查

每个服务都暴露探活端点，可直接作为容器 liveness / readiness 探针：

| 服务 | 端点 | 反映的依赖 |
|---|---|---|
| agent-gateway :8080 | `GET /health` | Redis（限流、幂等） |
| workflow-service :8084 | `GET /health` | MySQL + Redis |
| connector-service :8085 | `GET /health` | MySQL + Redis |
| audit-service :8086 | `GET /health` | MySQL |
| engine-api :8000 | `GET /internal/health` | 进程存活 |
| engine-api :8000 | `GET /internal/metrics` | Prometheus 文本（需内部令牌） |

返回 200 为 `UP`，503 为 `DEGRADED`（至少一个依赖不可用，不应继续接流量）。这些端点不需要凭据——它们在 `/api/v1/**` 之外，不经过网关的认证、限流与 KillSwitch 过滤器，可直接配成 docker-compose healthcheck 或 k8s 的 liveness / readiness probe。

生产守护开启时不返回依赖明细，只给 `unavailable`，避免把内部拓扑暴露给未认证调用方。

### 执行看护（自愈 + 收口）

执行状态是**引擎侧事件的投影**。引擎没发出终态事件（进程崩了、事件流被清）或者派发在「写执行行」与「提交引擎」之间断掉时，那一行会永远停在 `PENDING` / `RUNNING`——列表里一直显示「运行中」，既没人收口也没法解释。

`ExecutionReaper` 每 60 秒扫一次「早该结束却还没收口」的执行，判据是**引擎自己的状态**：

| 引擎怎么说 | 看护做什么 | 审计事件 |
|---|---|---|
| 已终态（成功/失败/取消/超时） | 把状态与 token/steps 抄到投影（自愈，不制造新事实） | `EXECUTION_RECONCILED` |
| 已开始 / 已挂起 | 补上 `RUNNING` / `SUSPENDED`（投影器漏了这两条事件） | `EXECUTION_RECONCILED` |
| 还在跑 | 什么都不做——超期由引擎自己收口 | — |
| 不认识这条执行 / 连不上 | `RUNNING` → `TIMED_OUT`（`EXEC-DEADLINE_EXCEEDED`）；`PENDING` → `FAILED`（`EXEC-DISPATCH-LOST`） | `EXECUTION_REAPED` |

两个宽限阈值保证不抢正常收尾：过了 `deadline_at` 再等 120 秒（给引擎的超时事件留投递余量），`PENDING` 超过 180 秒才算派发丢失。都可用 `AF_REAP_GRACE_MS` / `AF_REAP_PENDING_GRACE_MS` 调整，`AF_REAP_ENABLED=false` 可整体关闭。

管理端（平台 ADMIN）两个端点读的是同一套口径，可以手动跑一轮，不必等下一个 60 秒：

```bash
GET  /api/v1/admin/executions/stale?limit=20   # 现在有哪些执行卡着（只读）
POST /api/v1/admin/executions/sweep            # 立刻巡检一轮，返回 扫描/自愈/收口/仍在运行/异常
```

界面在「管理端 → 看护」：候选表按卡住的时长排序，并区分「派发丢失」与「超过 deadline」——前者重跑一次就好，后者要去查引擎为什么没发终态事件。

## 工程门禁

```powershell
./scripts/verify-all.ps1      # 本地三端全量：mvn verify / ruff+pytest / tsc+eslint+vitest+build
pytest                        # 全栈验收（仓库根目录，需先 scripts/start-dev.* 起服务）
```

CI（`.github/workflows/`）：`java-ci`（测试+Checkstyle+ArchUnit）、`python-ci`（Ruff+Pytest+testcontainers PG+离线 eval 基线）、`frontend-ci`（typecheck+lint+vitest+build）、`contract-drift`（引擎 OpenAPI 生成物 vs 入库基线）、`e2e`（起真基础设施与服务，跑 `e2e/` 全栈验收，失败时上传各服务日志）、`eval-nightly`（真模型 llm 节点冒烟 + LLM judge）。

`e2e` 的模型对端是 `e2e/support/fake_openai.py`：产品侧不接受离线 provider，CI 也没有密钥，所以由这个进程在 127.0.0.1 上冒充 OpenAI 兼容端点，通过 `AF_LLM_*` 注入。引擎侧走的仍是真实 HTTP 调用、真实超时与错误分类，`usage` 由该端点给出，因此 token 计量与成本报表照常参与断言；要求真实语义的用例（检索质量、推理模型行为）由 `AF_E2E_REAL_LLM=1` 门控。本机注入了真实密钥时跑 `AF_E2E_REAL_LLM=1 AF_E2E_SCHEDULE=1 pytest e2e`，两条门控都会实际执行。

### 工作流确定性回归（eval harness）

`engine-api/app/eval/` 是引擎侧的工作流回归 harness：固定 DSL + 固定 executionId/seed，在内存事件库 + fakeredis + 单测同款离线夹具上跑 8 个场景，断言节点执行顺序、重试退避、condition 分支、parallel 汇合、checkpoint 中断→续跑（`resumed=True` 且已完成节点不重跑、工具副作用恰好一次）。全程离线、不触网、不调真实模型；报告剔除耗时/时间戳等非确定字段后与入库基线 `app/eval/baseline.json` 比对，`python-ci` 与 `tests/unit/test_eval_harness.py` 双重门禁。

```powershell
cd engine-api
.venv/Scripts/python.exe -m app.eval --check-baseline    # CI 同款门禁
.venv/Scripts/python.exe -m app.eval --update-baseline   # 引擎语义有意变更后刷新基线，随 PR 提交
```

`eval-nightly`（每日 cron + 手动 dispatch）在离线基线之外，用仓库 secrets `AF_LLM_BASE_URL` / `AF_LLM_API_KEY` / `AF_LLM_MODEL` 注入真实 OpenAI 兼容端点，跑 llm 节点冒烟并由自建 LLM judge 输出 JSON 评分（均分 ≥ 0.8 门禁），报告上传 artifact；未配置密钥时显式失败，不静默跳过。它与平台「评测 / A/B」功能无关：前者回归引擎调度语义，后者评测业务工作流输出。

提交规范、迁移与依赖升级流程见 [`CONTRIBUTING.md`](../CONTRIBUTING.md)；版本变更见 [`CHANGELOG.md`](../CHANGELOG.md)。

引擎侧新增或改动路由、请求/响应模型后，基线必须同步刷新，否则 `contract-drift` 会红：

```powershell
engine-api/.venv/Scripts/python.exe scripts/dump-openapi.py
git add docs/openapi/engine-api.json
```

Java 侧新增或改动 Controller 后，起好全栈再刷四份 spec。`contract-drift` 的 `java-route-guard`
先做秒级静态粗筛（不等起服务），`e2e` 再用运行时全量 spec 精查（见 [known-limitations.md](known-limitations.md) 第 5 条）：

```powershell
python scripts/dump-openapi-java.py
git add docs/openapi/java-*.json
```

## 生产部署与备份恢复（入口）

- 生产编排：在 `ops/docker-compose.infra.yml` + `ops/docker-compose.app.yml` 之上叠加 `ops/docker-compose.prod.yml`；必填变量模板见 `ops/env/prod.env.example`，缺失即配置失败，应用镜像由 `AF_IMAGE_TAG` 固定，服务带资源上限、日志轮转与安全 Cookie。用法与更完整的说明见 [README 的生产部署、备份与恢复](../README.md#生产部署备份与恢复)。
- 前端容器使用 `frontend/nginx.conf`：已加 CSP、`X-Content-Type-Options`、`Referrer-Policy`、`X-Frame-Options`、`Permissions-Policy` 等响应头；字体自托管在 `frontend/public/fonts/`（拉丁子集），中文回落系统字体，不请求外部字体服务。
- 备份与恢复：仓库提供 MySQL / PostgreSQL 逻辑备份与恢复脚本、cron / systemd timer 计划任务示例，见 [`ops/backup/`](../ops/backup/) 与完整文档 [`docs/03-operations/backup-restore.md](03-operations/backup-restore.md)（备份范围、变量说明、恢复步骤与演练）；`AF_CRED_MASTER_KEY` 等部署密钥需随密钥管理系统单独备份，Redis 租约/预算/缓存可重建。备份文件需放入受控磁盘或对象存储并自行配置加密与异地保留（脚本不会上传外部存储）。
- 监控、升级与数据保留：Prometheus / Alertmanager 最小部署、真实指标告警规则与覆盖边界见 [`ops/monitoring/README.md`](../ops/monitoring/README.md)（`docker compose -f ops/monitoring/docker-compose.monitoring.yml up -d`）；存量库升级与 Flyway checksum 核对见 [`docs/03-operations/upgrade.md`](03-operations/upgrade.md)；执行 / 节点索引归档与审计保留期见 [`docs/03-operations/retention.md`](03-operations/retention.md)（管理端「保留期」面板可手动触发并查看报告）。

## 安全

凭据加密、出网沙箱、多租户隔离等控制的位置与已知限制见 [`SECURITY.md`](../SECURITY.md)。漏洞请走私下渠道上报，不要开公开 Issue。

## 环境变量

| 变量 | 默认（本地） | 说明 |
|---|---|---|
| `AF_JWT_SECRET` | dev-only-… | JWT HS256 密钥（≥32 字节），三端共享 |
| `AF_INTERNAL_TOKEN` | dev-internal-token | 服务间内部令牌（/engine/** 与引擎入站） |
| `AF_MYSQL_HOST/PORT/USER/PASSWORD` | 127.0.0.1:**3307** root/root | 业务库（三个服务 `application.yml` 默认 `${AF_MYSQL_PORT:3307}`，不要按 3306 配置） |
| `AF_AUDIT_MYSQL_USER` | af_audit | 审计写入账号（仅 SELECT/INSERT audit_event） |
| `AF_AUDIT_SINK` | auto | 审计出口：`auto`（`AF_MQ_ENABLED=true` 走 MQ，否则直写）/ `mq` / `direct` |
| `AF_AUDIT_RELAY_INTERVAL_MS` / `AF_AUDIT_DEGRADE_AFTER_ATTEMPTS` | 2000 / 3 | outbox 重投扫描间隔、连续失败多少次后降级直写（两者都不可达才记 `audit LOST`） |
| `AF_PG_DSN` | postgresql://agentflow:agentflow@127.0.0.1:5433/agentflow_events | 事件库 |
| `AF_REDIS_HOST/PORT` / `AF_REDIS_URL` | 127.0.0.1:6379 | 缓存/租约/预算/事件频道 |
| `AF_MQ_ENABLED` / `AF_ROCKETMQ_NAMESRV` | true（本地，compose 已带 RocketMQ） / 127.0.0.1:9876 | 审计 MQ；false 时审计改走 `direct:audit_event` 直写库（outbox 仍在，只是出口不同） |
| `AF_DEFAULT_TOKEN_BUDGET` / `AF_DEFAULT_MAX_STEPS` / `AF_DEFAULT_DEADLINE_MS` | 50000 / 50 / 120000 | 租户政策上限（触发时钳制） |
| `AF_AUTHORIZED_CONNECTORS` | 空 | 额外授权的 connectorId（逗号分隔）；真实连接器由 connector-service 目录按空间自动授权 |
| `AF_CONNECTOR_SERVICE` | http://127.0.0.1:8085 | gateway → connector-service 路由目标 |
| `AF_CRED_MASTER_KEY` | 本地 dev 值（base64 32B） | 凭据主密钥；生产必须经 KMS/环境注入 |
| `AF_CRED_MASTER_KEY_PREVIOUS` | 空 | 轮换窗口内的旧主密钥（base64，逗号分隔），用于解密历史密文；全量重加密后清空 |
| `AF_PRODUCTION` | false | 生产守护开关（Java 与 Python 引擎一致，fail-closed）。`AF_PRODUCTION=true` 优先级最高（即使 `AF_ENV=dev` 也不豁免）；未声明环境时默认进入守护；只有显式 `AF_ENV=dev/local/test/development` 可退出；`AF_ENV=production/staging` 或 `SPRING_PROFILES_ACTIVE` 含 `prod` 也进入守护。守护期内若仍用 dev 默认密钥/弱口令、PG/Redis 默认地址或弱口令、Embedding/Rerank 弱凭据、未开 DB TLS 或未设 Cookie Secure，启动即 fail-fast |
| `AF_MYSQL_USE_TLS` / `AF_MYSQL_ALLOW_PUBLIC_KEY_RETRIEVAL` | false / true | 数据库 TLS；生产守护要求前者为 true，并应显式关闭后者 |
| `AF_SANDBOX_ALLOW_HTTP` / `AF_SANDBOX_ALLOW_LOOPBACK` | false / false | 沙箱是否允许明文 http / 环回地址（仅本地调试开启）。注意开启后实现仍只放行 **loopback 字面量**的 http 目标，非本机域名/IP 依旧拒绝（`SandboxPolicy`） |
| `AF_MONTHLY_CALL_LIMIT` / `AF_MONTHLY_TOKEN_LIMIT` | 10000 / 50000 | 成本中心月度初始限额（子租户沿祖先链取最小） |
| `AF_DEMO_ACCOUNTS` | **false** | 登录页是否下发演示账号提示；默认关闭，本地演示需显式设 true；生产守护开启时恒不下发；响应不含口令 |
| `AF_INVITE_REGISTRATION_ENABLED` | true | 是否开放邀请码注册入口；关闭后 `/auth/config` 隐藏入口且 `/auth/register` 返回 `USR-REGISTER-002` |
| `AF_CHECKPOINT_INTERVAL` | 10 | 每 N 事件一次 CheckpointCreated |
| `AF_GATE_SWEEP_INTERVAL_S` | 15 | human_gate 超时裁决扫描间隔 |
| `AF_LLM_BASE_URL` | 空 | 真实模型端点（OpenAI 兼容，如 `https://api.deepseek.com/v1`）；空则节点报 `LLM-NOT_CONFIGURED-001` |
| `AF_LLM_API_KEY` | 空 | 上游密钥；只在 engine-api 进程内使用，绝不写入日志/事件/仓库 |
| `AF_LLM_MODEL` | gpt-4o-mini | 默认模型名；`start-dev` 由 `DEEPSEEK_API_KEY` 派生为 `deepseek-flash`（推理型，引擎自动抬 token） |
| `AF_LLM_TIMEOUT_S` / `AF_LLM_MAX_RESPONSE_CHARS` | 60 / 100000 | 单次调用超时、响应文本上限 |
| `AF_LLM_JSON_RESPONSE_FORMAT` | true | 若上游不支持 `response_format` 则置 false |
| `AF_LLM_SEND_SEED` | false | 是否向上游传递确定性 seed（仅部分厂商支持） |
| `AF_LLM_ALLOW_INSECURE_HTTP` | false | 生产守护例外：允许明文 http 端点（仅本地调试） |
| `AF_LANGFUSE_TRACING_ENABLED` | **false** | LangFuse OTLP 导出开关；关闭时不安装 OTel 组件，执行管道不变 |
| `AF_LANGFUSE_PUBLIC_KEY` / `AF_LANGFUSE_SECRET_KEY` | 空 | AgentFlow 专属 project 的 pk/sk；启用导出但缺失即 fail-fast |
| `AF_LANGFUSE_OTLP_ENDPOINT` | http://127.0.0.1:13000/api/public/otel/v1/traces | OTLP HTTP 入口（复用 DocQA 实例） |
| `AF_LANGFUSE_ALLOW_PRIVATE` | false | 非回环 endpoint 需显式置 true |
| `AF_LANGFUSE_BASE_URL` | 空 | 执行详情 traceId 外链前缀（含 project 路径）；空则纯文本 |
| `AF_GATE_RELAY_INTERVAL_MS` | 5000 | 裁决 outbox 重投间隔（引擎不可达时补偿） |
| `AF_EVAL_POLL_INTERVAL_MS` | 3000 | 评测/A-B 结果收口轮询间隔 |
| `AF_RATE_LIMIT_TRIGGER_MAX` / `AF_RATE_LIMIT_LOGIN_MAX` | 20 / 10（start-dev 设 300） | 网关固定窗口限流（次/60s/用户｜IP） |
| `AF_LEASE_TTL_MS` / `AF_LEASE_RENEW_MS` | 30000 / 10000 | 执行租约 |
| `AF_GATEWAY_BASE` | http://127.0.0.1:8080 | workflow-service → gateway |
| `AF_ENGINE_SERVICE` | http://127.0.0.1:8000 | gateway /engine 路由目标 |

仓库内无任何真实密钥；以上默认值仅供本地开发。

## 已知限制与设计边界

完整的能力边界与有意取舍以 [known-limitations.md](known-limitations.md) 为准（单一来源，避免两处维护出现矛盾）。

与前端和本轮修复直接相关的边界：

- 画布编辑器面向桌面端：宽度小于 900px 时为只读预览，不支持移动端编辑；并发编辑采用草稿 If-Match 冲突提示（重新加载或另存为新工作流），不做实时协同编辑。
- 工作流复制、导入导出、分享仍不提供；「另存为新工作流」只在草稿冲突时作为保留本地改动的入口出现。
- 画布校验是客户端即时预校验，最终仍以服务端 / 引擎校验为准；`validateDslLocal` 与后端共享主要规则（环、引用、分支完整性、子图深度），但不替代发布校验。
- 提示词疑似密钥检测是启发式提醒（常见密钥前缀 + 高熵），不阻断保存也不保证覆盖所有密钥格式；系统提示词与提示模板会随 DSL、版本快照与事件保存，不是保密位置，请把密钥放在模型连接或环境变量。
- 失败执行的「重试」依赖 `ExecutionCreated` 事件里的入参快照：事件写入前已对 PII 做过脱敏，因此重试使用脱敏后的值；没有保存入参的旧执行会提示无法重试，需回到画布重新运行。若需要严格复用原始入参，需要后端新增专门的 retry 接口或保存加密入参。
- 单节点试跑只支持根层且目标与上游均不含 loop / parallel / human_gate 的节点；其他情况按钮禁用并提示原因。
- 触发器签名：新触发器默认要求签名；第一轮修复之前创建的旧触发器保持原设置。只读成员看不到完整触发令牌与地址。
- 跨域直连部署时需配置 `AF_CORS_ALLOWED_ORIGINS`；网关 CORS 已允许 `X-Space-Id`、`If-Match` 与 Webhook 签名头，但仍推荐使用前端 nginx / Vite 同源反代以避免 Cookie SameSite 问题。
- 文档截图拍摄于较早版本，尚未重新采集（见「界面」一节的说明）。

## 目录

```
common/ agent-gateway/ workflow-service/ audit-service/   # Java 控制面
engine-api/                                              # Python 执行引擎（数据面）
frontend/                                                # Vue3 + Vue Flow
db/mysql|postgres/                                       # 迁移 + 授权 + 事件库
e2e/                                                     # API 级验收（打 gateway）
ops/ scripts/ docs/                                      # 基础设施 / 脚本 / 架构与契约
```
