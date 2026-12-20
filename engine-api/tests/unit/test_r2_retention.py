"""第二轮回归：引擎数据保留期配置、后台任务与归档入口（单元部分）。"""

from __future__ import annotations

import asyncio
from typing import Any

import pytest

from app.config import Settings
from app.db.archive import _parse_args, archive_retention
from app.db.retention import RetentionWorker


def test_retention_settings_defaults_align_with_java(monkeypatch):
    for name in (
        "AF_RETENTION_ENABLED",
        "AF_RETENTION_EVENT_DAYS",
        "AF_RETENTION_NODE_IO_DAYS",
        "AF_RETENTION_BATCH_SIZE",
        "AF_RETENTION_SWEEP_INTERVAL_S",
    ):
        monkeypatch.delenv(name, raising=False)
    settings = Settings(_env_file=None)
    assert settings.retention_enabled is True
    assert settings.retention_event_days == 90
    assert settings.retention_node_io_days == 90
    assert settings.retention_batch_size == 500
    assert settings.retention_sweep_interval_s == 6 * 3600


def test_retention_settings_read_same_env_names_as_java(monkeypatch):
    monkeypatch.setenv("AF_RETENTION_ENABLED", "false")
    monkeypatch.setenv("AF_RETENTION_EVENT_DAYS", "7")
    monkeypatch.setenv("AF_RETENTION_NODE_IO_DAYS", "3")
    monkeypatch.setenv("AF_RETENTION_BATCH_SIZE", "11")
    monkeypatch.setenv("AF_RETENTION_SWEEP_INTERVAL_S", "60")
    settings = Settings(_env_file=None)
    assert settings.retention_enabled is False
    assert settings.retention_event_days == 7
    assert settings.retention_node_io_days == 3
    assert settings.retention_batch_size == 11
    assert settings.retention_sweep_interval_s == 60


async def test_archive_retention_argument_validation_and_disabled():
    class _NoPool:
        async def fetch(self, *a, **k):
            raise AssertionError("disabled retention must not query")

        async def fetchrow(self, *a, **k):
            raise AssertionError("disabled retention must not query")

    with pytest.raises(ValueError):
        await archive_retention(_NoPool(), event_days=-1, node_io_days=1)
    with pytest.raises(ValueError):
        await archive_retention(_NoPool(), event_days=1, node_io_days=-1)
    with pytest.raises(ValueError):
        await archive_retention(_NoPool(), event_days=1, node_io_days=1, batch_size=0)
    report = await archive_retention(_NoPool(), event_days=0, node_io_days=0, apply=True)
    assert report["events"] == 0 and report["nodeIo"] == 0 and report["executions"] == 0


async def test_retention_worker_run_once_delegates_and_respects_enabled(monkeypatch):
    calls: list[dict[str, Any]] = []

    async def fake_archive(pool, **kwargs):
        calls.append({"pool": pool, **kwargs})
        return {
            "events": 2,
            "eventOverflow": 0,
            "sideEffectLedger": 0,
            "nodeIo": 1,
            "specs": 0,
            "trackers": 1,
            "executions": 1,
        }

    monkeypatch.setattr("app.db.retention.archive_retention", fake_archive)
    pool = object()
    settings = Settings(
        _env_file=None,
        retention_enabled=True,
        retention_event_days=12,
        retention_node_io_days=34,
        retention_batch_size=56,
    )
    worker = RetentionWorker(pool, settings)  # type: ignore[arg-type]
    report = await worker.run_once()
    assert report["enabled"] is True and report["events"] == 2
    assert calls == [
        {
            "pool": pool,
            "event_days": 12,
            "node_io_days": 34,
            "batch_size": 56,
            "apply": True,
        }
    ]

    disabled = RetentionWorker(
        pool,
        settings.model_copy(update={"retention_enabled": False}),  # type: ignore[arg-type]
    )
    assert (await disabled.run_once())["enabled"] is False
    assert disabled.start() is None
    zero = RetentionWorker(
        pool,
        settings.model_copy(update={"retention_event_days": 0, "retention_node_io_days": 0}),  # type: ignore[arg-type]
    )
    assert zero.start() is None


async def test_retention_worker_background_loop_runs_and_stops(monkeypatch):
    ran = asyncio.Event()
    calls = 0

    async def fake_archive(pool, **kwargs):
        nonlocal calls
        calls += 1
        ran.set()
        return {
            "events": 1,
            "eventOverflow": 0,
            "sideEffectLedger": 0,
            "nodeIo": 0,
            "specs": 0,
            "trackers": 0,
            "executions": 1,
        }

    monkeypatch.setattr("app.db.retention.archive_retention", fake_archive)
    settings = Settings(
        _env_file=None,
        retention_enabled=True,
        retention_event_days=1,
        retention_node_io_days=0,
        retention_sweep_interval_s=3600,
    )
    worker = RetentionWorker(object(), settings)  # type: ignore[arg-type]
    task = worker.start(run_immediately=True)
    assert task is not None
    await asyncio.wait_for(ran.wait(), timeout=2)
    assert worker.active() is True
    await worker.stop()
    assert worker.active() is False
    assert worker.task is None
    assert calls >= 1


async def test_retention_worker_logs_sweep_failure_without_crashing(monkeypatch, caplog):
    import logging

    async def boom(pool, **kwargs):
        raise RuntimeError("pg down 13812345678")

    monkeypatch.setattr("app.db.retention.archive_retention", boom)
    settings = Settings(
        _env_file=None,
        retention_enabled=True,
        retention_event_days=1,
        retention_node_io_days=1,
        retention_sweep_interval_s=3600,
    )
    worker = RetentionWorker(object(), settings)  # type: ignore[arg-type]
    with caplog.at_level(logging.WARNING, logger="app.db.retention"):
        worker.start(run_immediately=True)
        await asyncio.sleep(0.05)
        await worker.stop()
    assert any("retention sweep failed" in r.getMessage() for r in caplog.records)
    assert "13812345678" not in caplog.text


def test_archive_cli_accepts_day_retention_flags():
    args = _parse_args(
        ["--event-days", "30", "--node-io-days", "60", "--batch-size", "10", "--apply"]
    )
    assert args.event_days == 30 and args.node_io_days == 60 and args.months is None
    assert args.batch_size == 10 and args.apply is True
    legacy = _parse_args(["--months", "6"])
    assert legacy.months == 6 and legacy.event_days is None
