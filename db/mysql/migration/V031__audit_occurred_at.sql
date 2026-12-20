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

-- V004 给 audit_event 装了 append-only 守卫（trg_ae_no_update / trg_ae_no_delete），
-- 任何 UPDATE 都会被拒绝，回填历史行也不例外。回填属于结构迁移而不是业务改写。
--
-- 与 V019 相同的「先建后删」：DDL 隐式提交，若先删后建而重建失败，审计保护会永久丢失。
-- 因此回填期间由一个临时守卫接管，任何时刻 audit_event 上都至少有一个 UPDATE 守卫：
-- 1) 先建临时守卫 trg_ae_no_update_af31：只放行「occurred_at 由 NULL 填成 created_at」
--    的回填，其余 UPDATE 仍然拒绝；
-- 2) 再移除 V004 的严格守卫；
-- 3) 执行回填；
-- 4) 回填完成后按 V004 的原始定义恢复严格守卫，再移除临时守卫。
-- 最终状态与 V004 完全一致。重放时临时守卫重新建立并同样被移除，结果不变。
DELIMITER $$
CREATE TRIGGER IF NOT EXISTS trg_ae_no_update_af31 BEFORE UPDATE ON audit_event
FOR EACH ROW
BEGIN
  IF NOT (OLD.occurred_at IS NULL AND NEW.occurred_at <=> OLD.created_at) THEN
    SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'AUD-APPENDONLY-001';
  END IF;
END$$
DELIMITER ;

DROP TRIGGER IF EXISTS trg_ae_no_update;

UPDATE audit_event SET occurred_at = created_at WHERE occurred_at IS NULL;

DELIMITER $$
CREATE TRIGGER IF NOT EXISTS trg_ae_no_update BEFORE UPDATE ON audit_event
FOR EACH ROW
BEGIN
  SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'AUD-APPENDONLY-001';
END$$
DELIMITER ;

DROP TRIGGER IF EXISTS trg_ae_no_update_af31;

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