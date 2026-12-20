"""运行期约束的回归护栏：截止时间、模板放大、生产守护信号。

这三处都属于「静默劣化」型缺陷——没有异常、没有报错，只是慢慢偏离设计语义，
因此各留一条显式断言，避免后续重构悄悄改回去。
"""

from __future__ import annotations

import time
import uuid
from datetime import UTC, datetime, timedelta

import pytest

from app.engine.scheduler import _deadline_from
from app.engine.state import ExecutionState, deadline_at_monotonic
from app.errors import ExpressionError
from app.expression.template import MAX_RENDERED_CHARS, render_template
from app.nodes.base import Policy


def _state_with_age(seconds: float) -> ExecutionState:
    state = ExecutionState(execution_id=uuid.uuid4(), seed="seed")
    state.created_at = datetime.now(UTC) - timedelta(seconds=seconds)
    return state


def test_deadline_counts_from_execution_creation() -> None:
    """崩溃恢复不重置总超时：已跑满预算的执行应立即到点，而不是重新计时。"""
    state = _state_with_age(30)
    deadline = _deadline_from(state, Policy(deadline_ms=10_000))

    assert deadline is not None
    assert deadline <= time.monotonic()


def test_deadline_keeps_remaining_budget_after_restart() -> None:
    state = _state_with_age(4)
    deadline = _deadline_from(state, Policy(deadline_ms=10_000))

    assert deadline is not None
    remaining = deadline - time.monotonic()
    assert 5.0 <= remaining <= 6.5


def test_deadline_absent_when_policy_has_none() -> None:
    assert _deadline_from(_state_with_age(1), Policy(deadline_ms=None)) is None


def _gate_event(event_type, created_at, version: int):
    from app.events.types import Event, EventType

    return Event(
        seq=version,
        execution_id=uuid.uuid4(),
        event_type=EventType(event_type),
        node_key="gate",
        payload={},
        aggregate_version=version,
        created_at=created_at,
    )


def test_deadline_excludes_time_spent_suspended_on_human_gate() -> None:
    """挂起等待审批的时间不计入执行总时限。"""
    now = datetime.now(UTC)
    state = ExecutionState(execution_id=uuid.uuid4(), seed="seed")
    state.created_at = now - timedelta(seconds=200)
    state.apply(_gate_event("GateSuspended", now - timedelta(seconds=199), 1))
    state.apply(_gate_event("GateResolved", now - timedelta(seconds=4), 2))
    assert 194_000 <= state.suspended_ms <= 196_000

    deadline = _deadline_from(state, Policy(deadline_ms=10_000))
    assert deadline is not None
    remaining = deadline - time.monotonic()
    # 实际运行约 5s，10s 时限还剩约 5s（旧口径按 200s 会直接到点）。
    assert 4.0 <= remaining <= 6.5


def test_template_output_is_capped() -> None:
    oversized = "x" * (MAX_RENDERED_CHARS + 1)
    with pytest.raises(ExpressionError, match="too large"):
        render_template("{{ text }}", {"text": oversized})


def test_template_allows_output_at_limit() -> None:
    at_limit = "x" * MAX_RENDERED_CHARS
    assert len(render_template("{{ text }}", {"text": at_limit})) == MAX_RENDERED_CHARS


def test_production_guard_defaults_to_production_when_undeclared(monkeypatch) -> None:
    """与 Java ProductionGuard 一致：未声明环境时 fail-closed，按生产处理。"""
    from app.config import production_enabled

    for env in ("AF_PRODUCTION", "AF_ENV", "SPRING_PROFILES_ACTIVE"):
        monkeypatch.delenv(env, raising=False)
    assert production_enabled()


def test_production_guard_accepts_multiple_signals(monkeypatch) -> None:
    from app.config import production_enabled

    for env in ("AF_PRODUCTION", "AF_ENV", "SPRING_PROFILES_ACTIVE"):
        monkeypatch.delenv(env, raising=False)

    monkeypatch.setenv("AF_PRODUCTION", "true")
    assert production_enabled()

    monkeypatch.delenv("AF_PRODUCTION")
    monkeypatch.setenv("AF_ENV", "staging")
    assert production_enabled()

    monkeypatch.delenv("AF_ENV")
    monkeypatch.setenv("SPRING_PROFILES_ACTIVE", "prod,metrics")
    assert production_enabled()


def test_explicit_dev_markers_opt_out_unless_production_flag_is_set(monkeypatch) -> None:
    """AF_ENV=dev/local/test/development 是显式豁免；AF_PRODUCTION=true 优先级更高。"""
    from app.config import production_enabled

    for marker in ("dev", "local", "test", "development", " DEV "):
        monkeypatch.delenv("AF_PRODUCTION", raising=False)
        monkeypatch.delenv("SPRING_PROFILES_ACTIVE", raising=False)
        monkeypatch.setenv("AF_ENV", marker)
        assert not production_enabled(), marker

    monkeypatch.setenv("AF_ENV", "dev")
    monkeypatch.setenv("AF_PRODUCTION", "true")
    assert production_enabled()


def test_deadline_excludes_open_gate_suspension() -> None:
    """挂起尚未结束（有 GateSuspended 无 GateResolved）时也按到当前时刻扣除。"""
    now = datetime(2026, 12, 20, 12, 0, 0, tzinfo=UTC)
    state = ExecutionState(execution_id=uuid.uuid4(), seed="seed")
    state.created_at = now - timedelta(seconds=600)  # 10 分钟前创建
    state.apply(_gate_event("GateSuspended", now - timedelta(seconds=510), 1))  # 8.5 分钟前挂起
    # 预算 300s，实际运行 600-510=90s，剩余 210s；旧口径剩余 0s。
    assert state.suspended_total_ms(now) == pytest.approx(510_000)
    deadline = deadline_at_monotonic(
        state, Policy(deadline_ms=300_000), now_wall=now, now_mono=100.0
    )
    assert deadline is not None
    assert (deadline - 100.0) * 1000 == pytest.approx(210_000)

    # 挂起结束后进入续跑：剩余仍为「总时限 − 实际运行时间」。
    state.apply(_gate_event("GateResolved", now, 2))
    assert state.suspended_ms == pytest.approx(510_000)
    deadline_after = deadline_at_monotonic(
        state, Policy(deadline_ms=300_000), now_wall=now, now_mono=100.0
    )
    assert deadline_after is not None
    assert (deadline_after - 100.0) * 1000 == pytest.approx(210_000)
