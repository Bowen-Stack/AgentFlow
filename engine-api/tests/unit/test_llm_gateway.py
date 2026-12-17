"""模型网关：多模型降级、熔断、语义缓存。"""

from __future__ import annotations

import json
from types import SimpleNamespace
from typing import Any

import fakeredis.aioredis
import pytest

from app.commands.base import CommandResult
from app.llm_gateway import (
    CircuitBreaker,
    ModelRouter,
    ResilientLlmProvider,
    SemanticCache,
    build_llm_gateway,
    cosine,
)


class _Provider:
    name = "openai-compatible"

    def __init__(self, behaviours: dict[str, list[Any]]) -> None:
        self.behaviours = {k: list(v) for k, v in behaviours.items()}
        self.calls: list[dict[str, Any]] = []

    @property
    def configured(self) -> bool:
        return True

    async def complete(self, **kwargs: Any) -> CommandResult:
        self.calls.append(kwargs)
        model = kwargs["model"]
        script = self.behaviours.get(model, [])
        action = script.pop(0) if len(script) > 1 else (script[0] if script else "ok")
        if action == "ok":
            return CommandResult(
                ok=True,
                data={"text": f"answer-from-{model}", "parsed": None},
                token_usage=5,
                latency_ms=1,
                extra={"model": model},
            )
        if action == "transient":
            return CommandResult(ok=False, error_code="LLM-UPSTREAM-001", transient=True)
        if action == "permanent":
            return CommandResult(ok=False, error_code="LLM-AUTH-001", transient=False)
        raise RuntimeError(str(action))

    async def chat_with_tools(self, **kwargs: Any) -> CommandResult:
        self.calls.append({"chat_with_tools": True, **kwargs})
        model = kwargs["model"]
        script = self.behaviours.get(model, [])
        action = script.pop(0) if len(script) > 1 else (script[0] if script else "ok")
        if action == "transient":
            return CommandResult(ok=False, error_code="LLM-UPSTREAM-001", transient=True)
        if action == "permanent":
            return CommandResult(ok=False, error_code="LLM-AUTH-001", transient=False)
        return CommandResult(
            ok=True,
            data={"content": f"tool-answer-from-{model}", "toolCalls": [], "finishReason": "stop"},
            token_usage=7,
            latency_ms=1,
            extra={"model": model},
        )

    async def aclose(self) -> None:
        return None


class _Embedder:
    """把文本映射为 [1, 关键词位, 0...] 的假向量，便于验证相似度阈值。"""

    def __init__(self, vectors: dict[str, list[float]]) -> None:
        self.vectors = vectors

    async def embed(self, texts: list[str], timeout_s: float) -> list[list[float]]:
        return [self.vectors.get(t, [1.0, 0.0, 0.0]) for t in texts]


@pytest.mark.asyncio
async def test_router_fails_over_on_transient_error_and_reports_actual_model() -> None:
    provider = _Provider({"primary": ["transient"], "backup": ["ok"]})
    provider.name = "openai-compatible"
    wrapper = ResilientLlmProvider(
        provider, ModelRouter(["backup"], CircuitBreaker(failure_threshold=5))
    )
    result = await wrapper.complete(model="primary", prompt="hi", system="sys")
    assert result.ok
    assert result.data["text"] == "answer-from-backup"
    assert result.extra["model"] == "backup"
    assert result.extra["fallbackFrom"] == "primary"
    assert [c["model"] for c in provider.calls] == ["primary", "backup"]


@pytest.mark.asyncio
async def test_router_does_not_fail_over_on_permanent_error() -> None:
    provider = _Provider(
        {"primary": ["permanent"], "backup": ["ok"]},
    )
    provider.name = "openai-compatible"
    wrapper = ResilientLlmProvider(provider, ModelRouter(["backup"]))
    result = await wrapper.complete(model="primary", prompt="hi")
    assert not result.ok
    assert result.error_code == "LLM-AUTH-001"
    assert [c["model"] for c in provider.calls] == ["primary"]


@pytest.mark.asyncio
async def test_circuit_breaker_skips_failed_primary_during_cooldown() -> None:
    now = {"t": 100.0}
    breaker = CircuitBreaker(failure_threshold=2, cooldown_s=30.0, clock=lambda: now["t"])
    provider = _Provider({"primary": ["transient"], "backup": ["ok"]})
    provider.name = "openai-compatible"
    wrapper = ResilientLlmProvider(provider, ModelRouter(["backup"], breaker))

    await wrapper.complete(model="primary", prompt="1")
    await wrapper.complete(model="primary", prompt="2")
    assert not breaker.available("primary")

    provider.calls.clear()
    result = await wrapper.complete(model="primary", prompt="3")
    assert result.ok
    # 冷却期内直接走 backup，不再打 primary
    assert [c["model"] for c in provider.calls] == ["backup"]

    # 冷却结束放行一次探测；若成功则恢复
    now["t"] = 200.0
    provider.behaviours["primary"] = ["ok"]
    provider.calls.clear()
    result = await wrapper.complete(model="primary", prompt="4")
    assert result.extra["model"] == "primary"
    assert [c["model"] for c in provider.calls] == ["primary"]


@pytest.mark.asyncio
async def test_semantic_cache_hits_on_similar_prompt_and_skips_provider() -> None:
    redis = fakeredis.aioredis.FakeRedis(decode_responses=True)
    embedder = _Embedder(
        {
            "北京今天天气怎么样": [1.0, 0.0, 0.0],
            "北京今天的天气如何": [0.99, 0.14, 0.0],
            "如何配置 MySQL 主从": [0.0, 0.0, 1.0],
        }
    )
    cache = SemanticCache(redis, embedder, threshold=0.95)
    provider = _Provider({"primary": ["ok"]})
    provider.name = "openai-compatible"
    wrapper = ResilientLlmProvider(provider, ModelRouter(), cache)

    first = await wrapper.complete(model="primary", prompt="北京今天天气怎么样", system="sys")
    assert first.ok and "cacheHit" not in first.extra
    second = await wrapper.complete(model="primary", prompt="北京今天的天气如何", system="sys")
    assert second.ok
    assert second.extra["cacheHit"] is True
    assert second.data["text"] == "answer-from-primary"
    assert second.token_usage == 0
    assert len(provider.calls) == 1

    third = await wrapper.complete(model="primary", prompt="如何配置 MySQL 主从", system="sys")
    assert "cacheHit" not in third.extra
    assert len(provider.calls) == 2


@pytest.mark.asyncio
async def test_semantic_cache_not_used_for_json_or_streaming_and_falls_back_on_embed_error() -> (
    None
):
    class _BrokenEmbedder:
        async def embed(self, texts: list[str], timeout_s: float) -> list[list[float]]:
            raise RuntimeError("embedding down")

    redis = fakeredis.aioredis.FakeRedis(decode_responses=True)
    cache = SemanticCache(redis, _BrokenEmbedder())
    provider = _Provider({"primary": ["ok"]})
    provider.name = "openai-compatible"
    wrapper = ResilientLlmProvider(provider, ModelRouter(), cache)

    json_result = await wrapper.complete(model="primary", prompt="q", output_mode="json")
    assert json_result.ok and "cacheHit" not in json_result.extra
    stream_result = await wrapper.complete(model="primary", prompt="q", stream=True)
    assert stream_result.ok and "cacheHit" not in stream_result.extra
    assert len(provider.calls) == 2
    # 写入失败也不影响返回；重复请求不会命中
    again = await wrapper.complete(model="primary", prompt="q")
    assert again.ok and "cacheHit" not in again.extra


@pytest.mark.asyncio
async def test_chat_with_tools_fails_over_but_never_caches() -> None:
    redis = fakeredis.aioredis.FakeRedis(decode_responses=True)
    cache = SemanticCache(redis, _Embedder({"hello": [1.0, 0.0, 0.0]}))
    provider = _Provider({"primary": ["transient"], "backup": ["ok"]})
    provider.name = "openai-compatible"
    wrapper = ResilientLlmProvider(provider, ModelRouter(["backup"]), cache)

    result = await wrapper.chat_with_tools(
        model="primary", messages=[{"role": "user", "content": "hello"}], tools=[]
    )
    assert result.ok
    assert result.data["content"] == "tool-answer-from-backup"
    assert result.extra["fallbackFrom"] == "primary"
    assert await redis.keys("af:semcache:*") == []


def test_cosine_handles_invalid_inputs() -> None:
    assert cosine([1.0, 0.0], [1.0, 0.0]) == pytest.approx(1.0)
    assert cosine([1.0, 0.0], [0.0, 1.0]) == pytest.approx(0.0)
    assert cosine([1.0], [1.0, 2.0]) is None
    assert cosine([0.0, 0.0], [1.0, 0.0]) is None
    assert cosine([1.0], "bad") is None


def test_build_gateway_returns_original_provider_when_nothing_enabled() -> None:
    provider = _Provider({})
    settings = SimpleNamespace(llm_fallback_models="", semantic_cache_enabled=False)
    assert build_llm_gateway(provider, settings, None, None) is provider

    settings = SimpleNamespace(
        llm_fallback_models="backup",
        semantic_cache_enabled=False,
        llm_circuit_failure_threshold=2,
        llm_circuit_cooldown_s=10.0,
    )
    wrapped = build_llm_gateway(provider, settings, None, None)
    assert isinstance(wrapped, ResilientLlmProvider)
    assert wrapped._router.candidates("primary") == ["primary", "backup"]


def test_semantic_cache_entry_limit() -> None:
    import asyncio

    async def scenario() -> list[Any]:
        redis = fakeredis.aioredis.FakeRedis(decode_responses=True)
        cache = SemanticCache(redis, None, max_entries=2)
        # embedder=None 时 lookup/store 直接跳过；单独验证裁剪逻辑需可用的 embedder
        cache._embedder = _Embedder({f"q{i}": [1.0, float(i), 0.0] for i in range(5)})
        for i in range(5):
            await cache.store("ns", f"q{i}", {"text": f"a{i}"}, "m")
        raw = await redis.get(cache._key("ns"))
        return json.loads(raw)

    entries = asyncio.run(scenario())
    assert len(entries) == 2
    assert [e["r"]["text"] for e in entries] == ["a3", "a4"]


@pytest.mark.asyncio
async def test_semantic_cache_is_partitioned_by_space_and_model() -> None:
    redis = fakeredis.aioredis.FakeRedis(decode_responses=True)
    embedder = _Embedder({"北京今天天气怎么样": [1.0, 0.0, 0.0]})
    cache = SemanticCache(redis, embedder, threshold=0.95)
    provider = _Provider({"primary": ["ok"], "secondary": ["ok"]})
    wrapper = ResilientLlmProvider(provider, ModelRouter(), cache)

    first = await wrapper.complete(
        model="primary", prompt="北京今天天气怎么样", system="sys", space_id="space-a"
    )
    assert "cacheHit" not in first.extra

    other_space = await wrapper.complete(
        model="primary", prompt="北京今天天气怎么样", system="sys", space_id="space-b"
    )
    assert "cacheHit" not in other_space.extra

    other_model = await wrapper.complete(
        model="secondary", prompt="北京今天天气怎么样", system="sys", space_id="space-a"
    )
    assert "cacheHit" not in other_model.extra
    assert other_model.data["text"] == "answer-from-secondary"

    same = await wrapper.complete(
        model="primary", prompt="北京今天天气怎么样", system="sys", space_id="space-a"
    )
    assert same.extra.get("cacheHit") is True
    assert len(provider.calls) == 3
