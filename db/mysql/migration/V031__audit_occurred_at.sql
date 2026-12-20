-- V031__audit_occurred_at.sql
-- AF3-28：审计事件实际发生时间。
--
-- audit_event.created_at 记录的是审计服务「落库时间」：MQ 积压、outbox 降级重投会让它
-- 比事件真正发生晚几分钟到几小时，事故时间线因此失真。消息体里早已带 occurredAt，
-- 但建表与写入 SQL 都没有保存。这里新增 occurred_at 并回填历史行（用 created_at 近似），
-- 同时补一个按时间清理用的索引（审计默认不清理，仅提供配置）。
SET @af_ddl = (
  SELECT IF(
    EXISTS(SELECT 1 FROM information_schema.COLUMNS
           WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'audit_event'
             AND COLUMN_NAME = 'occurred_at'),
    'DO 0',
    'ALTER TABLE audit_event ADD COLUMN occurred_at DATETIME(3) NULL AFTER latency_ms'));
PREPARE af_stmt FROM @af_ddl;
EXECUTE af_stmt;
DEALLOCATE PREPARE af_stmt;

UPDATE audit_event SET occurred_at = created_at WHERE occurred_at IS NULL;

SET @af_ddl = (
  SELECT IF(
    EXISTS(SELECT 1 FROM information_schema.STATISTICS
           WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'audit_event'
             AND INDEX_NAME = 'idx_ae_occurred'),
    'DO 0',
    'ALTER TABLE audit_event ADD KEY idx_ae_occurred (occurred_at)'));
PREPARE af_stmt FROM @af_ddl;
EXECUTE af_stmt;
DEALLOCATE PREPARE af_stmt;