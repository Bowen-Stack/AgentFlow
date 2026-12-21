# 数据保留期、归档与清理

适用范围：AgentFlow MySQL 中的执行索引、节点索引、审计记录，以及引擎侧事件/节点 I/O 的保留策略说明。实现见 `workflow-service/.../retention/RetentionService.java`、`AdminRetentionController.java`，迁移见 `db/mysql/migration/V033__retention_archive.sql`。

## 1. 默认行为

| 数据 | 配置项（环境变量） | 默认 | 行为 |
|---|---|---|---|
| 执行记录 `workflow_execution` | `agentflow.retention.execution-days`（`AF_RETENTION_EXECUTION_DAYS`） | 90 天 | 仅归档**终态**（`SUCCEEDED/FAILED/CANCELLED/TIMED_OUT`）且 `created_at` 早于阈值的行：先写 `workflow_execution_archive`，再删在线行；`0` = 不清理 |
| 节点索引 `node_execution` | 同上（随所属执行） | 90 天 | 归档到 `node_execution_archive` 后删除；每批 500（`AF_RETENTION_BATCH_SIZE`） |
| 审计记录 `audit_event` | `agentflow.retention.audit-days`（`AF_RETENTION_AUDIT_DAYS`） | **0（永久保留）** | 保守策略：默认完全不清理；仅当显式设为正整数时尝试按 `occurred_at` 分批清理（见第 4 节） |
| 引擎事件 `execution_event` | `agentflow.retention.event-days`（`AF_RETENTION_EVENT_DAYS`） | 90 天 | **由 engine-api 执行**（PG 侧迁移 `V005__event_archive.sql` / `V006__event_overflow_and_vector_scope.sql`，后台任务间隔 `AF_RETENTION_SWEEP_INTERVAL_S` 默认 21600 秒）；Java 只暴露配置，不跨库删除 |
| 节点输入输出（node I/O） | `agentflow.retention.node-io-days`（`AF_RETENTION_NODE_IO_DAYS`） | 90 天 | **由 engine-api 执行**；Java 侧不持有节点 I/O 原文；每个 `NodeCompleted` 都会写 `node_io(OUT)`（不只溢出事件），与事件同保留期归档到 `node_io_archive` |

其他配置：

- `agentflow.retention.enabled` / `AF_RETENTION_ENABLED`（默认 `true`）
- `agentflow.retention.cron` / `AF_RETENTION_CRON`（默认 `0 15 3 * * *`，每天 03:15）
- 手动触发：平台管理员调用 `POST /api/v1/admin/retention/run`，返回各步骤计数（`nodesArchived` / `executionsArchived` / `nodesDeleted` / `executionsDeleted` / `auditDeleted` 等）。

## 2. 归档表

- `workflow_execution_archive`：保留原执行行字段 + `archived_at`。
- `node_execution_archive`：保留原节点行字段 + `archived_at`。
- 归档表本身目前不自动清理；如需二次保留期限，可在业务确认后对归档表做独立归档/导出（例如按 `archived_at` 导出后删除）。归档表带 `idx_wa_archived` / `idx_nea_archived` 索引。

## 3. 执行流程与一致性

`RetentionService` 每轮在单个连接上按批循环：

1. 把属于过期终态的节点行 `INSERT IGNORE INTO node_execution_archive`；
2. 把过期终态执行行 `INSERT IGNORE INTO workflow_execution_archive`；
3. `DELETE FROM node_execution WHERE id IN (SELECT id FROM (SELECT id FROM node_execution_archive LIMIT ?) doomed)`；
4. `DELETE FROM workflow_execution WHERE id IN (SELECT id FROM (SELECT id FROM workflow_execution_archive LIMIT ?) doomed)`。

所有插入使用 `INSERT IGNORE` + `NOT EXISTS`，删除只删已归档的 id，重复执行/中断重跑幂等。注意：`/api/v1/executions`、`/api/v1/executions/{id}` 与用量统计查询在线表，超过保留期的执行仅在归档表中可查。

## 4. 审计记录清理（需 DBA 配合）

`audit_event` 设计上 append-only：`trg_ae_no_delete` 触发器拒绝 DELETE，且 `least-privilege.sql` 只授予 `SELECT, INSERT`。因此：

- 默认 `audit-days=0`，任务不触碰审计表；
- 即使把 `audit-days` 设为正数，在未做下列 DBA 变更前 `DELETE` 会被拒绝，`RetentionService` 只记录一次 WARN 并返回 `auditDeleted=0`，不影响其它数据保留步骤，也不会破坏审计。
- 如确需按保留期清理审计（例如法务/合规要求），请先备份，再由 DBA 评估并显式执行：
  1. `DROP TRIGGER IF EXISTS trg_ae_no_delete;`
  2. 视需要授予业务账号 `DELETE` 权限（或直接以 DBA 账号手工按 `occurred_at` 分批删除/归档后导出）；
  3. 设置 `AF_RETENTION_AUDIT_DAYS=<天数>` 并观察 `auditDeleted`；
  4. 建议把删除前的记录导出到对象存储留档，而不是直接丢弃。

## 5. 验证与回滚

- 演练：先在测试库调用 `POST /api/v1/admin/retention/run`（或把 `AF_RETENTION_EXECUTION_DAYS` 临时设小），核对 `*_archive` 行数与在线表减少量一致、`workflow_execution` 中不再有被删 id、接口列表/统计不受异常影响。
- 回滚：归档表数据可回灌到在线表（按列 `INSERT IGNORE INTO workflow_execution SELECT ... FROM workflow_execution_archive WHERE ...`）；清理任务本身无不可逆 DDL。
- 引擎侧事件/节点 I/O/溢出事件/副作用账本由 engine-api 的 `RetentionWorker` 按 `AF_RETENTION_EVENT_DAYS` / `AF_RETENTION_NODE_IO_DAYS`（默认 90，0 = 不清理）定期归档到 `*_archive` 表，只处理已终态且超期的执行；Java 服务不触碰 PG。
