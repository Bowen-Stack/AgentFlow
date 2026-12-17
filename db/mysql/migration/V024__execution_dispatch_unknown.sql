-- V024__execution_dispatch_unknown.sql
-- 派发读超时（DISPATCH_UNKNOWN）是「结果未知、等待对账」的中间态，不是终态。
-- V006 把 workflow_execution.status 扩成 7 个值但漏了它：旧 ENUM 下写入会报错/截断，
-- 读超时时无法把执行标成待对账，只能误记成 FAILED 或卡在 PENDING。
-- 只扩展 ENUM 取值，不修改默认值，也不改任何历史迁移文件（Flyway 不可变纪律）。
ALTER TABLE workflow_execution
  MODIFY status ENUM('PENDING','RUNNING','SUSPENDED','SUCCEEDED','FAILED','CANCELLED','TIMED_OUT','DISPATCH_UNKNOWN')
  NOT NULL DEFAULT 'PENDING';
