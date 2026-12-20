-- V032__connector_side_effect_lease.sql
-- AF3-19：外部调用状态记录可能永久停在「进行中」。
--
-- IN_PROGRESS 行原本没有时间戳/租约：进程在出网过程中崩溃后，同一 callId 的重试
-- 永远看到 IN_PROGRESS（CONN-INFLIGHT），该外部调用此后一直被拒绝。
-- 这里给在途记录加租约到期时间：默认 120 秒（可配置），到期仍未完成由下一次 acquire
-- 或定时回收任务原子转为 UNKNOWN（结果未知，需人工对账），管理员可通过管理端接口
-- 查询与处置（标记未知 / 标记完成 / 删除以允许重新调用）。
SET @af_ddl = (
  SELECT IF(
    EXISTS(SELECT 1 FROM information_schema.COLUMNS
           WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'connector_side_effect'
             AND COLUMN_NAME = 'lease_expires_at'),
    'DO 0',
    'ALTER TABLE connector_side_effect ADD COLUMN lease_expires_at DATETIME(3) NULL AFTER error_code'));
PREPARE af_stmt FROM @af_ddl;
EXECUTE af_stmt;
DEALLOCATE PREPARE af_stmt;

UPDATE connector_side_effect
  SET lease_expires_at = DATE_ADD(updated_at, INTERVAL 120 SECOND)
  WHERE status = 'IN_PROGRESS' AND lease_expires_at IS NULL;

SET @af_ddl = (
  SELECT IF(
    EXISTS(SELECT 1 FROM information_schema.STATISTICS
           WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'connector_side_effect'
             AND INDEX_NAME = 'idx_cse_status_lease'),
    'DO 0',
    'ALTER TABLE connector_side_effect ADD KEY idx_cse_status_lease (status, lease_expires_at)'));
PREPARE af_stmt FROM @af_ddl;
EXECUTE af_stmt;
DEALLOCATE PREPARE af_stmt;