"""agent 节点：原生 tool calling 多步循环、授权、步数/预算边界与会话记忆。"""

from __future__ import annotations

import asyncio
import datetime
import json
import uuid
from typing import Any

import pytest

from app.commands.base import CommandResult, make_fingerprint, make_operation_id
from app.commands.idempotency import (
    IdempotencyLedger,
    SideEffectConflict,
    idempotency_key_from_op,
)
from app.config import Settings
from app.dsl.models import AgentConfig, AgentNode, AgentToolSpec
from app.dsl.validate import validate_dsl
from app.errors import (
    BudgetExhaustedError,
    PermanentNodeError,
    SideEffectConflictError,
    TransientNodeError,
)
from app.events.types import Event, EventType
from app.memory import InMemoryConversationMemory, RedisConversationMemory
from app.nodes.agent import AgentExecutor, _compiled_validator, _schema_error
from app.nodes.base import NodeContext, Policy
from app.nodes.tool import ConnectorRegistry


class _ScriptedProvider:
    """按脚本逐次返回响应；脚本项为 (content, toolCalls) 或异常。"""

    name = "openai-compatible"

    def __init__(self, script: list[Any]) -> None:
        self.script = list(script)
        self.calls: list[dict[str, Any]] = []
        self.closed = 0

    async def chat_with_tools(self, **kwargs: Any) -> CommandResult:
        self.calls.append(kwargs)
        nxt = self.script.pop(0) if len(self.script) > 1 else self.script[0]
        if isinstance(nxt, BaseException):
            raise nxt
        content, calls = nxt
        return CommandResult(
            ok=True,
            data={
                "content": content,
                "toolCalls": calls,
                "finishReason": "stop" if not calls else "tool_calls",
            },
            token_usage=10,
            latency_ms=2,
            extra={"model": kwargs["model"]},
        )

    async def aclose(self) -> None:
        self.closed += 1


def _tool_call(name: str, args: Any, call_id: str = "call_1") -> dict[str, Any]:
    return {
        "id": call_id,
        "type": "function",
        "name": name,
        "arguments": args if isinstance(args, str) else json.dumps(args),
    }


class _FakeConnector:
    def __init__(self, connector_id: str, result: CommandResult | None = None) -> None:
        self.connector_id = connector_id
        self.invocations: list[dict[str, Any]] = []
        self._result = result

    async def invoke(self, **kwargs: Any) -> CommandResult:
        self.invocations.append(kwargs)
        if self._result is not None:
            return self._result
        return CommandResult(ok=True, data={"echo": kwargs["params"]}, latency_ms=3)


def _make_node(**overrides: Any) -> AgentNode:
    base: dict[str, Any] = {
        "provider": "openai-compatible",
        "model": "qwen-plus",
        "system_prompt": "you are helpful",
        "user_prompt_template": "{{ vars.question }}",
        "tools": [
            AgentToolSpec(
                name="get_weather",
                description="查询城市天气",
                connector_id="conn-weather",
                operation="weather.query",
                parameters_schema={
                    "type": "object",
                    "properties": {"city": {"type": "string"}},
                    "required": ["city"],
                },
            )
        ],
        "memory_key": "{{ vars.sessionId }}",
        "memory_window": 4,
    }
    base.update(overrides)
    return AgentNode(key="researcher", type="agent", config=AgentConfig(**base))


def _ctx(
    emitted: list[tuple[str, dict[str, Any]]],
    *,
    variables: dict[str, Any] | None = None,
    authorized: frozenset[str] = frozenset({"conn-weather"}),
    policy: Policy | None = None,
    budget: Any = None,
    ledger: Any = None,
    space_id: str = "space-test",
    execution_id: uuid.UUID | None = None,
    attempt: int = 0,
    node_key: str = "researcher",
) -> NodeContext:
    async def emit(event_type: Any, payload: dict[str, Any], *, node_key: str | None = None):
        emitted.append((str(event_type), payload))
        return None

    return NodeContext(
        execution_id=execution_id or uuid.uuid4(),
        node_key=node_key,
        attempt=attempt,
        seed="seed",
        trace_id="trace",
        variables=variables
        if variables is not None
        else {"question": "北京天气", "sessionId": "s-1"},
        variables_spec={},
        outputs={},
        node_statuses={},
        policy=policy or Policy(),
        budget=budget,
        emit=emit,
        authorized_connector_ids=authorized,
        idempotency_ledger=ledger,
        space_id=space_id,
    )


def _executor(
    provider: Any, connector: _FakeConnector | None = None, memory: Any = None
) -> AgentExecutor:
    conn = connector or _FakeConnector("conn-weather")
    registry = ConnectorRegistry(lambda _cid: conn)
    return AgentExecutor({"openai-compatible": provider}, None, registry, memory=memory)


def _events(emitted: list[tuple[str, dict[str, Any]]], name: str) -> list[dict[str, Any]]:
    return [payload for event, payload in emitted if name in event]


@pytest.mark.asyncio
async def test_agent_runs_native_tool_loop_until_final_answer() -> None:
    emitted: list[tuple[str, dict[str, Any]]] = []
    provider = _ScriptedProvider(
        [
            ("", [_tool_call("get_weather", {"city": "北京"})]),
            ("北京今天晴，22 度。", []),
        ]
    )
    connector = _FakeConnector("conn-weather")
    memory = InMemoryConversationMemory()
    executor = _executor(provider, connector, memory)
    result = await executor.execute(_make_node(), _ctx(emitted))

    assert result.output["text"] == "北京今天晴，22 度。"
    assert result.output["steps"] == 2
    assert result.output["toolCalls"][0]["name"] == "get_weather"
    assert result.output["toolCalls"][0]["ok"] is True
    assert result.token_used == 20
    assert len(connector.invocations) == 1
    assert connector.invocations[0]["operation"] == "weather.query"
    assert connector.invocations[0]["params"] == {"city": "北京"}

    # 第二轮请求必须带 assistant(tool_calls) 与 tool 结果回灌
    second_messages = provider.calls[1]["messages"]
    assert any(m["role"] == "tool" and "北京" in m["content"] for m in second_messages)
    assert any(m["role"] == "assistant" and m.get("tool_calls") for m in second_messages)
    # 工具 schema 随请求下发，但 connectorId 绝不暴露给模型
    tools_sent = provider.calls[0]["tools"]
    assert tools_sent[0]["function"]["name"] == "get_weather"
    assert "conn-weather" not in json.dumps(tools_sent)

    # 审计事件：每个模型步骤一条 LLM 命令，每个工具调用一条 TOOL 命令 + 副作用意图/完成
    issued = _events(emitted, "CommandIssued")
    assert len([p for p in issued if p.get("kind") == "LLM"]) == 2
    assert len([p for p in issued if p.get("kind") == "TOOL"]) == 1
    assert len(_events(emitted, "SideEffectIntended")) == 1
    assert len(_events(emitted, "SideEffectCompleted")) == 1
    # 会话记忆写入 user/assistant 两条
    history = await memory.load("space-test:s-1", max_messages=10)
    assert history == [
        {"role": "user", "content": "北京天气"},
        {"role": "assistant", "content": "北京今天晴，22 度。"},
    ]


@pytest.mark.asyncio
async def test_agent_memory_feeds_previous_turns_into_next_execution() -> None:
    memory = InMemoryConversationMemory()
    await memory.append(
        "space-test:s-1",
        [
            {"role": "user", "content": "上一轮问题"},
            {"role": "assistant", "content": "上一轮回答"},
        ],
        max_messages=8,
    )
    provider = _ScriptedProvider([("本轮回答", [])])
    executor = _executor(provider, memory=memory)

    await executor.execute(_make_node(), _ctx([]))

    messages = provider.calls[0]["messages"]
    assert [m["role"] for m in messages] == ["system", "user", "assistant", "user"]
    from app.governance.untrusted import wrap_untrusted

    assert messages[1]["content"] == wrap_untrusted("上一轮问题", source="memory:user")
    assert messages[2]["content"] == wrap_untrusted("上一轮回答", source="memory:assistant")
    assert messages[3]["content"] == wrap_untrusted("北京天气", source="var:question")


@pytest.mark.asyncio
async def test_agent_unknown_tool_and_bad_args_are_fed_back_to_model() -> None:
    provider = _ScriptedProvider(
        [
            (
                "",
                [
                    _tool_call("nonexistent", {"x": 1}, "c1"),
                    _tool_call("get_weather", "{not-json", "c2"),
                ],
            ),
            ("抱歉，我换一种方式回答。", []),
        ]
    )
    connector = _FakeConnector("conn-weather")
    emitted: list[tuple[str, dict[str, Any]]] = []
    executor = _executor(provider, connector)

    result = await executor.execute(_make_node(), _ctx(emitted))

    assert result.output["text"] == "抱歉，我换一种方式回答。"
    assert connector.invocations == []
    codes = [c["errorCode"] for c in result.output["toolCalls"]]
    assert codes == ["AGENT-UNKNOWN-TOOL-001", "AGENT-BAD-ARGS-001"]
    tool_msgs = [m for m in provider.calls[1]["messages"] if m["role"] == "tool"]
    assert len(tool_msgs) == 2
    assert "unknown tool" in tool_msgs[0]["content"]
    assert "not valid JSON" in tool_msgs[1]["content"]


@pytest.mark.asyncio
async def test_agent_tool_not_authorized_is_permanent_failure_not_model_feedback() -> None:
    provider = _ScriptedProvider([("", [_tool_call("get_weather", {"city": "北京"})])])
    connector = _FakeConnector("conn-weather")
    executor = _executor(provider, connector)

    with pytest.raises(PermanentNodeError) as info:
        await executor.execute(_make_node(), _ctx([], authorized=frozenset()))

    assert info.value.code == "CONN-FORBIDDEN-001"
    assert connector.invocations == []


@pytest.mark.asyncio
async def test_agent_max_steps_is_enforced() -> None:
    provider = _ScriptedProvider([("", [_tool_call("get_weather", {"city": "北京"})])])
    executor = _executor(provider)

    with pytest.raises(PermanentNodeError) as info:
        await executor.execute(_make_node(max_steps=3, memory_key=None), _ctx([]))

    assert info.value.code == "AGENT-MAX_STEPS-001"
    assert len(provider.calls) == 3


@pytest.mark.asyncio
async def test_agent_budget_exhausted_blocks_model_call() -> None:
    class _Budget:
        def __init__(self) -> None:
            self.reserved = 0
            self.settled: list[tuple[int, int]] = []

        async def reserve(self, _exec: Any, _budget: int, requested: int) -> int:
            self.reserved += 1
            return -1

        async def settle(self, _exec: Any, grant: int, actual: int) -> None:
            self.settled.append((grant, actual))

    provider = _ScriptedProvider([("never", [])])
    executor = _executor(provider)
    budget = _Budget()
    with pytest.raises(BudgetExhaustedError):
        await executor.execute(
            _make_node(), _ctx([], policy=Policy(token_budget=10), budget=budget)
        )
    assert provider.calls == []
    assert budget.reserved == 1


@pytest.mark.asyncio
async def test_agent_tool_error_is_returned_to_model_without_aborting() -> None:
    provider = _ScriptedProvider(
        [
            ("", [_tool_call("get_weather", {"city": "北京"})]),
            ("工具暂时不可用，已告知用户。", []),
        ]
    )
    failing = _FakeConnector(
        "conn-weather",
        result=CommandResult(ok=False, error_code="CONN-TIMEOUT", transient=True, latency_ms=5),
    )
    executor = _executor(provider, failing)
    emitted: list[tuple[str, dict[str, Any]]] = []

    result = await executor.execute(_make_node(memory_key=None), _ctx(emitted))

    assert result.output["text"] == "工具暂时不可用，已告知用户。"
    assert result.output["toolCalls"][0]["ok"] is False
    assert result.output["toolCalls"][0]["errorCode"] == "CONN-TIMEOUT"
    tool_msg = next(m for m in provider.calls[1]["messages"] if m["role"] == "tool")
    assert "CONN-TIMEOUT" in tool_msg["content"]
    assert len(_events(emitted, "SideEffectUnknown")) == 1


@pytest.mark.asyncio
async def test_agent_provider_without_native_tool_calling_fails_explicitly() -> None:
    class _LegacyProvider:
        name = "openai-compatible"

        async def complete(self, **kwargs: Any) -> CommandResult:  # pragma: no cover - 不应被调用
            raise AssertionError("complete must not be called for agent nodes")

    executor = _executor(_LegacyProvider())
    with pytest.raises(PermanentNodeError) as info:
        await executor.execute(_make_node(), _ctx([]))
    assert info.value.code == "AGENT-TOOLCALL-UNSUPPORTED-001"


@pytest.mark.asyncio
async def test_agent_transient_provider_error_settles_budget_and_propagates() -> None:
    class _Budget:
        def __init__(self) -> None:
            self.settled: list[tuple[int, int]] = []

        async def reserve(self, _exec: Any, _budget: int, requested: int) -> int:
            return requested

        async def settle(self, _exec: Any, grant: int, actual: int) -> None:
            self.settled.append((grant, actual))

    provider = _ScriptedProvider([TransientNodeError("LLM-TIMEOUT-001", "timeout")])
    executor = _executor(provider)
    budget = _Budget()
    with pytest.raises(TransientNodeError):
        await executor.execute(
            _make_node(), _ctx([], policy=Policy(token_budget=1000), budget=budget)
        )
    assert budget.settled and budget.settled[0][1] == 0


def test_agent_dsl_validation_accepts_agent_node() -> None:
    dsl = {
        "dslVersion": "1.0",
        "variables": {"question": {"type": "string", "required": True}},
        "nodes": [
            {"key": "start", "type": "start", "config": {}},
            {
                "key": "researcher",
                "type": "agent",
                "config": {
                    "model": "qwen-plus",
                    "userPromptTemplate": "{{ vars.question }}",
                    "tools": [
                        {
                            "name": "get_weather",
                            "description": "查询天气",
                            "connectorId": "conn-weather",
                            "operation": "weather.query",
                            "parametersSchema": {"type": "object", "properties": {}},
                        }
                    ],
                },
            },
            {
                "key": "end",
                "type": "end",
                "config": {"resultMapping": {"answer": "{{ nodes.researcher.output.text }}"}},
            },
        ],
        "edges": [
            {"from": "start", "to": "researcher"},
            {"from": "researcher", "to": "end"},
        ],
    }
    result = validate_dsl(dsl, Settings())
    assert result.ok, result.errors


def test_agent_dsl_rejects_duplicate_tool_names() -> None:
    with pytest.raises(ValueError, match="duplicate agent tool name"):
        AgentConfig(
            model="m",
            userPromptTemplate="hi",
            tools=[
                AgentToolSpec(name="t", description="a", connector_id="c", operation="o"),
                AgentToolSpec(name="t", description="b", connector_id="c", operation="o"),
            ],
        )


@pytest.mark.asyncio
async def test_redis_conversation_memory_window_and_key_hashing() -> None:
    import fakeredis.aioredis

    redis = fakeredis.aioredis.FakeRedis(decode_responses=True)
    memory = RedisConversationMemory(redis)
    for i in range(4):
        await memory.append(
            "user-123",
            [
                {"role": "user", "content": f"q{i}"},
                {"role": "assistant", "content": f"a{i}"},
            ],
            max_messages=4,
        )
    loaded = await memory.load("user-123", max_messages=4)
    assert [m["content"] for m in loaded] == ["q2", "a2", "q3", "a3"]
    # 原始会话键不得出现在 Redis 键名中
    keys = await redis.keys("*")
    assert keys and all("user-123" not in k for k in keys)
    # 非 user/assistant 内容不落库
    await memory.append("user-123", [{"role": "tool", "content": "secret"}], max_messages=4)
    assert all(
        m["role"] in ("user", "assistant") for m in await memory.load("user-123", max_messages=10)
    )


@pytest.mark.asyncio
async def test_agent_rejects_tool_arguments_violating_parameters_schema() -> None:
    provider = _ScriptedProvider(
        [
            ("", [_tool_call("get_weather", {"city": 123})]),
            ("参数不对，我改用别的方式回答。", []),
        ]
    )
    connector = _FakeConnector("conn-weather")
    emitted: list[tuple[str, dict[str, Any]]] = []
    executor = _executor(provider, connector)

    result = await executor.execute(_make_node(memory_key=None), _ctx(emitted))

    assert connector.invocations == []
    assert result.output["toolCalls"][0]["errorCode"] == "AGENT-BAD-ARGS-001"
    tool_msg = next(m for m in provider.calls[1]["messages"] if m["role"] == "tool")
    assert "parametersSchema" in tool_msg["content"]


@pytest.mark.asyncio
async def test_agent_same_tool_called_twice_gets_distinct_operation_ids() -> None:
    provider = _ScriptedProvider(
        [
            (
                "",
                [
                    _tool_call("get_weather", {"city": "北京"}, "c1"),
                    _tool_call("get_weather", {"city": "上海"}, "c2"),
                ],
            ),
            ("北京晴，上海多云。", []),
        ]
    )
    connector = _FakeConnector("conn-weather")
    emitted: list[tuple[str, dict[str, Any]]] = []
    executor = _executor(provider, connector)

    await executor.execute(_make_node(memory_key=None), _ctx(emitted))

    intended = _events(emitted, "SideEffectIntended")
    assert len(intended) == 2
    assert intended[0]["operationId"] != intended[1]["operationId"]
    assert len(_events(emitted, "SideEffectCompleted")) == 2
    assert [call["params"] for call in connector.invocations] == [
        {"city": "北京"},
        {"city": "上海"},
    ]


@pytest.mark.asyncio
async def test_agent_same_args_at_different_indexes_have_distinct_stable_keys() -> None:
    provider = _ScriptedProvider(
        [
            (
                "",
                [
                    _tool_call("get_weather", {"city": "北京"}, "c1"),
                    _tool_call("get_weather", {"city": "北京"}, "c2"),
                ],
            ),
            ("两次独立查询", []),
        ]
    )
    connector = _FakeConnector("conn-weather")
    emitted: list[tuple[str, dict[str, Any]]] = []
    await _executor(provider, connector).execute(_make_node(memory_key=None), _ctx(emitted))

    intended = _events(emitted, "SideEffectIntended")
    assert len(intended) == 2
    assert intended[0]["operationId"] != intended[1]["operationId"]
    assert intended[0]["idempotencyKey"] != intended[1]["idempotencyKey"]
    assert intended[0]["fingerprint"] == intended[1]["fingerprint"]
    assert len(connector.invocations) == 2


@pytest.mark.asyncio
async def test_agent_memory_is_isolated_per_space() -> None:
    memory = InMemoryConversationMemory()
    provider = _ScriptedProvider([("回答 A", []), ("回答 B", [])])
    executor = _executor(provider, memory=memory)

    await executor.execute(_make_node(), _ctx([], space_id="space-a"))
    await executor.execute(_make_node(), _ctx([], space_id="space-b"))

    # 第二个空间的首轮请求不得带上 space-a 的历史（只应有 system + 本轮 user）。
    second_messages = provider.calls[1]["messages"]
    assert [m["role"] for m in second_messages] == ["system", "user"]
    assert await memory.load("space-a:s-1", max_messages=10)


@pytest.mark.asyncio
async def test_agent_memory_is_disabled_when_space_id_is_missing() -> None:
    memory = InMemoryConversationMemory()
    provider = _ScriptedProvider([("无租户回答", [])])
    executor = _executor(provider, memory=memory)

    await executor.execute(_make_node(), _ctx([], space_id=""))

    assert provider.calls[0]["messages"][0]["role"] == "system"
    assert [m["role"] for m in provider.calls[0]["messages"][1:]] == ["user"]
    assert await memory.load("s-1", max_messages=10) == []


class _BarrierConnector(_FakeConnector):
    """在全部并发调用都进入后才放行，用来证明同一步工具调用确实并行。"""

    def __init__(self, expected: int) -> None:
        super().__init__("conn-weather")
        self._expected = expected
        self._entered = 0
        self._ready = asyncio.Event()
        self.active = 0
        self.max_active = 0

    async def invoke(self, **kwargs: Any) -> CommandResult:
        self.invocations.append(kwargs)
        self.active += 1
        self.max_active = max(self.max_active, self.active)
        self._entered += 1
        if self._entered >= self._expected:
            self._ready.set()
        try:
            await asyncio.wait_for(self._ready.wait(), timeout=1.0)
            return CommandResult(ok=True, data={"echo": kwargs["params"]}, latency_ms=1)
        finally:
            self.active -= 1


@pytest.mark.asyncio
async def test_agent_runs_multiple_tool_calls_in_one_step_concurrently() -> None:
    connector = _BarrierConnector(expected=2)
    provider = _ScriptedProvider(
        [
            (
                "",
                [
                    _tool_call("get_weather", {"city": "北京"}, "c1"),
                    _tool_call("get_weather", {"city": "上海"}, "c2"),
                ],
            ),
            ("都查到了", []),
        ]
    )
    executor = _executor(provider, connector)
    emitted: list[tuple[str, dict[str, Any]]] = []

    result = await asyncio.wait_for(
        executor.execute(_make_node(memory_key=None), _ctx(emitted)), timeout=5.0
    )

    assert connector.max_active == 2
    assert [call["toolCallId"] for call in result.output["toolCalls"]] == ["c1", "c2"]
    assert [call["params"]["city"] for call in connector.invocations] == ["北京", "上海"]
    tool_messages = [m for m in provider.calls[1]["messages"] if m["role"] == "tool"]
    assert [m["tool_call_id"] for m in tool_messages] == ["c1", "c2"]
    assert "北京" in tool_messages[0]["content"]
    assert "上海" in tool_messages[1]["content"]


def test_compiled_validator_ignores_invalid_and_non_object_schemas() -> None:
    assert _compiled_validator("{not-json") is None
    assert _compiled_validator("[]") is None
    assert _compiled_validator(json.dumps({"type": "string"})) is None
    assert _compiled_validator(json.dumps({"type": "object", "properties": 1})) is None
    validator = _compiled_validator(
        json.dumps({"type": "object", "properties": {"a": {"type": "string"}}})
    )
    assert validator is not None
    assert validator.is_valid({"a": "ok"})


def test_schema_error_handles_empty_uncompilable_and_unserialisable_schemas() -> None:
    assert _schema_error(None, {}) is None
    assert _schema_error({}, {}) is None
    # 非法 schema 默认 fail-closed；仅迁移开关显式打开时才保留旧 fail-open 行为。
    assert _schema_error({"type": "string"}, {}) == "invalid parametersSchema"
    assert _schema_error({1: "a", "b": 2, "type": "object"}, {}) == "invalid parametersSchema"
    assert _schema_error({"type": "string"}, {}, fail_open=True) is None
    assert _schema_error({1: "a", "b": 2}, {}, fail_open=True) is None
    assert _schema_error({"type": "object", "required": ["city"]}, {"city": "上海"}) is None
    assert (
        _schema_error({"type": "object", "required": ["city"]}, {})
        == "tool arguments do not match parametersSchema at $"
    )


def test_provider_selection_connector_checks_and_unknown_provider() -> None:
    cfg = _make_node(connection_id="conn-llm").config

    with pytest.raises(PermanentNodeError) as unauthorized:
        AgentExecutor({})._provider_for(cfg, frozenset())
    assert unauthorized.value.code == "CONN-FORBIDDEN-001"

    with pytest.raises(PermanentNodeError) as disabled:
        AgentExecutor({}, None)._provider_for(cfg, frozenset({"conn-llm"}))
    assert disabled.value.code == "LLM-CONNECTION-001"

    class _ToolCallingProvider:
        async def chat_with_tools(self, **kwargs: Any) -> CommandResult:  # pragma: no cover
            raise AssertionError("not called during provider selection")

    chosen = _ToolCallingProvider()

    class _ConnectorPool:
        def for_connection(self, connection_id: str) -> Any:
            assert connection_id == "conn-llm"
            return chosen

    executor = AgentExecutor({}, _ConnectorPool())
    assert executor._provider_for(cfg, frozenset({"conn-llm"})) is chosen

    with pytest.raises(PermanentNodeError) as unknown:
        AgentExecutor({})._provider_for(_make_node().config, frozenset({"conn-weather"}))
    assert unknown.value.code == "LLM-PROVIDER-001"


@pytest.mark.asyncio
async def test_executor_aclose_closes_providers_with_and_without_closer() -> None:
    class _Bare:
        name = "openai-compatible"

    class _Pool:
        def __init__(self) -> None:
            self.closed = 0

        async def aclose(self) -> None:
            self.closed += 1

    provider = _ScriptedProvider([("ok", [])])
    pool = _Pool()
    executor = AgentExecutor({"openai-compatible": provider, "bare": _Bare()}, pool)
    await executor.aclose()
    assert provider.closed == 1
    assert pool.closed == 1

    await AgentExecutor({"openai-compatible": provider}, None).aclose()
    assert provider.closed == 2


# ---- 重试同 step 换参数不再被泛化成 NODE-INTERNAL-001 ----


def _side_effect_event(
    execution_id: uuid.UUID, event_type: EventType, payload: dict[str, Any]
) -> Event:
    return Event(
        seq=1,
        execution_id=execution_id,
        event_type=event_type,
        node_key="researcher",
        payload=payload,
        aggregate_version=1,
        created_at=datetime.datetime.now(datetime.UTC),
    )


def _ledger_with_prior_call(
    execution_id: uuid.UUID,
    slot_operation_id: str,
    old_args: dict[str, Any],
    *,
    completed: bool,
) -> IdempotencyLedger:
    old_fp = make_fingerprint("conn-weather", "weather.query", old_args)
    stable = idempotency_key_from_op(slot_operation_id, old_fp)
    meta = {"operationId": slot_operation_id, "fingerprint": old_fp, "idempotencyKey": stable}
    events = [
        _side_effect_event(execution_id, EventType.SIDE_EFFECT_INTENDED, {**meta, "attempt": 1})
    ]
    if completed:
        events.append(
            _side_effect_event(
                execution_id,
                EventType.SIDE_EFFECT_COMPLETED,
                {**meta, "result": {"echo": old_args}, "status": "COMPLETED"},
            )
        )
    return IdempotencyLedger.from_events(execution_id, events)


@pytest.mark.asyncio
async def test_agent_retry_with_changed_args_uses_new_operation_not_internal_error() -> None:
    """第一次 attempt 工具 A 已完成，第二次同槽位模型改口 B（KEY_BASED）：走新操作。"""
    eid = uuid.uuid4()
    old_args = {"city": "北京"}
    slot_op = make_operation_id(eid, "researcher:agent:get_weather:s1:t0")
    ledger = _ledger_with_prior_call(eid, slot_op, old_args, completed=True)

    provider = _ScriptedProvider(
        [
            ("", [_tool_call("get_weather", {"city": "上海"}, "c1")]),
            ("上海多云。", []),
        ]
    )
    connector = _FakeConnector("conn-weather")
    emitted: list[tuple[str, dict[str, Any]]] = []
    result = await _executor(provider, connector).execute(
        _make_node(memory_key=None),
        _ctx(emitted, execution_id=eid, attempt=2, ledger=ledger),
    )

    assert result.output["text"] == "上海多云。"
    assert [call["params"] for call in connector.invocations] == [{"city": "上海"}]
    intended = _events(emitted, "SideEffectIntended")
    assert len(intended) == 1
    assert intended[0]["operationId"] != slot_op
    assert intended[0]["operationId"].startswith(f"{slot_op}:fp:")
    assert len(_events(emitted, "SideEffectCompleted")) == 1


@pytest.mark.asyncio
async def test_agent_retry_changed_args_non_idempotent_unresolved_conflicts() -> None:
    """NONE 能力工具旧意图未落定 + 同槽位换参数 → 独立冲突错误码，且不调用连接器。"""
    eid = uuid.uuid4()
    old_args = {"city": "北京"}
    slot_op = make_operation_id(eid, "researcher:agent:get_weather:s1:t0")
    ledger = _ledger_with_prior_call(eid, slot_op, old_args, completed=False)

    provider = _ScriptedProvider(
        [
            ("", [_tool_call("get_weather", {"city": "上海"}, "c1")]),
            ("不应该走到这里", []),
        ]
    )
    connector = _FakeConnector("conn-weather")
    emitted: list[tuple[str, dict[str, Any]]] = []
    node = _make_node(
        memory_key=None,
        tools=[
            AgentToolSpec(
                name="get_weather",
                description="查询城市天气",
                connector_id="conn-weather",
                operation="weather.query",
                parameters_schema={
                    "type": "object",
                    "properties": {"city": {"type": "string"}},
                    "required": ["city"],
                },
                idempotency="NONE",
            )
        ],
    )
    with pytest.raises(SideEffectConflict) as excinfo:
        await _executor(provider, connector).execute(
            node, _ctx(emitted, execution_id=eid, attempt=2, ledger=ledger)
        )

    assert isinstance(excinfo.value, SideEffectConflictError)
    assert excinfo.value.code == "SIDE-EFFECT-CONFLICT-001"
    assert connector.invocations == []
    assert _events(emitted, "SideEffectIntended") == []
