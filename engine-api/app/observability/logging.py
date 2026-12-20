"""结构化日志：JSON Lines，每行带 traceId。日志红线：禁 PII 原文/提示词全文/密钥/DSN。"""

from __future__ import annotations

import json
import logging
from datetime import UTC, datetime

from ..governance.redact import safe_exc_info_summary
from .trace import current_trace_id


class TraceIdLogFilter(logging.Filter):
    def filter(self, record: logging.LogRecord) -> bool:
        record.trace_id = current_trace_id.get("") or "-"
        return True


class JsonFormatter(logging.Formatter):
    """One JSON object per line: collectors index traceId/level/logger without regex parsing."""

    def format(self, record: logging.LogRecord) -> str:
        payload: dict[str, object] = {
            "ts": datetime.fromtimestamp(record.created, tz=UTC).isoformat(timespec="milliseconds"),
            "level": record.levelname,
            "logger": record.name,
            "traceId": getattr(record, "trace_id", "-"),
            "message": record.getMessage(),
        }
        if record.exc_info:
            # 日志红线：只保留异常类型与经过脱敏/截断的单行摘要，不落完整堆栈
            # （堆栈与异常文本可能夹带用户输入 / 提示词片段）。
            payload["exc"] = safe_exc_info_summary(record.exc_info)
        return json.dumps(payload, ensure_ascii=False)


def setup_logging(level: str = "INFO") -> None:
    handler = logging.StreamHandler()
    handler.setFormatter(JsonFormatter())
    handler.addFilter(TraceIdLogFilter())
    root = logging.getLogger()
    root.handlers.clear()
    root.addHandler(handler)
    root.setLevel(level.upper())

    # uvicorn 自带 handler + formatter（`INFO:  ...`），会绕开上面的 traceId 格式，
    # 让同一进程里一半日志带 traceId、一半不带 —— 排查时最容易被误读成「链路断了」。
    # 接管这两类日志，统一走 root 的格式。
    for name in ("uvicorn", "uvicorn.error"):
        uvicorn_logger = logging.getLogger(name)
        uvicorn_logger.handlers.clear()
        uvicorn_logger.propagate = True

    # access 行由协议层在响应发送完毕后记录，此时请求级 traceId 已随上下文销毁，
    # 写出来必然是 `traceId=-`。该职责改由 main.guard 承担：只在失败/慢请求时落一行，
    # 且那行带真实 traceId（否则投影器 500ms 轮询会把日志刷满）。
    logging.getLogger("uvicorn.access").disabled = True
