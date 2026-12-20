#!/usr/bin/env bash
# AgentFlow MySQL 逻辑恢复（mysql 客户端导入 .sql 或 .sql.gz）。
#
# 只写入显式指定的目标库；不执行 DROP DATABASE。默认要求 --yes 防止误操作。
set -euo pipefail

usage() {
  cat <<'EOF'
用法: mysql-restore.sh [--yes] [--target-db DB] [--allow-database-statements] <dump.sql[.gz]>

从环境变量读取连接配置（没有任何默认口令）：
  MYSQL_HOST           MySQL 主机（默认 127.0.0.1）
  MYSQL_PORT           MySQL 端口（默认 3306；本地 compose 映射在 3307）
  MYSQL_USER           MySQL 用户（默认 root）
  MYSQL_PASSWORD       口令；也可直接设置 MYSQL_PWD
  MYSQL_DATABASE       目标库缺省值（默认 agentflow）；--target-db / MYSQL_TARGET_DB 优先
  MYSQL_TARGET_DB      目标库（等同于 --target-db）
  MYSQL_BIN            mysql 客户端（默认 mysql）
  GZIP_BIN             gzip（默认 gzip）

选项：
  --yes, -y                      确认执行恢复（或设置 MYSQL_RESTORE_CONFIRM=YES）
  --target-db DB                 恢复到指定库（库不存在时按 utf8mb4/utf8mb4_unicode_ci 创建）
  --allow-database-statements    允许 dump 内含 CREATE DATABASE / USE 语句（默认拒绝，防止写错库）

说明：
  - 目标库名只允许字母、数字、下划线（避免注入 SQL 标识符）。
  - 只支持由 mysql-backup.sh 产生的单库 dump（不含 CREATE DATABASE / USE）。
  - 恢复前请先确认目标库可被覆盖；建议先备份现有目标库。
EOF
}

confirm="${MYSQL_RESTORE_CONFIRM:-}"
target_db="${MYSQL_TARGET_DB:-${MYSQL_DATABASE:-agentflow}}"
allow_db_statements=0
dump_file=""

while [ "$#" -gt 0 ]; do
  case "$1" in
    -h|--help) usage; exit 0 ;;
    -y|--yes) confirm=YES; shift ;;
    --target-db)
      [ "$#" -ge 2 ] || { echo "--target-db 需要参数" >&2; exit 2; }
      target_db="$2"; shift 2 ;;
    --target-db=*) target_db="${1#*=}"; shift ;;
    --allow-database-statements) allow_db_statements=1; shift ;;
    --) shift; break ;;
    -*) echo "未知选项: $1" >&2; usage >&2; exit 2 ;;
    *)
      if [ -n "$dump_file" ]; then
        echo "一次只能恢复一个文件: $1" >&2; exit 2
      fi
      dump_file="$1"; shift ;;
  esac
done
if [ -z "$dump_file" ] && [ "$#" -gt 0 ]; then
  dump_file="$1"; shift
fi
if [ "$#" -gt 0 ]; then
  echo "多余参数: $*" >&2; exit 2
fi

if [ -z "$dump_file" ]; then
  echo "缺少备份文件" >&2
  usage >&2
  exit 2
fi
if [ ! -f "$dump_file" ] || [ ! -s "$dump_file" ]; then
  echo "备份文件不存在或为空: $dump_file" >&2
  exit 2
fi
if ! [[ "$target_db" =~ ^[A-Za-z0-9_]+$ ]]; then
  echo "目标库名只允许字母、数字、下划线: $target_db" >&2
  exit 2
fi
if [ "$confirm" != "YES" ]; then
  echo "拒绝执行：恢复会写入目标库 ${target_db}。确认请加 --yes 或设置 MYSQL_RESTORE_CONFIRM=YES" >&2
  exit 3
fi

MYSQL_HOST="${MYSQL_HOST:-127.0.0.1}"
MYSQL_PORT="${MYSQL_PORT:-3306}"
MYSQL_USER="${MYSQL_USER:-root}"
MYSQL_BIN="${MYSQL_BIN:-mysql}"
GZIP_BIN="${GZIP_BIN:-gzip}"

if [ -z "${MYSQL_PWD:-}" ]; then
  if [ -z "${MYSQL_PASSWORD:-}" ]; then
    echo "缺少口令：请设置 MYSQL_PASSWORD 或 MYSQL_PWD" >&2
    exit 2
  fi
  export MYSQL_PWD="$MYSQL_PASSWORD"
fi

for bin in "$MYSQL_BIN"; do
  command -v "$bin" >/dev/null 2>&1 || { echo "找不到可执行文件: $bin" >&2; exit 127; }
done

is_gzip=0
case "$dump_file" in
  *.gz)
    is_gzip=1
    command -v "$GZIP_BIN" >/dev/null 2>&1 || { echo "找不到可执行文件: $GZIP_BIN" >&2; exit 127; }
    if ! "$GZIP_BIN" -t "$dump_file"; then
      echo "gzip 校验失败: $dump_file" >&2
      exit 2
    fi ;;
esac

if [ "$allow_db_statements" -ne 1 ]; then
  # 用进程替换而不是管道：grep -q 提前退出会让 gzip 收到 SIGPIPE，pipefail 下误判为未命中。
  if [ "$is_gzip" -eq 1 ]; then
    if grep -Eq '^[[:space:]]*(USE[[:space:]]+|CREATE[[:space:]]+DATABASE\b)' <("$GZIP_BIN" -dc "$dump_file"); then
      echo "dump 内含 CREATE DATABASE / USE 语句；默认拒绝以防写错库（确需执行请加 --allow-database-statements）" >&2
      exit 2
    fi
  else
    if grep -Eq '^[[:space:]]*(USE[[:space:]]+|CREATE[[:space:]]+DATABASE\b)' "$dump_file"; then
      echo "dump 内含 CREATE DATABASE / USE 语句；默认拒绝以防写错库（确需执行请加 --allow-database-statements）" >&2
      exit 2
    fi
  fi
fi

echo "[mysql-restore] 确保目标库存在: ${target_db}"
"$MYSQL_BIN" --host="$MYSQL_HOST" --port="$MYSQL_PORT" --user="$MYSQL_USER" \
  --default-character-set=utf8mb4 \
  -e "CREATE DATABASE IF NOT EXISTS \`${target_db}\` CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci"

echo "[mysql-restore] 导入 ${dump_file} -> ${MYSQL_HOST}:${MYSQL_PORT}/${target_db}"
if [ "$is_gzip" -eq 1 ]; then
  "$GZIP_BIN" -dc "$dump_file" | "$MYSQL_BIN" \
    --host="$MYSQL_HOST" --port="$MYSQL_PORT" --user="$MYSQL_USER" \
    --default-character-set=utf8mb4 "$target_db"
else
  "$MYSQL_BIN" --host="$MYSQL_HOST" --port="$MYSQL_PORT" --user="$MYSQL_USER" \
    --default-character-set=utf8mb4 "$target_db" < "$dump_file"
fi
echo "[mysql-restore] 完成。建议核对：SHOW TABLES; SELECT MAX(version) FROM flyway_schema_history;"
