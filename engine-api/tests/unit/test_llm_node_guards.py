"""llm 节点的防线：调用前置拒绝、预算硬停止、幂等复用、JSON 模式关流。

这些分支的共同点是「不产生外部副作用」或「必须精确回冲预算」——错误一旦犯，
账面上看不出来（凭空多一次计费、或 pending 预算永久不归零），所以逐条钉住。
"""

from __future__ import annotations

import uuid
from typing import Any

import pytest

from app.commands.base import CommandResult
from app.commands.idempotency import SideEffectRecord
from app.dsl.models import LlmConfig, LlmNode
from app.errors import BudgetExhaustedError, PermanentNodeError, PiiBlockedError, TransientNodeError
from app.events.types import EventType
from app.nodes import llm as llm_module
from app.nodes.base import NodeContext, Policy
from app.nodes.llm import LlmExecutor


class _Provider:
    """记录调用次数与实参的假 provider。"""

    name = "openai-compatible"

    def __init__(self, result: CommandResult | None = None) -> None:
        self.calls = 0
        self.kwargs: dict[str, Any] = {}
        self.closed = 0
        self._result = result

    async def complete(self, **kwargs: Any) -> CommandResult:
        self.calls += 1
        self.kwargs = kwargs
        if self._result is not None:
            return self._result
        return CommandResult(
            ok=True,
            data={"text": "ok", "parsed": None},
            token_usage=3,
            latency_ms=1,
            extra={"model": "deepseek-chat"},
        )

    async def aclose(self) -> None:
        self.closed += 1


class _StreamCapableProvider(_Provider):
    """签名里显式带 stream：模拟直连 openai-compatible（真流式）。"""

    async def complete(self, *, stream: bool | None = None, **kwargs: Any) -> CommandResult:
        self.kwargs = {"stream": stream, **kwargs}
        self.calls += 1
        return CommandResult(
            ok=True,
            data={"text": "ok", "parsed": None},
            token_usage=3,
            latency_ms=1,
            extra={"model": "deepseek-chat"},
        )


class _Budget:
    def __init__(self, grant: int) -> None:
        self.grant = grant
        self.requested: int | None = None
        self.settled: list[tuple[int, int]] = []

    async def reserve(self, _execution_id: Any, _budget: int, requested: int) -> int:
        self.requested = requested
        return self.grant

    async def settle(self, _execution_id: Any, grant: int, actual: int) -> None:
        self.settled.append((grant, actual))


class _Ledger:
    def __init__(self, record: SideEffectRecord | None) -> None:
        self._record = record

    def check_no_conflict(self, _operation_id: str, _fingerprint: str) -> None:
        return None

    def lookup(self, _key: str) -> SideEffectRecord | None:
        return self._record


def _node(model: str = "deepseek-chat", **config: Any) -> LlmNode:
    return LlmNode(
        key="draft",
        type="llm",
        config=LlmConfig(
            provider="openai-compatible",
            model=model,
            prompt_template="{{ vars.question }}",
            **config,
        ),
    )


def _ctx(
    emitted: list[tuple[str, dict[str, Any]]],
    *,
    policy: Policy | None = None,
    budget: Any = None,
) -> NodeContext:
    async def emit(event_type: Any, payload: dict[str, Any], *, node_key: str | None = None):
        emitted.append((str(event_type), payload))
        return None

    return NodeContext(
        execution_id=uuid.uuid4(),
        node_key="draft",
        attempt=0,
        seed="seed",
        trace_id="trace",
        variables={"question": "什么是事件溯源"},
        variables_spec={},
        outputs={},
        node_statuses={},
        policy=policy or Policy(),
        budget=budget,
        emit=emit,
    )


async def test_unknown_provider_fails_before_issuing_any_command() -> None:
    """未知 provider 是永久错误，且一个 Command 都不能发出去。"""
    emitted: list[tuple[str, dict[str, Any]]] = []
    executor = LlmExecutor({})

    with pytest.raises(PermanentNodeError) as exc:
        await executor.execute(_node(), _ctx(emitted))

    assert exc.value.code == "LLM-PROVIDER-001"
    assert exc.value.transient is False
    assert emitted == []


async def test_connector_backed_model_without_connector_layer_is_permanent() -> None:
    """声明了 connectionId 但部署未启用连接器层：给出可解释错误，不静默回落本地 provider。"""
    node = LlmNode(
        key="draft",
        type="llm",
        config=LlmConfig(connection_id="conn-1", model="deepseek-chat", prompt_template="hi"),
    )
    ctx = _ctx([])
    ctx.authorized_connector_ids = frozenset({"conn-1"})
    executor = LlmExecutor({"openai-compatible": _Provider()}, connector_llms=None)

    with pytest.raises(PermanentNodeError) as exc:
        await executor.execute(node, ctx)

    assert exc.value.code == "LLM-CONNECTION-001"


async def test_exhausted_budget_never_reaches_the_provider() -> None:
    """grant < 0：预算已耗尽，provider 一次都不能调。"""
    emitted: list[tuple[str, dict[str, Any]]] = []
    provider = _Provider()
    budget = _Budget(-1)
    ctx = _ctx(emitted, policy=Policy(token_budget=10), budget=budget)

    executor = LlmExecutor({"openai-compatible": provider})
    with pytest.raises(BudgetExhaustedError):
        await executor.execute(_node(), ctx)

    assert provider.calls == 0
    assert budget.settled == []
    assert [t for t, _ in emitted] == []


async def test_budget_smaller_than_prompt_settles_back_and_stops() -> None:
    """剩余额度连 prompt 都不够：先回冲预占再报预算耗尽，避免鬼影 pending。"""
    emitted: list[tuple[str, dict[str, Any]]] = []
    provider = _Provider()
    budget = _Budget(0)
    ctx = _ctx(emitted, policy=Policy(token_budget=10), budget=budget)

    executor = LlmExecutor({"openai-compatible": provider})
    with pytest.raises(BudgetExhaustedError):
        await executor.execute(_node(), ctx)

    assert provider.calls == 0
    assert budget.settled == [(0, 0)]


async def test_pii_surviving_second_pass_blocks_before_the_call(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    """二次脱敏后仍检出 PII（不应发生）：永久失败，绝不把原文发给模型。"""
    monkeypatch.setattr(llm_module, "contains_pii", lambda _text: True)
    emitted: list[tuple[str, dict[str, Any]]] = []
    provider = _Provider()

    executor = LlmExecutor({"openai-compatible": provider})
    with pytest.raises(PiiBlockedError) as exc:
        await executor.execute(_node(), _ctx(emitted))

    assert exc.value.code == "PII-BLOCKED-001"
    assert provider.calls == 0


@pytest.mark.parametrize(
    ("transient", "expected"), [(True, TransientNodeError), (False, PermanentNodeError)]
)
async def test_failed_command_settles_grant_and_raises_matching_class(
    transient: bool, expected: type[Exception]
) -> None:
    """provider 返回失败结果：按 transient 分类抛错，并把预占按 0 结算。"""
    failed = CommandResult(
        ok=False, error_code="LLM-RATE_LIMIT-001", transient=transient, token_usage=0
    )
    emitted: list[tuple[str, dict[str, Any]]] = []
    budget = _Budget(500)
    ctx = _ctx(emitted, policy=Policy(token_budget=1000), budget=budget)

    executor = LlmExecutor({"openai-compatible": _Provider(failed)})
    with pytest.raises(expected) as exc:
        await executor.execute(_node(), ctx)

    assert exc.value.code == "LLM-RATE_LIMIT-001"
    assert exc.value.transient is transient
    assert budget.settled == [(500, 0)]
    failed_events = [p for t, p in emitted if t == str(EventType.COMMAND_FAILED)]
    assert failed_events and failed_events[0]["errorCode"] == "LLM-RATE_LIMIT-001"


async def test_completed_side_effect_is_reused_without_calling_the_provider(
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    """崩溃恢复命中已完成的副作用：直接复用缓存结果，绝不重放（会二次计费）。"""
    monkeypatch.setattr(llm_module, "recovery_decision", lambda *_args: "REUSE_RESULT")
    cached = SideEffectRecord(
        status="COMPLETED",
        fingerprint="fp",
        result={"text": "缓存答案", "tokenUsed": 7},
    )
    emitted: list[tuple[str, dict[str, Any]]] = []
    provider = _Provider()
    ctx = _ctx(emitted)
    ctx.idempotency_ledger = _Ledger(cached)  # type: ignore[assignment]

    executor = LlmExecutor({"openai-compatible": provider})
    result = await executor.execute(_node(), ctx)

    assert provider.calls == 0
    assert result.output["text"] == "缓存答案"
    assert result.token_used == 7
    reused = [p for t, p in emitted if t == str(EventType.SIDE_EFFECT_COMPLETED)]
    assert reused and reused[0]["status"] == "REUSED"
    assert str(EventType.COMMAND_ISSUED) not in [t for t, _ in emitted]


async def test_json_output_mode_forces_stream_off_even_for_stream_capable_provider() -> None:
    """JSON 模式必须一次拿全结果做 schema 校验，流式在协议上不成立。"""
    provider = _StreamCapableProvider()
    executor = LlmExecutor({"openai-compatible": provider})

    await executor.execute(
        _node(output_mode="json", output_schema={"type": "object", "properties": {}}), _ctx([])
    )

    assert provider.kwargs["stream"] is False


async def test_aclose_releases_provider_and_connector_pools() -> None:
    """连接池必须能被关掉，否则进程退出前句柄泄漏。"""
    provider = _Provider()
    connectors = _Provider()
    executor = LlmExecutor({"openai-compatible": provider}, connector_llms=connectors)

    await executor.aclose()

    assert provider.closed == 1
    assert connectors.closed == 1
