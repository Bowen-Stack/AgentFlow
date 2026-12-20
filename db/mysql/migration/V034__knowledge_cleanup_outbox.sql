-- V034__knowledge_cleanup_outbox.sql
-- AF3-16：删除知识库文档/知识库后主动清理引擎侧向量。
--
-- 引擎侧（PostgreSQL knowledge_chunk_embedding）按 content hash 懒索引；旧行为只在下次
-- 检索同一知识库时才对账，删除后原文与向量长期残留。现在删除时在同一事务里写一条
-- outbox，由后台 relay 调用引擎清理接口（POST /engine/internal/knowledge/vectors/delete），
-- 失败按退避重试；管理员可查询与手动重试。
CREATE TABLE IF NOT EXISTS knowledge_cleanup_outbox (
  id             CHAR(36)     NOT NULL,
  tenant_id      CHAR(36)     NOT NULL,
  kb_id          CHAR(36)     NULL,
  document_id    CHAR(36)     NULL,
  reason         VARCHAR(24)  NOT NULL DEFAULT 'DELETE',
  status         ENUM('PENDING','DONE','FAILED') NOT NULL DEFAULT 'PENDING',
  attempts       INT          NOT NULL DEFAULT 0,
  next_attempt_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  last_error     VARCHAR(500) NULL,
  created_at     DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at     DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  KEY idx_kco_due (status, next_attempt_at),
  KEY idx_kco_tenant (tenant_id, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;