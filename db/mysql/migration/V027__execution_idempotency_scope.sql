-- 幂等键作用域（AF3-11）：从「租户 + 幂等键」改为「租户 + 工作流 + 幂等键」，
-- 并记录请求参数摘要；同键不同参数应返回 409 而不是回放旧结果。
-- 新唯一索引比旧索引更宽松，存量数据不会冲突；已有行的 request_digest 为 NULL，
-- 视为迁移前记录，继续按幂等回放兼容。
SET @af_added = (
  SELECT COUNT(*) = 0 FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'workflow_execution'
    AND COLUMN_NAME = 'request_digest');
SET @af_ddl = IF(@af_added,
  'ALTER TABLE workflow_execution ADD COLUMN request_digest CHAR(64) NULL AFTER idempotency_key',
  'DO 0');
PREPARE af_stmt FROM @af_ddl;
EXECUTE af_stmt;
DEALLOCATE PREPARE af_stmt;

SET @af_drop = (
  SELECT IF(
    EXISTS(SELECT 1 FROM information_schema.STATISTICS
           WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'workflow_execution'
             AND INDEX_NAME = 'uq_we_tenant_idem'),
    'ALTER TABLE workflow_execution DROP INDEX uq_we_tenant_idem',
    'DO 0'));
PREPARE af_stmt FROM @af_drop;
EXECUTE af_stmt;
DEALLOCATE PREPARE af_stmt;

SET @af_new = (
  SELECT IF(
    EXISTS(SELECT 1 FROM information_schema.STATISTICS
           WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'workflow_execution'
             AND INDEX_NAME = 'uq_we_tenant_def_idem'),
    'DO 0',
    'ALTER TABLE workflow_execution ADD UNIQUE KEY uq_we_tenant_def_idem (tenant_id, definition_id, idempotency_key)'));
PREPARE af_stmt FROM @af_new;
EXECUTE af_stmt;
DEALLOCATE PREPARE af_stmt;
