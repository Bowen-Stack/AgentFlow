# 迁移升级 / 回滚 runbook（含 V019 历史补救）

> 本文件保留为**历史迁移（V001–V025 期间曾修改过的已发布迁移、以及 V019 触发器保护
> 恢复）**的专用说明，并从旧口径（「19 份迁移 / 3 个门禁」等已过时的数字与步骤）收敛到
> 与当前仓库一致的版本。**通用升级流程、checksum 核对与安全修复选项以
> [`docs/03-operations/upgrade.md`](../docs/03-operations/upgrade.md) 为准**，本文与之冲突时
> 以 upgrade.md 为准。
>
> 当前（`main`）迁移目录 `db/mysql/migration/` 中 `V001`–`V025` 是 v0.6.3 之前已发布的迁移，
> `V026`–`V028` 是之后新增的迁移；本轮新增的 `V029+` 自提交起同样**不可再修改**。
> CI `config-guard.yml` 的 `check_migration_immutability.py` 会在发布 tag 之后拦截对已发布
> 迁移的改动；新迁移一律新增 `V+1` 并保持幂等。

## 0. 前置事实（必须知道）

- Flyway（`ops/docker-compose.infra.yml` 固定 `flyway/flyway:10`）默认
  `validateOnMigrate=true`：它把每个已应用迁移文件的 checksum 记在
  `flyway_schema_history`。**改了已应用的 V*.sql，checksum 就会不匹配**，服务启动报
  `Validate failed: Migration checksum mismatch`。
- 历史版本（v0.5.x–v0.6.3 之前）曾修改过 `V001`–`V011` 的 `COLLATE`、`V008` /
  `V012`–`V018` 的幂等守卫、`V019` 的触发器替换顺序、`V021` 等；这些改动只对**空库新建**
  生效，对已经建过表的存量库需要按 [upgrade.md](../docs/03-operations/upgrade.md) 核对
  schema 与 `flyway_schema_history` checksum 后再决定是否 `flyway repair`。
- DDL 隐式提交，MySQL 无法把 `DROP TRIGGER` + `CREATE TRIGGER` 放进一个事务。
  这是 V019 保护空窗的根因，也是必须用「先建后删」顺序而非「加事务」来修的原因。
- `CREATE TRIGGER IF NOT EXISTS` 与「同表同事件多触发器」在 **MySQL 8.4** 上实测可用
  （仓库 `ops/docker-compose.infra.yml` / CI 固定 `mysql:8.4`）。低于该版本请先升级。
- `ADD COLUMN / ADD KEY / CREATE INDEX IF NOT EXISTS` 在 MySQL 8.4 **不可用**，
  因此幂等守卫用 `information_schema` + `PREPARE` 动态 DDL。

## 1. 存量库升级（正常路径）

完整步骤（备份 → 校验 checksum → 判断 schema 是否一致 → 选择 repair / 补偿 / 重建）见
[`docs/03-operations/upgrade.md`](../docs/03-operations/upgrade.md)。最小口径：

```bash
# 1) 先按 docs/03-operations/backup-restore.md 备份 MySQL 与 PostgreSQL
# 2) 停掉所有连库服务（workflow-service / connector-service / audit-service）
# 3) 按 upgrade.md 用 scripts/flyway_checksum.py 对比 flyway_schema_history.checksum
# 4) 仅当确认存量 schema 与仓库迁移内容语义一致时，才执行 repair 重算 checksum：
#    docker run --rm --network agentflow_default \
#      -v "$PWD/db/mysql/migration:/flyway/sql:ro" \
#      -e FLYWAY_URL='jdbc:mysql://mysql:3306/agentflow?useSSL=false&serverTimezone=UTC&allowPublicKeyRetrieval=true' \
#      -e FLYWAY_USER=root -e FLYWAY_PASSWORD \
#      flyway/flyway:10@sha256:43592cc125eb0594d9b013e8dced2fa67d473c091abaa5dec03b22f49e682949 repair
# 5) 核对 repair 只是重算 checksum，没有删掉历史版本行或掩盖失败迁移：
#    SELECT version, description, checksum, success FROM flyway_schema_history ORDER BY installed_rank;
# 6) 启动服务；V008/V012–V019 等的幂等守卫即使在 `success=0` 补跑时也不会报重复列/键
```

> `flyway repair` 会重算 checksum、并**删除 `success=0` 的失败记录**（下次启动会重跑该迁移），
> 不会改表结构。不要在未备份、未核对 schema 的情况下执行；具体风险与备选方案见 upgrade.md。

## 2. 存量表的 collation（边界，不粉饰）

`V001`–`V011` 补的 `ENGINE/CHARSET/COLLATE` **只影响空库新建的表**。已经存在的表
不会因为改了迁移文件而自动变色。要统一存量表，需单独评估后执行（会重建索引，务必
在维护窗口做，先备份）：

```sql
ALTER TABLE <table> CONVERT TO CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
```

`scripts/check_migration_table_options.py` 守卫的是**迁移文件**（防新增表再漏），
不校验存量表的实际 collation；`scripts/check_migrations_idempotent.py` 的
`verify_schema` 会在它新建的库上断言全部业务表为 `utf8mb4_unicode_ci`。

## 3. V019 保护丢失 / 升级失败

症状：`workflow_version` 的 `immutable=1` 行竟然能被改 `dsl_json` / `published_at`。

```bash
# A. 只丢了旧版触发器（trg_wv_no_update_af10）：
mysql <db> < scripts/rollback/reapply_V019_protection.sql
# 该文件 CREATE ... IF NOT EXISTS，不 DROP，任何状态下执行都不会扩大空窗。

# B. 需要整体回退到 V002 旧定义：
mysql <db> < scripts/rollback/U019__restore_v002_immutable_trigger.sql
# 先建回原名触发器，再删新版，全程至少一条保护存在。
```

验证保护真的生效（本机 MySQL 8.4 实测口径）：

```sql
-- 首次发布（published_at 从 NULL 写成值）应成功
UPDATE workflow_version SET published_at = NOW(3) WHERE id='<id>';
-- 再次改写 published_at 应报 ERROR 1644 (45000) WF-IMMUTABLE-001
UPDATE workflow_version SET published_at = DATE_ADD(published_at, INTERVAL 1 DAY) WHERE id='<id>';
```

## 4. 迁移门禁（CI 接线）

| 脚本 | 作用 |
| --- | --- |
| `scripts/check_migrations_idempotent.py` | 空库重放全部迁移 + 已迁移库重放增量迁移，断言 0 错误（CI `--require-replay`） |
| `scripts/check_migration_table_options.py` | 断言所有 `CREATE TABLE` 带 `ENGINE`+`CHARSET`+`COLLATE` |
| `scripts/check_cross_table_consistency.py` | 迁移后跨表引用孤儿行计数 + FK `DELETE_RULE` 检查（CI `--require-db --bootstrap-migrations`） |
| `scripts/test_migration_guards.py` | 上述脚本的静态回归用例 |
| `scripts/check_migration_immutability.py` | 对比最近发布 tag 与 HEAD，已发布迁移文件被修改即失败（`config-guard.yml`） |

门禁脚本都支持 `--self-test` 或不接 MySQL 时只做静态审计并打印 `SKIP`；
CI 已加 `--require-replay` / `--require-db`，避免「忘了提供服务」时蒙混过关。
