#!/bin/bash
# 失败路径 trace 定位验证：故意带错内部令牌，看日志能否按 traceId 找到这次拒绝
set -u
TID=$(/root/venv-af/bin/python -c 'import uuid; print(uuid.uuid4().hex)')
SPAN=$(/root/venv-af/bin/python -c 'import uuid; print(uuid.uuid4().hex[:16])')
echo "sent traceparent: 00-${TID}-${SPAN}-01"
curl -sS -m 5 -o /dev/null -w "http_status=%{http_code}\n" \
  -H "traceparent: 00-${TID}-${SPAN}-01" \
  -H "X-Internal-Token: wrong-token" \
  "http://127.0.0.1:8000/internal/events?after_seq=0&limit=5"
echo "--- 引擎日志按 traceId=${TID} 定位 ---"
grep "${TID}" /root/s2logs/engine-trace.log || echo "NO_MATCH"
