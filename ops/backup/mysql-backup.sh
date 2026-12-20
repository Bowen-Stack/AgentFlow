#!/usr/bin/env bash
# AgentFlow MySQL 逻辑备份（mysqldump --single-transaction）。
#
# 只读 mysqldump，不锁表（InnoDB 一致性快照），包含存储过程/函数、触发器与事件。
# 口令只通过环境变量 MYSQL_PWD 传给客户端，绝不出现在进程命令行。
set -euo pipefail

usage() {
  cat <<'EOF'
用法: mysql-backup.sh

从环境变量读取配置（没有任何默认口令）：
  MYSQL_HOST           MySQL 主机（默认 127.0.0.1）
  MYSQL_PORT           MySQL 端口（默认 3306；本地 compose 映射在 3307）
  MYSQL_USER           MySQL 用户（默认 root）
  MYSQL_PASSWORD       口令；也可直接设置 MYSQL_PWD（推荐，避免误写进脚本）
  MYSQL_DATABASE       要备份的库（默认 agentflow）
  BACKUP_DIR           备份输出目录（默认 ./backups/mysql）
  RETENTION_DAYS       保留天数（默认 7；0 表示不清理旧备份）
  MYSQLDUMP_BIN        mysqldump 可执行文件（默认 mysqldump）
  GZIP_BIN             gzip 可执行文件（默认 gzip）

输出：$BACKUP_DIR/<database>-<UTC时间戳>.sql.gz（权限 0600），并在清理旧文件时
只删除匹配 "<database>-*.sql.gz" 且超过保留期的文件。

示例：
  export MYSQL_HOST=127.0.0.1 MYSQL_PORT=3307 MYSQL_USER=root
  export MYSQL_PASSWORD='CHANGE_ME'
  export MYSQL_DATABASE=agentflow BACKUP_DIR=./backups/mysql RETENTION_DAYS=7
  ./ops/backup/mysql-backup.sh
EOF
}

if [ "${1:-}" = "-h" ] || [ "${1:-}" = "--help" ]; then
  usage
  exit 0
fi
if [ "$#" -gt 0 ]; then
  echo "未知参数: $1" >&2
  usage >&2
  exit 2
fi

MYSQL_HOST="${MYSQL_HOST:-127.0.0.1}"
MYSQL_PORT="${MYSQL_PORT:-3306}"
MYSQL_USER="${MYSQL_USER:-root}"
MYSQL_DATABASE="${MYSQL_DATABASE:-agentflow}"
BACKUP_DIR="${BACKUP_DIR:-./backups/mysql}"
RETENTION_DAYS="${RETENTION_DAYS:-7}"
MYSQLDUMP_BIN="${MYSQLDUMP_BIN:-mysqldump}"
GZIP_BIN="${GZIP_BIN:-gzip}"

if ! [[ "$RETENTION_DAYS" =~ ^[0-9]+$ ]]; then
  echo "RETENTION_DAYS 必须是非负整数: $RETENTION_DAYS" >&2
  exit 2
fi
if ! [[ "$MYSQL_PORT" =~ ^[0-9]+$ ]]; then
  echo "MYSQL_PORT 必须是数字: $MYSQL_PORT" >&2
  exit 2
fi
if ! [[ "$MYSQL_DATABASE" =~ ^[A-Za-z0-9_]+$ ]]; then
  echo "MYSQL_DATABASE 只允许字母、数字、下划线: $MYSQL_DATABASE" >&2
  exit 2
fi

# 兼容只设置 MYSQL_PWD 的调用方；两者都为空则直接失败，不做弱口令兜底。
if [ -z "${MYSQL_PWD:-}" ]; then
  if [ -z "${MYSQL_PASSWORD:-}" ]; then
    echo "缺少口令：请设置 MYSQL_PASSWORD 或 MYSQL_PWD" >&2
    exit 2
  fi
  export MYSQL_PWD="$MYSQL_PASSWORD"
fi

for bin in "$MYSQLDUMP_BIN" "$GZIP_BIN"; do
  if ! command -v "$bin" >/dev/null 2>&1; then
    echo "找不到可执行文件: $bin（请安装 MySQL 8 客户端或设置对应 *_BIN 变量）" >&2
    exit 127
  fi
done

umask 077
mkdir -p "$BACKUP_DIR"
timestamp="$(date -u +%Y%m%dT%H%M%SZ)"
out_file="$BACKUP_DIR/${MYSQL_DATABASE}-${timestamp}.sql.gz"
tmp_file="${out_file}.partial"
cleanup() {
  rm -f "$tmp_file"
}
trap cleanup EXIT

echo "[mysql-backup] dumping ${MYSQL_DATABASE} from ${MYSQL_HOST}:${MYSQL_PORT} -> ${out_file}"
"$MYSQLDUMP_BIN" \
  --host="$MYSQL_HOST" \
  --port="$MYSQL_PORT" \
  --user="$MYSQL_USER" \
  --single-transaction \
  --routines \
  --triggers \
  --events \
  --default-character-set=utf8mb4 \
  --hex-blob \
  --set-gtid-purged=OFF \
  "$MYSQL_DATABASE" | "$GZIP_BIN" -c > "$tmp_file"

if [ ! -s "$tmp_file" ]; then
  echo "备份失败：输出为空" >&2
  exit 1
fi
"$GZIP_BIN" -t "$tmp_file"
mv "$tmp_file" "$out_file"
echo "[mysql-backup] ok: $(wc -c < "$out_file") bytes"

if [ "$RETENTION_DAYS" -gt 0 ]; then
  echo "[mysql-backup] pruning backups older than ${RETENTION_DAYS}d in ${BACKUP_DIR}"
  find "$BACKUP_DIR" -maxdepth 1 -type f -name "${MYSQL_DATABASE}-*.sql.gz" \
    -mmin +"$((RETENTION_DAYS * 1440))" -print -delete
fi
