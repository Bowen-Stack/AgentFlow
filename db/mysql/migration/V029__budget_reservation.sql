-- V029__budget_reservation.sql
-- 月度预算的原子预占（AF3-07）。
--
-- 旧实现是「先读账本、再创建执行、事后记账」：并发触发时多个请求可以同时通过检查，
-- 新租户没有账本行时检查直接跳过，子空间的执行也不计入上级空间。
--
-- 这里给账本拆出「已结算用量（calls_used / tokens_used）」与「在途预占
-- （reserved_calls / reserved_tokens）」两组列：创建执行时在同一个事务里为租户及其
-- 所有祖先空间原子预占「1 次调用 + 估计 token」，任一层额度不足即整体回滚并拒绝；
-- 执行落终态或派发失败时按实际用量结算（NodeCompleted 照常累加实际调用与 token，
-- 结算只释放预占，不重复扣减）。
--
-- 限额来源：tenant_limit 保存管理员为租户设置的独立限额（0 表示沿用/无上限由上层决定）；
-- budget_ledger 行在首次预占、记账或管理员修改限额时按「租户限额表 → 全局配置」初始化，
-- 管理员修改限额时同步更新当月已存在的账本行。
SET @af_ddl = (
  SELECT IF(
    EXISTS(SELECT 1 FROM information_schema.COLUMNS
           WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'budget_ledger'
             AND COLUMN_NAME = 'reserved_calls'),
    'DO 0',
    'ALTER TABLE budget_ledger ADD COLUMN reserved_calls INT NOT NULL DEFAULT 0 AFTER tokens_used'));
PREPARE af_stmt FROM @af_ddl;
EXECUTE af_stmt;
DEALLOCATE PREPARE af_stmt;

SET @af_ddl = (
  SELECT IF(
    EXISTS(SELECT 1 FROM information_schema.COLUMNS
           WHERE TABLE_SCHEMA = DATABASE() AND TABLE_NAME = 'budget_ledger'
             AND COLUMN_NAME = 'reserved_tokens'),
    'DO 0',
    'ALTER TABLE budget_ledger ADD COLUMN reserved_tokens BIGINT NOT NULL DEFAULT 0 AFTER reserved_calls'));
PREPARE af_stmt FROM @af_ddl;
EXECUTE af_stmt;
DEALLOCATE PREPARE af_stmt;

CREATE TABLE IF NOT EXISTS tenant_limit (
  tenant_id    CHAR(36)    NOT NULL,
  call_limit   INT         NOT NULL DEFAULT 0,
  token_limit  BIGINT      NOT NULL DEFAULT 0,
  updated_by   CHAR(36)    NULL,
  updated_at   DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (tenant_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 每次预占一行：预占与释放（结算）都只对 ACTIVE 行生效，崩溃重放/重复终态事件
-- 不会把同一笔预占释放两次，从而不会出现「负预占」导致额度被放大。
CREATE TABLE IF NOT EXISTS budget_reservation (
  id               VARCHAR(64)  NOT NULL,
  tenant_id        CHAR(36)     NOT NULL,
  period           CHAR(7)      NOT NULL,
  kind             ENUM('EXECUTION','PREVIEW') NOT NULL DEFAULT 'EXECUTION',
  execution_id     VARCHAR(64)  NULL,
  reserved_calls   INT          NOT NULL DEFAULT 0,
  reserved_tokens  BIGINT       NOT NULL DEFAULT 0,
  status           ENUM('ACTIVE','SETTLED') NOT NULL DEFAULT 'ACTIVE',
  created_at       DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  settled_at       DATETIME(3)  NULL,
  PRIMARY KEY (id),
  KEY idx_br_execution (execution_id),
  KEY idx_br_status_created (status, created_at),
  KEY idx_br_tenant_period (tenant_id, period)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

-- 管理员修改租户限额后，当月已存在的账本记录同步更新；没有记录时以 0 用量建一行，
-- 让管理端与后续预占都立刻看到新限额。
-- （具体更新由应用层执行；此处只负责结构。）