-- 触发器签名策略（AF3-06）：新触发器默认要求 X-AF-Signature 校验。
-- 已存在的触发器保持「签名可选」的历史行为，避免升级后打断既有 webhook 集成；
-- 只有迁移时新加列的那一刻才把存量行置 0，重放迁移不会重置后来新建的触发器。
SET @af_added = (
  SELECT COUNT(*) = 0 FROM information_schema.COLUMNS
  WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'workflow_trigger'
    AND COLUMN_NAME = 'require_signature');
SET @af_ddl = IF(@af_added,
  'ALTER TABLE workflow_trigger ADD COLUMN require_signature TINYINT(1) NOT NULL DEFAULT 1 AFTER enabled',
  'DO 0');
PREPARE af_stmt FROM @af_ddl;
EXECUTE af_stmt;
DEALLOCATE PREPARE af_stmt;

SET @af_update = IF(@af_added,
  'UPDATE workflow_trigger SET require_signature = 0',
  'DO 0');
PREPARE af_stmt FROM @af_update;
EXECUTE af_stmt;
DEALLOCATE PREPARE af_stmt;
