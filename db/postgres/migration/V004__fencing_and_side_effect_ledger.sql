-- V004 执行 writer fencing + 副作用持久账本约束
-- fencing_token 是同一次租约获取的 epoch；同一 worker 可写多条同 epoch 事件，
-- 较旧 epoch 一律由 EventStore.append 拒绝，避免租约丢失后的迟到完成事件。
ALTER TABLE execution_event ADD COLUMN fencing_token BIGINT NOT NULL DEFAULT 0;

-- 独立账本表而非在历史 JSON 事件上直接建表达式唯一索引：既有版本可能已含
-- 合法重试留下的重复 INTENDED，直接建索引会让升级失败；新写入由引擎同事务登记。
CREATE TABLE side_effect_ledger (
  operation_id   TEXT NOT NULL,
  fingerprint    TEXT NOT NULL,
  execution_id   UUID NOT NULL,
  first_event_seq BIGINT NOT NULL REFERENCES execution_event(seq),
  created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
  PRIMARY KEY (operation_id, fingerprint)
);
CREATE INDEX idx_side_effect_ledger_execution ON side_effect_ledger(execution_id);
