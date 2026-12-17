-- P0-2 §3.2 ③：连接器外部副作用的持久化幂等记录。
-- Redis 只做加速与并发互斥；DB 唯一约束是最终去重闸门。
-- callId 由引擎下发的是稳定键 (operationId#fingerprint)，跨崩溃恢复 attempt 不变，
-- 因此 Redis 失效后重放同一键时，这里已完成的结果可直接查回，绝不重复出网。
-- idempotency_key 即稳定 callId；唯一约束保证同键只落一条记录。
CREATE TABLE IF NOT EXISTS connector_side_effect (
  idempotency_key VARCHAR(256) NOT NULL,
  tenant_id       CHAR(36)     NOT NULL,
  connector_id    CHAR(36)     NOT NULL,
  operation       VARCHAR(128) NOT NULL,
  status          ENUM('IN_PROGRESS','COMPLETED','UNKNOWN') NOT NULL,
  result_json     JSON         NULL,
  error_code      VARCHAR(64)  NULL,
  created_at      DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at      DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (idempotency_key),
  KEY idx_cse_tenant (tenant_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
