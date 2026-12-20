"""运行时配置。全部经环境变量注入（前缀 AF_），仓库内无任何真实密钥。"""

import os
from functools import lru_cache
from urllib.parse import unquote, urlsplit

from pydantic import AliasChoices, Field
from pydantic_settings import BaseSettings, SettingsConfigDict


class Settings(BaseSettings):
    model_config = SettingsConfigDict(
        env_prefix="AF_", env_file=".env", extra="ignore", populate_by_name=True
    )

    pg_dsn: str = "postgresql://agentflow:agentflow@127.0.0.1:5433/agentflow_events"
    redis_url: str = "redis://127.0.0.1:6379/0"
    # 出站回调控制面用的共享令牌（gateway / workflow-service / connector-service 认它）。
    internal_token: str = "dev-internal-token"  # noqa: S105 # 本地默认值；部署必须经 AF_INTERNAL_TOKEN 覆盖
    # 入站 /internal/** 专用凭据。网关转发时会**剥离客户端的 X-Internal-Token**
    # 并注入这个值；客户端即使持有控制面令牌也无法直连引擎的全局事件/执行接口。
    # 未显式配置时回退 AF_INTERNAL_TOKEN，保证本地 dev 与现有部署零改动；生产模式
    # 由 _guard_production 强制要求显式配置且与控制面令牌不同。
    engine_token: str = Field(
        default="dev-internal-token",
        validation_alias=AliasChoices("AF_ENGINE_INTERNAL_TOKEN", "AF_INTERNAL_TOKEN"),
    )
    gateway_base_url: str = "http://127.0.0.1:8080"  # 引擎回调控制面的唯一入口
    pg_migrations_path: str = "../db/postgres/migration"

    host: str = "0.0.0.0"
    port: int = 8000
    log_level: str = "INFO"
    # 慢请求阈值：超过才打一行 access 日志。正常 2xx 快速请求不落日志，
    # 否则投影器 500ms 轮询会把事件尾读日志刷满（只要求可定位，不要求全量）。
    slow_request_ms: int = 800

    # 阶段门：只有已实现执行器的节点类型才放行（DSL 校验阶段拒绝未实现的）
    # start/end/llm/tool；逐步放开 condition/transform/loop/parallel/subworkflow；
    # retrieval 在文档知识库落地后放开（V009 + KnowledgeService + RetrievalExecutor）。
    supported_node_types: frozenset[str] = frozenset(
        {
            "start",
            "end",
            "llm",
            "retrieval",
            "tool",
            "condition",
            "transform",
            "loop",
            "parallel",
            "subworkflow",
            "human_gate",
            "mcp",
            "agent",
        }
    )

    gate_sweep_interval_s: int = 15  # human_gate 超时扫描间隔

    # 语义检索（retrieval 节点 vector/hybrid 模式）：未配置时向量模式明确报
    # RETRIEVAL-VECTOR-NOT_CONFIGURED-001，lexical 默认行为逐字节不变。
    embedding_base_url: str = ""
    embedding_api_key: str = ""
    embedding_model: str = "text-embedding-v3"
    embedding_dimensions: int = 1024
    embedding_timeout_ms: int = 10000
    # 单次请求懒索引的切片上限（超出明确拒绝，不静默截断）
    retrieval_index_cap: int = 2000
    # 查询请求内联 embedding 的切片上限：超出转后台预热，节点以可重试的
    # RETRIEVAL-INDEX-WARMING-001 显式失败，避免单请求承担全量索引
    retrieval_inline_embed_limit: int = 32
    # rerank 精排（retrieval 节点 rerank=true 时启用）：OpenAI 兼容 /rerank 端点。
    # 未配置时 rerank=true 明确报 RERANK-NOT_CONFIGURED-001，不静默回退到融合次序。
    rerank_base_url: str = ""
    rerank_api_key: str = ""
    rerank_model: str = "bge-reranker-v2-m3"
    rerank_timeout_ms: int = 5000
    # rerank 前召回的候选放大因子：先取 top_k * factor 个候选再精排截断，
    # 让 rerank 能从更大范围捞回被向量/词法排序误杀的块。
    rerank_candidate_factor: int = 3
    checkpoint_interval: int = 10  # 每 N 个事件写一次 CheckpointCreated
    lease_ttl_ms: int = 30_000  # 执行租约 TTL
    lease_renew_ms: int = 10_000  # 续约间隔
    # Redis TCP 半开防护：socket 级超时防止单次调用永久阻塞；
    # 关停 drain 上限防止某个在途任务卡死整个 lifespan 收尾。
    redis_socket_timeout_s: float = 2.0
    redis_socket_connect_timeout_s: float = 2.0
    shutdown_drain_timeout_s: float = 15.0
    health_probe_timeout_s: float = 1.0  # readiness 单次依赖探测超时
    event_payload_max_bytes: int = 256 * 1024  # 溢出转 node_io
    default_max_parallelism: int = 4
    event_tail_max_limit: int = 500

    # 真实 LLM（OpenAI 兼容 /chat/completions）。默认全部关闭：未配置时项目仍完全离线可跑。
    # 端点/密钥只从这里注入，绝不来自 DSL 或用户入参（SSRF / 凭据注入防线）。
    llm_base_url: str = ""
    llm_api_key: str = ""
    llm_model: str = "gpt-4o-mini"  # 默认模型名；真实调用需注入 AF_LLM_BASE_URL / AF_LLM_API_KEY
    llm_timeout_s: float = 60.0
    llm_max_response_chars: int = 100_000
    llm_json_response_format: bool = True  # 上游不支持 response_format 时置 false
    llm_send_seed: bool = False  # 部分厂商支持 seed，用于重放确定性；不支持时须关闭
    llm_allow_insecure_http: bool = False  # 生产默认禁止明文 http 外送密钥
    llm_stream: bool = False  # LLM 节点逐 token 流式（OutputDelta 展示事件）；opt-in，默认关闭
    # agent 工具参数 schema 非法时默认拒绝；仅在迁移旧 DSL 时允许临时 fail-open。
    agent_schema_fail_open: bool = False
    # Agent 单步并行执行的工具调用上限与整个节点的工具调用总数上限。
    agent_max_parallel_tool_calls: int = 4
    agent_max_total_tool_calls: int = 32

    # 模型网关（opt-in）：主模型瞬时失败时按顺序降级到 fallback 模型；
    # 连续失败达阈值熔断冷却，冷却后半开探测。留空 = 不启用路由，行为不变。
    llm_fallback_models: str = ""
    llm_circuit_failure_threshold: int = 3
    llm_circuit_cooldown_s: float = 30.0
    # 语义缓存：embedding 余弦相似度命中即返回历史回答（仅 text 模式、非流式）。
    # 需要同时配置 AF_EMBEDDING_*；默认关闭，避免缓存悄悄改变模型输出。
    semantic_cache_enabled: bool = False
    semantic_cache_threshold: float = 0.95
    semantic_cache_ttl_s: int = 3600
    semantic_cache_max_entries: int = 500

    # LangFuse 追踪导出：复用 DocQA 自托管实例（compose profile langfuse），按 project 隔离。
    # 默认关闭：不安装任何 OTel 组件，执行管道与关闭前逐字节一致。
    langfuse_tracing_enabled: bool = False
    langfuse_otlp_endpoint: str = "http://127.0.0.1:13000/api/public/otel/v1/traces"
    langfuse_public_key: str = ""
    langfuse_secret_key: str = ""
    # 非回环 endpoint 必须显式 opt-in：pk/sk 组成的 Basic 凭据默认只发往本机
    langfuse_allow_private: bool = False

    # ---------- 数据保留期（与 Java application.yml agentflow.retention 同名环境变量） ----------
    # 只归档/清理已终态且超过保留期的执行；0 天表示对应数据集不清理，enabled=false 全部停用。
    retention_enabled: bool = True  # AF_RETENTION_ENABLED
    retention_event_days: int = Field(default=90, ge=0)  # AF_RETENTION_EVENT_DAYS
    retention_node_io_days: int = Field(default=90, ge=0)  # AF_RETENTION_NODE_IO_DAYS
    retention_batch_size: int = Field(default=500, ge=1)  # AF_RETENTION_BATCH_SIZE
    # 定期后台清理间隔（秒）；Java 用 cron 每日一次，引擎用固定间隔等价实现。
    retention_sweep_interval_s: int = Field(default=6 * 3600, ge=1)  # AF_RETENTION_SWEEP_INTERVAL_S

    @property
    def event_days(self) -> int:
        """与 Java agentflow.retention.event-days 同义访问器。"""
        return self.retention_event_days

    @property
    def node_io_days(self) -> int:
        """与 Java agentflow.retention.node-io-days 同义访问器。"""
        return self.retention_node_io_days


_WEAK_INTERNAL_TOKENS = {"dev-internal-token", ""}
# 与 Java ProductionGuard.WEAK_VALUES 保持一致：仓库中出现过的 dev 默认值/弱口令。
_WEAK_VALUES = {
    "root",
    "agentflow",
    "dev-internal-token",
    "dev-only-secret-key-0123456789abcdef",
    "ZGV2LW9ubHktY3JlZC1tYXN0ZXIta2V5LTMyYnl0ZXM=",
}
_DEFAULT_PG_DSN = "postgresql://agentflow:agentflow@127.0.0.1:5433/agentflow_events"
_DEFAULT_REDIS_URL = "redis://127.0.0.1:6379/0"
_DEV_MARKERS = {"dev", "local", "test", "development"}


def _is_true(value: str) -> bool:
    return value.strip().lower() in {"1", "true", "yes", "on"}


def production_enabled() -> bool:
    """生产守护判定，与 Java ProductionGuard 语义一致（fail-closed）。

    判定优先级：
    1. ``AF_PRODUCTION=true`` 强制守护（即使同时残留 ``AF_ENV=dev``）；
    2. ``AF_ENV=dev/local/test/development`` 显式豁免；
    3. ``AF_ENV=production/prod/staging`` 或 active profiles 含 prod；
    4. 以上均未声明时仍按生产处理（未声明环境不再等价于可裸奔）。
    """
    if _is_true(os.getenv("AF_PRODUCTION", "")):
        return True
    env_name = os.getenv("AF_ENV", "").strip().lower()
    if env_name in _DEV_MARKERS:
        return False
    if env_name in {"production", "prod", "staging"}:
        return True
    profiles = os.getenv("SPRING_PROFILES_ACTIVE", "")
    if any(p.strip().lower().startswith("prod") for p in profiles.split(",")):
        return True
    return True


def _is_weak_secret(value: str) -> bool:
    """Java ProductionGuard.requireStrong 的等义判定（空值、dev- 前缀、弱口令集合）。"""
    normalized = value.strip()
    return (
        not normalized
        or normalized.lower().startswith("dev-")
        or normalized in _WEAK_VALUES
        or normalized.lower() in _WEAK_VALUES
    )


def _guard_database_and_cache(settings: "Settings") -> None:
    """生产模式拒绝 PG / Redis 连接串中的弱口令或默认地址。"""
    if not settings.pg_dsn or settings.pg_dsn.strip() == _DEFAULT_PG_DSN:
        raise RuntimeError(
            "FAIL-FAST: AF_PG_DSN still uses the development default. "
            "Provide a strong PostgreSQL connection string in production."
        )
    pg = urlsplit(settings.pg_dsn)
    if pg.scheme not in {"postgresql", "postgres"} or not pg.hostname:
        raise RuntimeError("FAIL-FAST: AF_PG_DSN must be a valid postgresql:// URL in production.")
    pg_user = unquote(pg.username or "")
    pg_password = unquote(pg.password or "")
    if not pg_user.strip() or pg_user.strip().lower() == "root":
        raise RuntimeError(
            "FAIL-FAST: AF_PG_DSN must use an explicit non-root database account in production."
        )
    if _is_weak_secret(pg_password):
        raise RuntimeError("FAIL-FAST: AF_PG_DSN uses a weak or default password in production.")

    redis_raw = (settings.redis_url or "").strip()
    if not redis_raw or redis_raw == _DEFAULT_REDIS_URL:
        raise RuntimeError(
            "FAIL-FAST: AF_REDIS_URL still uses the development default. "
            "Provide a production Redis URL in production."
        )
    redis = urlsplit(redis_raw)
    if redis.scheme not in {"redis", "rediss"} or not redis.hostname:
        raise RuntimeError("FAIL-FAST: AF_REDIS_URL must be a valid redis:// URL in production.")
    redis_password = unquote(redis.password or "")
    if redis_password:
        if _is_weak_secret(redis_password):
            raise RuntimeError(
                "FAIL-FAST: AF_REDIS_URL uses a weak or default password in production."
            )
    elif (redis.hostname or "").strip().lower() in {"127.0.0.1", "localhost", "::1"}:
        raise RuntimeError(
            "FAIL-FAST: AF_REDIS_URL points at the default unauthenticated local Redis. "
            "Provide a production Redis URL with a strong password."
        )


def _guard_model_endpoints(settings: "Settings") -> None:
    """生产模式拒绝 Embedding / Rerank 的弱口令或已知 dev 默认值。"""
    for name, base_url, api_key in (
        ("AF_EMBEDDING", settings.embedding_base_url, settings.embedding_api_key),
        ("AF_RERANK", settings.rerank_base_url, settings.rerank_api_key),
    ):
        if api_key and _is_weak_secret(api_key):
            raise RuntimeError(
                f"FAIL-FAST: {name}_API_KEY uses a weak or default value in production."
            )
        if base_url and api_key and not base_url.startswith("https://"):
            raise RuntimeError(
                f"FAIL-FAST: {name}_BASE_URL must use https when a real API key is configured. "
                "Use a local endpoint only in non-production environments."
            )


def _guard_production(settings: "Settings") -> None:
    """生产模式拒绝仓库内的 dev 默认令牌、弱口令与外送密钥的明文通道。"""
    if not production_enabled():
        return
    token = settings.internal_token
    if _is_weak_secret(token) or token in _WEAK_INTERNAL_TOKENS:
        raise RuntimeError(
            "FAIL-FAST: AF_INTERNAL_TOKEN still uses a development default. "
            "Provide a strong value in production."
        )
    # 入站凭据必须与控制面凭据分离，否则「剥离客户端令牌」形同虚设 ——
    # 拿到控制面令牌的人依然可以直连引擎 /internal/**。
    engine_token = settings.engine_token
    if (
        engine_token == token
        or _is_weak_secret(engine_token)
        or engine_token in _WEAK_INTERNAL_TOKENS
    ):
        raise RuntimeError(
            "FAIL-FAST: AF_ENGINE_INTERNAL_TOKEN must be set to a strong value distinct from "
            "AF_INTERNAL_TOKEN in production "
            "(engine ingress credentials are server-injected)."
        )
    _guard_database_and_cache(settings)
    _guard_model_endpoints(settings)
    if settings.llm_api_key:
        if _is_weak_secret(settings.llm_api_key):
            raise RuntimeError(
                "FAIL-FAST: AF_LLM_API_KEY uses a weak or default value in production."
            )
        insecure = not settings.llm_base_url.startswith("https://")
        if insecure and not settings.llm_allow_insecure_http:
            raise RuntimeError(
                "FAIL-FAST: AF_LLM_BASE_URL must use https when a real model key is configured. "
                "Set AF_LLM_ALLOW_INSECURE_HTTP=true only for local debugging."
            )
        if not settings.llm_model or settings.llm_model.startswith("mock"):
            raise RuntimeError(
                "FAIL-FAST: AF_LLM_MODEL must be a real model name when a real model key is set."
            )


@lru_cache
def get_settings() -> Settings:
    settings = Settings()
    _guard_production(settings)
    return settings
