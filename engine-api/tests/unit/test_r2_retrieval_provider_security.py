"""第二轮回归：检索阈值/超时/追踪/脱敏、表达式沙箱、连接器结构化输出校验。"""

from __future__ import annotations

import asyncio
import json
from typing import Any

import fakeredis.aioredis
import httpx
import pytest

from app.commands.providers.connector_llm import ConnectorLlmProvider
from app.commands.providers.knowledge_search import KnowledgeSearchClient
from app.commands.providers.openai_compatible import validate_output_schema
from app.dsl.models import RetrievalNode
from app.errors import ExpressionError
from app.expression.safeexpr import evaluate
from app.llm_gateway import ModelRouter, ResilientLlmProvider, SemanticCache
from app.nodes.retrieval import RetrievalExecutor
from app.nodes.subworkflow_resolver import GatewaySubworkflowResolver
from app.rag.embedding import OpenAIEmbeddingProvider
from app.rag.rerank import OpenAIRerankProvider

TRACE = "0123456789abcdef0123456789abcdef"


def _chunk(cid: str, content: str) -> dict:
    return {
        "chunkId": cid,
        "kbId": "kb1",
        "documentId": "doc1",
        "documentTitle": "标题",
        "ordinal": 0,
        "content": content,
    }


class _Embedding:
    model = "test-embed"

    def __init__(self) -> None:
        self.timeouts: list[float] = []
        self.traces: list[str] = []

    async def embed(self, texts, timeout_s, trace_id: str = ""):
        self.timeouts.append(timeout_s)
        self.traces.append(trace_id)
        return [[1.0, 0.0, 0.0, 0.0] for _ in texts]


class _Reranker:
    model = "test-rerank"

    def __init__(self, order: list[int]) -> None:
        self.order = order
        self.traces: list[str] = []

    async def rerank(self, query, documents, timeout_s, trace_id: str = ""):
        self.traces.append(trace_id)
        return [(index, 0.9 - idx * 0.1) for idx, index in enumerate(self.order)]


class _VectorStore:
    def __init__(self, hits: list[dict]) -> None:
        self.hits = hits
        self.rows: dict[str, dict] = {}

    async def indexed_hashes(self, tenant_id, kb_ids, model):
        return {cid: row["contentHash"] for cid, row in self.rows.items()}

    async def upsert(self, tenant_id, model, rows):
        for row in rows:
            self.rows[row["chunkId"]] = row

    async def delete_stale(self, tenant_id, kb_ids, model, keep):
        for cid in list(self.rows):
            if cid not in keep:
                del self.rows[cid]

    async def search(self, tenant_id, kb_ids, model, query_vector, top_k):
        return list(self.hits[:top_k])


class _Client:
    def __init__(self, chunks=None, hits=None) -> None:
        self.chunks = chunks or []
        self.hits = hits or []

    async def search(self, **kwargs):
        return {"results": self.hits, "matchedChunks": len(self.hits), "scannedChunks": 9}

    async def list_chunks(self, **kwargs):
        return self.chunks


class _Ctx:
    space_id = "t1"
    execution_id = "e1"
    node_key = "r1"
    attempt = 1
    trace_id = TRACE

    def __init__(self) -> None:
        self.events: list[tuple] = []

    async def emit(self, event_type, payload):
        self.events.append((event_type, payload))

    def template_context(self) -> dict:
        return {}


def _node(mode: str, *, min_score: float = 0.0, rerank: bool = False) -> RetrievalNode:
    return RetrievalNode(
        type="retrieval",
        key="r1",
        config={
            "knowledgeBaseIds": ["kb1"],
            "queryTemplate": "问题",
            "topK": 5,
            "minScore": min_score,
            "retrievalMode": mode,
            "rerank": rerank,
        },
    )


def _hit(cid: str, score: float, content: str = "内容") -> dict:
    return {
        "chunkId": cid,
        "kbId": "kb1",
        "documentId": "doc1",
        "documentTitle": "标题",
        "ordinal": 0,
        "content": content,
        "score": score,
    }


@pytest.mark.asyncio
async def test_min_score_applied_on_vector_path() -> None:
    store = _VectorStore([_hit("hi", 0.9), _hit("lo", 0.2)])
    executor = RetrievalExecutor(_Client([_chunk("c1", "甲")]), _Embedding(), store)
    result = await executor.execute(_node("vector", min_score=0.5), _Ctx())
    assert [r["chunkId"] for r in result.output["results"]] == ["hi"]
    assert result.output["matchedChunks"] == 1


@pytest.mark.asyncio
async def test_min_score_applied_on_hybrid_fused_results() -> None:
    store = _VectorStore([_hit("v1", 0.9)])
    client = _Client([_chunk("c1", "甲")], hits=[_hit("l1", 0.9)])
    executor = RetrievalExecutor(client, _Embedding(), store)
    # 融合后的 RRF 分数约 0.016；阈值 0.5 必须把混合检索结果也过滤掉
    result = await executor.execute(_node("hybrid", min_score=0.5), _Ctx())
    assert result.output["results"] == []


@pytest.mark.asyncio
async def test_min_score_applied_after_rerank() -> None:
    hits = [_hit("low", 0.1), _hit("high", 0.9)]
    executor = RetrievalExecutor(
        _Client(hits=hits), reranker=_Reranker(order=[0, 1]), rerank_candidate_factor=1
    )
    result = await executor.execute(_node("lexical", min_score=0.5, rerank=True), _Ctx())
    # rerank 把 low 排到前面，但阈值过滤后只剩 high
    assert [r["chunkId"] for r in result.output["results"]] == ["high"]


@pytest.mark.asyncio
async def test_embedding_timeout_setting_and_trace_are_forwarded() -> None:
    embedding = _Embedding()
    executor = RetrievalExecutor(
        _Client([_chunk("c1", "甲")]),
        embedding,
        _VectorStore([]),
        embedding_timeout_s=2.5,
    )
    await executor.execute(_node("vector"), _Ctx())
    assert embedding.timeouts == [2.5, 2.5]  # 索引批次 + 查询向量都使用配置超时
    assert embedding.traces == [TRACE, TRACE]


@pytest.mark.asyncio
async def test_rerank_trace_is_forwarded() -> None:
    reranker = _Reranker(order=[0])
    executor = RetrievalExecutor(
        _Client(hits=[_hit("a", 0.9)]), reranker=reranker, rerank_candidate_factor=1
    )
    await executor.execute(_node("lexical", rerank=True), _Ctx())
    assert reranker.traces == [TRACE]


@pytest.mark.asyncio
async def test_knowledge_search_client_propagates_trace_headers() -> None:
    seen: list[dict[str, str]] = []

    def handler(request: httpx.Request) -> httpx.Response:
        seen.append({k.lower(): v for k, v in request.headers.items()})
        if request.url.path.endswith("/chunks"):
            return httpx.Response(200, json={"data": []})
        return httpx.Response(
            200,
            json={
                "data": {
                    "results": [],
                    "matchedChunks": 0,
                    "scannedChunks": 0,
                }
            },
        )

    client = KnowledgeSearchClient("http://gateway", "tok", transport=httpx.MockTransport(handler))
    await client.search(
        tenant_id="t", knowledge_base_ids=["k"], query="q", top_k=3, min_score=0.0, trace_id=TRACE
    )
    await client.list_chunks(tenant_id="t", knowledge_base_ids=["k"], limit=10, trace_id=TRACE)
    assert len(seen) == 2
    for headers in seen:
        assert headers["x-trace-id"] == TRACE
        assert headers["traceparent"].startswith(f"00-{TRACE}-")
    await client.aclose()


@pytest.mark.asyncio
async def test_subworkflow_resolver_propagates_trace_headers() -> None:
    seen: dict[str, str] = {}

    def handler(request: httpx.Request) -> httpx.Response:
        seen.update({k.lower(): v for k, v in request.headers.items()})
        return httpx.Response(200, json={"data": {"dsl": {"dslVersion": "1.0"}}})

    resolver = GatewaySubworkflowResolver("http://gateway", "tok")
    resolver._client = httpx.AsyncClient(
        base_url="http://gateway", transport=httpx.MockTransport(handler)
    )
    await resolver.resolve(definition_id="wf", space_id="s", version_id=None, trace_id=TRACE)
    assert seen["x-trace-id"] == TRACE
    assert seen["traceparent"].startswith(f"00-{TRACE}-")
    await resolver.aclose()


@pytest.mark.asyncio
async def test_embedding_provider_masks_pii_and_propagates_trace() -> None:
    captured: dict[str, Any] = {}

    def handler(request: httpx.Request) -> httpx.Response:
        captured["headers"] = {k.lower(): v for k, v in request.headers.items()}
        captured["body"] = json.loads(request.content)
        return httpx.Response(200, json={"data": [{"index": 0, "embedding": [1.0, 0.0]}]})

    provider = OpenAIEmbeddingProvider(
        "http://embed/v1",
        "k",
        "m",
        dimensions=2,
        client=httpx.AsyncClient(transport=httpx.MockTransport(handler)),
    )
    await provider.embed(["手机 13812345678 邮箱 a@b.com"], timeout_s=3, trace_id=TRACE)
    body_text = json.dumps(captured["body"], ensure_ascii=False)
    assert "13812345678" not in body_text and "a@b.com" not in body_text
    assert "[PHONE]" in body_text and "[EMAIL]" in body_text
    assert captured["headers"]["x-trace-id"] == TRACE
    assert captured["headers"]["traceparent"].startswith(f"00-{TRACE}-")
    await provider.aclose()


@pytest.mark.asyncio
async def test_rerank_provider_masks_pii_and_propagates_trace() -> None:
    captured: dict[str, Any] = {}

    def handler(request: httpx.Request) -> httpx.Response:
        captured["headers"] = {k.lower(): v for k, v in request.headers.items()}
        captured["body"] = json.loads(request.content)
        return httpx.Response(200, json={"results": [{"index": 0, "relevance_score": 0.9}]})

    provider = OpenAIRerankProvider(
        "http://rerank/v1",
        "k",
        "m",
        client=httpx.AsyncClient(transport=httpx.MockTransport(handler)),
    )
    await provider.rerank("用户手机 13812345678", ["证件 a@b.com"], timeout_s=3, trace_id=TRACE)
    body_text = json.dumps(captured["body"], ensure_ascii=False)
    assert "13812345678" not in body_text and "a@b.com" not in body_text
    assert "[PHONE]" in body_text and "[EMAIL]" in body_text
    assert captured["headers"]["x-trace-id"] == TRACE
    assert captured["headers"]["traceparent"].startswith(f"00-{TRACE}-")
    await provider.aclose()


# ---------------------------------------------------------------- expression sandbox


@pytest.mark.parametrize(
    "expr",
    [
        "vars._secret",
        "vars['_secret']",
        "nodes.n.output.__class__",
        "json_get(vars, '$._secret')",
        "json_get(vars, '$.a.__class__')",
        "json_get(vars, '$.a._hidden')",
    ],
)
def test_expression_blocks_dunder_attributes_and_underscore_paths(expr: str) -> None:
    names = {
        "vars": {"_secret": "s", "a": {"__class__": "x", "_hidden": "y"}},
        "nodes": {"n": {"output": {"text": "t"}}},
    }
    with pytest.raises(ExpressionError) as exc:
        evaluate(expr, names)
    assert exc.value.code == "EXPR-EVAL-001"


def test_expression_json_get_still_works_for_normal_paths() -> None:
    assert evaluate("json_get(vars, '$.a.b')", {"vars": {"a": {"b": 3}}}) == 3


# ---------------------------------------------------------------- connector schema


def _connector_provider(handler, **overrides: Any) -> ConnectorLlmProvider:
    opts: dict[str, Any] = {
        "gateway_base_url": "http://127.0.0.1:1",
        "internal_token": "tok",
        "connector_id": "conn-1",
        "transport": httpx.MockTransport(handler),
    }
    opts.update(overrides)
    return ConnectorLlmProvider(**opts)


def _envelope(text: str) -> dict:
    return {
        "ok": True,
        "data": {
            "choices": [{"message": {"role": "assistant", "content": text}}],
            "usage": {"prompt_tokens": 1, "completion_tokens": 1, "total_tokens": 2},
        },
    }


@pytest.mark.asyncio
async def test_connector_llm_validates_output_schema_as_permanent_error() -> None:
    provider = _connector_provider(lambda _req: httpx.Response(200, json=_envelope('{"a": "x"}')))
    result = await provider.complete(
        model="m",
        prompt="p",
        seed="0" * 64,
        trace_id="t",
        output_mode="json",
        output_schema={
            "type": "object",
            "properties": {"a": {"type": "integer"}},
            "required": ["a"],
        },
    )
    await provider.aclose()
    assert result.ok is False
    assert result.error_code == "LLM-SCHEMA-001"
    assert result.transient is False


@pytest.mark.asyncio
async def test_connector_llm_accepts_matching_schema_and_rejects_bad_schema() -> None:
    ok = _connector_provider(lambda _req: httpx.Response(200, json=_envelope('{"a": 1}')))
    good = await ok.complete(
        model="m",
        prompt="p",
        seed="0" * 64,
        trace_id="t",
        output_mode="json",
        output_schema={"type": "object", "properties": {"a": {"type": "integer"}}},
    )
    await ok.aclose()
    assert good.ok and good.data["parsed"] == {"a": 1}

    bad = _connector_provider(lambda _req: httpx.Response(200, json=_envelope('{"a": 1}')))
    res = await bad.complete(
        model="m",
        prompt="p",
        seed="0" * 64,
        trace_id="t",
        output_mode="json",
        output_schema={"type": 123},
    )
    await bad.aclose()
    assert res.ok is False and res.error_code == "LLM-RESPONSE-001" and res.transient is False


def test_validate_output_schema_shared_helper() -> None:
    assert validate_output_schema({"a": 1}, None) is None
    schema = {
        "type": "object",
        "properties": {"a": {"type": "integer"}},
        "required": ["a"],
    }
    failure = validate_output_schema({"a": "x"}, schema)
    assert failure is not None and failure[0] == "LLM-SCHEMA-001"


# ---------------------------------------------------------------- semantic cache


async def test_semantic_cache_concurrent_stores_keep_all_entries() -> None:
    redis = fakeredis.aioredis.FakeRedis(decode_responses=True)

    class _Embedder:
        async def embed(self, texts, timeout_s):
            return [[float(i), 1.0] for i, _ in enumerate(texts)]

    cache = SemanticCache(redis, _Embedder(), max_entries=100)
    # 每个 store 用不同 query，但 embedding 固定；并发写入必须串行化不丢条目
    await asyncio.gather(*[cache.store("ns", f"q{i}", {"text": f"a{i}"}, "m") for i in range(12)])
    raw = await redis.get(cache._key("ns"))
    entries = json.loads(raw)
    assert len(entries) == 12
    assert {e["r"]["text"] for e in entries} == {f"a{i}" for i in range(12)}


async def test_semantic_cache_skips_streaming_provider_by_default() -> None:
    from tests.unit.test_llm_gateway import _Embedder, _Provider

    redis = fakeredis.aioredis.FakeRedis(decode_responses=True)
    cache = SemanticCache(redis, _Embedder({"q": [1.0, 0.0, 0.0]}), threshold=0.9)
    provider = _Provider({"primary": ["ok"]})
    provider.name = "openai-compatible"
    provider._stream = True  # type: ignore[attr-defined]
    wrapper = ResilientLlmProvider(provider, ModelRouter(), cache)
    first = await wrapper.complete(model="primary", prompt="q")
    second = await wrapper.complete(model="primary", prompt="q")
    assert "cacheHit" not in first.extra
    assert "cacheHit" not in second.extra
    assert len(provider.calls) == 2
    assert await redis.keys("af:semcache:*") == []
