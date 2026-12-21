"""模型网关：多模型路由/降级、熔断、语义缓存。

为什么放在 provider 外层而不是节点里：节点只管「一次模型调用」的预算与幂等；
模型不可用换下一个、相同语义问题命中缓存，属于模型服务治理，和具体节点类型无关
（llm 节点与 agent 节点的每一轮模型调用都能复用）。未配置 fallback / 缓存时
直接返回原始 provider，行为与改造前逐字节一致。
"""

from __future__ import annotations

import asyncio
import hashlib
import inspect
import json
import logging
import math
import time
from collections.abc import Awaitable, Callable
from typing import Any

from redis.exceptions import WatchError

from .commands.base import CommandResult
from .governance.redact import safe_exception_summary

logger = logging.getLogger(__name__)


class CircuitBreaker:
    """按模型粒度的连续失败熔断：OPEN 后冷却期内跳过，冷却结束放行一次探测。"""

    def __init__(
        self,
        *,
        failure_threshold: int = 3,
        cooldown_s: float = 30.0,
        clock: Callable[[], float] = time.monotonic,
    ) -> None:
        self._threshold = max(1, failure_threshold)
        self._cooldown_s = max(0.0, cooldown_s)
        self._clock = clock
        self._failures: dict[str, int] = {}
        self._open_until: dict[str, float] = {}

    def available(self, model: str) -> bool:
        until = self._open_until.get(model)
        if until is None:
            return True
        if self._clock() >= until:
            # HALF_OPEN：放行一次探测；成功清零，失败重新打开。
            self._open_until.pop(model, None)
            return True
        return False

    def record_success(self, model: str) -> None:
        self._failures.pop(model, None)
        self._open_until.pop(model, None)

    def record_failure(self, model: str) -> None:
        count = self._failures.get(model, 0) + 1
        self._failures[model] = count
        if count >= self._threshold:
            self._open_until[model] = self._clock() + self._cooldown_s
            self._failures[model] = 0


class ModelRouter:
    """候选模型顺序：请求的 model → 配置的 fallback 列表（去重、跳过熔断中的模型）。"""

    def __init__(
        self, fallbacks: list[str] | None = None, breaker: CircuitBreaker | None = None
    ) -> None:
        self._fallbacks = [m.strip() for m in (fallbacks or []) if m and m.strip()]
        self._breaker = breaker

    @property
    def breaker(self) -> CircuitBreaker | None:
        return self._breaker

    def candidates(self, requested: str) -> list[str]:
        ordered: list[str] = []
        for model in [requested, *self._fallbacks]:
            if model and model not in ordered:
                ordered.append(model)
        if self._breaker is None:
            return ordered
        available = [m for m in ordered if self._breaker.available(m)]
        # 全部熔断时仍尝试主模型（半开探测），否则请求会永远无模型可用。
        return available or ordered[:1]


class SemanticCache:
    """基于 embedding 余弦相似度的语义缓存（Redis 存储，尽力而为）。

    存储结构：每个 namespace 一个 JSON 数组（[{v: 向量, r: 响应, m: 模型}]），
    上限 max_entries 条，命中阈值默认 0.95。读写失败只记 warning，不阻断主流程。
    """

    def __init__(
        self,
        redis: Any,
        embedder: Any,
        *,
        threshold: float = 0.95,
        ttl_s: int = 3600,
        max_entries: int = 500,
        prefix: str = "af:semcache:",
        embed_timeout_s: float = 5.0,
    ) -> None:
        self._redis = redis
        self._embedder = embedder
        self._threshold = threshold
        self._ttl_s = ttl_s
        self._max_entries = max(1, max_entries)
        self._prefix = prefix
        self._embed_timeout_s = embed_timeout_s
        # 同进程内串行化读-改-写；跨进程冲突由下面的 WATCH/MULTI 兜底。
        self._lock = asyncio.Lock()

    def _key(self, namespace: str) -> str:
        return self._prefix + hashlib.sha256(namespace.encode("utf-8")).hexdigest()[:32]

    async def _embed(self, text: str, trace_id: str = "") -> list[float] | None:
        if self._embedder is None:
            return None
        try:
            embed = self._embedder.embed
            try:
                accepts_trace = "trace_id" in inspect.signature(embed).parameters
            except (TypeError, ValueError):
                accepts_trace = False
            if trace_id and accepts_trace:
                vectors = await embed([text], self._embed_timeout_s, trace_id=trace_id)
            else:
                vectors = await embed([text], self._embed_timeout_s)
        except Exception as exc:  # 缓存增强失败不影响真实调用
            logger.warning("semantic cache embed failed error=%s", safe_exception_summary(exc))
            return None
        if not vectors or not isinstance(vectors[0], list):
            return None
        return [float(x) for x in vectors[0]]

    async def lookup(
        self, namespace: str, query: str, *, trace_id: str = ""
    ) -> dict[str, Any] | None:
        vector = await self._embed(query, trace_id)
        if vector is None:
            return None
        try:
            raw = await self._redis.get(self._key(namespace))
            if not raw:
                return None
            entries = json.loads(raw)
        except Exception as exc:
            logger.warning("semantic cache read failed error=%s", safe_exception_summary(exc))
            return None
        if not isinstance(entries, list):
            return None
        best_score = -2.0
        best: dict[str, Any] | None = None
        for entry in entries:
            if not isinstance(entry, dict):
                continue
            other = entry.get("v")
            score = cosine(vector, other)
            if score is not None and score > best_score:
                best_score = score
                best = entry
        if best is not None and best_score >= self._threshold and isinstance(best.get("r"), dict):
            return {**best["r"], "similarity": round(best_score, 4)}
        return None

    async def store(
        self,
        namespace: str,
        query: str,
        response: dict[str, Any],
        model: str,
        *,
        trace_id: str = "",
    ) -> None:
        vector = await self._embed(query, trace_id)
        if vector is None:
            return
        key = self._key(namespace)
        async with self._lock:
            try:
                async with self._redis.pipeline() as pipe:
                    for _ in range(8):
                        try:
                            await pipe.watch(key)
                            raw = await pipe.get(key)
                            entries = json.loads(raw) if raw else []
                            if not isinstance(entries, list):
                                entries = []
                            entries.append({"v": vector, "r": response, "m": model})
                            if len(entries) > self._max_entries:
                                entries = entries[-self._max_entries :]
                            pipe.multi()
                            pipe.set(
                                key,
                                json.dumps(entries, ensure_ascii=False),
                                ex=self._ttl_s,
                            )
                            await pipe.execute()
                            break
                        except WatchError:
                            continue
                    else:
                        # 乐观冲突重试耗尽：在进程内锁保护下做一次无条件写入，
                        # 避免并发写整批丢失；跨进程极端冲突下最坏只丢一次合并。
                        await self._redis.set(
                            key, json.dumps(entries, ensure_ascii=False), ex=self._ttl_s
                        )
                        logger.warning("semantic cache store degraded after watch contention")
            except Exception as exc:
                logger.warning("semantic cache write failed error=%s", safe_exception_summary(exc))


def cosine(a: list[float], b: Any) -> float | None:
    if not isinstance(b, list) or len(a) != len(b) or not a:
        return None
    dot = 0.0
    na = 0.0
    nb = 0.0
    for x, y in zip(a, b, strict=True):
        try:
            fx, fy = float(x), float(y)
        except (TypeError, ValueError):
            return None
        dot += fx * fy
        na += fx * fx
        nb += fy * fy
    if na <= 0 or nb <= 0:
        return None
    return dot / (math.sqrt(na) * math.sqrt(nb))


def _accepted_kwargs(func: Any) -> set[str]:
    try:
        params = inspect.signature(func).parameters
    except (TypeError, ValueError):
        return set()
    if any(p.kind is inspect.Parameter.VAR_KEYWORD for p in params.values()):
        return set()  # 空集表示「全部接受」
    return set(params)


class ResilientLlmProvider:
    """包装真实 provider：语义缓存 → 主模型 → fallback 模型（熔断感知）。"""

    def __init__(
        self,
        provider: Any,
        router: ModelRouter,
        cache: SemanticCache | None = None,
    ) -> None:
        self._provider = provider
        self._router = router
        self._cache = cache
        self.name = getattr(provider, "name", "openai-compatible")

    @property
    def configured(self) -> bool:
        return bool(getattr(self._provider, "configured", False))

    @property
    def cache_enabled(self) -> bool:
        """语义缓存是否启用：节点据此把缓存查询/写入的 embedding 估算计入预算。"""
        return self._cache is not None

    @property
    def inner(self) -> Any:
        return self._provider

    async def list_models(self) -> Any:
        lister = getattr(self._provider, "list_models", None)
        if lister is None:
            return None
        return await lister()

    async def aclose(self) -> None:
        closer = getattr(self._provider, "aclose", None)
        if closer is not None:
            await closer()

    @staticmethod
    def _namespace(
        output_mode: str, system: str | None, temperature: float, *, model: str, space_id: str
    ) -> str:
        # 命名空间必须带租户与模型维度：语义缓存命中是「直接返回旧答案」，
        # 少了任一项都会让不同空间/不同模型的同问句互相串答案。
        raw = f"{space_id}|{model}|{output_mode}|{system or ''}|{round(float(temperature), 3)}"
        return hashlib.sha256(raw.encode("utf-8")).hexdigest()[:24]

    def _forward_kwargs(self, kwargs: dict[str, Any]) -> dict[str, Any]:
        accepted = _accepted_kwargs(self._provider.complete)
        if not accepted:
            return kwargs
        return {k: v for k, v in kwargs.items() if k in accepted}

    async def complete(
        self,
        *,
        model: str,
        prompt: str,
        system: str | None = None,
        temperature: float = 0.7,
        max_tokens: int = 1024,
        output_mode: str = "text",
        output_schema: dict[str, Any] | None = None,
        seed: str = "",
        trace_id: str = "",
        call_id: str = "",
        space_id: str = "",
        stream: bool | None = None,
        on_delta: Callable[[str], Awaitable[None]] | None = None,
        **extra: Any,
    ) -> CommandResult:
        # 流式响应（显式 stream=True，或底层 provider 默认流式）逐 token 产出，
        # 不读也不写语义缓存：半截/流式结果不能固化进缓存。
        effective_stream = (
            stream if stream is not None else bool(getattr(self._provider, "_stream", False))
        )
        cache_allowed = self._cache is not None and output_mode == "text" and not effective_stream
        namespace = self._namespace(
            output_mode, system, temperature, model=model, space_id=space_id
        )
        if cache_allowed:
            cached = await self._cache.lookup(namespace, prompt, trace_id=trace_id)
            if cached is not None:
                return CommandResult(
                    ok=True,
                    data={"text": str(cached.get("text", "")), "parsed": cached.get("parsed")},
                    token_usage=0,
                    latency_ms=0,
                    extra={
                        "usage": {"prompt": 0, "completion": 0, "total": 0},
                        "provider": self.name,
                        "model": str(cached.get("model") or model),
                        "cacheHit": True,
                        "similarity": cached.get("similarity"),
                    },
                )

        base_kwargs: dict[str, Any] = {
            "prompt": prompt,
            "system": system,
            "temperature": temperature,
            "max_tokens": max_tokens,
            "output_mode": output_mode,
            "output_schema": output_schema,
            "seed": seed,
            "trace_id": trace_id,
            "call_id": call_id,
            "space_id": space_id,
            **extra,
        }
        if stream is not None:
            base_kwargs["stream"] = stream
        if on_delta is not None:
            base_kwargs["on_delta"] = on_delta
        # 流式逐 token 展示结果不完整，写入缓存会固化半截文本，因此仅非流式缓存。
        cacheable_result = cache_allowed

        last: CommandResult | None = None
        breaker = self._router.breaker
        for index, candidate in enumerate(self._router.candidates(model)):
            kwargs = {**base_kwargs, "model": candidate, **self._forward_kwargs(base_kwargs)}
            try:
                result = await self._provider.complete(**kwargs)
            except Exception as exc:
                if breaker is not None:
                    breaker.record_failure(candidate)
                if index == len(self._router.candidates(model)) - 1:
                    raise
                logger.warning("model %s raised %s; failing over", candidate, type(exc).__name__)
                continue
            if result.ok:
                if breaker is not None:
                    breaker.record_success(candidate)
                if candidate != model:
                    result.extra["fallbackFrom"] = model
                    result.extra["model"] = result.extra.get("model") or candidate
                if cacheable_result and result.data is not None:
                    await self._cache.store(
                        namespace,
                        prompt,
                        {
                            "text": result.data.get("text", ""),
                            "parsed": result.data.get("parsed"),
                            "model": result.extra.get("model") or candidate,
                        },
                        candidate,
                        trace_id=trace_id,
                    )
                return result
            if not result.transient:
                return result
            if breaker is not None:
                breaker.record_failure(candidate)
            last = result
            logger.warning(
                "model %s transient failure code=%s; trying fallback", candidate, result.error_code
            )
        if last is None:  # 候选列表为空时调用方已拒绝；此处兜底并收窄类型
            raise RuntimeError("no model candidate was attempted")
        return last

    async def chat_with_tools(
        self,
        *,
        model: str,
        messages: list[dict[str, Any]],
        tools: list[dict[str, Any]],
        tool_choice: str = "auto",
        temperature: float = 0.2,
        max_tokens: int = 1024,
        seed: str = "",
        trace_id: str = "",
        call_id: str = "",
        space_id: str = "",
    ) -> CommandResult:
        fn = getattr(self._provider, "chat_with_tools", None)
        if not callable(fn):
            raise AttributeError("underlying provider does not support chat_with_tools")
        breaker = self._router.breaker
        last: CommandResult | None = None
        for candidate in self._router.candidates(model):
            try:
                result = await fn(
                    model=candidate,
                    messages=messages,
                    tools=tools,
                    tool_choice=tool_choice,
                    temperature=temperature,
                    max_tokens=max_tokens,
                    seed=seed,
                    trace_id=trace_id,
                    call_id=call_id,
                    space_id=space_id,
                )
            except Exception:
                if breaker is not None:
                    breaker.record_failure(candidate)
                raise
            if result.ok:
                if breaker is not None:
                    breaker.record_success(candidate)
                if candidate != model:
                    result.extra["fallbackFrom"] = model
                    result.extra["model"] = result.extra.get("model") or candidate
                return result
            if not result.transient:
                return result
            if breaker is not None:
                breaker.record_failure(candidate)
            last = result
        if last is None:  # 候选列表为空时调用方已拒绝；此处兜底并收窄类型
            raise RuntimeError("no model candidate was attempted")
        return last


def build_llm_gateway(base_provider: Any, settings: Any, redis: Any, embedder: Any) -> Any:
    """按配置装配模型网关；未启用 fallback 与语义缓存时零包装直接返回原 provider。"""
    fallbacks = [
        m.strip() for m in str(getattr(settings, "llm_fallback_models", "") or "").split(",")
    ]
    fallbacks = [m for m in fallbacks if m]
    cache = None
    if getattr(settings, "semantic_cache_enabled", False) and embedder is not None:
        cache = SemanticCache(
            redis,
            embedder,
            threshold=float(getattr(settings, "semantic_cache_threshold", 0.95)),
            ttl_s=int(getattr(settings, "semantic_cache_ttl_s", 3600)),
            max_entries=int(getattr(settings, "semantic_cache_max_entries", 500)),
            embed_timeout_s=float(getattr(settings, "embedding_timeout_ms", 10_000)) / 1000.0,
        )
    if not fallbacks and cache is None:
        return base_provider
    router = ModelRouter(
        fallbacks,
        CircuitBreaker(
            failure_threshold=int(getattr(settings, "llm_circuit_failure_threshold", 3)),
            cooldown_s=float(getattr(settings, "llm_circuit_cooldown_s", 30.0)),
        ),
    )
    return ResilientLlmProvider(base_provider, router, cache)
