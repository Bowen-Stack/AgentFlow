"""一条 trace 定位失败环节（验收）。

验收标准不是「代码里写了 header」，而是：拿到用户报障时给的**那一个** traceId，
就能指认卡在哪个节点、哪一跳、什么错误码、是否可重试。所以这里让真实 HTTP 出站
失败（本机 http.server 返回 503），再只用 traceId 从两条独立证据链复原现场：

- span 链：execution span → node span（node_key / outcome / attempts）
- 事件流：NodeFailed（errorCode / class / retryable）与 ExecutionFailed

两条链必须在同一个 traceId 下自洽，否则故障时只能靠猜。
"""

from __future__ import annotations

import json
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Any, ClassVar

import pytest
from opentelemetry.sdk.trace.export.in_memory_span_exporter import InMemorySpanExporter

from app.commands.providers.http_tool import HttpToolConnector
from app.config import Settings
from app.engine.requests import ExecuteRequest
from app.events.types import EventType
from app.nodes.tool import ConnectorRegistry, ToolExecutor
from app.observability.tracing import setup_tracing, shutdown_tracing
from tests.unit.conftest import make_execute_request, make_stack

TRACEPARENT_RE = r"^00-([0-9a-f]{32})-([0-9a-f]{16})-01$"


class _FailingConnector(BaseHTTPRequestHandler):
    """模拟 connector-service：服务自身异常，响应体带错误码与瞬时性。"""

    seen: ClassVar[list[dict[str, str]]] = []

    def do_POST(self) -> None:
        length = int(self.headers.get("content-length") or 0)
        self.rfile.read(length)
        type(self).seen.append({k.lower(): v for k, v in self.headers.items()})
        body = json.dumps(
            {"ok": False, "errorCode": "CONN-HTTP-5XX", "transientError": False}
        ).encode()
        self.send_response(503)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *args: Any) -> None:
        pass


@pytest.fixture
def failing_gateway():
    _FailingConnector.seen = []
    server = ThreadingHTTPServer(("127.0.0.1", 0), _FailingConnector)
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    try:
        yield f"http://127.0.0.1:{server.server_port}", _FailingConnector.seen
    finally:
        server.shutdown()
        server.server_close()
        thread.join(timeout=5)


@pytest.fixture
def memory_exporter():
    exporter = InMemorySpanExporter()
    settings = Settings(
        _env_file=None,
        langfuse_tracing_enabled=True,
        langfuse_public_key="pk-test",
        langfuse_secret_key="sk-test",
        langfuse_otlp_endpoint="http://127.0.0.1:4318/v1/traces",
    )
    provider = setup_tracing(settings, exporter=exporter)
    assert provider is not None
    try:
        yield exporter, provider
    finally:
        shutdown_tracing(provider)


def _dsl() -> dict[str, Any]:
    return {
        "dslVersion": "1.0",
        "variables": {},
        "defaults": {
            "timeoutMs": 5000,
            "maxParallelism": 2,
            "retry": {"maxAttempts": 1, "backoffMs": 100, "backoffMultiplier": 1},
        },
        "nodes": [
            {
                "key": "charge",
                "type": "tool",
                "config": {
                    "connectorId": "test.echo",
                    "operation": "charge",
                    "paramsMapping": {"order": "A-1"},
                },
            },
            {"key": "end", "type": "end", "config": {"resultMapping": {"status": "done"}}},
        ],
        "edges": [{"from": "charge", "to": "end"}],
    }


async def test_single_trace_id_locates_the_failing_hop(
    settings, fake_redis, mem_store, failing_gateway, memory_exporter
):
    base_url, seen = failing_gateway
    connector = HttpToolConnector(base_url, "internal-token", "test.echo")
    tool_executor = ToolExecutor(ConnectorRegistry(lambda _cid: connector))
    dispatcher, _, _ = make_stack(settings, fake_redis, mem_store, tool_executor=tool_executor)
    req = ExecuteRequest.model_validate(make_execute_request(_dsl(), initialVariables={}))
    trace_id = req.trace_id

    try:
        await dispatcher.submit(req)
        task = dispatcher._tasks[req.execution_id]
        await task
    finally:
        await connector.aclose()

    # 1) 出站这一跳带的是同一个 traceId（否则 Java 侧日志挂不到这条 trace 上）
    assert seen, "工具出站请求没有到达 stub"
    traceparent = seen[0]["traceparent"]
    assert traceparent.split("-")[1] == trace_id
    assert seen[0]["x-trace-id"] == trace_id

    # 2) 事件流：失败落在哪个节点、哪个错误码、是否可重试，一眼可见
    events = await mem_store.read_all(req.execution_id)
    failed = [e for e in events if e.event_type == EventType.NODE_FAILED]
    assert failed, "没有节点失败事件"
    payload = failed[-1].payload
    assert failed[-1].node_key == "charge"
    assert payload["errorCode"] == "CONN-HTTP-5XX"
    assert payload["retryable"] is False
    terminal = [e for e in events if e.event_type == EventType.EXECUTION_FAILED]
    assert terminal and terminal[-1].payload.get("errorCode") == "CONN-HTTP-5XX"
    # 失败后下游节点不得被调度
    assert all(e.node_key != "end" for e in events)

    # 3) span 链：同一条 traceId 下能找到这个节点及其结果码
    memory_exporter[1].force_flush()
    spans = memory_exporter[0].get_finished_spans()
    same_trace = [s for s in spans if s.context.trace_id == int(trace_id, 16)]
    assert same_trace, "span 没挂到透传的 traceId 上"
    node_spans = [s for s in same_trace if s.attributes.get("node_key") == "charge"]
    assert node_spans, (
        f"traceId 下找不到失败节点：{[(s.name, dict(s.attributes)) for s in same_trace]}"
    )
    assert node_spans[0].attributes["outcome"] == "CONN-HTTP-5XX"
    assert node_spans[0].attributes["attempts"] == 1


async def test_failed_execution_keeps_the_same_trace_in_the_event_stream(
    settings, fake_redis, mem_store, failing_gateway, memory_exporter
):
    """事件流里的 traceId 与 span 一致：只给用户一个 id 时，两侧都能查。"""
    base_url, _ = failing_gateway
    connector = HttpToolConnector(base_url, "internal-token", "test.echo")
    dispatcher, _, _ = make_stack(
        settings,
        fake_redis,
        mem_store,
        tool_executor=ToolExecutor(ConnectorRegistry(lambda _cid: connector)),
    )
    req = ExecuteRequest.model_validate(make_execute_request(_dsl(), initialVariables={}))
    try:
        await dispatcher.submit(req)
        await dispatcher._tasks[req.execution_id]
    finally:
        await connector.aclose()

    events = await mem_store.read_all(req.execution_id)
    assert events
    for event in events:
        stamped = event.payload.get("traceId")
        if stamped is not None:
            assert stamped == req.trace_id
        assert event.execution_id == req.execution_id

    memory_exporter[1].force_flush()
    traces = {s.context.trace_id for s in memory_exporter[0].get_finished_spans()}
    assert traces == {int(req.trace_id, 16)}, f"出现了断链的旁支 trace：{traces}"
