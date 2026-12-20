-- V030__projector_dead_letter.sql
-- AF3-24：事件投影的单条失败隔离。
--
-- 旧实现整批事件在一个事务里：任意一条事件抛出异常（脏数据、映射错误）会让整批回滚，
-- 游标无法前进，所有租户的状态写回一起卡住。现在逐条事件独立事务投影，失败的事件
-- 写入本表（保留原始事件与失败原因，供人工排查/修复后重放），游标照常越过它，
-- 其余事件不受影响。
CREATE TABLE IF NOT EXISTS projector_dead_letter (
  event_seq      BIGINT       NOT NULL,
  execution_id   VARCHAR(64)  NULL,
  event_type     VARCHAR(64)  NULL,
  node_key       VARCHAR(160) NULL,
  payload_json   JSON         NULL,
  error_message  VARCHAR(1000) NULL,
  attempts       INT          NOT NULL DEFAULT 1,
  created_at     DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  last_failed_at DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (event_seq),
  KEY idx_pdl_created (created_at),
  KEY idx_pdl_execution (execution_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;