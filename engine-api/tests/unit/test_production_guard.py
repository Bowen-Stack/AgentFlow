"""引擎生产守护：与 Java ProductionGuard 语义对齐的 fail-closed 回归。"""

from __future__ import annotations

import pytest

from app.config import Settings, _guard_production, production_enabled

STRONG_INTERNAL = "prod-control-plane-token-9f2c7e"
STRONG_ENGINE = "prod-engine-ingress-token-4a8d1b"
STRONG_PG = "postgresql://af_engine:S3curePgPassw0rd@postgres:5432/agentflow_events"
STRONG_REDIS = "redis://:S3cureRedisPassw0rd@redis:6379/0"


def valid_settings(**overrides):
    values = {
        "pg_dsn": STRONG_PG,
        "redis_url": STRONG_REDIS,
        "internal_token": STRONG_INTERNAL,
        "engine_token": STRONG_ENGINE,
        "llm_base_url": "https://api.deepseek.com/v1",
        "llm_model": "deepseek-chat",
    }
    values.update(overrides)
    return Settings(**values)


@pytest.fixture(autouse=True)
def _clear_guard_env(monkeypatch):
    for name in ("AF_PRODUCTION", "AF_ENV", "SPRING_PROFILES_ACTIVE"):
        monkeypatch.delenv(name, raising=False)


def test_undeclared_environment_is_production() -> None:
    assert production_enabled()


def test_dev_markers_disable_guard(monkeypatch) -> None:
    assert production_enabled()
    for marker in ("dev", "local", "test", "development"):
        monkeypatch.setenv("AF_ENV", marker)
        assert not production_enabled()


def test_production_flag_overrides_dev_marker(monkeypatch) -> None:
    monkeypatch.setenv("AF_ENV", "dev")
    monkeypatch.setenv("AF_PRODUCTION", "true")
    assert production_enabled()


def test_guard_is_noop_in_dev(monkeypatch) -> None:
    monkeypatch.setenv("AF_ENV", "dev")
    _guard_production(Settings())  # dev 默认令牌/连接串可用


def test_guard_rejects_dev_defaults_when_environment_undeclared() -> None:
    with pytest.raises(RuntimeError, match="AF_INTERNAL_TOKEN"):
        _guard_production(Settings())


@pytest.mark.parametrize("weak", ["root", "agentflow", "dev-internal-token", "dev-x"])
def test_guard_rejects_weak_internal_tokens(weak: str) -> None:
    with pytest.raises(RuntimeError, match="AF_INTERNAL_TOKEN"):
        _guard_production(valid_settings(internal_token=weak))


def test_guard_rejects_shared_engine_token() -> None:
    with pytest.raises(RuntimeError, match="AF_ENGINE_INTERNAL_TOKEN"):
        _guard_production(valid_settings(engine_token=STRONG_INTERNAL))


@pytest.mark.parametrize(
    "dsn",
    [
        "postgresql://agentflow:agentflow@127.0.0.1:5433/agentflow_events",
        "postgresql://af_engine:root@postgres:5432/agentflow_events",
        "postgresql://af_engine:agentflow@postgres:5432/agentflow_events",
        "postgresql://af_engine:dev-pass@postgres:5432/agentflow_events",
        "postgresql://af_engine@postgres:5432/agentflow_events",
        "postgresql://root:S3curePgPassw0rd@postgres:5432/agentflow_events",
        "mysql://af_engine:S3curePgPassw0rd@mysql:3306/agentflow",
    ],
)
def test_guard_rejects_weak_or_default_pg_dsn(dsn: str) -> None:
    with pytest.raises(RuntimeError, match="AF_PG_DSN"):
        _guard_production(valid_settings(pg_dsn=dsn))


@pytest.mark.parametrize(
    "url",
    [
        "redis://127.0.0.1:6379/0",
        "redis://localhost:6379/0",
        "redis://:root@redis:6379/0",
        "redis://:agentflow@redis:6379/0",
        "redis://:dev-redis-secret@redis:6379/0",
        "http://redis:6379/0",
    ],
)
def test_guard_rejects_weak_or_default_redis_url(url: str) -> None:
    with pytest.raises(RuntimeError, match="AF_REDIS_URL"):
        _guard_production(valid_settings(redis_url=url))


def test_guard_allows_passwordless_non_local_redis_in_private_network() -> None:
    _guard_production(valid_settings(redis_url="redis://redis:6379/0", llm_base_url=""))


@pytest.mark.parametrize("field", ["embedding_api_key", "rerank_api_key"])
@pytest.mark.parametrize("weak", ["root", "agentflow", "dev-key"])
def test_guard_rejects_weak_embedding_and_rerank_keys(field: str, weak: str) -> None:
    base = (
        "https://embedding.example/v1"
        if field == "embedding_api_key"
        else "https://rerank.example/v1"
    )
    url_field = field.replace("_api_key", "_base_url")
    with pytest.raises(RuntimeError, match=field.upper()):
        _guard_production(valid_settings(**{field: weak, url_field: base}))


@pytest.mark.parametrize(
    ("url_field", "key_field", "url"),
    [
        ("embedding_base_url", "embedding_api_key", "http://embedding.local/v1"),
        ("rerank_base_url", "rerank_api_key", "http://rerank.local/v1"),
    ],
)
def test_guard_rejects_plain_http_model_credentials(
    url_field: str, key_field: str, url: str
) -> None:
    with pytest.raises(RuntimeError, match="https"):
        _guard_production(valid_settings(**{url_field: url, key_field: "strong-model-key"}))


def test_guard_accepts_strong_production_settings() -> None:
    _guard_production(
        valid_settings(
            llm_api_key="sk-prod-strong-key",
            embedding_base_url="https://embedding.example/v1",
            embedding_api_key="strong-embedding-key",
            rerank_base_url="https://rerank.example/v1",
            rerank_api_key="strong-rerank-key",
        )
    )
