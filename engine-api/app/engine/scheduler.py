"""拓扑分层调度+ 取消/deadline/步数/预算约束+ 租约纪律。"""

from __future__ import annotations

import asyncio
import logging
import time
import uuid
from typing import Any

import redis.asyncio as aioredis

from ..config import Settings
from ..dsl.compile import compile_dag
from ..dsl.models import WorkflowDsl
from ..errors import (
    BudgetExhaustedError,
    DeadlineExceededError,
    EngineError,
    ExecutionCancelledError,
    GateSuspendedSignal,
    LeaseLostError,
    PermanentNodeError,
)
from ..events.log import EventLog
from ..events.store import EventStore
from ..events.types import TERMINAL_EVENTS, EventType
from ..governance.redact import redact_text, safe_exception_summary
from ..nodes.base import Policy, reconcile_budget
from ..nodes.registry import NodeExecutor
from ..observability.metrics import BUDGET_STOP_TOTAL, NODE_FAILED_TOTAL
from .executor import NodeRunner, checkpoint_payload
from .lease import Lease
from .state import ExecutionState, deadline_at_monotonic

logger = logging.getLogger(__name__)

_BRANCH_NODE_TYPES = frozenset({"condition", "human_gate"})


def _deadline_from(state: ExecutionState, policy: Policy) -> float | None:
    """把绝对截止时刻换算成本进程的 monotonic 时间点（扣除挂起时长）。"""
    return deadline_at_monotonic(state, policy)


def _edge_active(edge: Any, state: ExecutionState) -> bool:
    """入边是否激活：来源 SUCCEEDED 且（无 branch 约束或分支命中）。

    带 branch 的边只从 condition/human_gate 出发（validate 保证）；
    来源节点的 NodeCompleted 输出含 branch 字段，据此判定命中。
    """
    src = state.nodes.get(edge.from_)
    if src is None or src.status != "SUCCEEDED":
        return False
    if edge.branch is None:
        # 分支节点的出边必须带 branch 标签；无标签边不得当作无条件激活。
        return src.node_type not in _BRANCH_NODE_TYPES
    return (src.output or {}).get("branch") == edge.branch


class Scheduler:
    def __init__(
        self,
        settings: Settings,
        event_log: EventLog,
        store: EventStore,
        redis: aioredis.Redis,
        executors: dict[str, NodeExecutor],
        budget: Any,
        worker_id: str,
    ) -> None:
        self._settings = settings
        self._event_log = event_log
        self._redis = redis
        self._budget = budget
        self._worker_id = worker_id
        self._runner = NodeRunner(event_log, store, executors, settings.checkpoint_interval)

    async def _emit(
        self,
        execution_id: uuid.UUID,
        state: ExecutionState,
        node_key: str | None,
        event_type: str,
        payload: dict[str, Any],
    ):
        if state.lease_lost:
            raise LeaseLostError(str(execution_id))
        ev = await self._event_log.append(
            execution_id,
            event_type,
            payload,
            node_key=node_key,
            fencing_token=state.fencing_token,
            apply=state.apply,
        )
        if (
            EventType(event_type) not in TERMINAL_EVENTS
            and state.events_since_checkpoint >= self._settings.checkpoint_interval
        ):
            await self._event_log.append(
                execution_id,
                EventType.CHECKPOINT_CREATED,
                checkpoint_payload(state),
                fencing_token=state.fencing_token,
                apply=state.apply,
            )
            try:
                await reconcile_budget(
                    self._budget, execution_id, state.token_used, generation=state.fencing_token
                )
            except Exception as exc:
                logger.warning(
                    "budget reconcile failed execution=%s node=%s: %s",
                    execution_id,
                    node_key,
                    exc,
                )
        return ev

    async def _check_stop_conditions(
        self,
        execution_id: uuid.UUID,
        state: ExecutionState,
        deadline_at: float | None,
        lease: Lease,
    ) -> None:
        if state.lease_lost:
            raise LeaseLostError(str(execution_id))
        # Redis 故障与查询结果必须分开处理：查询拿到明确结果（租约不在我手上 /
        # 有取消标记）才走对应语义；连接不可达时无法确认租约，按「租约疑似丢失」
        # 静默停止让恢复扫描接管（与续约循环的静默停止语义一致），绝不传播成普通
        # 异常把活执行落成 ExecutionFailed 终态。
        try:
            held = await lease.held_by_me()
        except Exception as exc:
            logger.warning(
                "lease check unavailable for %s; stopping as lease lost: %s", execution_id, exc
            )
            state.lease_lost = True
            raise LeaseLostError(str(execution_id)) from exc
        if not held:
            state.lease_lost = True
            raise LeaseLostError(str(execution_id))
        try:
            cancelled = await self._redis.get(f"af:cancel:{execution_id}")
        except Exception as exc:
            logger.warning(
                "cancel flag unavailable for %s; stopping as lease lost: %s", execution_id, exc
            )
            state.lease_lost = True
            raise LeaseLostError(str(execution_id)) from exc
        if cancelled:
            raise ExecutionCancelledError()
        if deadline_at is not None and time.monotonic() > deadline_at:
            raise DeadlineExceededError()

    async def _run_one(
        self,
        *,
        key: str,
        sem: asyncio.Semaphore,
        dag,
        state: ExecutionState,
        dsl: WorkflowDsl,
        execution_id: uuid.UUID,
        trace_id: str,
        policy: Policy,
        deadline_at: float | None,
        lease: Lease,
        authorized_connector_ids: frozenset[str],
        space_id: str,
    ) -> None:
        async with sem:
            await self._check_stop_conditions(execution_id, state, deadline_at, lease)
            # 预占步数（单事件循环内同步完成）：steps_used 由 NODE_STARTED 事件折叠，
            # 这里调用 reserve_step 只做 admission 控制与「已计数节点重入不重复占用」。
            if policy.max_steps is not None and not state.reserve_step(key, policy.max_steps):
                raise PermanentNodeError(
                    "EXEC-MAX_STEPS_EXCEEDED", f"max steps {policy.max_steps} exceeded"
                )
            await self._runner.run(
                node=dag.nodes[key],
                dag=dag,
                state=state,
                dsl=dsl,
                execution_id=execution_id,
                seed=state.seed,
                trace_id=trace_id,
                policy=policy,
                budget=self._budget,
                authorized_connector_ids=authorized_connector_ids,
                space_id=space_id,
                deadline_at=deadline_at,
            )

    async def run(
        self,
        *,
        execution_id: uuid.UUID,
        dsl: WorkflowDsl,
        state: ExecutionState,
        trace_id: str,
        policy: Policy,
        authorized_connector_ids: frozenset[str],
        lease: Lease,
        space_id: str = "",
    ) -> str:
        dag = compile_dag(dsl)
        state.fencing_token = getattr(lease, "fencing_token", None)
        started_mono = time.monotonic()
        # 恢复扫描可能捞到「仍在等审批」的执行：有 SUSPENDED 节点就不要再跑，
        # 否则会重复落 GateSuspended（裁决回调才是唯一续跑入口）。
        if any(n.status == "SUSPENDED" for n in state.nodes.values()):
            return "SUSPENDED"
        if state.lease_lost:
            return "LEASE_LOST"
        if state.status == "PENDING":
            await self._emit(
                execution_id,
                state,
                None,
                EventType.EXECUTION_STARTED,
                {"workerId": self._worker_id},
            )
        deadline_at = _deadline_from(state, policy)
        try:
            for layer in dag.layers:
                await self._check_stop_conditions(execution_id, state, deadline_at, lease)
                ready: list[str] = []
                skipped: list[str] = []
                for key in layer:
                    nr = state.nodes.get(key)
                    if nr is not None and nr.status in ("SUCCEEDED", "SKIPPED"):
                        continue  # 重放：已完成节点直接注入输出，不重新执行
                    in_edges = dag.in_edges.get(key, [])
                    # 无入边（start）：直接就绪
                    if not in_edges:
                        ready.append(key)
                        continue
                    # 所有入边来源已落终态（SUCCEEDED 或 SKIPPED）才做分支判定
                    all_settled = all(
                        (state.nodes.get(e.from_).status in ("SUCCEEDED", "SKIPPED"))
                        if e.from_ in state.nodes
                        else False
                        for e in in_edges
                    )
                    if not all_settled:
                        continue  # 理论不发生：分层保证上游已处理；防御性等待
                    # 任一入边激活（来源成功且分支命中）→ 执行；否则整节点 SKIPPED
                    if any(_edge_active(e, state) for e in in_edges):
                        ready.append(key)
                    else:
                        skipped.append(key)
                for key in skipped:
                    await self._emit(
                        execution_id,
                        state,
                        key,
                        EventType.NODE_SKIPPED,
                        {"reason": "BRANCH_NOT_TAKEN_OR_UPSTREAM_SKIPPED"},
                    )

                sem = asyncio.Semaphore(dsl.defaults.max_parallelism)
                # 首个节点失败即取消同层仍在跑的兄弟节点。此前用
                # gather(return_exceptions=True) 会等所有兄弟自然结束，一个节点已永久
                # 失败时其余节点仍在消耗模型额度 / 执行外部副作用。改用
                # wait(FIRST_EXCEPTION) 尽早止损，并保留全部已捕获异常的诊断。
                tasks = {
                    asyncio.create_task(
                        self._run_one(
                            key=k,
                            sem=sem,
                            dag=dag,
                            state=state,
                            dsl=dsl,
                            execution_id=execution_id,
                            trace_id=trace_id,
                            policy=policy,
                            deadline_at=deadline_at,
                            lease=lease,
                            authorized_connector_ids=authorized_connector_ids,
                            space_id=space_id,
                        )
                    ): k
                    for k in ready
                }
                pending = set(tasks)
                failures: list[BaseException] = []
                try:
                    while pending:
                        done, pending = await asyncio.wait(
                            pending, return_when=asyncio.FIRST_EXCEPTION
                        )
                        for task in done:
                            exc = task.exception()
                            if exc is not None:
                                failures.append(exc)
                except asyncio.CancelledError:
                    # 外层被取消（如租约丢失）：asyncio.wait 不会自动取消 pending 子任务，
                    # 必须显式取消，让子任务（如 llm 节点）走其 BaseException 分支完成
                    # 预算 settle，否则清理会被推迟到事件循环 teardown。
                    for task in pending:
                        task.cancel()
                    if pending:
                        await asyncio.gather(*pending, return_exceptions=True)
                    raise
                for task in pending:
                    task.cancel()
                if pending:
                    await asyncio.gather(*pending, return_exceptions=True)
                if failures:
                    # 先记全部分支异常再抛首个，保留并发失败时的完整诊断。
                    for exc in failures:
                        logger.error(
                            "parallel branch failed execution=%s code=%s error=%s",
                            execution_id,
                            getattr(exc, "code", "NODE-INTERNAL-001"),
                            safe_exception_summary(exc),
                        )
                    # LeaseLostError 优先级最高：租约丢失意味着另一实例已接管，
                    # 必须立即停止而非写入普通 FAILED 终态；取消信号同样原样上抛。
                    for exc in failures:
                        if isinstance(exc, LeaseLostError):
                            raise exc
                    for exc in failures:
                        if isinstance(exc, asyncio.CancelledError):
                            raise exc
                    raise failures[0]

            # 收口只认真正跑成功的 end：分支工作流里 end 可以有多个，
            # 取「定义里的第一个」会把结果永远钉在被 SKIPPED 的那个上（返回空对象）。
            result: dict[str, Any] = {}
            for end_key in dag.end_keys():
                rt = state.nodes.get(end_key)
                if rt is None or rt.status != "SUCCEEDED":
                    continue
                produced = (rt.output or {}).get("result")
                if isinstance(produced, dict):
                    result.update(produced)
            await self._emit(
                execution_id,
                state,
                None,
                EventType.EXECUTION_COMPLETED,
                {
                    "result": result,
                    "tokenUsed": state.token_used,
                    "stepsUsed": state.steps_used,
                    "durationMs": int((time.monotonic() - started_mono) * 1000),
                },
            )
            return "SUCCEEDED"
        except LeaseLostError:
            logger.error("lease lost mid-run for %s; stopped writing events", execution_id)
            return "LEASE_LOST"  # 不落任何事件；接管方负责续跑
        except asyncio.CancelledError:
            # 租约丢失触发的硬取消：原样上抛、不写任何事件，由 Dispatcher 静默收尾。
            if state.lease_lost:
                raise
            # 续约循环发现取消标志后硬中断在途外呼（task.cancel()）：把取消转成
            # 与节点边界取消一致的 CANCELLED 终态，而不是让事件流悬在 OPEN 等恢复扫描。
            # 非 取消-意图 的外部取消（shutdown 等）原样上抛，保持既有清理语义。
            try:
                cancelled = await self._redis.get(f"af:cancel:{execution_id}")
            except Exception:
                cancelled = None
            if cancelled:
                await self._emit(
                    execution_id,
                    state,
                    None,
                    EventType.EXECUTION_CANCELLED,
                    {
                        "reason": "cancelled while node in flight",
                        "tokenUsed": state.token_used,
                        "stepsUsed": state.steps_used,
                    },
                )
                return "CANCELLED"
            raise
        except ExecutionCancelledError as exc:
            if state.lease_lost:
                return "LEASE_LOST"
            await self._emit(
                execution_id,
                state,
                None,
                EventType.EXECUTION_CANCELLED,
                {
                    "reason": exc.message,
                    "tokenUsed": state.token_used,
                    "stepsUsed": state.steps_used,
                },
            )
            return "CANCELLED"
        except DeadlineExceededError:
            if state.lease_lost:
                return "LEASE_LOST"
            await self._emit(
                execution_id,
                state,
                None,
                EventType.EXECUTION_TIMED_OUT,
                {
                    "phase": "RUNNING",
                    "tokenUsed": state.token_used,
                    "stepsUsed": state.steps_used,
                },
            )
            return "TIMED_OUT"
        except GateSuspendedSignal:
            # 挂起：不落任何执行级终态事件；tracker 保持 OPEN，裁决回调负责续跑。
            return "SUSPENDED"
        except BudgetExhaustedError as exc:
            if state.lease_lost:
                return "LEASE_LOST"
            BUDGET_STOP_TOTAL.inc()
            await self._emit(
                execution_id,
                state,
                None,
                EventType.EXECUTION_FAILED,
                {
                    "errorCode": exc.code,
                    "budgetStatus": "BUDGET_EXHAUSTED",
                    "message": redact_text(exc.message, limit=300),
                    "tokenUsed": state.token_used,
                    "stepsUsed": state.steps_used,
                },
            )
            return "FAILED"
        except EngineError as exc:
            if state.lease_lost:
                return "LEASE_LOST"
            NODE_FAILED_TOTAL.labels(node_type="-", error_code=exc.code).inc()
            await self._emit(
                execution_id,
                state,
                None,
                EventType.EXECUTION_FAILED,
                {
                    "errorCode": exc.code,
                    "message": redact_text(exc.message, limit=300),
                    "tokenUsed": state.token_used,
                    "stepsUsed": state.steps_used,
                },
            )
            return "FAILED"
        except Exception as exc:
            if state.lease_lost:
                return "LEASE_LOST"
            logger.error(
                "execution %s scheduler crashed code=NODE-INTERNAL-001 error=%s",
                execution_id,
                safe_exception_summary(exc),
            )
            await self._emit(
                execution_id,
                state,
                None,
                EventType.EXECUTION_FAILED,
                {
                    "errorCode": "NODE-INTERNAL-001",
                    "message": f"unexpected scheduler error ({type(exc).__name__})",
                    "tokenUsed": state.token_used,
                    "stepsUsed": state.steps_used,
                },
            )
            return "FAILED"
