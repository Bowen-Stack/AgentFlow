-- AF4-07：限额语义调整——旧口径 0 表示「不限」，新口径 -1 表示「不限」、0 表示「额度为零（禁止）」。
-- 升级时把历史上按旧口径写入的 0 迁移为 -1，避免升级后原有「不限」租户被意外清零。
UPDATE tenant_limit SET call_limit = -1 WHERE call_limit = 0;
UPDATE tenant_limit SET token_limit = -1 WHERE token_limit = 0;
UPDATE budget_ledger SET limit_calls = -1 WHERE limit_calls = 0;
UPDATE budget_ledger SET limit_tokens = -1 WHERE limit_tokens = 0;
-- 建表默认值同步为新口径的「不限」，避免省略限额列插入时被解释为「禁止」。
ALTER TABLE tenant_limit MODIFY call_limit INT NOT NULL DEFAULT -1,
                         MODIFY token_limit BIGINT NOT NULL DEFAULT -1;
