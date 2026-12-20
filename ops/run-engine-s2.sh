#!/usr/bin/env bash
# 本地起 engine-api（S2 trace / 故障演练用）。
# 原脚本硬编码了个人路径与固定解释器；现改为通用模板：仓库根目录按脚本位置推导，
# 解释器、监听地址与依赖地址都可用环境变量覆盖，不包含任何个人路径或真实凭据。
#
# 用法（从任意目录执行均可）：
#   ./ops/run-engine-s2.sh
#   AF_PYTHON_BIN=/path/to/venv/bin/python AF_ENGINE_PORT=8000 ./ops/run-engine-s2.sh
#
# 可覆盖的变量（默认值仅指向本地开发 compose 的映射端口，不是生产凭据）：
#   AF_REPO_ROOT        仓库根目录（默认：本脚本所在目录的上一级）
#   AF_PYTHON_BIN       Python 解释器（默认：$AF_REPO_ROOT/engine-api/.venv/bin/python，
#                       也兼容 Windows venv 的 Scripts/python.exe）
#   AF_ENV              运行环境（默认 dev）
#   AF_PG_DSN           PostgreSQL 连接串（默认指向本地 compose 的 127.0.0.1:5433）
#   AF_REDIS_URL        Redis 连接串（默认 redis://127.0.0.1:6379/0）
#   AF_INTERNAL_TOKEN   控制面内部令牌（默认 dev-internal-token，仅本地开发）
#   AF_MQ_ENABLED       是否启用 MQ（默认 false）
#   AF_BIND_HOST        uvicorn 监听地址（默认 127.0.0.1）
#   AF_ENGINE_PORT      uvicorn 监听端口（默认 8000）
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="${AF_REPO_ROOT:-$(cd "$SCRIPT_DIR/.." && pwd)}"
ENGINE_DIR="$REPO_ROOT/engine-api"

if [ ! -d "$ENGINE_DIR" ]; then
  echo "找不到引擎目录: $ENGINE_DIR（可用 AF_REPO_ROOT 指定仓库根目录）" >&2
  exit 1
fi

if [ -n "${AF_PYTHON_BIN:-}" ]; then
  PYTHON_BIN="$AF_PYTHON_BIN"
elif [ -x "$ENGINE_DIR/.venv/Scripts/python.exe" ]; then
  PYTHON_BIN="$ENGINE_DIR/.venv/Scripts/python.exe"
elif [ -x "$ENGINE_DIR/.venv/bin/python" ]; then
  PYTHON_BIN="$ENGINE_DIR/.venv/bin/python"
else
  PYTHON_BIN="${PYTHON:-python3}"
fi
if ! command -v "$PYTHON_BIN" >/dev/null 2>&1; then
  echo "找不到 Python 解释器: $PYTHON_BIN（请设置 AF_PYTHON_BIN 或先创建 engine-api/.venv）" >&2
  exit 127
fi

export AF_ENV="${AF_ENV:-dev}"
export AF_PG_DSN="${AF_PG_DSN:-postgresql://agentflow:agentflow@127.0.0.1:5433/agentflow_events}"
export AF_REDIS_URL="${AF_REDIS_URL:-redis://127.0.0.1:6379/0}"
export AF_INTERNAL_TOKEN="${AF_INTERNAL_TOKEN:-dev-internal-token}"
export AF_MQ_ENABLED="${AF_MQ_ENABLED:-false}"
BIND_HOST="${AF_BIND_HOST:-127.0.0.1}"
ENGINE_PORT="${AF_ENGINE_PORT:-8000}"

cd "$ENGINE_DIR"
exec "$PYTHON_BIN" -m uvicorn app.main:app --host "$BIND_HOST" --port "$ENGINE_PORT"
