# 升级与迁移校验（Flyway checksum / 存量库）

> 适用对象：从旧版本（v0.5.x / v0.6.x 早期）升级到当前 `main`，或对存量 MySQL 库
> 排查 `Validate failed: Migration checksum mismatch` 的运维与开发人员。
> 相关文档：[备份与恢复](backup-restore.md)、[发布回滚 runbook](../../ops/rollback-runbook.md)、
> [V019 历史补救与迁移门禁](../../scripts/ROLLBACK.md)。

## 1. 背景：为什么会出现 checksum mismatch

Flyway 把每个已应用迁移文件的内容 checksum（CRC32）与版本、描述、执行时间一起写入
`flyway_schema_history`。服务启动时（`validateOnMigrate=true`）会用仓库里的迁移文件重新
计算 checksum；**只要文件内容变了，checksum 就会不同**，Flyway 直接拒绝启动并报：

```
Validate failed: Migration checksum mismatch for migration version 12
-> Applied to database : 1234567890
-> Resolved locally    : -987654321
```

仓库历史发布中确实发生过对**已发布迁移**的修改（在 v0.6.3 之前的版本间）：

- `V001`–`V011`：补 `ENGINE/CHARSET/COLLATE`（让空库新建表统一为 `utf8mb4_unicode_ci`）；
- `V008`、`V012`–`V018`：把 DDL 改为基于 `information_schema` + `PREPARE` 的幂等守卫；
- `V019`：调整 `workflow_version` 不可变触发器的「先建后删」替换顺序；
- `V017`、`V021`、`V023`、`V025` 等后续也做过内容修订。

这些修改只影响**空库按当前文件重建**时的结果；已经建过的存量库不会因为改了文件而自动
变化。因此升级存量库时不能假定「文件改了 = 库里已经生效」。

**不可变纪律（从现在开始）**：

- `V001`–`V025` 是 v0.6.3 之前已发布的存量迁移，**不要再修改**；
- `V026`–`V028` 是 v0.6.3 之后新增的迁移；
- 本轮新增的 `V029+` 迁移自提交起同样**不可修改**；需要调整结构一律新增 `V+1` 迁移，
  并保持幂等（参考 `V026`–`V028` 的写法）。
- CI `.github/workflows/config-guard.yml` 的 `scripts/check_migration_immutability.py`
  会对比最近发布 tag 与 HEAD，拦截对 tag 中已存在迁移文件的修改；新 tag 发布后，
  新迁移进入受保护集合。本地可随时执行：
  `python scripts/check_migration_immutability.py`。

## 2. 升级前：备份与现场记录

1. 按 [备份与恢复](backup-restore.md) 备份 MySQL（`ops/backup/mysql-backup.sh`）与
   PostgreSQL（`ops/backup/postgres-backup.sh`）；记录备份文件名与大小。
2. 停止所有连 MySQL 的应用服务（`workflow-service` / `connector-service` /
   `audit-service`；全容器模式先停 `agent-gateway` / `frontend` 再停内部服务），避免
   升级期间有写入或自动迁移并发执行。
3. 记录升级前现场（下面的 SQL 可保存为文件留档）：

```sql
-- 1) Flyway 历史全量
SELECT installed_rank, version, description, type, script, checksum,
       installed_on, execution_time, success
FROM flyway_schema_history
ORDER BY installed_rank;

-- 2) 失败/未成功的迁移（正常情况下应为空）
SELECT installed_rank, version, script, checksum, success
FROM flyway_schema_history
WHERE success = 0;

-- 3) 当前最大版本与表数量
SELECT MAX(version) AS max_version, COUNT(*) AS applied_count
FROM flyway_schema_history WHERE success = 1;
SELECT COUNT(*) AS table_count
FROM information_schema.TABLES
WHERE TABLE_SCHEMA = DATABASE() AND TABLE_TYPE = 'BASE TABLE';

-- 4) 表 collation 现状（检查 V001–V011 的 COLLATE 修改是否已体现在存量表）
SELECT TABLE_NAME, TABLE_COLLATION
FROM information_schema.TABLES
WHERE TABLE_SCHEMA = DATABASE() AND TABLE_TYPE = 'BASE TABLE'
ORDER BY TABLE_NAME;

-- 5) V019 不可变触发器是否在位
SHOW TRIGGERS WHERE `Trigger` LIKE 'trg_wv_%';

-- 6) 关键结构快照（与空库迁移结果逐项比对时使用）
SHOW CREATE TABLE workflow_version\G
SHOW CREATE TABLE budget_ledger\G
SHOW CREATE TABLE execution\G
```

## 3. 核对 `flyway_schema_history.checksum` 与仓库文件

### 3.1 导出库内 checksum

```bash
# 本地 compose 映射端口为 3307（生产按实际 host/port 替换）。
# 口令通过 MYSQL_PWD 注入（不写进命令行参数，避免出现在进程列表/历史）：
read -r -s -p 'MySQL password: ' MYSQL_PWD; echo; export MYSQL_PWD
mysql -N -B -h 127.0.0.1 -P 3307 -u root agentflow \
  -e "SELECT version, script, checksum FROM flyway_schema_history WHERE success = 1 ORDER BY installed_rank" \
  > /tmp/flyway_history.tsv
unset MYSQL_PWD
head -5 /tmp/flyway_history.tsv
```

> `-N -B` 输出制表符分隔、无表头：`<version>\t<script>\t<checksum>`。
> 不要把真实口令写进命令行参数或文件；生产建议从密钥管理系统注入 `MYSQL_PWD` 或使用只读账号。

### 3.2 用脚本计算并比对

仓库提供 `scripts/flyway_checksum.py`（纯标准库，算法与 `flyway-core` 10/11 的
`ChecksumCalculator` 一致：按 UTF-8 逐行 CRC32，不含换行符，首行剥离 BOM，结果转 32 位
有符号整数；已用本地 `flyway-core-10.10.0.jar` / `11.7.2.jar` 对 V001/V002/V019 实测一致）：

```bash
# 打印仓库所有迁移文件的计算 checksum
python scripts/flyway_checksum.py

# 与库内 history 比对（版本号按数值归一，001 与 1 视为同一版本）
python scripts/flyway_checksum.py --history /tmp/flyway_history.tsv
```

输出会区分三类问题：

- `checksum 不一致`：文件在发布后被改过（或库内记录来自已被修订的旧文件）；
- `仓库存在但 flyway_schema_history 中无成功记录`：尚未迁移或此前失败；
- `库内存在但仓库缺失的版本`：库来自其他分支/更高版本，先查清来源再动。

也可以直接用 SQL 人工核对某个版本：

```sql
SELECT version, script, checksum, success
FROM flyway_schema_history
WHERE version IN ('1', '8', '12', '17', '19', '21', '23', '25')
ORDER BY installed_rank;
```

## 4. 判定与安全修复选项

先按第 5 节**验证存量 schema 是否与当前迁移内容语义一致**，再选择修复路径。
**绝对不要直接 UPDATE / DELETE `flyway_schema_history` 绕过校验**。

### 选项 A（推荐）：schema 已一致 → 备份后 `flyway repair` 重算 checksum

适用条件（建议全部满足）：

- 备份已完成，应用服务已停止；
- `flyway_schema_history` 没有 `success = 0` 的失败行（若有，先按选项 B/单独处理）；
- 已确认存量 schema 与当前迁移文件意图一致（见第 5 节检查清单：collation、幂等 DDL 的
  实际列/索引、V019 触发器行为等）；
- `check_migration_immutability.py` 之外，没有其他分支对同一版本做过不同的结构修改。

操作：

```bash
# 使用与 ops/docker-compose.infra.yml 相同版本与 digest 的 flyway 镜像；
# 容器模式下网络为 agentflow_default，mysql 为 compose 服务名；宿主机 MySQL 用
# jdbc:mysql://host.docker.internal:3307/agentflow 并加 --add-host=host.docker.internal:host-gateway。
export FLYWAY_URL='jdbc:mysql://mysql:3306/agentflow?useSSL=false&serverTimezone=UTC&allowPublicKeyRetrieval=true'
export FLYWAY_USER=root
# 从受控环境注入 FLYWAY_PASSWORD（不要写进仓库/命令历史）：
#   export FLYWAY_PASSWORD='CHANGE_ME'

FLYWAY_IMAGE='flyway/flyway:10@sha256:43592cc125eb0594d9b013e8dced2fa67d473c091abaa5dec03b22f49e682949'

# 1) 先看 info，确认待处理版本与失败行
docker run --rm --network agentflow_default \
  -v "$PWD/db/mysql/migration:/flyway/sql:ro" \
  -e FLYWAY_URL -e FLYWAY_USER -e FLYWAY_PASSWORD \
  "$FLYWAY_IMAGE" info

# 2) repair：只重算已应用迁移的 checksum/description，并删除 success=0 的失败行；
#    不会重放已成功迁移，也不会修改表结构。
docker run --rm --network agentflow_default \
  -v "$PWD/db/mysql/migration:/flyway/sql:ro" \
  -e FLYWAY_URL -e FLYWAY_USER -e FLYWAY_PASSWORD \
  "$FLYWAY_IMAGE" repair

# 3) 立刻对比 repair 前后的 history：除 checksum/description 外不应有变化；
#    特别确认没有意外删除已成功（success=1）的行。
read -r -s -p 'MySQL password: ' MYSQL_PWD; echo; export MYSQL_PWD
mysql -N -B -h 127.0.0.1 -P 3307 -u root agentflow \
  -e "SELECT installed_rank, version, script, checksum, success FROM flyway_schema_history ORDER BY installed_rank" \
  > /tmp/flyway_history_after_repair.tsv
unset MYSQL_PWD
diff -u /tmp/flyway_history.tsv /tmp/flyway_history_after_repair.tsv | head -80

# 4) validate + migrate（补齐 v0.6.3 之后新增的 V026+）
docker run --rm --network agentflow_default \
  -v "$PWD/db/mysql/migration:/flyway/sql:ro" \
  -e FLYWAY_URL -e FLYWAY_USER -e FLYWAY_PASSWORD \
  "$FLYWAY_IMAGE" validate
docker run --rm --network agentflow_default \
  -v "$PWD/db/mysql/migration:/flyway/sql:ro" \
  -e FLYWAY_URL -e FLYWAY_USER -e FLYWAY_PASSWORD \
  "$FLYWAY_IMAGE" migrate
```

之后启动应用服务（`ops/docker-compose.infra.yml` 的 `flyway` 服务也会执行 migrate，此时应
无 checksum 报错），并做第 6 节验证。

> `flyway repair` 不是「万能修复」：它不会把被改动迁移里新增的列/索引/触发器补到库里；
> 如果 schema 实际缺变更，repair 后校验能过但运行时结构不对。必须先完成第 5 节核对。

### 选项 B：schema 与迁移内容不一致 → 先补偿结构，再考虑 repair

如果第 5 节发现差异（常见：存量表 collation 仍是旧值、V019 旧触发器定义、「幂等守卫」
对应的列/索引缺失），按差异逐项补偿，**不要改已发布迁移文件**：

```sql
-- 例 1：统一存量表 collation（维护窗口执行，会重建索引；先备份）
ALTER TABLE <table> CONVERT TO CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;

-- 例 2：V019 触发器保护丢失
--   mysql <db> < scripts/rollback/reapply_V019_protection.sql
--   或整体回退旧定义：mysql <db> < scripts/rollback/U019__restore_v002_immutable_trigger.sql
-- 验证触发器：UPDATE workflow_version SET published_at = DATE_ADD(published_at, INTERVAL 1 DAY) ...
--   应报 ERROR 1644 WF-IMMUTABLE-001（完整验证见 scripts/ROLLBACK.md 第 3 节）
```

涉及 `ADD COLUMN` / 索引等结构变更时，优先从对应迁移文件里**抽取幂等 DDL**（这些迁移本身
设计了 `information_schema` 守卫）逐条执行，或新增一个补偿迁移版本 `V+1`（需要先让
Flyway validate 通过；validate 被 checksum 阻断时先完成一次确认过 schema 的 repair 再
`migrate`）。每步补偿后重新比对 `SHOW CREATE TABLE` 与空库迁移结果，再回到选项 A。

### 选项 C：恢复/重建（schema 差异大或 history 不可信）

- 从升级前备份恢复到临时库，在临时库上先完整演练 upgrade / repair / migrate 流程，
  确认无误后再对生产执行；
- 或新建空库（`CREATE DATABASE agentflow CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci`）
  让 Flyway 从 V001 全量迁移出与当前仓库一致的结构，再把旧库业务数据导入（大库需做
  FK/触发器处理，建议在维护窗口用逻辑备份 + 数据校验，或依赖 MySQL 在线迁库工具）；
- 如果 `flyway_schema_history` 来自比仓库更新的版本（库内有仓库缺失的版本），不要在
  旧代码上直接 `repair`；先按 [发布回滚 runbook](../../ops/rollback-runbook.md) 评估
  应用回退到匹配版本，或保留新版本代码。

## 5. 验证存量 schema 与当前迁移一致（修复前必做）

推荐用「空库重放」得到参照 schema，再与存量库对比：

1. 启动临时 MySQL 8.4（或使用 `scripts/check_migrations_idempotent.py` 自带的临时库逻辑，
   需要 Docker），用当前 `db/mysql/migration` 全量迁移得到参照库 `agentflow_ref`；
2. 对存量库与参照库分别执行 `SHOW CREATE TABLE`（覆盖全部业务表，至少包括
   `workflow_version`、`workflow_trigger`、`budget_ledger`、`execution`、`audit_outbox`、
   `connector` 等），归一化 `AUTO_INCREMENT=` 行后 diff；
3. 对比 `information_schema.TABLES.TABLE_COLLATION`：所有表应为 `utf8mb4_unicode_ci`；
4. `SHOW TRIGGERS`：确认 `workflow_version` 的不可变触发器存在，并按
   `scripts/ROLLBACK.md` 第 3 节的 UPDATE 语句验证行为符合 `WF-IMMUTABLE-001`；
5. 对比列集合：`SELECT TABLE_NAME, COLUMN_NAME, COLUMN_TYPE, IS_NULLABLE, COLUMN_DEFAULT
   FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = DATABASE() ORDER BY TABLE_NAME, ORDINAL_POSITION`；
6. 记录差异清单与处理方式；**任何未解释的差异都不要直接 repair**。

## 6. 升级后验证清单

- [ ] 按第 3.1 节重新导出 `/tmp/flyway_history.tsv` 后，`python scripts/flyway_checksum.py --history /tmp/flyway_history.tsv` 输出「checksum 全部一致」
- [ ] `flyway_schema_history` 无 `success = 0` 行，`MAX(version)` 等于仓库迁移最大版本
- [ ] 应用服务（workflow/connector/audit）启动无 Flyway 校验错误，`GET /health` 返回 200
- [ ] 登录、创建工作流、发布、触发执行、审批、SSE 事件流抽查通过
- [ ] `python scripts/check_migration_immutability.py` 通过（未修改已发布迁移）
- [ ] 审计继续写入、事件投影延迟正常（`af_projector_lag_seconds` 不持续增长）
- [ ] PostgreSQL 侧 `engine-api` 启动迁移正常，`execution_event` 可追加
- [ ] 升级窗口内如有结构差异补偿，已把补偿 SQL/版本号记录到变更单

## 7. 常见问题

| 现象 | 原因 | 处理 |
|---|---|---|
| `Migration checksum mismatch for migration version N` | 已应用迁移文件被修改 | 按第 3 节比对、第 5 节核对 schema，然后选项 A/B/C |
| `Detected failed migration to version N` | 上次迁移中途失败（`success=0`） | 先查失败 SQL/日志修复根因；备份后 `flyway repair` 删除失败行并重试，或手工完成补偿后 repair |
| `Detected resolved migration not applied to database` | 库版本落后于仓库新增迁移（如 V026+） | 直接 `migrate`（在完成 checksum 校验后） |
| `Detected applied migration not resolved locally` | 库来自更新版本或其他分支 | 不要 repair；回退到匹配的应用版本或恢复/核对分支 |
| 迁移 `Duplicate column` / `Duplicate key` | 幂等守卫缺失或手工执行过部分 DDL | 核对结构后补齐，避免手工重复执行非幂等 DDL |

> 说明：`V026__trigger_require_signature.sql` 的迁移语义是「新触发器默认要求签名
> （`require_signature` 默认 1），存量触发器在首次加列时置 0 保持旧集成可用」。它属于
> 新增迁移，不允许再修改；存量 webhook 集成如需强制签名，通过触发器更新接口把
> `requireSignature` 设为 `true`（见 [API 契约](../02-design/api-contract.md)）。
