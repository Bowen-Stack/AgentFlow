-- V028__invite_code.sql
-- 邀请码注册：管理员生成一次性/多次邀请码，新用户凭码注册并加入指定空间。
-- 只存 SHA-256 摘要；明文只在生成响应里返回一次。code_mask 仅用于后台列表打码展示。
CREATE TABLE invite_code (
  id          CHAR(36)     NOT NULL,
  code_hash   CHAR(64)     NOT NULL,
  code_mask   VARCHAR(32)  NOT NULL,
  tenant_id   CHAR(36)     NOT NULL,
  role        ENUM('OWNER','ADMIN','EDITOR','VIEWER') NOT NULL,
  max_uses    INT          NOT NULL,
  used_count  INT          NOT NULL DEFAULT 0,
  expires_at  DATETIME(3)  NOT NULL,
  created_by  CHAR(36)     NOT NULL,
  revoked     TINYINT(1)   NOT NULL DEFAULT 0,
  revoked_at  DATETIME(3)  NULL,
  created_at  DATETIME(3)  NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  UNIQUE KEY uq_invite_hash (code_hash),
  KEY idx_invite_tenant (tenant_id, created_at),
  KEY idx_invite_creator (created_by)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci;
