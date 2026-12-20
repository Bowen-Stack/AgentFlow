"""engine-api 应用装配。"""

from __future__ import annotations

import asyncio
import hmac
import logging
import sys
import time
from contextlib import asynccontextmanager

if sys.platform == "win32":
    # Windows 上 asyncio 默认 ProactorEventLoop；asyncpg/部分异步驱动在
    # SelectorEventLoop 下更稳（与 DocQA 一致）。须在 uvicorn 建循环前设置。
    asyncio.set_event_loop_policy(asyncio.WindowsSelectorEventLoopPolicy())

import redis.asyncio as aioredis
from fastapi import FastAPI, Request
from fastapi.exceptions import RequestValidationError
from pydantic import ValidationError

from . import __version__
from .api.internal import router as internal_router
from .api.problems import problem
from .commands.providers.openai_compatible import OpenAICompatibleProvider
from .config import Settings, get_settings
from .db.migrate import run_migrations
from .db.retention import RetentionWorker
from .engine.dispatcher import Dispatcher
from .errors import EngineError
from .events.log import EventLog
from .events.publisher import EventPublisher
from .events.store import EventStore
from .governance.budget import BudgetLedger
from .llm_gateway import build_llm_gateway
from .nodes import build_executors
from .observability.logging import setup_logging
from .observability.trace import current_trace_id, extract_trace_id
from .observability.tracing import setup_tracing, shutdown_tracing
from .rag import KnowledgeVectorStore, OpenAIEmbeddingProvider, OpenAIRerankProvider

logger = logging.getLogger(__name__)

_ERROR_STATUS = {
    "WF-NOT_FOUND-001": 404,
    "WF-FORBIDDEN-001": 403,
    "DSL-VALIDATION-001": 422,
    "DSL-CYCLE-001": 422,
    "DSL-REF-001": 422,
    "DSL-ORPHAN-001": 422,
    "DSL-BRANCH-001": 422,
    "PREVIEW-NODE-001": 422,
    "PREVIEW-GRAPH-001": 422,
    "PREVIEW-STRUCTURE-001": 422,
    "EXEC-GATE_BUSY-001": 409,
    "EXEC-DISPATCH_REJECTED-001": 409,  # 接受但未派发 ≠ 202 成功
}


def create_app(settings: Settings | None = None) -> FastAPI:
    settings = settings or get_settings()

    from .config import _guard_production

    _guard_production(settings)
    setup_logging(settings.log_level)

    @asynccontextmanager
    async def lifespan(app: FastAPI):
        tracing_provider = setup_tracing(settings)
        redis = aioredis.from_url(
            settings.redis_url,
            decode_responses=True,
            # TCP 半开时 socket 级超时让每次 Redis 调用最终返回/抛错，
            # 不再把续约循环或租约释放永久挂住。
            socket_timeout=settings.redis_socket_timeout_s,
            socket_connect_timeout=settings.redis_socket_connect_timeout_s,
        )
        store = EventStore(settings.pg_dsn, payload_max_bytes=settings.event_payload_max_bytes)
        await store.connect()
        await run_migrations(store.pool, settings.pg_migrations_path)
        event_log = EventLog(store, EventPublisher(redis))
        budget = BudgetLedger(redis)
        from .nodes.subworkflow_resolver import GatewaySubworkflowResolver

        subworkflow_resolver = GatewaySubworkflowResolver(
            settings.gateway_base_url, settings.internal_token
        )
        # 真实模型 provider 始终注册：未配置 AF_LLM_* 时调用会返回明确的
        # LLM-NOT_CONFIGURED-001，而不是笼统的 unknown provider。
        base_llm = OpenAICompatibleProvider.from_settings(settings)
        embedding_provider = OpenAIEmbeddingProvider.from_settings(settings)
        real_llm = build_llm_gateway(base_llm, settings, redis, embedding_provider)
        llm_providers = {real_llm.name: real_llm}
        vector_store = KnowledgeVectorStore(store.pool)
        executors = build_executors(
            redis,
            llm_providers,
            subworkflow_resolver,
            connector_gateway=(settings.gateway_base_url, settings.internal_token),
            knowledge_gateway=(settings.gateway_base_url, settings.internal_token),
            embedding_provider=embedding_provider,
            vector_store=vector_store,
            index_cap=settings.retrieval_index_cap,
            inline_embed_limit=settings.retrieval_inline_embed_limit,
            embedding_timeout_s=settings.embedding_timeout_ms / 1000.0,
            reranker=OpenAIRerankProvider.from_settings(settings),
            rerank_timeout_s=settings.rerank_timeout_ms / 1000.0,
            rerank_candidate_factor=settings.rerank_candidate_factor,
            agent_schema_fail_open=settings.agent_schema_fail_open,
            agent_max_parallel_tool_calls=settings.agent_max_parallel_tool_calls,
            agent_max_total_tool_calls=settings.agent_max_total_tool_calls,
        )
        dispatcher = Dispatcher(settings, store, event_log, redis, executors, budget)
        app.state.settings = settings
        app.state.redis = redis
        app.state.store = store
        app.state.event_log = event_log
        app.state.dispatcher = dispatcher
        app.state.llm_provider = real_llm  # /internal/llm/models 读模型清单
        app.state.vector_store = vector_store  # 内部向量清理接口使用
        dispatcher.start_recovery()  # 后台崩溃恢复扫描（不阻塞启动/健康检查）
        dispatcher.start_sweep()  # 周期兜底
        dispatcher.start_gate_sweeper()  # human_gate 超时自动裁决
        # 数据保留期后台归档：只处理已终态且超过保留期的执行（与 Java retention 配置同名）
        retention = RetentionWorker(store.pool, settings)
        retention.start()
        app.state.retention_worker = retention
        try:
            yield
        finally:
            await dispatcher.shutdown()
            await retention.stop()
            await subworkflow_resolver.aclose()
            # 释放 tool 节点持有的 httpx.AsyncClient（否则每次执行泄漏连接句柄）
            for executor in executors.values():
                closer = getattr(executor, "aclose", None)
                if closer is not None:
                    await closer()
            await store.close()
            await redis.aclose()
            shutdown_tracing(tracing_provider)

    app = FastAPI(
        title="agentflow-engine",
        version=__version__,
        docs_url=None,
        redoc_url=None,
        lifespan=lifespan,
    )

    @app.middleware("http")
    async def guard(request: Request, call_next):
        trace_id = extract_trace_id({k.lower(): v for k, v in request.headers.items()})
        token = current_trace_id.set(trace_id)
        started = time.perf_counter()
        status = 500  # 未走到响应分支（call_next 抛异常）时按 500 记账
        try:
            path = request.url.path
            # 探针免鉴权：healthcheck 不带内部令牌。除 liveness/readiness 三个路径外，
            # 其余 /internal/** 仍强制校验 X-Internal-Token。
            health_paths = {
                "/internal/health",
                "/internal/health/live",
                "/internal/health/ready",
            }
            if path.startswith("/internal") and path not in health_paths:
                provided = request.headers.get("x-internal-token", "")
                # 入站只认网关服务端注入的引擎专用凭据，不认控制面共享令牌。
                if not hmac.compare_digest(provided, settings.engine_token):
                    status = 401
                    return problem(401, "AGT-AUTH-001", "Unauthorized")
            response = await call_next(request)
            status = response.status_code
            response.headers["X-Trace-Id"] = trace_id
            return response
        finally:
            elapsed_ms = (time.perf_counter() - started) * 1000
            # 只在失败或慢请求时落一行：投影器每 500ms 轮询一次事件尾读，
            # 全量 access 日志会被空轮询刷满，反而盖掉真正要看的失败行。
            if status >= 400 or elapsed_ms >= settings.slow_request_ms:
                logger.warning(
                    "http_request method=%s path=%s status=%d durationMs=%.1f",
                    request.method,
                    request.url.path,
                    status,
                    elapsed_ms,
                )
            current_trace_id.reset(token)

    @app.exception_handler(EngineError)
    async def engine_error_handler(_: Request, exc: EngineError):
        status = _ERROR_STATUS.get(exc.code, 500)
        return problem(status, exc.code, exc.code, exc.message)

    @app.exception_handler(RequestValidationError)
    async def request_validation_error(_: Request, exc: RequestValidationError):
        # 请求参数边界不合法（含负数/零 policy、超长字段、超大变量）：按 Java 侧
        # COM-VALIDATION-001 约定返回 400，不静默修正成默认值。
        return problem(
            400,
            "COM-VALIDATION-001",
            "请求校验失败",
            "请求参数校验失败",
            errors=[
                {
                    "field": ".".join(str(p) for p in e.get("loc", ()) if p != "body"),
                    "message": str(e.get("msg", "")),
                }
                for e in exc.errors()
            ],
        )

    @app.exception_handler(ValidationError)
    async def validation_error(_: Request, exc: ValidationError):
        return problem(
            422,
            "DSL-VALIDATION-001",
            "Validation failed",
            errors=[
                {"path": ".".join(str(p) for p in e["loc"]), "message": e["msg"]}
                for e in exc.errors()
            ],
        )

    app.include_router(internal_router)
    return app


app = create_app()
