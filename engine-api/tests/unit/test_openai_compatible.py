"""OpenAI 兼容真实模型 provider：请求构造、错误分类、凭据脱敏、全链路执行。"""

from __future__ import annotations

import json
import logging
from typing import Any

import httpx
import pytest

from app.commands.providers.openai_compatible import OpenAICompatibleProvider
from app.config import Settings, _guard_production
from app.engine.requests import ExecuteRequest
from app.events.types import EXECUTION_STATUS_OF_EVENT, TERMINAL_EVENTS

from .conftest import make_execute_request, make_stack


async def wait_terminal(store, execution_id, timeout_s: float = 10.0) -> str:
    import asyncio

    for _ in range(int(timeout_s / 0.05)):
        events = await store.read_all(execution_id)
        terminal = [e for e in events if e.event_type in TERMINAL_EVENTS]
        if terminal:
            return str(EXECUTION_STATUS_OF_EVENT[terminal[-1].event_type])
        await asyncio.sleep(0.05)
    raise AssertionError(f"execution {execution_id} did not reach terminal in time")


BASE = "https://llm.example.test/v1"
KEY = "sk-unit-test-secret-DO-NOT-LOG"


def _ok_body(text: str = "真实模型输出", usage: dict[str, int] | None = None) -> dict[str, Any]:
    return {
        "choices": [{"message": {"role": "assistant", "content": text}}],
        "usage": usage or {"prompt_tokens": 12, "completion_tokens": 7, "total_tokens": 19},
    }


def _provider(handler: Any, **overrides: Any) -> OpenAICompatibleProvider:
    opts: dict[str, Any] = {
        "base_url": BASE,
        "api_key": KEY,
        "default_model": "deepseek-chat",
        "transport": httpx.MockTransport(handler),
    }
    opts.update(overrides)
    return OpenAICompatibleProvider(**opts)


def _static(status: int, payload: Any = None):
    def handler(request: httpx.Request) -> httpx.Response:
        return httpx.Response(status, json=payload if payload is not None else {})

    return handler


async def _complete(provider: OpenAICompatibleProvider, **kwargs: Any):
    params: dict[str, Any] = {
        "model": "mock-large",
        "prompt": "请回答：什么是事件溯源？",
        "system": None,
        "temperature": 0.7,
        "max_tokens": 1024,
        "output_mode": "text",
        "output_schema": None,
        "seed": "a" * 64,
        "trace_id": "trace-unit-1",
    }
    params.update(kwargs)
    return await provider.complete(**params)


async def test_text_completion_constructs_request_and_maps_usage():
    seen: dict[str, Any] = {}

    def handler(request: httpx.Request) -> httpx.Response:
        seen["url"] = str(request.url)
        seen["headers"] = dict(request.headers)
        seen["body"] = json.loads(request.content)
        return httpx.Response(200, json=_ok_body())

    provider = _provider(handler)
    result = await _complete(provider)
    await provider.aclose()

    assert result.ok is True
    assert result.data == {"text": "真实模型输出", "parsed": None}
    assert result.token_usage == 19
    assert result.extra["usage"] == {"prompt": 12, "completion": 7, "total": 19}
    assert seen["url"] == BASE + "/chat/completions"
    assert seen["headers"]["authorization"] == f"Bearer {KEY}"
    assert seen["headers"]["x-trace-id"] == "trace-unit-1"
    body = seen["body"]
    assert body["model"] == "deepseek-chat"  # mock-* 占位名回落
    assert body["messages"] == [{"role": "user", "content": "请回答：什么是事件溯源？"}]
    assert body["temperature"] == 0.7
    assert body["max_tokens"] == 1024
    assert body["stream"] is False
    assert "seed" not in body
    assert "response_format" not in body


async def test_real_model_name_is_preserved():
    seen: dict[str, Any] = {}

    def handler(request: httpx.Request) -> httpx.Response:
        seen["body"] = json.loads(request.content)
        return httpx.Response(200, json=_ok_body())

    provider = _provider(handler)
    await _complete(provider, model="qwen-plus")
    await provider.aclose()
    assert seen["body"]["model"] == "qwen-plus"


async def test_full_chat_completions_url_is_not_duplicated():
    seen: dict[str, Any] = {}

    def handler(request: httpx.Request) -> httpx.Response:
        seen["path"] = request.url.path
        return httpx.Response(200, json=_ok_body())

    provider = _provider(handler, base_url=BASE + "/chat/completions")
    await _complete(provider)
    await provider.aclose()
    assert seen["path"] == "/v1/chat/completions"


async def test_json_mode_sends_response_format_and_parses():
    seen: dict[str, Any] = {}

    def handler(request: httpx.Request) -> httpx.Response:
        seen["body"] = json.loads(request.content)
        return httpx.Response(200, json=_ok_body('{"answer": 42}'))

    provider = _provider(handler)
    result = await _complete(
        provider,
        output_mode="json",
        system="你是助手",
        output_schema={"type": "object", "properties": {"answer": {"type": "integer"}}},
    )
    await provider.aclose()

    assert result.ok is True
    assert result.data["parsed"] == {"answer": 42}
    body = seen["body"]
    assert body["response_format"] == {"type": "json_object"}
    assert body["messages"][0]["role"] == "system"
    assert "Return a valid JSON object only" in body["messages"][0]["content"]
    assert '"answer"' in body["messages"][0]["content"]


async def test_json_schema_mismatch_is_permanent_and_does_not_expose_response(caplog):
    provider = _provider(_static(200, _ok_body('{"answer": "not-an-integer"}')))
    with caplog.at_level(logging.WARNING, logger="app.commands.providers.openai_compatible"):
        result = await _complete(
            provider,
            output_mode="json",
            output_schema={
                "type": "object",
                "properties": {"answer": {"type": "integer"}},
                "required": ["answer"],
            },
        )
    await provider.aclose()
    assert result.ok is False
    assert result.error_code == "LLM-SCHEMA-001"
    assert result.transient is False
    assert "not-an-integer" not in caplog.text


async def test_json_mode_invalid_json_is_permanent():
    provider = _provider(_static(200, _ok_body("not-json")))
    result = await _complete(provider, output_mode="json")
    await provider.aclose()
    assert result.ok is False
    assert result.error_code == "LLM-RESPONSE-001"
    assert result.transient is False


async def test_send_seed_is_opt_in_and_deterministic():
    seen: dict[str, Any] = {}

    def handler(request: httpx.Request) -> httpx.Response:
        seen["body"] = json.loads(request.content)
        return httpx.Response(200, json=_ok_body())

    provider = _provider(handler, send_seed=True)
    await _complete(provider, seed="abcdef12" + "0" * 56)
    await provider.aclose()
    assert seen["body"]["seed"] == 0xABCDEF12 % (2**31)


@pytest.mark.parametrize(
    ("status", "code", "transient"),
    [
        (401, "LLM-AUTH-001", False),
        (403, "LLM-AUTH-001", False),
        (429, "LLM-RATE_LIMIT-001", True),
        (400, "LLM-REQUEST-001", False),
        (404, "LLM-REQUEST-001", False),
        (422, "LLM-REQUEST-001", False),
        (500, "LLM-UPSTREAM-001", True),
        (503, "LLM-UPSTREAM-001", True),
    ],
)
async def test_status_classification(status: int, code: str, transient: bool):
    provider = _provider(_static(status))
    result = await _complete(provider)
    await provider.aclose()
    assert result.ok is False
    assert result.error_code == code
    assert result.transient is transient


async def test_timeout_is_transient():
    def handler(request: httpx.Request) -> httpx.Response:
        raise httpx.ReadTimeout("upstream too slow", request=request)

    provider = _provider(handler)
    result = await _complete(provider)
    await provider.aclose()
    assert result.error_code == "LLM-TIMEOUT-001"
    assert result.transient is True


async def test_network_error_is_transient():
    def handler(request: httpx.Request) -> httpx.Response:
        raise httpx.ConnectError("dns failed", request=request)

    provider = _provider(handler)
    result = await _complete(provider)
    await provider.aclose()
    assert result.error_code == "LLM-UPSTREAM-001"
    assert result.transient is True


async def test_empty_and_oversized_content_are_permanent():
    empty = _provider(_static(200, {"choices": [{"message": {"content": " "}}]}))
    r1 = await _complete(empty)
    await empty.aclose()
    assert r1.error_code == "LLM-RESPONSE-001"
    assert r1.transient is False

    big = _provider(_static(200, _ok_body("x" * 50)), max_response_chars=10)
    r2 = await _complete(big)
    await big.aclose()
    assert r2.error_code == "LLM-RESPONSE-001"


async def test_multimodal_content_parts_are_joined():
    body = {
        "choices": [{"message": {"content": [{"type": "text", "text": "A"}, {"text": "B"}]}}],
        "usage": {},
    }
    provider = _provider(_static(200, body))
    result = await _complete(provider)
    await provider.aclose()
    assert result.ok is True
    assert result.data["text"] == "AB"
    assert result.token_usage > 0  # 上游无 usage 时回落估算


def _unreachable(request: httpx.Request) -> httpx.Response:
    raise AssertionError("未配置时不应发出任何网络请求")


async def test_not_configured_returns_actionable_error_without_network():
    provider = _provider(_unreachable, api_key="", base_url="")
    result = await _complete(provider)
    await provider.aclose()
    assert result.ok is False
    assert result.error_code == "LLM-NOT_CONFIGURED-001"
    assert result.transient is False


async def test_api_key_is_never_logged(caplog):
    def handler(request: httpx.Request) -> httpx.Response:
        return httpx.Response(500, text=f"upstream echoed secret {KEY}")

    with caplog.at_level(logging.WARNING, logger="app.commands.providers.openai_compatible"):
        provider = _provider(handler)
        result = await _complete(provider)
        await provider.aclose()
    assert result.error_code == "LLM-UPSTREAM-001"
    assert KEY not in caplog.text
    assert "upstream echoed secret" not in caplog.text
    assert "detail=status=500" in caplog.text


_PROD_STORAGE = {
    "pg_dsn": "postgresql://af_engine:s3cure-prod-db-pass@postgres:5432/agentflow_events",
    "redis_url": "redis://:s3cure-prod-redis-pass@redis:6379/0",
}


def test_production_guard_rejects_plain_http_endpoint(monkeypatch):
    monkeypatch.setenv("AF_PRODUCTION", "true")
    settings = Settings(
        **_PROD_STORAGE,
        internal_token="strong-production-token",
        engine_token="distinct-engine-token",  # 生产入站凭据须与控制面分离
        llm_base_url="http://internal-llm.local/v1",
        llm_api_key=KEY,
    )
    with pytest.raises(RuntimeError, match="https"):
        _guard_production(settings)


def test_production_guard_allows_https(monkeypatch):
    monkeypatch.setenv("AF_PRODUCTION", "true")
    settings = Settings(
        **_PROD_STORAGE,
        internal_token="strong-production-token",
        engine_token="distinct-engine-token",  # 生产入站凭据须与控制面分离
        llm_base_url="https://api.deepseek.com/v1",
        llm_api_key=KEY,
    )
    _guard_production(settings)


def test_production_guard_requires_distinct_engine_token(monkeypatch):
    """生产模式不允入站凭据回退成控制面共享令牌。"""
    monkeypatch.setenv("AF_PRODUCTION", "true")
    merged = Settings(
        **_PROD_STORAGE,
        internal_token="strong-production-token",
        engine_token="strong-production-token",
        llm_base_url="https://api.deepseek.com/v1",
    )
    with pytest.raises(RuntimeError, match="AF_ENGINE_INTERNAL_TOKEN"):
        _guard_production(merged)

    weak = Settings(
        **_PROD_STORAGE,
        internal_token="strong-production-token",
        engine_token="dev-internal-token",
        llm_base_url="https://api.deepseek.com/v1",
    )
    with pytest.raises(RuntimeError, match="AF_ENGINE_INTERNAL_TOKEN"):
        _guard_production(weak)


async def test_end_to_end_execution_uses_real_provider(settings, fake_redis, mem_store, demo_dsl):
    """把真实 provider 注入 dispatcher，验证整条工作流用真实模型输出跑完。"""
    calls: list[str] = []

    def handler(request: httpx.Request) -> httpx.Response:
        calls.append(json.loads(request.content)["model"])
        return httpx.Response(200, json=_ok_body("来自真实模型的答案"))

    real = _provider(handler)

    for node in demo_dsl["nodes"]:
        if node["type"] == "llm":
            node["config"]["provider"] = "openai-compatible"
    dispatcher, _, _ = make_stack(
        settings,
        fake_redis,
        mem_store,
        llm_providers={real.name: real},
    )
    req = ExecuteRequest.model_validate(make_execute_request(demo_dsl))
    await dispatcher.submit(req)
    status = await wait_terminal(mem_store, req.execution_id)
    await real.aclose()

    assert status == "SUCCEEDED"
    assert calls == ["deepseek-chat", "deepseek-chat"]


# ---------- 模型清单（画布下拉的数据来源） ----------


async def test_list_models_reads_upstream_catalog() -> None:
    seen: dict[str, Any] = {}

    def handler(request: httpx.Request) -> httpx.Response:
        seen["url"] = str(request.url)
        seen["auth"] = request.headers.get("authorization")
        return httpx.Response(
            200,
            json={
                "object": "list",
                "data": [
                    {"id": "deepseek-reasoner", "owned_by": "x"},
                    {"id": "deepseek-chat"},
                    {"id": "deepseek-chat"},  # 上游重复项不应重复出现
                ],
            },
        )

    catalog = await _provider(handler).list_models()

    assert catalog.configured is True
    assert catalog.error is None
    assert catalog.models == ["deepseek-chat", "deepseek-reasoner"]
    assert seen["url"] == "https://llm.example.test/v1/models"
    assert seen["auth"] == f"Bearer {KEY}"


async def test_list_models_unconfigured_returns_empty_without_request() -> None:
    def handler(request: httpx.Request) -> httpx.Response:
        raise AssertionError("未配置端点时不应发起请求")

    catalog = await _provider(handler, api_key="").list_models()

    assert catalog.configured is False
    assert catalog.models == []
    assert catalog.error is None


async def test_list_models_rejects_without_leaking_upstream_body() -> None:
    def handler(request: httpx.Request) -> httpx.Response:
        return httpx.Response(401, json={"error": {"message": f"bad key {KEY}"}})

    catalog = await _provider(handler).list_models()

    assert catalog.configured is True
    assert catalog.models == []
    assert catalog.error == "LLM-AUTH-001"


async def test_list_models_handles_non_json_body() -> None:
    def handler(request: httpx.Request) -> httpx.Response:
        return httpx.Response(200, text="<html>not json</html>")

    catalog = await _provider(handler).list_models()

    assert catalog.configured is True
    assert catalog.models == []
    assert catalog.error == "LLM-RESPONSE-001"


async def test_list_models_transport_failure_is_reported_not_raised() -> None:
    def handler(request: httpx.Request) -> httpx.Response:
        raise httpx.ConnectError("boom", request=request)

    catalog = await _provider(handler).list_models()

    assert catalog.configured is True
    assert catalog.models == []
    assert catalog.error == "LLM-UPSTREAM-001"


# ---------- 流式（OutputDelta 展示层） ----------


def _sse_body(*events: dict[str, Any]) -> bytes:
    """拼出 OpenAI 兼容的 SSE 流响应体。"""
    chunks = [f"data: {json.dumps(e, ensure_ascii=False)}\n\n".encode() for e in events]
    chunks.append(b"data: [DONE]\n\n")
    return b"".join(chunks)


def _delta(content: str) -> dict[str, Any]:
    return {"choices": [{"delta": {"content": content}}]}


async def test_stream_enabled_sends_stream_flag_and_assembles_deltas():
    seen: dict[str, Any] = {}

    def handler(request: httpx.Request) -> httpx.Response:
        seen["body"] = json.loads(request.content)
        return httpx.Response(
            200,
            content=_sse_body(_delta("事件"), _delta("溯源"), _delta("是"), _delta("好文明")),
            headers={"Content-Type": "text/event-stream"},
        )

    provider = _provider(handler, stream=True)
    result = await _complete(provider)
    await provider.aclose()

    assert seen["body"]["stream"] is True
    assert result.ok is True
    # 完整结果与非流式路径完全一致
    assert result.data["text"] == "事件溯源是好文明"
    # 增量作为展示层事件单独携带，供节点在 COMMAND_COMPLETED 前逐个推送
    assert result.extra["deltas"] == ["事件", "溯源", "是", "好文明"]


async def test_stream_on_delta_is_invoked_per_token_in_order():
    """真实时流式：on_delta 在上游每产出一个 delta 时立即回调，顺序与到达一致。

    回调发生在整段流读完之前（_complete_stream 的 aiter_lines 循环内），
    而非完整响应到达后批量回放——这是此前流式修复的核心断言。
    """
    invocation_log: list[str] = []
    completed_at: list[int] = []  # 记录回调发生时已读到的 delta 数

    async def on_delta(text: str) -> None:
        invocation_log.append(text)
        completed_at.append(len(invocation_log))

    def handler(request: httpx.Request) -> httpx.Response:
        return httpx.Response(
            200,
            content=_sse_body(_delta("逐"), _delta("token"), _delta("实时")),
            headers={"Content-Type": "text/event-stream"},
        )

    provider = _provider(handler, stream=True)
    result = await _complete(provider, on_delta=on_delta)
    await provider.aclose()

    # 回调按到达顺序逐个触发，且数量与 deltas 一致
    assert invocation_log == ["逐", "token", "实时"]
    # deltas 仍保留完整序列（审计/重放用），调用方不应再二次 emit
    assert result.extra["deltas"] == ["逐", "token", "实时"]
    # 回调在循环内逐次发生：每次调用时已完成数量单调递增（非末尾一次性）
    assert completed_at == [1, 2, 3]


async def test_stream_disabled_by_default_is_non_streaming():
    seen: dict[str, Any] = {}

    def handler(request: httpx.Request) -> httpx.Response:
        seen["body"] = json.loads(request.content)
        return httpx.Response(200, json=_ok_body())

    provider = _provider(handler)  # 未传 stream=True，默认关闭
    result = await _complete(provider)
    await provider.aclose()

    assert seen["body"]["stream"] is False
    assert result.ok is True
    assert "deltas" not in result.extra


async def test_stream_single_delta_is_still_reported():
    """即使只切出一条增量也要如实返回：上游切分粒度不可控，
    用条数去「优化」展示层会造成打字机时灵时不灵的间歇性 bug。"""

    def handler(request: httpx.Request) -> httpx.Response:
        return httpx.Response(200, content=_sse_body(_delta("一锤定音")))

    provider = _provider(handler, stream=True)
    result = await _complete(provider)
    await provider.aclose()

    assert result.ok is True
    assert result.data["text"] == "一锤定音"
    assert result.extra["deltas"] == ["一锤定音"]


async def test_stream_skips_reasoning_and_heartbeat_lines():
    def handler(request: httpx.Request) -> httpx.Response:
        reasoning = json.dumps(
            {"choices": [{"delta": {"reasoning_content": "thinking"}}]}, ensure_ascii=False
        ).encode()
        delta = json.dumps(_delta("正文"), ensure_ascii=False).encode()
        chunks = [
            b"data: " + reasoning + b"\n\n",
            b": heartbeat\n\n",
            b"data: " + delta + b"\n\n",
            b"data: [DONE]\n\n",
        ]
        return httpx.Response(200, content=b"".join(chunks))

    provider = _provider(handler, stream=True)
    result = await _complete(provider)
    await provider.aclose()

    assert result.ok is True
    assert result.data["text"] == "正文"
    assert result.extra["deltas"] == ["正文"]


async def test_stream_malformed_data_between_valid_frames_is_not_success(caplog):
    secret_payload = "broken-json-containing-sensitive-upstream-data"

    def handler(request: httpx.Request) -> httpx.Response:
        chunks = [
            _sse_body(_delta("before")).replace(b"data: [DONE]\n\n", b""),
            f"data: {secret_payload}\n\n".encode(),
            _sse_body(_delta("after")),
        ]
        return httpx.Response(200, content=b"".join(chunks))

    provider = _provider(handler, stream=True)
    with caplog.at_level(logging.WARNING, logger="app.commands.providers.openai_compatible"):
        result = await _complete(provider)
    await provider.aclose()

    assert result.ok is False
    assert result.error_code == "LLM-RESPONSE-001"
    assert result.transient is False
    assert "malformed SSE data JSON" in caplog.text
    assert secret_payload not in caplog.text


class _TrackingStream(httpx.AsyncByteStream):
    def __init__(self, chunks: list[bytes]):
        self.chunks = chunks
        self.chunks_read = 0

    async def __aiter__(self):
        for chunk in self.chunks:
            self.chunks_read += 1
            yield chunk


async def test_stream_limit_stops_consumption_and_never_forwards_over_limit_delta():
    chunks = [(_sse_body(_delta("abc"))).replace(b"data: [DONE]\n\n", b"") for _ in range(1)]
    chunks.extend(
        [
            (_sse_body(_delta("def"))).replace(b"data: [DONE]\n\n", b""),
            _sse_body(_delta("must-not-be-read")),
        ]
    )
    stream = _TrackingStream(chunks)

    def handler(request: httpx.Request) -> httpx.Response:
        return httpx.Response(200, stream=stream)

    forwarded: list[str] = []

    async def on_delta(text: str) -> None:
        forwarded.append(text)

    provider = _provider(handler, stream=True, max_response_chars=5)
    result = await _complete(provider, on_delta=on_delta)
    await provider.aclose()

    assert result.ok is False
    assert result.error_code == "LLM-RESPONSE-001"
    assert forwarded == ["abc"]
    assert stream.chunks_read == 2


async def test_stream_limit_bounds_sustained_small_deltas():
    stream = _TrackingStream(
        [(_sse_body(_delta("x"))).replace(b"data: [DONE]\n\n", b"") for _ in range(20)]
    )

    def handler(request: httpx.Request) -> httpx.Response:
        return httpx.Response(200, stream=stream)

    provider = _provider(handler, stream=True, max_response_chars=5)
    result = await _complete(provider)
    await provider.aclose()

    assert result.ok is False
    assert result.error_code == "LLM-RESPONSE-001"
    assert stream.chunks_read == 6


async def test_stream_non_object_data_is_permanent_error():
    provider = _provider(
        lambda request: httpx.Response(200, content=b"data: []\n\ndata: [DONE]\n\n"),
        stream=True,
    )
    result = await _complete(provider)
    await provider.aclose()

    assert result.ok is False
    assert result.error_code == "LLM-RESPONSE-001"


async def test_stream_empty_result_is_permanent_error():
    def handler(request: httpx.Request) -> httpx.Response:
        return httpx.Response(200, content=b"data: [DONE]\n\n")

    provider = _provider(handler, stream=True)
    result = await _complete(provider)
    await provider.aclose()

    assert result.ok is False
    assert result.error_code == "LLM-RESPONSE-001"
    assert result.transient is False


async def test_stream_prefers_upstream_usage_when_present():
    """SSE 末帧携带 usage 时必须用真实值，而非本地字符估算。"""
    usage_frame = {
        "choices": [{"delta": {}}],
        "usage": {"prompt_tokens": 10, "completion_tokens": 5, "total_tokens": 15},
    }

    def handler(request: httpx.Request) -> httpx.Response:
        return httpx.Response(
            200,
            content=_sse_body(_delta("答"), _delta("案"), usage_frame),
            headers={"Content-Type": "text/event-stream"},
        )

    provider = _provider(handler, stream=True)
    result = await _complete(provider)
    await provider.aclose()

    assert result.ok is True
    assert result.token_usage == 15
    assert result.extra["usage"]["prompt"] == 10
    assert result.extra["usage"]["completion"] == 5
    assert result.extra["usage"]["total"] == 15


# ---------- 边界分支：请求构造、响应解析、模型清单与 tool calling ----------


def test_build_payload_stream_usage_and_extract_text_shapes(monkeypatch):
    from app.commands.providers.openai_compatible import (
        _content_text,
        build_chat_payload,
        extract_text,
    )

    monkeypatch.setenv("AF_LLM_STREAM_INCLUDE_USAGE", "yes")
    payload = build_chat_payload(
        model="m",
        prompt="p",
        system="",
        temperature=0.1,
        max_tokens=10,
        output_mode="text",
        output_schema=None,
        json_response_format=False,
        stream=True,
    )
    assert payload["messages"] == [{"role": "user", "content": "p"}]
    assert payload["stream_options"] == {"include_usage": True}

    assert extract_text("not-a-dict") == ""
    assert extract_text({}) == ""
    assert extract_text({"choices": "oops"}) == ""
    assert extract_text({"choices": []}) == ""
    assert extract_text({"choices": ["oops"]}) == ""
    assert extract_text({"choices": [{"message": "oops"}]}) == ""
    assert extract_text({"choices": [{"message": {"content": 123}}]}) == ""
    assert (
        extract_text(
            {
                "choices": [
                    {
                        "message": {
                            "content": [
                                {"type": "text", "text": " a "},
                                {"type": "image"},
                                {"text": "b"},
                            ]
                        }
                    }
                ]
            }
        )
        == "a b"
    )
    assert _content_text(None) == ""
    assert _content_text(["not-a-dict", {"type": "text", "text": " hi "}]) == "hi"


async def test_list_models_rejects_non_list_and_skips_bad_entries() -> None:
    def non_list(request: httpx.Request) -> httpx.Response:
        return httpx.Response(200, json={"data": "not-a-list"})

    catalog = await _provider(non_list).list_models()
    assert catalog.configured is True
    assert catalog.models == []
    assert catalog.error == "LLM-RESPONSE-001"

    def bad_entries(request: httpx.Request) -> httpx.Response:
        return httpx.Response(
            200,
            json={
                "data": [
                    "not-a-dict",
                    {"id": 42},
                    {"id": "   "},
                    {"id": "  gpt-4o  ", "context_length": 128000},
                    {"id": "gpt-4o"},
                ]
            },
        )

    catalog = await _provider(bad_entries, default_model="qwen-plus").list_models()
    assert catalog.error is None
    assert catalog.models == ["gpt-4o", "qwen-plus"]
    assert [item.id for item in catalog.items] == ["gpt-4o", "qwen-plus"]


async def test_list_models_caps_entries_and_merges_default() -> None:
    def many(request: httpx.Request) -> httpx.Response:
        return httpx.Response(
            200, json={"data": [{"id": f"model-{index:03d}"} for index in range(205)]}
        )

    catalog = await _provider(many, default_model="deepseek-chat").list_models()
    assert len(catalog.models) == 201
    assert catalog.models[-1] == "model-199"
    assert "deepseek-chat" in catalog.models
    assert len(catalog.items) == 201


async def test_complete_rejects_non_object_body_and_reasoning_only_reply(caplog) -> None:
    non_object = _provider(lambda request: httpx.Response(200, json=["not-an-object"]))
    result = await _complete(non_object)
    await non_object.aclose()
    assert result.ok is False
    assert result.error_code == "LLM-RESPONSE-001"

    def reasoning_only(request: httpx.Request) -> httpx.Response:
        return httpx.Response(
            200,
            json={
                "choices": [
                    {"message": {"content": "", "reasoning_content": "long chain of thought"}}
                ]
            },
        )

    provider = _provider(reasoning_only)
    with caplog.at_level(logging.WARNING):
        result = await _complete(provider)
    await provider.aclose()
    assert result.ok is False
    assert result.error_code == "LLM-RESPONSE-001"
    assert "raise maxTokens" in caplog.text


async def test_chat_with_tools_requires_configuration() -> None:
    provider = _provider(_unreachable, api_key="")
    result = await provider.chat_with_tools(
        model="m", messages=[{"role": "user", "content": "hi"}], tools=[]
    )
    await provider.aclose()
    assert result.ok is False
    assert result.error_code == "LLM-NOT-CONFIGURED-001"
    assert result.transient is False


async def test_chat_with_tools_payload_and_call_normalisation() -> None:
    seen: dict[str, Any] = {}

    def handler(request: httpx.Request) -> httpx.Response:
        seen["body"] = json.loads(request.content)
        seen["headers"] = dict(request.headers)
        return httpx.Response(
            200,
            json={
                "choices": [
                    {
                        "finish_reason": "tool_calls",
                        "message": {
                            "content": [
                                {"type": "text", "text": "先查一下"},
                                {"type": "tool_use", "text": "忽略"},
                            ],
                            "tool_calls": [
                                "not-a-dict",
                                {"id": "no-fn", "function": "not-a-dict"},
                                {"id": "blank-name", "function": {"name": "  ", "arguments": "{}"}},
                                {
                                    "id": "call_ok",
                                    "function": {"name": "lookup", "arguments": {"q": "x"}},
                                },
                                {
                                    "function": {
                                        "name": " second ",
                                        "arguments": ["not", "a", "string"],
                                    }
                                },
                            ],
                        },
                    }
                ]
            },
        )

    provider = _provider(handler, send_seed=True)
    tools = [{"type": "function", "function": {"name": "lookup"}}]
    result = await provider.chat_with_tools(
        model="mock-any",
        messages=[{"role": "user", "content": "hi"}],
        tools=tools,
        tool_choice="required",
        seed="00000010",
        trace_id="trace-tools",
        call_id="call-trace-1",
    )
    await provider.aclose()

    assert result.ok is True
    assert result.data["content"] == "先查一下"
    assert result.data["finishReason"] == "tool_calls"
    assert result.data["toolCalls"] == [
        {
            "id": "call_ok",
            "type": "function",
            "name": "lookup",
            "arguments": json.dumps({"q": "x"}, ensure_ascii=False),
        },
        {"id": "call_4", "type": "function", "name": "second", "arguments": "{}"},
    ]
    assert result.token_usage > 0
    assert seen["body"]["model"] == "deepseek-chat"
    assert seen["body"]["tools"] == tools
    assert seen["body"]["tool_choice"] == "required"
    assert seen["body"]["seed"] == 16
    assert seen["headers"]["x-call-id"] == "call-trace-1"


async def test_chat_with_tools_without_tools_omits_tools_key() -> None:
    seen: dict[str, Any] = {}

    def handler(request: httpx.Request) -> httpx.Response:
        seen["body"] = json.loads(request.content)
        return httpx.Response(200, json=_ok_body("plain answer"))

    provider = _provider(handler)
    result = await provider.chat_with_tools(
        model="qwen-plus",
        messages=[{"role": "user", "content": "hi"}],
        tools=[],
        seed="00000010",
    )
    await provider.aclose()

    assert result.ok is True
    assert result.data["content"] == "plain answer"
    assert result.data["toolCalls"] == []
    assert result.data["finishReason"] == ""
    assert "tools" not in seen["body"]
    assert "tool_choice" not in seen["body"]
    assert "seed" not in seen["body"]
    assert seen["body"]["model"] == "qwen-plus"


async def test_chat_with_tools_error_paths() -> None:
    def timeout(request: httpx.Request) -> httpx.Response:
        raise httpx.ReadTimeout("slow", request=request)

    def network(request: httpx.Request) -> httpx.Response:
        raise httpx.ConnectError("down", request=request)

    cases: list[tuple[Any, str, bool]] = [
        (timeout, "LLM-TIMEOUT-001", True),
        (network, "LLM-UPSTREAM-001", True),
        (_static(429, {"error": "busy"}), "LLM-RATE_LIMIT-001", True),
        (lambda request: httpx.Response(200, text="<html>"), "LLM-RESPONSE-001", False),
        (lambda request: httpx.Response(200, json=["not-an-object"]), "LLM-RESPONSE-001", False),
        (lambda request: httpx.Response(200, json={}), "LLM-RESPONSE-001", False),
        (lambda request: httpx.Response(200, json={"choices": []}), "LLM-RESPONSE-001", False),
        (lambda request: httpx.Response(200, json={"choices": ["x"]}), "LLM-RESPONSE-001", False),
        (
            lambda request: httpx.Response(200, json={"choices": [{"message": "x"}]}),
            "LLM-RESPONSE-001",
            False,
        ),
        (
            lambda request: httpx.Response(200, json={"choices": [{"message": {"content": " "}}]}),
            "LLM-RESPONSE-001",
            False,
        ),
    ]
    for handler, code, transient in cases:
        provider = _provider(handler)
        result = await provider.chat_with_tools(
            model="m", messages=[{"role": "user", "content": "hi"}], tools=[]
        )
        await provider.aclose()
        assert result.ok is False, code
        assert result.error_code == code
        assert result.transient is transient


async def test_chat_with_tools_enforces_response_size_limit() -> None:
    def big_content(request: httpx.Request) -> httpx.Response:
        return httpx.Response(
            200, json={"choices": [{"message": {"content": "abcdef", "tool_calls": []}}]}
        )

    def big_calls(request: httpx.Request) -> httpx.Response:
        return httpx.Response(
            200,
            json={
                "choices": [
                    {
                        "message": {
                            "content": "",
                            "tool_calls": [
                                {"id": "c1", "function": {"name": "lookup", "arguments": "{}"}}
                            ],
                        }
                    }
                ]
            },
        )

    for handler in (big_content, big_calls):
        provider = _provider(handler, max_response_chars=5)
        result = await provider.chat_with_tools(
            model="m", messages=[{"role": "user", "content": "hi"}], tools=[]
        )
        await provider.aclose()
        assert result.ok is False
        assert result.error_code == "LLM-RESPONSE-001"


async def test_stream_rejects_non_200_and_parses_json_output() -> None:
    def limited(request: httpx.Request) -> httpx.Response:
        return httpx.Response(429, content=b"", headers={"Content-Type": "text/event-stream"})

    provider = _provider(limited, stream=True)
    result = await _complete(provider)
    await provider.aclose()
    assert result.ok is False
    assert result.error_code == "LLM-RATE_LIMIT-001"
    assert result.transient is True

    def json_stream(request: httpx.Request) -> httpx.Response:
        return httpx.Response(
            200,
            content=_sse_body(_delta('{"answer": 42}')),
            headers={"Content-Type": "text/event-stream"},
        )

    provider = _provider(json_stream, stream=True)
    result = await _complete(provider, output_mode="json")
    await provider.aclose()
    assert result.ok is True
    assert result.data == {"text": '{"answer": 42}', "parsed": {"answer": 42}}


async def test_stream_empty_body_and_delta_shapes() -> None:
    def empty(request: httpx.Request) -> httpx.Response:
        return httpx.Response(200, content=b"", headers={"Content-Type": "text/event-stream"})

    provider = _provider(empty, stream=True)
    result = await _complete(provider)
    await provider.aclose()
    assert result.ok is False
    assert result.error_code == "LLM-RESPONSE-001"

    extract = OpenAICompatibleProvider._extract_delta
    assert extract("not-a-dict") == ""
    assert extract({}) == ""
    assert extract({"choices": []}) == ""
    assert extract({"choices": ["x"]}) == ""
    assert extract({"choices": [{"delta": "x"}]}) == ""
    assert (
        extract(
            {
                "choices": [
                    {
                        "delta": {
                            "content": [
                                {"type": "text", "text": "a"},
                                {"type": "image"},
                                {"text": "b"},
                            ]
                        }
                    }
                ]
            }
        )
        == "ab"
    )
