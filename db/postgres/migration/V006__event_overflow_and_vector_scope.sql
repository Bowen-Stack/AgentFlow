-- V006 事件溢出独立存储 + 知识库向量租户复合主键
-- 事件溢出原先只写 node_io(OUT, node_key)，同一节点的不同类事件互相覆盖，
-- 重放按节点回填会串到别的事件上；这里按 (execution_id, event_seq) 精确保存。
CREATE TABLE IF NOT EXISTS event_overflow (
  execution_id  UUID        NOT NULL,
  event_seq     BIGINT      NOT NULL,
  payload       JSONB       NOT NULL,
  content_hash  TEXT        NOT NULL,
  created_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
  PRIMARY KEY (execution_id, event_seq)
);
CREATE INDEX IF NOT EXISTS idx_event_overflow_exec ON event_overflow (execution_id);

CREATE TABLE IF NOT EXISTS event_overflow_archive (
  LIKE event_overflow INCLUDING DEFAULTS
);
CREATE INDEX IF NOT EXISTS idx_event_overflow_archive_exec
  ON event_overflow_archive (execution_id);

-- 向量表主键加入 tenant_id：不同租户出现相同 chunk_id 时不会互相覆盖，
-- 同时 upsert 重新写入时按 (tenant_id, chunk_id, model) 更新 kb_id/document_id 归属。
DO $$
DECLARE
  pk_name TEXT;
  pk_cols TEXT;
BEGIN
  SELECT c.conname,
         string_agg(a.attname, ',' ORDER BY k.ordinality)
    INTO pk_name, pk_cols
  FROM pg_constraint c
  JOIN unnest(c.conkey) WITH ORDINALITY AS k(attnum, ordinality) ON true
  JOIN pg_attribute a ON a.attrelid = c.conrelid AND a.attnum = k.attnum
  WHERE c.conrelid = 'knowledge_chunk_embedding'::regclass AND c.contype = 'p'
  GROUP BY c.conname;
  IF pk_cols IS DISTINCT FROM 'tenant_id,chunk_id,model' THEN
    IF pk_name IS NOT NULL THEN
      EXECUTE format('ALTER TABLE knowledge_chunk_embedding DROP CONSTRAINT %I', pk_name);
    END IF;
    ALTER TABLE knowledge_chunk_embedding
      ADD CONSTRAINT knowledge_chunk_embedding_pkey PRIMARY KEY (tenant_id, chunk_id, model);
  END IF;
END $$;

CREATE INDEX IF NOT EXISTS idx_kce_document
  ON knowledge_chunk_embedding (tenant_id, kb_id, document_id, model);
