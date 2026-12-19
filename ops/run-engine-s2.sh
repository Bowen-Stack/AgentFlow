#!/bin/bash
# 起 engine-api（S2 trace 实测用）；命令放在脚本里，避免 pkill -f 匹配到宿主的命令行
cd /mnt/c/Users/YYYBBW/Desktop/AgentFlow/engine-api || exit 1
export AF_ENV="${AF_ENV:-dev}"
export AF_PG_DSN='postgresql://agentflow:agentflow@127.0.0.1:5433/agentflow_events'
export AF_REDIS_URL='redis://127.0.0.1:56379/0'
export AF_INTERNAL_TOKEN='dev-internal-token'
export AF_MQ_ENABLED='false'
exec /root/venv-af/bin/python -m uvicorn app.main:app --host 0.0.0.0 --port 8000
