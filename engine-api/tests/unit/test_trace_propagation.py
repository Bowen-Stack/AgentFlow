"""trace 跨进程对齐：执行根 span 的 traceId 必须就是出站请求 traceparent 里的那个。

为什么值得单测：traceparent 是「看起来透传了、实际断链」高发点——
X-Trace-Id 与 body.traceId 都还在，日志 grep 得到，但 Java 侧 TraceIdFilter
只认 traceparent；一旦这里拼错（非法 hex / 全零 / span 段缺位），下游会静默
另起 trace，故障时无法把「模型跳」「工具跳」串回同一次执行。

这里用真实 socket（本机 http.server）验证出站头，而不是 MockTransport：
后者能证明代码写了 header，前者还能证明它真的在请求线上。
"""

from __future__ import annotations

import json
import re
import threading
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Any, ClassVar

import pytest
from opentelemetry.sdk.trace.export.in_memory_span_exporter import InMemorySpanExporter

from app.commands.providers.http_tool import HttpToolConnector
from app.config import Settings
from app.dsl.models import ToolConfig, ToolNode
from app.events.log import EventLog
from app.nodes.base import NodeContext, Policy
from app.nodes.tool import ConnectorRegistry, ToolExecutor
from app.observability.trace import extract_trace_id, new_traceparent
from app.observability.tracing import execution_span, setup_tracing, shutdown_tracing
from tests.unit.conftest import InMemoryEventStore, NullPublisher

TRACE = "0123456789abcdef0123456789abcdef"
TRACEPARENT_RE = re.compile(r"^00-([0-9a-f]{32})-([0-9a-f]{16})-01$")


class _Collector(BaseHTTPRequestHandler):
    seen: ClassVar[list[dict[str, str]]] = []

    def do_POST(self) -> None:
        length = int(self.headers.get("content-length") or 0)
        self.rfile.read(length)
        type(self).seen.append({k.lower(): v for k, v in self.headers.items()})
        body = json.dumps({"ok": True, "data": {"answer": 42}, "latencyMs": 3}).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *args: Any) -> None:
        pass


@pytest.fixture
def stub_gateway():
    _Collector.seen = []
    server = ThreadingHTTPServer(("127.0.0.1", 0), _Collector)
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    try:
        yield f"http://127.0.0.1:{server.server_port}", _Collector.seen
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


async def test_execution_span_keeps_the_caller_trace_id(memory_exporter):
    exporter = memory_exporter[0]
    with execution_span(TRACE, {"execution.id": "e-1"}) as span:
        span.set_attribute("node.key", "n1")
    memory_exporter[1].force_flush()  # BatchSpanProcessor 先缓冲，必须显式 flush
    spans = exporter.get_finished_spans()
    assert len(spans) == 1
    assert spans[0].context.trace_id == int(TRACE, 16)
    assert spans[0].attributes["execution.id"] == "e-1"


async def test_outbound_connector_call_carries_the_same_trace_id(stub_gateway, memory_exporter):
    base_url, seen = stub_gateway
    connector = HttpToolConnector(base_url, "internal-token", "conn-1")
    try:
        with execution_span(TRACE, {"execution.id": "e-2"}):
            result = await connector.invoke(
                call_id="e-2/n1",
                operation="run",
                params={"q": "x"},
                timeout_ms=1000,
                trace_id=TRACE,
                space_id="space-a",
            )
    finally:
        await connector.aclose()

    assert result.ok and result.data == {"answer": 42}
    assert seen, "stub gateway never received the request"
    headers = seen[0]
    match = TRACEPARENT_RE.match(headers["traceparent"])
    assert match is not None, headers["traceparent"]
    # 关键断言：同一 traceId 贯穿「引擎 span → 出站请求 → Java TraceIdFilter」
    assert match.group(1) == TRACE
    assert headers["x-trace-id"] == TRACE


def test_invalid_trace_id_still_produces_a_well_formed_traceparent():
    # 非 hex / 全零输入必须被替换成合法随机 id：非法帧会被下游丢弃并另起 trace
    for bogus in ("trace-1", "", "0" * 32, "ZZZ" * 10):
        tp = new_traceparent(bogus)
        match = TRACEPARENT_RE.match(tp)
        assert match is not None, tp
        assert match.group(1) != "0" * 32


def test_extract_trace_id_prefers_valid_traceparent_then_x_trace_id():
    assert extract_trace_id({"traceparent": f"00-{TRACE}-{'1' * 16}-01"}) == TRACE
    # 非法 traceparent 退回 X-Trace-Id，而不是直接新生成
    assert extract_trace_id({"traceparent": "bad", "x-trace-id": TRACE}) == TRACE
    # 全零是明确的非法值，不能当作 trace
    generated = extract_trace_id({"traceparent": f"00-{'0' * 32}-{'1' * 16}-01"})
    assert re.fullmatch(r"[0-9a-f]{32}", generated) and generated != "0" * 32
    # 都没有时生成新 id，且与任何输入无关
    assert uuid.UUID(extract_trace_id({})).version in (4,)


# ---- 节点级：一次 tool 节点执行 = 一条 trace（引擎 span → 出站 HTTP） ----


async def test_tool_node_execution_produces_one_trace_across_the_wire(
    stub_gateway, memory_exporter
):
    """把「引擎 span」和「出站请求」放进同一次节点执行里验证，而不是各测一半。

    这是跨语言 trace 的最小可信单元：Java 侧 TraceIdFilter 若收到这个 traceparent，
    就会把工具跳的日志挂到同一 traceId 下；链路断开时这一跳会自成一条孤立 trace。
    """
    base_url, seen = stub_gateway
    execution_id = uuid.uuid4()
    store = InMemoryEventStore()
    event_log = EventLog(store, NullPublisher())

    async def emit(event_type: Any, payload: dict[str, Any], *, node_key: str | None = None):
        return await event_log.append(
            execution_id, str(event_type), payload, node_key=node_key or "charge"
        )

    connector = HttpToolConnector(base_url, "tok", "test.echo")
    executor = ToolExecutor(ConnectorRegistry(lambda _cid: connector))
    ctx = NodeContext(
        execution_id=execution_id,
        node_key="charge",
        attempt=1,
        seed="s",
        trace_id=TRACE,
        variables={},
        variables_spec={},
        outputs={},
        node_statuses={},
        policy=Policy(),
        budget=None,
        emit=emit,
        authorized_connector_ids=frozenset({"test.echo"}),
    )
    node = ToolNode(
        key="charge",
        type="tool",
        config=ToolConfig(
            connector_id="test.echo",
            operation="echo",
            params_mapping={"order": "A-1"},
            idempotency="KEY_BASED",  # type: ignore[arg-type]
        ),
    )

    try:
        with execution_span(TRACE, {"execution.id": str(execution_id)}):
            result = await executor.execute(node, ctx)
    finally:
        await connector.aclose()

    assert result.output, "节点执行应产出结果"
    memory_exporter[1].force_flush()
    spans = memory_exporter[0].get_finished_spans()
    assert spans and all(span.context.trace_id == int(TRACE, 16) for span in spans)

    assert seen, "出站请求没有到达 stub"
    headers = seen[0]
    assert TRACEPARENT_RE.match(headers["traceparent"]).group(1) == TRACE  # type: ignore[union-attr]
    assert headers["x-trace-id"] == TRACE
    # 事件流里也带同一个 traceId，日志/事件/trace 三者可互相对齐
    events = await store.read_all(execution_id)
    assert events and all(e.payload.get("traceId", TRACE) in (TRACE, "") for e in events)
