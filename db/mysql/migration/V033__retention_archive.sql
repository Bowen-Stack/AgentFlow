-- V033__retention_archive.sql
-- AF3-38：执行记录保留期与归档。
--
-- 执行索引/节点索引会随运行时间无限增长。保留任务按配置天数把过期的执行记录与节点行
-- 归档到 *_archive 表（保留原始字段，默认保留期 0 = 不清理），再从在线表删除；
-- 审计记录默认不清理，只提供配置（audit_event 有 append-only 触发器，清理需要显式
-- 开启并先由 DBA 按升级文档移除触发器）。
CREATE TABLE IF NOT EXISTS workflow_execution_archive (
  seq           BIGINT       NOT NULL,
  id            CHAR(36)     NOT NULL,
  definition_id CHAR(36)     NOT NULL,
  version_id    CHAR(36)     NOT NULL,
  tenant_id     CHAR(36)     NOT NULL,
  triggered_by  CHAR(36)     NOT NULL,
  status        VARCHAR(32)  NOT NULL,
  idempotency_key VARCHAR(128) NOT NULL,
  trace_id      VARCHAR(64)  NOT NULL,
  token_budget  INT          NULL,
  max_steps     INT          NULL,
  deadline_at   DATETIME(3)  NULL,
  token_used    INT          NOT NULL DEFAULT 0,
  steps_used    INT          NOT NULL DEFAULT 0,
  error_code    VARCHAR(64)  NULL,
  started_at    DATETIME(3)  NULL,
  finished_at   DATETIME(3)  NULL,
  created_at    DATETIME(3)  NOT NULL,
  request_digest CHAR(64)    NULL,
  archived_at   DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  KEY idx_wea_archived (archived_at),
  KEY idx_wea_tenant_created (tenant_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;

CREATE TABLE IF NOT EXISTS node_execution_archive (
  seq           BIGINT       NOT NULL,
  id            CHAR(36)     NOT NULL,
  execution_id  CHAR(36)     NOT NULL,
  node_key      VARCHAR(160) NOT NULL,
  display_order INT          NOT NULL,
  status        VARCHAR(32)  NOT NULL,
  attempt       INT          NOT NULL DEFAULT 0,
  input_digest  CHAR(64)     NULL,
  output_digest CHAR(64)     NULL,
  token_used    INT          NOT NULL DEFAULT 0,
  latency_ms    INT          NULL,
  model         VARCHAR(128) NULL,
  retry_count   INT          NOT NULL DEFAULT 0,
  error_code    VARCHAR(64)  NULL,
  error_message VARCHAR(2000) NULL,
  started_at    DATETIME(3)  NULL,
  finished_at   DATETIME(3)  NULL,
  created_at    DATETIME(3)  NOT NULL,
  archived_at   DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  KEY idx_nea_execution (execution_id),
  KEY idx_nea_archived (archived_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;