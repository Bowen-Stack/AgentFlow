#!/usr/bin/env bash
# AgentFlow PostgreSQL（引擎事件库）恢复：pg_restore 自定义格式 dump。
#
# 校验输入归档、目标库连接与 pgvector 可用性；支持恢复到新的目标库（--create-db）。
# 默认要求 --yes 防止误操作。
set -euo pipefail

usage() {
  cat <<'EOF'
用法: postgres-restore.sh [--yes] [--target-db DB] [--create-db] [--clean] <dump-file.dump>

从环境变量读取连接配置（没有任何默认口令）：
  PGHOST               主机（默认 127.0.0.1）
  PGPORT               端口（默认 5432；本地 compose 映射在 5433）
  PGUSER               用户（默认 agentflow）
  PGPASSWORD           口令（必填）
  PGDATABASE           目标库缺省值（默认 agentflow_events）；--target-db / PG_TARGET_DB 优先
  PG_TARGET_DB         目标库（等同于 --target-db）
  PG_ADMIN_DB          创建目标库时连接的维护库（默认 postgres）
  PG_RESTORE_BIN       pg_restore（默认 pg_restore）
  PSQL_BIN             psql（默认 psql）
  PG_SKIP_EXTENSION_CHECK=1  跳过 pgvector 可用性校验（不推荐；仅限确认不需要向量的环境）

选项：
  --yes, -y            确认执行恢复（或设置 PG_RESTORE_CONFIRM=YES）
  --target-db DB       恢复到指定库
  --create-db          目标库不存在时尝试创建（需要建库权限）
  --clean              恢复前 DROP 归档中已有的对象（pg_restore --clean --if-exists）
  --skip-extension-check  跳过 pgvector 可用性校验

说明：
  - 目标库名只允许字母、数字、下划线且不以数字开头。
  - 源库备份时安装了 pgvector 的，目标库必须运行在带 vector 扩展的 PostgreSQL 上
    （例如 pgvector/pgvector:pg16，见 ops/docker-compose.infra.yml）。
  - 恢复会对目标库现有同名对象产生影响，请先确认目标库或先做备份。
EOF
}

confirm="${PG_RESTORE_CONFIRM:-}"
target_db="${PG_TARGET_DB:-${PGDATABASE:-agentflow_events}}"
create_db=0
clean=0
skip_ext_check="${PG_SKIP_EXTENSION_CHECK:-0}"
dump_file=""

while [ "$#" -gt 0 ]; do
  case "$1" in
    -h|--help) usage; exit 0 ;;
    -y|--yes) confirm=YES; shift ;;
    --target-db)
      [ "$#" -ge 2 ] || { echo "--target-db 需要参数" >&2; exit 2; }
      target_db="$2"; shift 2 ;;
    --target-db=*) target_db="${1#*=}"; shift ;;
    --create-db) create_db=1; shift ;;
    --clean) clean=1; shift ;;
    --skip-extension-check) skip_ext_check=1; shift ;;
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
if ! [[ "$target_db" =~ ^[A-Za-z_][A-Za-z0-9_]*$ ]]; then
  echo "目标库名只允许字母、数字、下划线且不以数字开头: $target_db" >&2
  exit 2
fi
if [ "$confirm" != "YES" ]; then
  echo "拒绝执行：恢复会写入目标库 ${target_db}。确认请加 --yes 或设置 PG_RESTORE_CONFIRM=YES" >&2
  exit 3
fi

PGHOST="${PGHOST:-127.0.0.1}"
PGPORT="${PGPORT:-5432}"
PGUSER="${PGUSER:-agentflow}"
PG_ADMIN_DB="${PG_ADMIN_DB:-postgres}"
PG_RESTORE_BIN="${PG_RESTORE_BIN:-pg_restore}"
PSQL_BIN="${PSQL_BIN:-psql}"

if [ -z "${PGPASSWORD:-}" ]; then
  echo "缺少口令：请设置 PGPASSWORD 环境变量" >&2
  exit 2
fi
for bin in "$PG_RESTORE_BIN" "$PSQL_BIN"; do
  command -v "$bin" >/dev/null 2>&1 || { echo "找不到可执行文件: $bin" >&2; exit 127; }
done
export PGHOST PGPORT PGUSER

# 1) 校验归档可被 pg_restore 读取，并列出内容用于扩展判断。
archive_list="$("$PG_RESTORE_BIN" -l "$dump_file")" || {
  echo "备份文件不是合法的 pg_restore 归档: $dump_file" >&2
  exit 2
}

# 2) 判断备份是否需要 pgvector：优先读 .meta，其次检查归档中的 CREATE EXTENSION vector。
meta_file="${dump_file%.dump}.meta"
needs_vector=0
if [ -f "$meta_file" ]; then
  if grep -Eq '^pgvector=present$' "$meta_file"; then
    needs_vector=1
  fi
elif printf '%s\n' "$archive_list" | grep -Eiq 'EXTENSION[[:space:]]+vector\b'; then
  needs_vector=1
fi

# 3) 确认目标库是否存在；不存在时按 --create-db 决定创建或报错。
db_exists_raw=""
if ! db_exists_raw="$("$PSQL_BIN" -X -A -t --dbname="$PG_ADMIN_DB" -v ON_ERROR_STOP=1 \
  -c "SELECT 1 FROM pg_database WHERE datname = '${target_db}'" 2>/dev/null)"; then
  echo "无法连接 PostgreSQL 维护库 ${PG_ADMIN_DB}（主机 ${PGHOST}:${PGPORT}，用户 ${PGUSER}）" >&2
  exit 2
fi
db_exists="$(printf '%s' "$db_exists_raw" | tr -d '[:space:]')"
if [ "$db_exists" != "1" ]; then
  if [ "$create_db" -eq 1 ]; then
    echo "[postgres-restore] 创建目标库: ${target_db}"
    "$PSQL_BIN" -X --dbname="$PG_ADMIN_DB" -v ON_ERROR_STOP=1 \
      -c "CREATE DATABASE \"${target_db}\""
  else
    echo "目标库 ${target_db} 不存在；如希望脚本创建请加 --create-db 或预先 createdb" >&2
    exit 2
  fi
fi

# 4) pgvector 感知：备份包含 vector 扩展时，目标实例必须提供该扩展。
if [ "$needs_vector" -eq 1 ] && [ "$skip_ext_check" != "1" ]; then
  available="$("$PSQL_BIN" -X -A -t --dbname="$target_db" -v ON_ERROR_STOP=1 \
    -c "SELECT 1 FROM pg_available_extensions WHERE name = 'vector'" 2>/dev/null | tr -d '[:space:]' || true)"
  if [ "$available" != "1" ]; then
    echo "目标库 ${target_db} 所在实例未提供 pgvector 扩展（vector）；请使用 pgvector/pgvector:pg16 等镜像，或迁移到已安装扩展的实例。" >&2
    echo "如确认不需要向量功能可加 --skip-extension-check 跳过（可能导致 CREATE EXTENSION vector 失败）。" >&2
    exit 2
  fi
fi

# 5) 执行恢复。
args=(--dbname="$target_db" --no-owner --no-privileges --exit-on-error)
if [ "$clean" -eq 1 ]; then
  args+=(--clean --if-exists)
fi
echo "[postgres-restore] 恢复 ${dump_file} -> ${PGHOST}:${PGPORT}/${target_db}（pgvector=$([ "$needs_vector" -eq 1 ] && echo required || echo absent)）"
"$PG_RESTORE_BIN" "${args[@]}" "$dump_file"

# 6) 恢复后核验扩展状态。
echo "[postgres-restore] 完成。扩展状态："
"$PSQL_BIN" -X --dbname="$target_db" -v ON_ERROR_STOP=1 \
  -c "SELECT extname, extversion FROM pg_extension WHERE extname = 'vector'"
echo "[postgres-restore] 建议核对：SELECT count(*) FROM execution_event; 以及 engine-api 启动迁移版本。"
