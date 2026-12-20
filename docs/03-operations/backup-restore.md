# 备份与恢复（MySQL / PostgreSQL）

> 适用对象：自托管 / 生产部署的运维人员。仓库提供可直接执行的逻辑备份与恢复脚本，
> 以及 cron / systemd timer 计划备份示例。**本仓库不包含真实凭据，也不会自动向任何外部
> 存储上传备份**；请把备份目录放到受控磁盘或对象存储，并自行配置加密与异地保留。

## 1. 备什么、不备什么

| 组件 | 数据性质 | 是否由本方案备份 | 说明 |
|---|---|---|---|
| MySQL `agentflow` | 控制面业务库：租户/用户、工作流定义与版本、执行索引/投影、连接器密文、审计 outbox 与审计事件、邀请码、预算账本 | **是**（`mysqldump` 逻辑备份） | 迁移历史表 `flyway_schema_history` 也在库内，随库恢复 |
| PostgreSQL `agentflow_events` | 执行真相：`execution_event`（追加写，旧文档称 event_log）、向量检索表（pgvector `vector` 扩展） | **是**（`pg_dump -Fc` 自定义格式） | 事件流是执行状态的唯一权威，优先级最高 |
| Redis | 租约、预算在途键、幂等键、nonce、限流计数、SSE 频道 | 否 | 运行期状态，设计上可由事件流/预算对账重建；不单独备份 |
| RocketMQ | 审计/裁决消息中转 | 否 | 审计有 `audit_outbox` + 直写库降级与死信区，不依赖 MQ 持久化 |
| 连接器主密钥 `AF_CRED_MASTER_KEY` | 环境变量/密钥管理系统 | 否 | 不在数据库内；**丢失将导致连接器密文凭据无法解密**，必须随密钥管理系统单独备份 |

> 两个数据库是分别备份的：MySQL 与 PostgreSQL 的备份时间点可能相差数分钟（脚本按各自
> 计划运行）。如果业务要求两个库严格同一时间点，请在备份窗口内先暂停写入（停
> `agentflow-workflow` / `agentflow-connector` / `agentflow-audit` 与 `engine-api`），
> 备份完成后再启动；或者接受秒级到分钟级的不一致并在恢复后做对账。

## 2. 脚本与前置工具

脚本位于 [`ops/backup/`](../../ops/backup/)：

| 文件 | 作用 |
|---|---|
| `mysql-backup.sh` | `mysqldump --single-transaction --routines --triggers --events`，gzip 压缩，按天清理 |
| `mysql-restore.sh` | 校验归档，恢复到指定目标库（可自动建库），默认要求 `--yes` |
| `postgres-backup.sh` | `pg_dump -Fc --no-owner --no-privileges`，写出 `.dump` 与 `.meta`（记录 pgvector 是否安装/版本） |
| `postgres-restore.sh` | 校验归档与目标库、校验 pgvector 可用性，`pg_restore --exit-on-error` 恢复到目标库 |
| `examples/agentflow-backup.cron` | cron 计划任务示例 |
| `systemd/agentflow-{mysql,postgres}-backup.{service,timer}` | systemd timer 计划任务示例（与 cron 二选一） |

前置要求：

- MySQL 客户端版本与服务端一致（本仓库固定 `mysql:8.4`，`ops/docker-compose.infra.yml`）。
- PostgreSQL 客户端 `pg_dump` / `pg_restore` 版本不低于服务端（本仓库固定
  `pgvector/pgvector:pg16`，PostgreSQL 16）。
- 脚本要求 bash、`gzip`、`find`；所有脚本均使用 `set -euo pipefail`，失败即返回非零。
- 口令只通过环境变量传递：MySQL 使用 `MYSQL_PWD`（由 `MYSQL_PASSWORD` 自动派生，不出现在
  进程命令行）；PostgreSQL 使用标准 `PGPASSWORD`。不要把口令写进脚本、crontab 或仓库。

## 3. 变量说明

### 3.1 MySQL（`mysql-backup.sh` / `mysql-restore.sh`）

| 变量 | 默认值 | 说明 |
|---|---|---|
| `MYSQL_HOST` | `127.0.0.1` | 数据库主机；本地 compose 用 `127.0.0.1`，容器内用 `mysql` |
| `MYSQL_PORT` | `3306` | 端口；本地 compose（infra）映射到宿主机 `3307` |
| `MYSQL_USER` | `root` | 备份用户；生产建议使用具备 `SELECT`、`LOCK TABLES`、`SHOW VIEW`、`TRIGGER`、`EVENT`、`PROCESS` 的只读备份账号 |
| `MYSQL_PASSWORD` / `MYSQL_PWD` | 无 | **必填**；`MYSQL_PASSWORD` 会被导出为 `MYSQL_PWD` |
| `MYSQL_DATABASE` | `agentflow` | 要备份/恢复的库 |
| `BACKUP_DIR` | `./backups/mysql` | 备份目录（不存在自动创建，文件权限 `0600`） |
| `RETENTION_DAYS` | `7` | 保留天数；`0` 表示不自动清理 |
| `MYSQL_TARGET_DB` / `--target-db` | `MYSQL_DATABASE` | 恢复的目标库（缺省与源库同名）；库不存在会按 `utf8mb4 / utf8mb4_unicode_ci` 创建 |
| `MYSQL_RESTORE_CONFIRM` / `--yes` | 无 | 恢复确认开关，未确认时脚本退出码 3 |

### 3.2 PostgreSQL（`postgres-backup.sh` / `postgres-restore.sh`）

| 变量 | 默认值 | 说明 |
|---|---|---|
| `PGHOST` | `127.0.0.1` | 主机；本地 compose 映射在宿主机 `127.0.0.1:5433`，容器内为 `postgres` |
| `PGPORT` | `5432` | 端口；本地 compose 为 `5433` |
| `PGUSER` | `agentflow` | 用户；生产建议使用只读备份角色 |
| `PGPASSWORD` | 无 | **必填** |
| `PGDATABASE` | `agentflow_events` | 要备份的库 |
| `BACKUP_DIR` | `./backups/postgres` | 备份目录 |
| `RETENTION_DAYS` | `7` | 保留天数；`0` 表示不自动清理 |
| `PG_TARGET_DB` / `--target-db` | `PGDATABASE` | 恢复目标库；`--create-db` 在库不存在时创建 |
| `--clean` | 关 | 恢复前 `DROP` 归档中已有对象（`pg_restore --clean --if-exists`）；用于覆盖已有库 |
| `--skip-extension-check` / `PG_SKIP_EXTENSION_CHECK=1` | 关 | 跳过 pgvector 可用性校验（不推荐） |
| `PG_RESTORE_CONFIRM` / `--yes` | 无 | 恢复确认开关，未确认时脚本退出码 3 |

## 4. 手动备份（本地 compose 示例）

本地基础设施由 `ops/docker-compose.infra.yml` 启动：MySQL 映射在 `127.0.0.1:3307`，
PostgreSQL 映射在 `127.0.0.1:5433`。两个库的口令见 `ops/env/local.env.example` /
`ops/docker-compose.infra.yml` 的默认值（仅本地开发；生产请用强口令）。

```bash
# MySQL（本地 compose）
export MYSQL_HOST=127.0.0.1 MYSQL_PORT=3307 MYSQL_USER=root
export MYSQL_PASSWORD='CHANGE_ME' MYSQL_DATABASE=agentflow
export BACKUP_DIR="$PWD/backups/mysql" RETENTION_DAYS=7
./ops/backup/mysql-backup.sh
# 产物形如：backups/mysql/agentflow-20260101T020000Z.sql.gz

# PostgreSQL（本地 compose）
export PGHOST=127.0.0.1 PGPORT=5433 PGUSER=agentflow
export PGPASSWORD='CHANGE_ME' PGDATABASE=agentflow_events
export BACKUP_DIR="$PWD/backups/postgres" RETENTION_DAYS=7
./ops/backup/postgres-backup.sh
# 产物形如：backups/postgres/agentflow_events-20260101T030000Z.dump
#           backups/postgres/agentflow_events-20260101T030000Z.meta
```

说明：

- 两个脚本都支持 `-h` / `--help` 打印完整用法。
- `MYSQL_PWD` / `PGPASSWORD` 只存在于当前 shell 进程环境；不要使用 `MYSQL_PWD=... ./script`
  之外的持久化明文文件，操作完执行 `unset MYSQL_PASSWORD MYSQL_PWD PGPASSWORD`。
- `mysql-backup.sh` 使用 `--single-transaction`，对 InnoDB 不锁表；备份期间仍会产生一致性
  快照读的 IO 开销，建议低峰执行。`--routines --triggers --events` 保证过程、触发器、事件
  不丢失（V002/V019 依赖触发器保护版本不可变）。
- `postgres-backup.sh` 写出自定义格式归档，并用 `pg_restore -l` 做归档可读性校验；`.meta`
  记录 `pgvector=present/absent` 与版本，供恢复脚本判断目标实例是否需要 vector 扩展。
- 保留期清理只删除匹配 `<database>-*.sql.gz` / `<database>-*.dump`（及同名 `.meta`）且
  超过 `RETENTION_DAYS` 的普通文件；不会碰目录里的其他文件。

## 5. 恢复

### 5.1 MySQL 恢复到新库（推荐先恢复到临时库核对）

```bash
export MYSQL_HOST=127.0.0.1 MYSQL_PORT=3307 MYSQL_USER=root
export MYSQL_PASSWORD='CHANGE_ME'
DUMP=backups/mysql/agentflow-20260101T020000Z.sql.gz

# 预检：只检查参数、gzip 完整性、目标库名，不写库（不带 --yes 会以退出码 3 拒绝）
./ops/backup/mysql-restore.sh --target-db agentflow_restore_check "$DUMP" || true
# 真正恢复（自动创建 agentflow_restore_check）
./ops/backup/mysql-restore.sh --yes --target-db agentflow_restore_check "$DUMP"

# 核对（使用目标库名与对应连接参数）
mysql --host=127.0.0.1 --port=3307 --user=root -e \
  "SHOW TABLES FROM agentflow_restore_check; SELECT MAX(version), SUM(success = 0) AS failed FROM agentflow_restore_check.flyway_schema_history;"
```

覆盖恢复现有库（例如 `agentflow`）：脚本不会 `DROP DATABASE`，会把 dump 中的表结构/数据
导入现有库。若现有库里存在 dump 中不存在的表或数据，不会被自动清理；生产覆盖恢复建议
先备份现有库，或恢复到一个新库并切换连接串/做数据对账。

### 5.2 PostgreSQL 恢复到新库

```bash
export PGHOST=127.0.0.1 PGPORT=5433 PGUSER=agentflow
export PGPASSWORD='CHANGE_ME'
DUMP=backups/postgres/agentflow_events-20260101T030000Z.dump

# 恢复到新库（目标库不存在时 --create-db 会用 PGUSER 在维护库 postgres 中创建）
./ops/backup/postgres-restore.sh --yes --create-db --target-db agentflow_events_restore_check "$DUMP"

# 覆盖恢复到已有库（谨慎：--clean 会删除归档中已存在的对象）
./ops/backup/postgres-restore.sh --yes --clean --target-db agentflow_events "$DUMP"
```

脚本在恢复前会：

1. 用 `pg_restore -l` 校验归档可读；
2. 读取同名 `.meta`（没有 `.meta` 时检查归档中是否包含 `EXTENSION vector`）判断是否需要
   pgvector；
3. 查询目标实例 `pg_available_extensions`，若备份含 vector 而目标实例没有该扩展则直接失败
   并提示使用 `pgvector/pgvector:pg16` 镜像；**不会静默跳过向量表**；
4. 用 `pg_restore --no-owner --no-privileges --exit-on-error` 导入，任意 SQL 错误都会让
   恢复失败（非零退出）。

恢复后核验：

```sql
SELECT extname, extversion FROM pg_extension WHERE extname = 'vector';
SELECT count(*) FROM execution_event;
SELECT max(seq) FROM execution_event;
```

`engine-api` 启动时会执行 `db/postgres/migration`（按文件校验和记录）；从旧备份恢复后
重启引擎，确认启动日志中迁移版本与预期一致。

### 5.3 两个库一起恢复的顺序

1. 先停应用服务（全容器模式 `docker compose -f ops/docker-compose.infra.yml -f ops/docker-compose.app.yml stop agent-gateway frontend engine-api workflow-service connector-service audit-service`，宿主机 dev 模式用 `scripts/stop-dev.sh`）；
2. 恢复 PostgreSQL（执行真相）；
3. 恢复 MySQL（控制面投影与业务表）；
4. 启动基础设施与迁移（Flyway 会校验 `flyway_schema_history`，见 [升级与迁移校验](upgrade.md)）；
5. 启动应用服务，核对执行列表/事件流/审计是否一致；
6. 如果 MySQL 的投影落后或超前于 PostgreSQL 事件流，以事件流为准，按既有投影/对账运维流程
   处理，不要手工改终态。

## 6. 恢复演练（必须实际演练并留档）

建议每季度至少一次，在隔离环境（不是生产库）执行：

1. **准备**：从备份存储取最新一份 MySQL 与 PostgreSQL 备份，核对文件大小与校验和（若
   备份系统有 manifest，可先 `sha256sum` 记录）。
2. **恢复 MySQL 到临时库**：执行 5.1 的 `--target-db agentflow_restore_check`，预期：
   - 命令退出码 0；
   - `SHOW TABLES` 数量与源库一致（与当前 `db/mysql/migration` 迁移出的表集合一致）；
   - `flyway_schema_history` 无 `success = 0` 行，`MAX(version)` 等于仓库 `db/mysql/migration`
     的最大版本；
   - 抽样核对 `tenant`、`workflow_definition`、`workflow_version`、`execution` 行数。
3. **恢复 PostgreSQL 到临时库**：执行 5.2 的 `--target-db agentflow_events_restore_check`，预期：
   - 命令退出码 0，且 `SELECT extname FROM pg_extension WHERE extname='vector'` 有返回；
   - `execution_event` 行数与源库备份时点一致，`max(seq)` 连续（允许备份时间点之后的增量差异）；
   - `engine-api` 连接到临时库可启动（或至少启动期迁移检查通过）。
4. **记录**：把执行时间、备份文件名、恢复耗时（RTO）、备份时点到恢复完成的间隔（RPO
   实测）、校验结果填进下表，并归档到运维记录。
5. **清理**：删除临时库（`DROP DATABASE agentflow_restore_check` /
   `DROP DATABASE agentflow_events_restore_check`），确认不残留测试数据。

| 字段 | 记录值 |
|---|---|
| 演练日期 / 执行人 / 环境 | |
| MySQL 备份文件 / 大小 / 恢复耗时 | |
| PostgreSQL 备份文件 / 大小 / 恢复耗时 | |
| `flyway_schema_history` 最大版本 / 失败行数 | |
| MySQL 关键表行数核对 | |
| `execution_event` 行数与 `max(seq)` | |
| pgvector 扩展版本 | |
| 结论与问题 | |

> 诚实边界：仓库内没有真实生产数据与异地备份系统；上述演练步骤是可执行清单，需要部署方
> 在实际环境执行后填写记录。脚本未实现 MySQL binlog / PostgreSQL WAL 的连续归档与
> 时间点恢复（PITR）；需要 RPO 接近 0 时请使用云数据库快照/PITR 或自行接入 WAL/binlog
> 归档工具，本方案的逻辑备份作为逻辑损坏与误操作兜底。

## 7. 计划备份示例

### 7.1 systemd timer（推荐）

```bash
sudo install -d -m 0700 /etc/agentflow
sudo install -m 0600 ops/backup/examples/mysql-backup.env.example /etc/agentflow/mysql-backup.env
sudo install -m 0600 ops/backup/examples/postgres-backup.env.example /etc/agentflow/postgres-backup.env
# 编辑这两个文件填入真实连接参数与 BACKUP_DIR
sudo cp ops/backup/systemd/agentflow-*.service ops/backup/systemd/agentflow-*.timer /etc/systemd/system/
sudo systemctl daemon-reload
sudo systemctl enable --now agentflow-mysql-backup.timer agentflow-postgres-backup.timer
systemctl list-timers 'agentflow-*'
# 立即演练一次（不等定时器）：
sudo systemctl start agentflow-mysql-backup.service
sudo systemctl start agentflow-postgres-backup.service
journalctl -u agentflow-mysql-backup.service -n 50 --no-pager
```

两个 service 分别读取 `/etc/agentflow/mysql-backup.env` 与
`/etc/agentflow/postgres-backup.env`（示例见 `ops/backup/examples/*.env.example`，
**切勿提交真实值**，文件权限保持 `0600`）。这样两个库可以使用各自的 `BACKUP_DIR`。

### 7.2 cron

```bash
sudo install -m 0644 ops/backup/examples/agentflow-backup.cron /etc/cron.d/agentflow-backup
# 确认 /etc/agentflow/mysql-backup.env 与 /etc/agentflow/postgres-backup.env 为 0600 且由 root 拥有
```

cron 示例每天 02:30 备份 MySQL、03:00 备份 PostgreSQL，并把日志追加到
`/var/log/agentflow-*-backup.log`。与 systemd timer 二选一即可。

## 8. 跨主机 / 容器内备份

- 在容器内或同网络运行脚本时，把 `MYSQL_HOST` 设为 compose 服务名 `mysql`、`MYSQL_PORT`
  设为 `3306`；PostgreSQL 设 `PGHOST=postgres`、`PGPORT=5432`。`BACKUP_DIR` 必须是容器内
  已挂载的持久卷路径。
- 直接对本地 compose 容器做宿主机侧备份时，可使用宿主机端口 `3307` / `5433`（如上示例），
  需要宿主机已安装匹配版本的客户端工具。
- 备份文件建议再做一次传输层/存储层加密（如 `age`、`gpg` 或对象存储服务端加密），并定期
  做恢复演练；本仓库脚本不替你选择密钥管理方案。
