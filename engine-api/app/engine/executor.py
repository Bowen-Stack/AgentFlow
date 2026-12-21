"""单节点执行：调度事件 + 重试 + 超时 + checkpoint 触发。

错误分类：瞬时（超时/限流/5xx）指数退避 ≤ maxAttempts；永久（DSL/参数/权限/PII/
表达式）不重试。tool/mcp 节点按 idempotency 枚举判定：NONE / QUERYABLE 不自动重试。
"""

from __future__ import annotations

import asyncio
import copy
import logging
import time
import uuid
from typing import Any

from ..commands.base import (
    digest_of,
)
from ..commands.idempotency import (
    IdempotencyLedger,
)
from ..dsl.compile import Dag
from ..dsl.models import AnyNode, WorkflowDsl
from ..errors import (
    DeadlineExceededError,
    EngineError,
    GateSuspendedSignal,
    LeaseLostError,
    PermanentNodeError,
    TransientNodeError,
)
from ..events.log import EventLog
from ..events.store import EventStore
from ..events.types import EventType
from ..governance.redact import redact_text, safe_exception_summary
from ..nodes.base import (
    NodeContext,
    NodeResult,
    Policy,
    charge_budget_quietly,
    reconcile_budget,
)
from ..nodes.registry import NodeExecutor
from ..nodes.subgraph import SubgraphRunner
from ..observability.tracing import node_span
from .replay import hydrate_events
from .state import ExecutionState, deadline_at_monotonic

logger = logging.getLogger(__name__)

RETRYABLE_NODE_TYPES = frozenset(
    {"llm", "retrieval", "tool", "mcp", "agent", "loop", "parallel", "subworkflow"}
)
_SIDE_EFFECT_EVENTS = frozenset(
    {
        EventType.SIDE_EFFECT_INTENDED,
        EventType.SIDE_EFFECT_IN_PROGRESS,
        EventType.SIDE_EFFECT_COMPLETED,
        EventType.SIDE_EFFECT_UNKNOWN,
    }
)


def checkpoint_payload(state: ExecutionState) -> dict[str, Any]:
    return {
        "completedNodes": sorted(k for k, n in state.nodes.items() if n.status == "SUCCEEDED"),
        # 必须深拷贝：事件落库后 state.apply 会用同一份快照复原变量，
        # 若 payload 直接引用 state.variables，apply 的 clear() 会把快照清空，
        # 变量在写完 checkpoint 的瞬间整体丢失（下游节点看到空 vars）。
        "variablesSnapshot": copy.deepcopy(state.variables),  # 入网前已脱敏
        "tokenUsed": state.token_used,
        "stepsUsed": state.steps_used,
        "version": state.version,
    }


class NodeRunner:
    def __init__(
        self,
        event_log: EventLog,
        store: EventStore,
        executors: dict[str, NodeExecutor],
        checkpoint_interval: int,
    ) -> None:
        self._event_log = event_log
        self._store = store
        self._executors = executors
        self._checkpoint_interval = checkpoint_interval

    async def run(
        self,
        *,
        node: AnyNode,
        dag: Dag,
        state: ExecutionState,
        dsl: WorkflowDsl,
        execution_id: uuid.UUID,
        seed: str,
        trace_id: str,
        policy: Policy,
        budget: Any,
        authorized_connector_ids: frozenset[str],
        space_id: str = "",
        variables_override: dict[str, Any] | None = None,
        outputs_override: dict[str, dict[str, Any]] | None = None,
        deadline_at: float | None = None,
        subgraph_depth: int = 0,
        subgraph_call_stack: tuple[str, ...] = (),
    ) -> None:
        """成功返回；最终失败抛 EngineError 交给调度器。

        variables_override 供子图并发迭代使用：各迭代拿独立变量副本，
        避免共享 state.variables 造成竞态（loop 并发度）。
        outputs_override 供子图节点以原始 key 引用兄弟节点输出（命名空间映射）。
        deadline_at 是执行总截止时间的 monotonic 时间点；节点超时与重试退避
        都不得越过它（为 None 时按 state/policy 计算）。
        """
        if deadline_at is None:
            deadline_at = deadline_at_monotonic(state, policy)
        retry = node.retry or dsl.defaults.retry
        retryable = node.type in RETRYABLE_NODE_TYPES
        if node.type in ("tool", "mcp"):
            capability = getattr(node.config, "idempotency", "KEY_BASED")
            # NONE（非幂等不可查）与 QUERYABLE（尚无先查询协议）在结果未知时
            # 不得自动重放，因此只允许可安全重放的能力自动重试。
            if capability not in ("IDEMPOTENT", "KEY_BASED"):
                retryable = False
        max_attempts = retry.max_attempts if retryable else 1
        timeout_ms = node.timeout_ms or dsl.defaults.timeout_ms
        # 崩溃恢复重放时从事件折叠恢复 attempt 计数：上一个 attempt 已开始但未
        # 到终态，重放从 attempt+1 继续，保证 (node, attempt) 生命周期不重号。
        # 首次执行时无折叠记录（attempt=0），从 1 开始。恢复尝试若已越过
        # max_attempts，允许恰好一次额外尝试以保证收敛（attempt 仍唯一，
        # 失败时 retry_left 为 False 直接落终态），并对越界记告警。
        previous = state.nodes.get(node.key)
        resumed = previous is not None and previous.attempt > 0
        start_attempt = previous.attempt + 1 if resumed else 1

        # 崩溃恢复时从事件流折叠幂等账本（事件是唯一真相）。
        # 首次执行无需读取（账本为空），恢复时据此决定是否复用结果/硬停。
        if resumed:
            # 溢出事件（如大结果 SideEffectCompleted）先回填再折叠账本，
            # 否则恢复时会把已完成的大结果当成未完成意图而重复执行。
            history = await hydrate_events(
                self._store, execution_id, await self._store.read_all(execution_id)
            )
            ledger = IdempotencyLedger.from_events(execution_id, history)
        else:
            ledger = IdempotencyLedger()
        if start_attempt > max_attempts:
            logger.warning(
                "node %s execution=%s resumed past retry budget (attempt=%s > %s); "
                "allowing one recovery try",
                node.key,
                execution_id,
                start_attempt,
                max_attempts,
            )
        last_attempt = max(max_attempts, start_attempt)

        async def emit(
            event_type: str,
            payload: dict[str, Any],
            *,
            node_key: str | None = None,
            charge_tokens: int = 0,
        ):
            if state.lease_lost:
                raise LeaseLostError(str(execution_id))
            ev = await self._event_log.append(
                execution_id,
                event_type,
                payload,
                node_key=node_key or node.key,
                fencing_token=state.fencing_token,
                apply=state.apply,
            )
            try:
                et = event_type if isinstance(event_type, EventType) else EventType(event_type)
            except ValueError:
                et = None
            if et in _SIDE_EFFECT_EVENTS:
                ledger.apply_payload(et, payload)
            if charge_tokens > 0:
                # 未预占的实际用量（如 MCP sampling）在状态已计入 tokenUsed 之后、
                # checkpoint 对账之前补记，避免 checkpoint 用事件汇总额把补记抹掉或重复。
                await charge_budget_quietly(
                    budget,
                    execution_id,
                    charge_tokens,
                    node_key=node.key,
                    generation=state.fencing_token,
                    limit=policy.token_budget if policy is not None else None,
                )
            if state.events_since_checkpoint >= self._checkpoint_interval:
                await self._event_log.append(
                    execution_id,
                    EventType.CHECKPOINT_CREATED,
                    checkpoint_payload(state),
                    fencing_token=state.fencing_token,
                    apply=state.apply,
                )
                # checkpoint 顺带对账 Redis 预占，避免长执行累计泄漏；
                # 对账失败不能覆盖节点失败/取消等真实原因。
                try:
                    await reconcile_budget(
                        budget, execution_id, state.token_used, generation=state.fencing_token
                    )
                except Exception as exc:
                    logger.warning(
                        "budget reconcile failed execution=%s node=%s error=%s",
                        execution_id,
                        node.key,
                        safe_exception_summary(exc),
                    )
            return ev

        if deadline_at is not None and time.monotonic() >= deadline_at:
            raise DeadlineExceededError()
        await emit(
            EventType.NODE_SCHEDULED,
            {
                "nodeType": node.type,
                "attempt": start_attempt,
                "dependsOn": dag.dependencies_of(node.key),
            },
        )

        with node_span(
            f"{node.type} {node.key}",
            {
                "execution_id": str(execution_id),
                "node_key": node.key,
                "node_type": node.type,
                # 只取配置的模型名；渲染后的 prompt 与输出文本一律不进 span
                **({"model": node.config.model} if node.type == "llm" else {}),
            },
        ) as span:
            for attempt in range(start_attempt, last_attempt + 1):
                if deadline_at is not None:
                    remaining_s = deadline_at - time.monotonic()
                    if remaining_s <= 0:
                        raise DeadlineExceededError()
                else:
                    remaining_s = None
                effective_timeout_s = timeout_ms / 1000
                deadline_limited = False
                if remaining_s is not None and remaining_s < effective_timeout_s:
                    effective_timeout_s = remaining_s
                    deadline_limited = True
                ctx = NodeContext(
                    execution_id=execution_id,
                    node_key=node.key,
                    attempt=attempt,
                    seed=seed,
                    trace_id=trace_id,
                    variables=variables_override
                    if variables_override is not None
                    else state.variables,
                    variables_spec=dsl.variables,
                    outputs=outputs_override
                    if outputs_override is not None
                    else state.completed_outputs(),
                    node_statuses=state.node_statuses(),
                    policy=policy,
                    budget=budget,
                    emit=emit,
                    authorized_connector_ids=authorized_connector_ids,
                    space_id=space_id,
                    idempotency_ledger=ledger,
                    resumed=resumed,
                    fencing_token=state.fencing_token,
                )
                ctx.subgraph = SubgraphRunner(
                    self,
                    state,
                    ctx,
                    dsl,
                    depth=subgraph_depth,
                    call_stack=subgraph_call_stack,
                )
                await emit(EventType.NODE_STARTED, {"attempt": attempt})
                started = time.monotonic()
                result: NodeResult | None = None
                error: EngineError | None = None
                try:
                    async with asyncio.timeout(effective_timeout_s):
                        result = await self._executors[node.type].execute(node, ctx)
                except asyncio.CancelledError:
                    raise
                except DeadlineExceededError:
                    raise
                except GateSuspendedSignal as signal:
                    # human_gate：挂起事件先落库，再原样上抛给调度器。
                    # 不进入 NodeFailed/重试分支 —— 挂起不是失败。
                    span.set_attribute("outcome", "SUSPENDED")
                    span.set_attribute("attempts", attempt)
                    await emit(
                        EventType.NODE_SUSPENDED,
                        {"reason": "HUMAN_GATE", "attempt": attempt},
                    )
                    await emit(EventType.GATE_SUSPENDED, signal.payload)
                    # 强制落 checkpoint：变量只活在内存与快照里，不落快照就等于
                    # 裁决续跑时丢掉 upstream transform 的结果（会静默用回初始值）。
                    await self._event_log.append(
                        execution_id,
                        EventType.CHECKPOINT_CREATED,
                        checkpoint_payload(state),
                        fencing_token=state.fencing_token,
                        apply=state.apply,
                    )
                    try:
                        await reconcile_budget(
                            budget,
                            execution_id,
                            state.token_used,
                            generation=state.fencing_token,
                        )
                    except Exception as exc:
                        logger.warning(
                            "budget reconcile after gate failed execution=%s node=%s error=%s",
                            execution_id,
                            node.key,
                            safe_exception_summary(exc),
                        )
                    raise
                except TimeoutError:
                    if deadline_limited or (
                        deadline_at is not None and time.monotonic() >= deadline_at
                    ):
                        raise DeadlineExceededError() from None
                    error = TransientNodeError("NODE-TIMEOUT", f"node exceeded {timeout_ms}ms")
                except EngineError as exc:
                    if state.lease_lost:
                        raise LeaseLostError(str(execution_id)) from exc
                    error = exc
                except Exception as exc:  # 未分类异常按永久失败处理，不盲目重试
                    if state.lease_lost:
                        raise LeaseLostError(str(execution_id)) from exc
                    logger.error(
                        "node %s crashed unexpectedly code=NODE-INTERNAL-001 error=%s",
                        node.key,
                        safe_exception_summary(exc),
                    )
                    # 持久化失败信息按模式化处理，不把可能含用户输入的异常文本落事件。
                    error = PermanentNodeError(
                        "NODE-INTERNAL-001",
                        f"unexpected internal error ({type(exc).__name__})",
                    )

                if state.lease_lost:
                    raise LeaseLostError(str(execution_id))
                latency_ms = int((time.monotonic() - started) * 1000)
                if error is None and result is not None:
                    span.set_attribute("outcome", "SUCCEEDED")
                    span.set_attribute("attempts", attempt)
                    span.set_attribute("token_used", result.token_used)
                    span.set_attribute("latency_ms", latency_ms)
                    await self._store.put_node_io(
                        execution_id, node.key, "IN", result.input_snapshot or {}
                    )
                    completed_payload: dict[str, Any] = {
                        "attempt": attempt,
                        "output": result.output,
                        "outputDigest": digest_of(result.output),
                        "tokenUsed": result.token_used,
                        "latencyMs": latency_ms,
                    }
                    if result.sampling_token_used is not None:
                        completed_payload["samplingTokenUsed"] = max(
                            0, int(result.sampling_token_used)
                        )
                    await emit(
                        EventType.NODE_COMPLETED,
                        completed_payload,
                        charge_tokens=(result.token_used if result.unreserved_tokens else 0),
                    )
                    return

                if error is None:  # 防御：error 与 result 不会同时为空
                    raise PermanentNodeError("NODE-INTERNAL-001", "missing node error context")
                retry_left = error.transient and attempt < max_attempts
                await emit(
                    EventType.NODE_FAILED,
                    {
                        "attempt": attempt,
                        "errorCode": error.code,
                        "class": "TRANSIENT" if error.transient else "PERMANENT",
                        "retryable": retry_left,
                        "message": redact_text(error.message, limit=300),
                        "latencyMs": latency_ms,
                    },
                )
                if retry_left:
                    delay_ms = int(retry.backoff_ms * (retry.backoff_multiplier ** (attempt - 1)))
                    if deadline_at is not None:
                        remaining_ms = (deadline_at - time.monotonic()) * 1000
                        if remaining_ms <= 0:
                            raise DeadlineExceededError()
                        delay_ms = min(delay_ms, int(remaining_ms))
                        if delay_ms <= 0:
                            raise DeadlineExceededError()
                    await emit(
                        EventType.NODE_RETRY_SCHEDULED,
                        {"nextAttempt": attempt + 1, "delayMs": delay_ms, "cause": error.code},
                    )
                    await asyncio.sleep(delay_ms / 1000)
                    if deadline_at is not None and time.monotonic() >= deadline_at:
                        raise DeadlineExceededError()
                    continue
                # 失败只记错误码：error.message 可能含用户文本，不进 span
                span.set_attribute("outcome", error.code)
                span.set_attribute("attempts", attempt)
                span.set_attribute("latency_ms", latency_ms)
                raise error
