#!/usr/bin/env bash
# AgentFlow PostgreSQL（引擎事件库）逻辑备份：pg_dump -Fc 自定义格式。
#
# 自定义格式支持 pg_restore 选择性恢复与并行恢复；pgvector 扩展是否安装记录在
# 同目录 .meta 清单中，恢复脚本据此校验目标库是否具备 vector 扩展。
# 口令通过标准 PGPASSWORD 环境变量传递，不出现在命令行。
set -euo pipefail

usage() {
  cat <<'EOF'
用法: postgres-backup.sh

从环境变量读取配置（没有任何默认口令）：
  PGHOST               主机（默认 127.0.0.1）
  PGPORT               端口（默认 5432；本地 compose 映射在 5433）
  PGUSER               用户（默认 agentflow）
  PGPASSWORD           口令（必填；PostgreSQL 客户端原生环境变量）
  PGDATABASE           要备份的库（默认 agentflow_events）
  BACKUP_DIR           备份输出目录（默认 ./backups/postgres）
  RETENTION_DAYS       保留天数（默认 7；0 表示不清理旧备份）
  PG_DUMP_BIN          pg_dump（默认 pg_dump）
  PSQL_BIN             psql（默认 psql）

输出：
  $BACKUP_DIR/<database>-<UTC时间戳>.dump        pg_dump -Fc 自定义格式
  $BACKUP_DIR/<database>-<UTC时间戳>.meta        文本清单（含 pgvector 版本/是否安装）

pgvector 说明：engine-api 的向量索引依赖 vector 扩展；备份只读数据，不修改扩展。
若源库未安装 vector，清单会写明 absent，恢复时不做 vector 校验。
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

PGHOST="${PGHOST:-127.0.0.1}"
PGPORT="${PGPORT:-5432}"
PGUSER="${PGUSER:-agentflow}"
PGDATABASE="${PGDATABASE:-agentflow_events}"
BACKUP_DIR="${BACKUP_DIR:-./backups/postgres}"
RETENTION_DAYS="${RETENTION_DAYS:-7}"
PG_DUMP_BIN="${PG_DUMP_BIN:-pg_dump}"
PSQL_BIN="${PSQL_BIN:-psql}"

if ! [[ "$RETENTION_DAYS" =~ ^[0-9]+$ ]]; then
  echo "RETENTION_DAYS 必须是非负整数: $RETENTION_DAYS" >&2
  exit 2
fi
if ! [[ "$PGPORT" =~ ^[0-9]+$ ]]; then
  echo "PGPORT 必须是数字: $PGPORT" >&2
  exit 2
fi
if ! [[ "$PGDATABASE" =~ ^[A-Za-z_][A-Za-z0-9_]*$ ]]; then
  echo "PGDATABASE 只允许字母、数字、下划线且不以数字开头: $PGDATABASE" >&2
  exit 2
fi
if [ -z "${PGPASSWORD:-}" ]; then
  echo "缺少口令：请设置 PGPASSWORD 环境变量" >&2
  exit 2
fi

for bin in "$PG_DUMP_BIN" "$PSQL_BIN"; do
  if ! command -v "$bin" >/dev/null 2>&1; then
    echo "找不到可执行文件: $bin（请安装 PostgreSQL 16 客户端或设置 *_BIN 变量）" >&2
    exit 127
  fi
done

export PGHOST PGPORT PGUSER PGDATABASE

# pgvector 感知：记录扩展版本（未安装返回空串，不视为错误）。
vector_version="$("$PSQL_BIN" -X -A -t -v ON_ERROR_STOP=1 \
  -c "SELECT extversion FROM pg_extension WHERE extname = 'vector'" 2>/dev/null | tr -d '[:space:]' || true)"
# 检查当前库的安装情况；上面的查询若因连接失败被吞掉，由下面的 pg_dump 兜底报错。

umask 077
mkdir -p "$BACKUP_DIR"
timestamp="$(date -u +%Y%m%dT%H%M%SZ)"
out_file="$BACKUP_DIR/${PGDATABASE}-${timestamp}.dump"
meta_file="$BACKUP_DIR/${PGDATABASE}-${timestamp}.meta"
tmp_dump="${out_file}.partial"
tmp_meta="${meta_file}.partial"
cleanup() {
  rm -f "$tmp_dump" "$tmp_meta"
}
trap cleanup EXIT

echo "[postgres-backup] dumping ${PGDATABASE} from ${PGHOST}:${PGPORT} -> ${out_file}"
"$PG_DUMP_BIN" -Fc --no-owner --no-privileges \
  --dbname="$PGDATABASE" --file="$tmp_dump"

if [ ! -s "$tmp_dump" ]; then
  echo "备份失败：输出为空" >&2
  exit 1
fi
"$PG_DUMP_BIN" --version >/dev/null 2>&1 || true
if ! command -v pg_restore >/dev/null 2>&1 || ! pg_restore -l "$tmp_dump" >/dev/null 2>&1; then
  echo "备份归档校验失败：pg_restore -l 无法读取 $tmp_dump" >&2
  exit 1
fi

pg_dump_version="$("$PG_DUMP_BIN" --version | awk '{print $NF}')"
{
  echo "database=${PGDATABASE}"
  echo "timestamp_utc=${timestamp}"
  echo "format=custom"
  echo "pg_dump_version=${pg_dump_version}"
  if [ -n "$vector_version" ]; then
    echo "pgvector=present"
    echo "pgvector_version=${vector_version}"
  else
    echo "pgvector=absent"
  fi
} > "$tmp_meta"

mv "$tmp_dump" "$out_file"
mv "$tmp_meta" "$meta_file"
echo "[postgres-backup] ok: $(wc -c < "$out_file") bytes（pgvector=${vector_version:-absent}）"

if [ "$RETENTION_DAYS" -gt 0 ]; then
  echo "[postgres-backup] pruning backups older than ${RETENTION_DAYS}d in ${BACKUP_DIR}"
  while IFS= read -r old; do
    [ -n "$old" ] || continue
    echo "$old"
    rm -f "$old" "${old%.dump}.meta"
  done < <(find "$BACKUP_DIR" -maxdepth 1 -type f -name "${PGDATABASE}-*.dump" \
    -mmin +"$((RETENTION_DAYS * 1440))" | sort)
fi
