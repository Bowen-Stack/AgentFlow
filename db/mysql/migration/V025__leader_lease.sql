-- V025__leader_lease.sql
-- 后台轮询（事件投影、执行看护等）的数据库选主租约。
-- 旧实现用 Redis SETNX 尽力租约，GET 与 SETNX 之间的竞态会让两个副本同时认为自己持有锁，
-- 且 Redis 故障时 fail-open，多副本下会产生重复劳动甚至重复写账本。
-- 这里以 MySQL 单行记录做条件更新（holder + 过期时间），同一个 key 同一时刻只有一个持有者；
-- 应用时钟不参与判断，统一用数据库 NOW(3)，避免副本间时钟偏移导致误抢占。
CREATE TABLE leader_lease (
  lease_key  VARCHAR(128) NOT NULL,
  holder_id  VARCHAR(64)  NOT NULL,
  expires_at DATETIME(3)  NOT NULL,
  PRIMARY KEY (lease_key)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci;
