# 长运行业务流：决策 → 副作用 → 审批 → 恢复 → 对账 → 补偿

> S4-4 设计记录。对应最终方案 §6.1「把事件溯源 / checkpoint / 投影一致性 / 并发恢复讲透」。
> 本文只描述**已经跑过的能力**，不把引擎包装成自主 Agent。

## 1. 定位与红线

- AgentFlow 是**确定性 DAG 工作流引擎**：节点、边、分支在 DSL 里静态声明；本文长流中的
  `llm` 节点只输出 JSON 决策，随后仍按静态边流转。`agent` 节点另有受步数约束的自主选工具
  循环，但同样不能动态增删 DAG 节点；本文不把长流包装成模型自主规划。
- 补偿与对账**不是新增 DSL 节点类型**：由现有 `tool` + `condition` + `human_gate` 编排。
  这是刻意的边界——S4 停手信号明确禁止「新增节点类型与页面」。
- 引擎侧验证使用确定性替身（`_DecisionProvider` / `_PayConnector` + fakeredis），
  被测对象是引擎语义（事件折叠、幂等、租约、投影），**不宣称验证真实模型质量或支付网关行为**。

## 2. 一条完整长流的拓扑

```
start → decide(llm,JSON) → charge(tool,KEY_BASED) → gate(human_gate)
  ├─ approved → settle(tool,KEY_BASED) → recon(tool,QUERYABLE) → check(condition)
  │     ├─ ok       → end_ok      （对账一致，落 COMPLETED）
  │     └─ mismatch → refund(tool,KEY_BASED) → end_comp（对账驱动补偿）
  └─ rejected → refund(tool,KEY_BASED) → end_comp（审批拒绝 → 补偿）
```

- `decide` 的 `parsed.amount` 直接渲染进 `charge.paramsMapping`；
  `charge.output.result.txn` 再渲染进 `settle` / `refund`，构成决策→副作用→履约的显式数据链。
- `check` 的 `when` 是受限表达式 `nodes.recon.output.result.status == "SETTLED"`；
  未命中分支及其下游标 `NODE_SKIPPED`，汇聚节点（refund）只要有一条激活入边就执行。
- `refund` 由 `gate:rejected` 与 `check:mismatch` 两条分支汇聚，因此"补偿"覆盖**拒批**与
  **对账不一致**两种触发源，而正常完成路径不会调用退款。
- DSL 通过 `validate_dsl`，且同一条 DSL 被全部 7 个测试复用；没有为某个故障场景改写拓扑。

## 3. 事件溯源、checkpoint 与状态折叠

- 事件是唯一真相：`ExecutionState.apply()` 逐事件折叠出 `status` / `nodes` / `variables` /
  `token_used` / `steps_used`；`version == 事件总数`。
- `NODE_COMPLETED.output` 保存节点完整输出；`EXECUTION_CREATED.initialVariables`（脱敏后）与
  `CHECKPOINT_CREATED.variablesSnapshot` 深拷贝变量，事件流是恢复的唯一来源，旧事件流在缺失
  `initialVariables` 时回退 `ExecuteRequest.initial_variables`。start/transform/subworkflow 的
  完成输出在折叠时写回变量，所以首个 checkpoint 之前崩溃也不会丢初始变量与默认值。
- 恢复入口 `rebuild_state_hydrated()` 先按 `_overflow` 标记从 `node_io(OUT)` 回填超大载荷，再折叠。
  **重放只读事件，不会重发任何 Command**（`app/engine/replay.py` 顶部契约）。
- 测试断言：每个完整跑完的场景里，重建状态的 status / token / 节点状态与增量执行状态一致；
  `charge` 的完成输出可被下游模板解析（含恢复后的 `_replayed` 标记）。

## 4. 崩溃恢复与副作用幂等

稳定键分层在 P0-2 已落地：外部执行使用 `(operationId, fingerprint)` 推导的 `callId`，
attempt 级标识只做诊断；调用前先落 `SIDE_EFFECT_INTENDED`，成功后落 `SIDE_EFFECT_COMPLETED`。
崩溃恢复时折叠 `IdempotencyLedger`：`COMPLETED` → `REUSE_RESULT`，`INTENDED/UNKNOWN` +
`KEY_BASED` → `SAFE_REPLAY`，`NONE` → `HALT`。

长流里注入了两个**真实进程中段**的 kill -9（用 `BaseException` 子类，不被 `except Exception`
吞掉，也不掀翻 pytest 事件循环）：

| 崩溃点 | 注入位置 | 恢复后断言 |
|---|---|---|
| `crash_after={"charge": 1}` | 外部扣款已写入连接器去重缓存，引擎完成事件未落库 | 新 worker `submit(spec)` 返回 `resumed=True`；`charge` 外部计数仍为 1；决策节点不重跑；`charge` attempt 为 `[1,2]` |
| `crash_after={"refund": 1}` | 已外部退款、响应未交付引擎 | 恢复后退款仍只发生 1 次；`SIDE_EFFECT_INTENDED` 2 条（两次 attempt），`SIDE_EFFECT_COMPLETED` 1 条；终态是 `COMPENSATED` |

新 worker 用**全新的连接器实例**（无本地状态），只有 Redis 去重缓存与事件库是共享的——这正是
"进程崩了、缓存/事件还在"的最小可信模型。同时明确边界：`QUERYABLE` 的 `recon` 在本替身里由
稳定键命中缓存返回同样结果，真实 connector-service 的 `resultQuery` 端点仍是后续能力。

## 5. 并发恢复与裁决单活

- 两个 worker 对同一 `executionId` 同时 `submit`：租约 `af:lease:{eid}` 的 `SET NX` 只有一个赢家，
  另一个返回带 `note` 的 `RUNNING`。事件流只有 1 条 `ExecutionCreated`，扣款/履约各 1 次。
- 两个 worker 同时 `resolve_gate(APPROVED)`：`resolve_gate` 先重建状态、再取租约、在租约内**重新折叠**
  事件并二次检查 gate 是否已裁决；结果只有一个 `RESOLVED`，其余为 `ALREADY_RESOLVED` /
  `ALREADY_TERMINAL` / `BUSY`。事件流只有 1 条 `GateResolved` 与 1 条终态。
- 这是"执行级单活 + 裁决幂等"，不是全局分布式事务；租约是效率优化，正确性依赖事件账本与稳定键。

## 6. 结果对账与补偿语义

- 对账是**业务判定**而非引擎原语：`recon` 从外部账本读回真实状态，`check` 用受限表达式比较；
  不一致时条件边把流程路由到 `refund`，而不是自动回滚已发生的副作用。
- 补偿操作本身是普通 `tool` 节点（`KEY_BASED`）：它享有与扣款同样的意图先行、稳定键去重、
  崩溃恢复复用；因此"补偿只执行一次"由同一套幂等语义保证，没有第二套补偿框架。
- 拒批与对账不一致都汇聚到同一个 `refund` 节点，最终 `end_comp` 输出 `outcome=COMPENSATED`
  与 `refundTxn`，可被审计直接检索。
- **未覆盖的边界**（不夸大）：节点永久失败 / 预算耗尽 / deadline 超时会让执行落 `FAILED` /
  `TIMED_OUT`，当前**不会自动触发补偿**；`NONE` 能力的工具在结果 `UNKNOWN` 时硬停转人工，
  也不能自动补偿；补偿操作没有跨系统事务语义，只能靠幂等键 + 对账收敛。这些属于后续能力，
  不因为这条演练就宣称"完整 Saga 框架"。

## 7. 投影一致性

- 定义：MySQL 里的执行索引 / 节点行 / 成本账本 / 审批待办是**派生视图**；真相仍是 PG 事件流。
  Java `ProjectorWriter.writeBatch()` 在一个事务里写投影并推进 `projector_cursor`，并按事件 seq
  用 `budget_ledger_seen.claim()` 去重成本累加（SQL 层细节由 `ProjectorWriterTest` 覆盖）。
- 引擎侧用 `_Projection`（测试内）按同一映射规则折叠真实长流事件：终态不被迟到事件回写；
  节点行键为 `(executionId, nodeKey, attempt)`；成本按 seq 只累加一次；游标 = 批内最大 seq。
- 验证三类一致性：
  1. **同源收敛**：`_Projection` 的执行状态、token 合计、节点最新状态与 `rebuild_state_hydrated`
     及 `ExecutionCompleted` 载荷一致；审批待办从 `PENDING` 收敛到 `APPROVED/REJECTED`。
  2. **至少一次投递**：整批事件重投一次，投影快照不变（成本不重复累加）。
  3. **崩溃点后续读**：投影到一半丢弃未提交批次（游标不动），从 `seq > cursor` 续读，
     结果与一次性投影完全相同；半批提交被显式断言为不一致，证明游标+事务是必要而非装饰。

## 8. 执行记录（2026-12-16）

命令（engine-api 目录，无 PG/Redis 依赖）：

```
.venv/Scripts/python.exe -m pytest tests/unit/test_long_running_compensation.py --no-cov -p no:logging -q
```

结果：**7 passed in 1.03s**；`.venv/Scripts/python.exe -m ruff format/check` 通过。
7 个用例：批准+对账一致、扣款崩溃恢复、拒批补偿、对账不一致补偿、补偿自身崩溃恢复、
并发 submit + 并发裁决单活、投影游标续读/重投幂等。关键断言与数字见测试源码与本文 §4–§7。

Java 侧 `ProjectorWriterTest` 本轮联网重跑通过：14 tests / 0 errors / 0 failures
（`workflow-service/target/surefire-reports/TEST-com.agentflow.workflow.projector.ProjectorWriterTest.xml`，
命令日志 `logs/s4-projector-test-online2.log`）。离线模式因缺少 `jacoco-maven-plugin` 离线制品未启动，
不是测试失败。近三轮全量引擎单测 `418 passed`（含新增 7 项，覆盖率 81.55%），无回归。

## 9. 复现与后续

- 全部替身只在 `tests/support/mocks.py` 与本测试文件内，产品装配不变；`make_stack` 的
  `tool_executor` 注入点无需改产品代码。
- 后续若要真正的"动态补偿编排 / Saga 状态机 / resultQuery 端点"，应作为独立能力重新预注册
  与评测，不在这条演练里顺手加节点类型或页面。
