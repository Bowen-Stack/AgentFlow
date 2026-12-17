"""请求级日志：失败/慢请求与事件尾读必须带调用方 traceId。

回归点：uvicorn 自带 access log 由协议层在响应发送完毕后记录，此时请求级 traceId
已随上下文销毁，写出来恒为 ``traceId=-``。若把它当成「trace 已打通」的证据，
会得出完全相反的结论 —— 所以这里钉的是「由谁记录、记录时上下文还在不在」。
"""

from __future__ import annotations

import logging
import uuid

import pytest
from httpx import ASGITransport, AsyncClient

from app.observability.logging import TraceIdLogFilter, setup_logging


class _Collector(logging.Handler):
    """收集 root 上的日志，并复刻生产 handler 的 traceId 注入行为。"""

    def __init__(self) -> None:
        super().__init__()
        self.records: list[logging.LogRecord] = []

    def emit(self, record: logging.LogRecord) -> None:
        TraceIdLogFilter().filter(record)
        self.records.append(record)

    def messages(self, logger_name: str, needle: str) -> list[logging.LogRecord]:
        return [r for r in self.records if r.name == logger_name and needle in r.getMessage()]


@pytest.fixture
def traced_app(settings, mem_store):
    """建好 app 之后再挂收集器：setup_logging 会清空 root handlers。"""
    from app.main import create_app

    app = create_app(settings)
    app.state.settings = settings
    app.state.store = mem_store
    collector = _Collector()
    root = logging.getLogger()
    root.addHandler(collector)
    try:
        yield app, collector
    finally:
        root.removeHandler(collector)


def _traceparent(trace_id: str) -> dict[str, str]:
    return {"traceparent": f"00-{trace_id}-{uuid.uuid4().hex[:16]}-01"}


def test_setup_logging_takes_over_the_uvicorn_loggers() -> None:
    setup_logging("INFO")

    assert logging.getLogger("uvicorn.access").disabled, (
        "不接管 uvicorn access log 的话，每个请求都会多出一行 traceId=- 的噪音，"
        "掩盖真正带 traceId 的失败行"
    )
    assert logging.getLogger("uvicorn").propagate, "uvicorn 日志应走 root 的 traceId 格式"
    assert logging.getLogger("uvicorn").handlers == []


@pytest.mark.asyncio
async def test_a_rejected_request_is_logged_with_the_callers_trace_id(traced_app):
    app, collector = traced_app
    trace_id = uuid.uuid4().hex

    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://t") as client:
        response = await client.get("/internal/events", headers=_traceparent(trace_id))

    assert response.status_code == 401
    rows = collector.messages("app.main", "http_request")
    assert len(rows) == 1, "被拒的请求必须留下恰好一行，否则线上根本不知道谁被挡了"
    assert rows[0].trace_id == trace_id, "日志里的 traceId 必须是调用方带进来的那个"
    assert "status=401" in rows[0].getMessage()
    assert "/internal/events" in rows[0].getMessage()


@pytest.mark.asyncio
async def test_a_fast_successful_call_stays_quiet(traced_app):
    app, collector = traced_app

    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://t") as client:
        response = await client.get(
            "/internal/events", headers={"X-Internal-Token": app.state.settings.internal_token}
        )

    assert response.status_code == 200
    assert not collector.messages("app.main", "http_request"), (
        "投影器每 500ms 轮询一次，2xx 快请求也记的话日志会被刷满"
    )


@pytest.mark.asyncio
async def test_event_tail_logs_the_producers_trace_id(traced_app):
    app, collector = traced_app
    execution_id = uuid.uuid4()
    await app.state.store.append(execution_id, "NodeStarted", {"i": 1})
    trace_id = uuid.uuid4().hex

    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://t") as client:
        response = await client.get(
            "/internal/events",
            headers={
                **_traceparent(trace_id),
                "X-Internal-Token": app.state.settings.internal_token,
            },
        )

    assert response.status_code == 200
    rows = collector.messages("app.api.internal", "events_tail")
    assert len(rows) == 1, "真读到事件时必须落一行，这是跨进程 trace 在引擎侧的落点"
    assert rows[0].trace_id == trace_id, "引擎侧 traceId 必须与投影器出站的一致"
    assert "count=1" in rows[0].getMessage()


@pytest.mark.asyncio
async def test_an_invalid_traceparent_still_logs_a_single_valid_trace_id(traced_app):
    app, collector = traced_app

    async with AsyncClient(transport=ASGITransport(app=app), base_url="http://t") as client:
        response = await client.get(
            "/internal/events", headers={"traceparent": f"00-{'0' * 32}-{'0' * 16}-01"}
        )

    assert response.status_code == 401
    rows = collector.messages("app.main", "http_request")
    assert len(rows) == 1
    logged = rows[0].trace_id
    assert len(logged) == 32 and logged != "0" * 32, f"全零 trace-id 应被丢弃换新值，实际：{logged}"


def test_json_formatter_emits_one_parseable_object_with_trace_id() -> None:
    import json
    import sys

    from app.observability.logging import JsonFormatter

    formatter = JsonFormatter()
    record = logging.LogRecord("app.demo", logging.INFO, __file__, 1, "hello %s", ("world",), None)
    record.trace_id = "0123456789abcdef0123456789abcdef"
    payload = json.loads(formatter.format(record))
    assert payload["level"] == "INFO"
    assert payload["logger"] == "app.demo"
    assert payload["traceId"] == "0123456789abcdef0123456789abcdef"
    assert payload["message"] == "hello world"
    assert "ts" in payload

    try:
        raise RuntimeError("boom")
    except RuntimeError:
        error_record = logging.LogRecord(
            "app.demo", logging.ERROR, __file__, 1, "failed", (), sys.exc_info()
        )
        error_record.trace_id = "-"
        failed = json.loads(formatter.format(error_record))
        assert "RuntimeError: boom" in failed["exc"]
