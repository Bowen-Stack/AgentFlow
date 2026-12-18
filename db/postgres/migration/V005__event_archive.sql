-- V005 事件表归档区（）
-- execution_event 只增不减会持续膨胀；按月归档由 app/db/archive.py 以批事务执行：
-- 终态且超过保留期的执行，其事件/副作用账本/node_io/spec/tracker 迁入 *_archive 表，
-- 主表只保留活跃与近期执行，read_all/read_page 的查询规模随之收敛。
-- 归档表刻意不建 side_effect_ledger 的外键，避免迁出父表事件时被旧外键阻塞。

CREATE TABLE IF NOT EXISTS execution_event_archive (
  LIKE execution_event INCLUDING CONSTRAINTS INCLUDING INDEXES
);
CREATE INDEX IF NOT EXISTS idx_ee_archive_created ON execution_event_archive (created_at);
CREATE INDEX IF NOT EXISTS idx_ee_archive_exec ON execution_event_archive (execution_id, seq);

CREATE TABLE IF NOT EXISTS side_effect_ledger_archive (
  LIKE side_effect_ledger INCLUDING DEFAULTS
);
CREATE INDEX IF NOT EXISTS idx_sel_archive_exec
  ON side_effect_ledger_archive (execution_id);

CREATE TABLE IF NOT EXISTS node_io_archive (
  LIKE node_io INCLUDING DEFAULTS
);
CREATE INDEX IF NOT EXISTS idx_node_io_archive_exec ON node_io_archive (execution_id);

CREATE TABLE IF NOT EXISTS execution_spec_archive (
  LIKE execution_spec INCLUDING DEFAULTS
);

CREATE TABLE IF NOT EXISTS execution_tracker_archive (
  LIKE execution_tracker INCLUDING DEFAULTS
);
