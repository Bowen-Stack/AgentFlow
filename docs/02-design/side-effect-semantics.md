# ADR：AgentFlow 副作用语义与崩溃恢复取舍

> 类型：架构决策记录（ADR）｜决策日期：2026-12-14（P0-2）｜S5 文档核对补齐：2026-12-16
> 证据：《AI Agent 工程质量最终方案 S1》§2、《S4》§2、`docs/02-design/long-running-flow.md`、
> 源码 `engine-api/app/commands/base.py`、`nodes/tool.py`、`dsl/models.py`。

## 1. 背景与问题

早期实现用 `call_id = executionId/nodeKey/attempt` 同时做诊断标识和幂等键。恢复时 `attempt` 递增 →
`callId` 变化 → 同一外部副作用被再次发出。事件流（PG `execution_event`）是真相、MySQL 是投影，
但外部调用前没有 write-ahead 意图记录，崩溃窗口无法判定「到底发出去没有」。这会把「流程重放」
变成「真实世界重复扣款/重复计费」。

## 2. 决策

**① 身份分层，幂等键与 attempt 解耦：**

```text
operationId          = executionId / nodeKey                        # 稳定，与 attempt 无关
fingerprint          = sha256(canonical_json(connector, tool, params))  # 参数摘要，防同键异参
stableKey            = operationId # fingerprint                   # 唯一幂等键
attemptId / callId   = attempt 级诊断标识，绝不再用于去重
```

**② 意图先行（write-ahead intent）**：任何外部调用前先向事件流落 `SideEffectIntended`，
只有落库成功才允许发出调用。保证「已发生的外部调用都有稳定意图记录」。

**③ 持久化幂等状态机**：`INTENDED → IN_PROGRESS → COMPLETED(resultRef) / UNKNOWN`。
`COMPLETED` 有结果直接复用，不重放；`UNKNOWN` 禁止盲目重放——按能力声明选择稳定键重放、
查询或 `NEEDS_RECONCILIATION` 转人工。PG `side_effect_ledger` 的唯一约束
`(operation_id, fingerprint)` 登记首次意图，MySQL connector 账本继续承担调用侧去重；
Redis 只做加速与并发互斥。需要特别注意：**当前 QUERY_FIRST 没有独立 resultQuery 协议**，
只完成重放前账本检查并沿用稳定键调用，不能宣称「先远端查询、未命中绝不执行」。

**④ 能力声明分流恢复策略**，`tool.idempotency ∈ {IDEMPOTENT, KEY_BASED, QUERYABLE, NONE}`：

| 能力 | 恢复策略 | 可承诺边界 |
|---|---|---|
| `IDEMPOTENT`（纯读/天然幂等） | 可安全重放 | 限定范围内效果只发生一次 |
| `KEY_BASED`（幂等键/唯一约束） | 用稳定键重放 | 限定范围内效果只发生一次 |
| `QUERYABLE`（可按键查结果） | 当前先检查事件账本，再以稳定键调用；命中时返回首次结果 | 稳定键命中可对账；**独立 resultQuery 尚未实现，未命中仍可能执行** |
| `NONE`（非幂等且不可查不可补偿） | `UNKNOWN` 即 `HALT` | **诚实保留结果未知，不承诺任何保证** |

**⑤ 投影一致性**：完成事件落库与投影更新之间崩溃，靠事件折叠重建状态，不触发外部重调用。

## 3. 放弃了什么 / 为什么

- **放弃「整体 at-least-once」一句话叙事**：它对所有外部系统一刀切，既夸大了对幂等系统的保证，
  也掩盖了 `NONE` 能力下的真实未知。改为按外部系统能力的谱系表述（这是方案 §3.2 定死的口径）。
- **放弃「恰好一次」宣称**：只有在外部系统天然幂等或支持幂等键时，才能在限定范围内做到效果一次；
  不支持查询与补偿的系统无法提供该保证。
- **放弃 Redis 缓存作为正确性来源**：Redis 有 fail-open 路径，缓存过期/跨进程崩溃会击穿；
  正确性锚定在 PG 事件账本 + DB 唯一约束，Redis 降级为加速。
- **放弃 attempt 级 callId 的去重职责**：保留原格式仅为兼容历史事件与可读日志。

## 4. 验证证据（实测，不宣称未测项）

S1 五个崩溃点用真实 `InMemoryEventStore` + 可控连接器 + 外部执行计数器 + `_KillNine(BaseException)`
在精确时点模拟：`调用前`（外部 0 次）、`已执行未返回`（UNKNOWN+NONE→HALT，1 次）、
`成功但缓存未写`（事件折叠 REUSE_RESULT，1 次）、`连接器成功但完成事件未落库`（KEY_BASED 稳定键 SAFE_REPLAY，1 次）、
`完成事件已落库但投影未更新`（rebuild_state 不产生外部调用）。另有 Redis 全丢、operationId 跨 attempt 稳定、
fingerprint 排除诊断字段、同键异参拒绝四项断言。S4 §2 把上述语义串成一条长流，
7 项测试覆盖扣款/退款两个崩溃点与并发单活。

**边界（未验证）**：未做进程级真实 `kill -9` + 真 PG/Redis 的并发恢复压测；补偿是
`tool + condition + human_gate` 编排的长业务流，**不是完整 Saga/自动回滚框架**；
失败/预算耗尽/deadline 只落 `FAILED`/`TIMED_OUT`，不自动补偿（见 `known-limitations.md` 第 16 条）。

## 5. 文件时录

`docs/README.md` 设计文档索引、`README.md`「幂等与恢复」、`docs/product-guide.md`、
`docs/architecture.md` 均指向本文；`execution-engine.md` 顶部加「时效更正」注记指向本文。
