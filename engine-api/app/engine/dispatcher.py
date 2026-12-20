"""派发器：单执行单活跃执行器（租约）+ 崩溃恢复扫描。

恢复链路：execution_spec 表使引擎自足（不读业务库）；启动扫描 +
周期扫描双保险；租约 TTL 到期后接管；重放不重复执行已完成节点。
"""

from __future__ import annotations

import asyncio
import hashlib
import json
import logging
import secrets
import time
import uuid
from datetime import UTC, datetime
from typing import Any

import redis.asyncio as aioredis

from ..commands.base import digest_of
from ..config import Settings
from ..dsl.models import WorkflowDsl
from ..events.log import EventLog
from ..events.store import EventStore
from ..events.types import EXECUTION_STATUS_OF_EVENT, TERMINAL_EVENTS, EventType
from ..governance.pii import mask_text
from ..governance.redact import safe_exception_summary
from ..nodes.base import Policy, reconcile_budget
from ..nodes.registry import NodeExecutor
from ..observability.metrics import EXECUTION_TOTAL, LEASE_CONTENTION_TOTAL, REPLAY_TOTAL
from ..observability.tracing import execution_span
from .lease import Lease
from .replay import hydrate_events, rebuild_state_hydrated
from .requests import ExecuteRequest
from .scheduler import Scheduler
from .state import ExecutionState

logger = logging.getLogger(__name__)

# 关停 / 故障清理：finally 里的续约循环与租约释放必须带超时，
# Redis TCP 半开时它们既不抛也不返回，无条件 await 会让 _run 永久卡在收尾。
_CLEANUP_AWAIT_TIMEOUT_S = 3.0


class Dispatcher:
    def __init__(
        self,
        settings: Settings,
        store: EventStore,
        event_log: EventLog,
        redis: aioredis.Redis,
        executors: dict[str, NodeExecutor],
        budget: Any,
    ) -> None:
        self._settings = settings
        self._store = store
        self._event_log = event_log
        self._redis = redis
        self._budget = budget
        self._worker_id = f"engine-{uuid.uuid4().hex[:12]}"
        self._scheduler = Scheduler(
            settings, event_log, store, redis, executors, budget, self._worker_id
        )
        self._tasks: dict[uuid.UUID, asyncio.Task] = {}
        self._sweep_task: asyncio.Task | None = None
        self._gate_task: asyncio.Task | None = None
        self._recovery_task: asyncio.Task | None = None
        # executionId -> (due_monotonic, attempts_left)；启动恢复只做非阻塞扫描，
        # 租约未过期的执行按到期时间挂起重试，绝不原地等待 TTL。
        self._recovery_pending: dict[uuid.UUID, tuple[float, int]] = {}
        self._stopping = False  # 关停第一级：停止接收（submit / 扫描不再派发）

    async def submit(self, req: ExecuteRequest) -> dict[str, Any]:
        if self._stopping:
            # 关停中不再接收新派发：不建任务、不落事件，避免收尾窗口里又冒出
            # 一个会撞上已关闭连接池的执行（第一级）。
            return {
                "executionId": str(req.execution_id),
                "status": "SHUTTING_DOWN",
                "resumed": False,
                "note": "dispatcher is shutting down",
            }
        events = await self._store.read_all(req.execution_id)
        if events:
            # 溢出事件（审批挂起、副作用完成、节点完成）先按事件序号回填完整
            # 载荷，审批超时/分支裁决与状态折叠都依赖原始结构化字段。
            events = await hydrate_events(self._store, req.execution_id, events)
        if events and events[-1].event_type in TERMINAL_EVENTS:
            return {
                "executionId": str(req.execution_id),
                "status": str(EXECUTION_STATUS_OF_EVENT[events[-1].event_type]),
                "resumed": False,
                "terminal": True,
            }
        gate = _unresolved_gate(events) if events else None
        if gate is not None:
            # 仍在等审批：续跑的唯一入口是裁决回调，调度器不该被反复唤醒
            return {
                "executionId": str(req.execution_id),
                "status": "SUSPENDED",
                "resumed": False,
                "suspended": True,
                "gateNodeKey": gate[0],
            }
        existing = self._tasks.get(req.execution_id)
        if existing is not None and not existing.done():
            return {"executionId": str(req.execution_id), "status": "RUNNING", "resumed": False}

        # 租约 owner 带上随机后缀：同一个 dispatcher 可能先后处理「挂起释放」与
        # 「裁决续跑」，共用 owner 会让上一轮的 release 删掉下一轮刚拿到的租约。
        lease = Lease(
            self._redis,
            f"af:lease:{req.execution_id}",
            self._settings.lease_ttl_ms,
            f"{self._worker_id}:{uuid.uuid4().hex[:8]}",
        )
        if not await lease.acquire(floor=await self._durable_fencing_floor(req.execution_id)):
            LEASE_CONTENTION_TOTAL.inc()
            return {
                "executionId": str(req.execution_id),
                "status": "RUNNING",
                "resumed": False,
                "note": "lease held by another worker",
            }

        # acquire 后立即 try——后续 DSL 校验、状态重建、事件写入等
        # 任何失败都必须释放租约，否则租约 TTL 内阻塞接管。
        try:
            dsl = WorkflowDsl.model_validate(req.version_snapshot)
            if events:
                state = await rebuild_state_hydrated(
                    req.execution_id,
                    events,
                    self._store,
                    initial_variables_fallback=dict(req.initial_variables),
                )
                REPLAY_TOTAL.inc()
                resumed = True
                # 预算对账：旧执行器已不在，未完成节点重放时会重新 reserve，因此
                # 清空在途计数后按事件流汇总额重建。不重置会把上一轮残留的
                # 在途计数带进新执行器，让 checkpoint 的 reconcile 一直空转。
                await reconcile_budget(
                    self._budget,
                    req.execution_id,
                    state.token_used,
                    reset_inflight=True,
                    generation=lease.fencing_token,
                )
            else:
                state = ExecutionState(
                    execution_id=req.execution_id, seed=req.execution_seed or secrets.token_hex(16)
                )
                await self._store.put_spec(req.execution_id, req.canonical_dump())
                masked_vars = _mask_variables(req.initial_variables)
                created_payload: dict[str, Any] = {
                    "definitionId": req.definition_id,
                    "versionId": req.version_id,
                    "tenantId": req.tenant_id,
                    "spaceId": req.space_id,
                    "triggeredBy": req.triggered_by,
                    "idempotencyKey": req.idempotency_key,
                    "policy": req.policy.canonical_dump(),
                    "variablesDigest": _digest(req.initial_variables),
                    "traceId": req.trace_id,
                    "executionSeed": state.seed,
                }
                # 初始变量随 ExecutionCreated 进事件流，恢复不再依赖额外请求记录。
                # 仅在脱敏后且不超过事件大小上限时写入；超限时退回执行请求快照，
                # 但当前这次执行仍需拿到变量。
                with_vars = {**created_payload, "initialVariables": masked_vars}
                include_vars = _json_size(with_vars) <= self._settings.event_payload_max_bytes
                if include_vars:
                    created_payload = with_vars
                else:
                    created_payload["initialVariablesOmitted"] = True
                await self._event_log.append(
                    req.execution_id,
                    EventType.EXECUTION_CREATED,
                    created_payload,
                    fencing_token=lease.fencing_token,
                    apply=state.apply,
                )
                if not include_vars:
                    state.variables.clear()
                    state.variables.update(masked_vars)
                resumed = False
            state.fencing_token = lease.fencing_token
            if events:
                await self._repair_resolved_gates(req.execution_id, events, state)
        except Exception:
            # 准备阶段失败，立即释放租约让其他 worker 接管
            await lease.release()
            raise

        task = asyncio.create_task(self._run(req, dsl, state, lease))
        self._tasks[req.execution_id] = task
        return {"executionId": str(req.execution_id), "status": state.status, "resumed": resumed}

    async def _repair_resolved_gates(
        self, execution_id: uuid.UUID, events: list[Any], state: ExecutionState
    ) -> None:
        """补齐「GateResolved 已落、NodeCompleted 前崩溃」的半截裁决。

        裁决已经持久化就不能再要求用户点击一次；在接管租约的保护下按原裁决
        重建同一个完成事件，后续正常调度即可从分支边继续。
        """
        for node_key, runtime in state.nodes.items():
            if runtime.status != "SUSPENDED":
                continue
            gate = _gate_for(events, node_key)
            if gate is None or not gate["resolved"]:
                continue
            resolved = next(
                e
                for e in reversed(events)
                if e.node_key == node_key and e.event_type == EventType.GATE_RESOLVED
            )
            decision = str(resolved.payload.get("decision", ""))
            branch = _branch_of(decision, gate["payload"])
            output: dict[str, Any] = {
                "branch": branch,
                "decision": branch,
                "resolution": decision,
                "resolvedBy": resolved.payload.get("resolvedBy"),
            }
            if resolved.payload.get("comment"):
                output["comment"] = resolved.payload["comment"]
            await self._event_log.append(
                execution_id,
                EventType.NODE_COMPLETED,
                {
                    "attempt": runtime.attempt or 1,
                    "output": output,
                    "outputDigest": digest_of(output),
                    "tokenUsed": 0,
                    "latencyMs": 0,
                    "recovered": True,
                },
                node_key=node_key,
                fencing_token=state.fencing_token,
                apply=state.apply,
            )

    async def wait(self, execution_id: uuid.UUID, timeout_s: float) -> bool:
        """等一个执行跑到当前这一轮结束（试跑用；返回是否在超时前收口）。

        只等本进程持有的任务：超时后置取消位，调度器在下一个节点边界收口，
        不会把已经发出去的模型调用硬砍断。
        """
        task = self._tasks.get(execution_id)
        if task is None:
            return True
        try:
            await asyncio.wait_for(asyncio.shield(task), timeout=max(timeout_s, 0.1))
            return True
        except TimeoutError:
            await self.cancel(execution_id)
            return False

    async def _run(
        self, req: ExecuteRequest, dsl: WorkflowDsl, state: ExecutionState, lease: Lease
    ) -> None:
        renew_stop = asyncio.Event()
        renew_task = asyncio.create_task(self._renew_loop(lease, renew_stop, state))
        try:
            policy = Policy(
                token_budget=req.policy.token_budget,
                max_steps=req.policy.max_steps,
                deadline_ms=req.policy.deadline_ms,
            )
            with execution_span(
                req.trace_id,
                {
                    "execution_id": str(req.execution_id),
                    "definition_id": req.definition_id,
                    "version_id": req.version_id,
                },
            ) as span:
                status = await self._scheduler.run(
                    execution_id=req.execution_id,
                    dsl=dsl,
                    state=state,
                    trace_id=req.trace_id,
                    policy=policy,
                    authorized_connector_ids=frozenset(req.authorized_connector_ids),
                    lease=lease,
                    space_id=req.space_id,
                )
                span.set_attribute("status", status)
                span.set_attribute("token_used", state.token_used)
                span.set_attribute("steps_used", state.steps_used)
            if status != "LEASE_LOST":
                EXECUTION_TOTAL.labels(status=status.lower()).inc()
        except asyncio.CancelledError:
            if not state.lease_lost and not self._stopping:
                raise
            # 续约循环/关停主动硬取消属于正常收口，不让任务以 CancelledError
            # 泄漏给恢复扫描或调用方；事件库保持 OPEN 由接管者续跑。
            logger.info("execution %s interrupted after lease loss/shutdown", req.execution_id)
        except Exception as exc:
            # 不吞异常也不落事件：事件库保持 OPEN，恢复扫描会接管。
            # 日志只保留错误码与脱敏摘要，不写完整堆栈（可能含用户输入）。
            logger.error(
                "execution %s worker crashed code=NODE-INTERNAL-001 error=%s",
                req.execution_id,
                safe_exception_summary(exc),
            )
        finally:
            renew_stop.set()
            # Redis 半开时 renew_task / lease.release 可能既不返回也不抛：
            # gather + return_exceptions 让两步清理互不牵连，外层 wait_for 兜底，
            # 且无论清理成功与否都移除 _tasks —— 否则「租约不释放 + _tasks 不清」
            # 会让 start_sweep 因 eid in _tasks 永不接管，执行永久僵死。
            cleanup = asyncio.gather(renew_task, lease.release(), return_exceptions=True)
            try:
                await asyncio.wait_for(cleanup, timeout=_CLEANUP_AWAIT_TIMEOUT_S)
            except TimeoutError:
                cleanup.cancel()
                logger.warning(
                    "cleanup of execution %s timed out; forcing task removal", req.execution_id
                )
            self._tasks.pop(req.execution_id, None)

    async def _renew_loop(self, lease: Lease, stop: asyncio.Event, state: ExecutionState) -> None:
        interval = self._settings.lease_renew_ms / 1000
        while not stop.is_set():
            try:
                await asyncio.wait_for(stop.wait(), timeout=interval)
                break
            except TimeoutError:
                pass
            try:
                renewed = await lease.renew()
            except Exception as exc:
                # Redis 抖动：把连接异常按「租约疑似丢失」处理，避免续约协程崩溃后
                # 主执行继续写事件、租约 TTL 过期被另一 worker 接管（双执行）。
                logger.error("lease %s renew failed; treating as lease lost: %s", lease.key, exc)
                renewed = False
            if not renewed:
                logger.error("lease %s lost; interrupting in-flight execution", lease.key)
                state.lease_lost = True
                # 只在边界置标志不够：正在等待的模型/连接器调用可能几分钟后才返回，
                # 那时新 worker 已接管。硬取消让旧 writer 不再落到完成事件写入点；
                # 事件库 fencing 仍作为跨进程的最后防线。
                task = self._tasks.get(state.execution_id)
                if task is not None and not task.done():
                    task.cancel()
                # 不在这里 reset_inflight：在途调用取消后的 settle 还会结算一次，
                # 提前清零再覆盖 used 会把预算键算成负值。接管 submit 时统一重建。
                return
            try:
                cancelled = await self._redis.get(f"af:cancel:{state.execution_id}")
            except Exception:
                cancelled = None  # 查询失败不误伤：节点边界的取消检查仍是兜底
            if cancelled:
                # 取消不再等当前节点跑完才生效：硬中断在途外呼（120s 的 LLM 调用
                # 也立刻停），调度器把 CancelledError 转成与节点边界取消一致的
                # CANCELLED 终态（scheduler.run 捕获后落 EXECUTION_CANCELLED）。
                task = self._tasks.get(state.execution_id)
                if task is not None and not task.done():
                    logger.info(
                        "cancel flag seen in renew loop for %s; interrupting in-flight node",
                        state.execution_id,
                    )
                    task.cancel()
                return

    async def cancel(self, execution_id: uuid.UUID) -> dict[str, Any]:
        try:
            await self._redis.set(f"af:cancel:{execution_id}", "1", ex=3600)
        except Exception as exc:
            logger.error("cancel flag write failed for %s: %s", execution_id, exc)
            return {
                "ok": False,
                "status": "DEPENDENCY_UNAVAILABLE",
                "errorCode": "EXEC-DEPENDENCY-001",
            }
        task = self._tasks.get(execution_id)
        if task is not None and not task.done():
            return {"ok": True, "status": "CANCELLING"}  # 执行器在节点边界收口
        events = await self._store.read_all(execution_id)
        if not events:
            return {"ok": False, "status": "NOT_FOUND"}
        if events[-1].event_type in TERMINAL_EVENTS:
            return {"ok": True, "status": str(EXECUTION_STATUS_OF_EVENT[events[-1].event_type])}
        # 无活跃执行器（如崩溃后）：取租约后直接落取消事件
        lease = Lease(
            self._redis, f"af:lease:{execution_id}", self._settings.lease_ttl_ms, self._worker_id
        )
        if await lease.acquire(floor=await self._durable_fencing_floor(execution_id)):
            try:
                state = await rebuild_state_hydrated(execution_id, events, self._store)
                state.fencing_token = lease.fencing_token
                await self._event_log.append(
                    execution_id,
                    EventType.EXECUTION_CANCELLED,
                    {
                        "requestedBy": "control-plane",
                        "tokenUsed": state.token_used,
                        "stepsUsed": state.steps_used,
                    },
                    fencing_token=state.fencing_token,
                    apply=state.apply,
                )
            finally:
                await lease.release()
            return {"ok": True, "status": "CANCELLED"}
        return {"ok": True, "status": "CANCELLING"}

    def start_recovery(self) -> None:
        """启动后台恢复任务；不阻塞应用启动与健康检查。"""
        if self._stopping:
            return
        if self._recovery_task is not None and not self._recovery_task.done():
            return
        self._recovery_task = asyncio.create_task(self._recovery_loop())

    async def _recovery_loop(self) -> None:
        try:
            await self._recover_startup_once()
            if self._recovery_pending:
                await self._recovery_retry_loop()
        except asyncio.CancelledError:
            raise
        except Exception as exc:
            logger.error(
                "background recovery failed code=EXEC-RECOVERY-001 error=%s",
                safe_exception_summary(exc),
            )

    async def recover_on_startup(self) -> None:
        """启动扫描：立即恢复租约已过期的执行，其余按租约到期时间安排重试。

        兼容直接 await 的调用方：扫描本身不等待租约过期，需重试的执行交给
        后台任务调度；main 通过 start_recovery() 让扫描也在后台进行。
        """
        await self._recover_startup_once()
        if self._recovery_pending:
            self._ensure_retry_task()

    async def _recover_startup_once(self) -> None:
        try:
            open_ids = await self._store.open_executions()
        except Exception as exc:
            logger.error(
                "recovery scan failed code=EXEC-RECOVERY-001 error=%s",
                safe_exception_summary(exc),
            )
            return
        if not open_ids:
            return
        expired: list[tuple[uuid.UUID, dict[str, Any]]] = []
        leased: list[tuple[int, uuid.UUID]] = []
        for execution_id in open_ids:
            try:
                spec = await self._store.get_spec(execution_id)
            except Exception as exc:
                logger.error(
                    "recovery spec read failed execution=%s code=EXEC-RECOVERY-001 error=%s",
                    execution_id,
                    safe_exception_summary(exc),
                )
                continue
            if spec is None:
                logger.error("open execution %s has no spec; skipping", execution_id)
                continue
            if spec.get("preview") is True:
                logger.info(
                    "preview execution %s is not recoverable; forcing terminal", execution_id
                )
                await self.finalize_preview(execution_id)
                continue
            ttl_ms = await self._lease_ttl_ms(execution_id)
            if ttl_ms <= 0:
                expired.append((execution_id, spec))
            else:
                leased.append((ttl_ms, execution_id))
        # 优先恢复租约已过期 / 无租约的执行。
        for execution_id, spec in expired:
            if self._stopping:
                return
            await self._recover_one(execution_id, attempts=3, spec=spec)
        for ttl_ms, execution_id in sorted(leased):
            if self._stopping:
                return
            logger.info(
                "execution %s lease still held for %dms; deferring recovery",
                execution_id,
                ttl_ms,
            )
            self._schedule_recovery(execution_id, ttl_ms, attempts=3)

    async def _recovery_retry_loop(self) -> None:
        while not self._stopping and self._recovery_pending:
            due_eid = min(self._recovery_pending, key=lambda key: self._recovery_pending[key][0])
            due, _ = self._recovery_pending[due_eid]
            wait_s = due - time.monotonic()
            if wait_s > 0:
                await asyncio.sleep(wait_s)
            if self._stopping:
                return
            now = time.monotonic()
            due_ids = [
                eid
                for eid, (when, _attempts) in list(self._recovery_pending.items())
                if when <= now
            ]
            for execution_id in due_ids:
                entry = self._recovery_pending.pop(execution_id, None)
                if entry is None or self._stopping:
                    continue
                attempts = entry[1]
                try:
                    spec = await self._store.get_spec(execution_id)
                except Exception as exc:
                    logger.error(
                        "recovery spec read failed execution=%s code=EXEC-RECOVERY-001 error=%s",
                        execution_id,
                        safe_exception_summary(exc),
                    )
                    continue
                if spec is None:
                    logger.error("open execution %s has no spec; skipping", execution_id)
                    continue
                if spec.get("preview") is True:
                    await self.finalize_preview(execution_id)
                    continue
                await self._recover_one(execution_id, attempts=attempts, spec=spec)

    async def _lease_ttl_ms(self, execution_id: uuid.UUID) -> int:
        """租约剩余毫秒；无租约/已过期/查询失败均返回 0（立即可尝试恢复）。"""
        try:
            ttl = await asyncio.wait_for(
                self._redis.pttl(f"af:lease:{execution_id}"),
                timeout=min(self._settings.redis_socket_timeout_s, 2.0),
            )
            value = int(ttl)
        except Exception:
            return 0
        return value if value > 0 else 0

    def _schedule_recovery(self, execution_id: uuid.UUID, ttl_ms: int, *, attempts: int) -> None:
        if self._stopping or attempts <= 0:
            return
        due = time.monotonic() + max(int(ttl_ms), 1) / 1000
        existing = self._recovery_pending.get(execution_id)
        if existing is not None:
            due = min(due, existing[0])
            attempts = max(attempts, existing[1])
        self._recovery_pending[execution_id] = (due, attempts)
        self._ensure_retry_task()

    def _ensure_retry_task(self) -> None:
        if self._stopping or not self._recovery_pending:
            return
        if self._recovery_task is not None and not self._recovery_task.done():
            return
        self._recovery_task = asyncio.create_task(self._recovery_retry_loop())

    async def finalize_preview(self, execution_id: uuid.UUID) -> None:
        """试跑无条件收口 —— 正常结束 / 超时 / 异常 / 恢复扫描都要走这里。

        顺序不可颠倒：**先落终态，再删 spec**。spec 是恢复扫描唯一能识别
        「这是试跑」的依据；若先删 spec 而 tracker 仍为 OPEN，下一轮扫描就会
        把它当崩溃业务执行续跑。终态事件同时让事件存储的终态保护拒绝任何迟到的
        节点事件，避免试跑超时后仍继续消费模型额度。
        """
        task = self._tasks.pop(execution_id, None)
        if task is not None and not task.done():
            task.cancel()
            try:
                await asyncio.wait_for(asyncio.gather(task, return_exceptions=True), timeout=2.0)
            except TimeoutError:
                logger.warning("preview task %s did not stop within 2s", execution_id)

        try:
            events = await self._store.read_all(execution_id)
            if not events or events[-1].event_type not in TERMINAL_EVENTS:
                # 终态补偿也是一次 writer 接管，必须拿新 epoch；否则旧执行已经
                # 写过 fencing_token>0 时，无 token 的系统事件会被正确拒绝。
                lease = Lease(
                    self._redis,
                    f"af:lease:{execution_id}",
                    self._settings.lease_ttl_ms,
                    f"{self._worker_id}:preview:{uuid.uuid4().hex[:8]}",
                )
                if not await lease.acquire(floor=await self._durable_fencing_floor(execution_id)):
                    logger.warning("preview %s is leased elsewhere; will retry", execution_id)
                    return
                try:
                    state = await rebuild_state_hydrated(
                        execution_id,
                        await hydrate_events(self._store, execution_id, events),
                        self._store,
                    )
                    await self._event_log.append(
                        execution_id,
                        EventType.EXECUTION_CANCELLED,
                        {
                            "requestedBy": "preview-finalizer",
                            "reason": "preview scope closed",
                            "tokenUsed": state.token_used,
                            "stepsUsed": state.steps_used,
                        },
                        fencing_token=lease.fencing_token,
                    )
                finally:
                    await lease.release()
        except Exception as exc:
            logger.error(
                "failed to force terminal state for preview %s code=EXEC-RECOVERY-001 error=%s",
                execution_id,
                safe_exception_summary(exc),
            )
            return  # 保留 spec：让下一轮恢复扫描重新收口，绝不留下无标记的 OPEN

        for key in (f"af:lease:{execution_id}", f"af:cancel:{execution_id}"):
            try:
                await self._redis.delete(key)
            except Exception as exc:
                logger.warning("preview cleanup failed for %s: %s", key, exc)
        try:
            await self._store.delete_spec(execution_id)
        except Exception as exc:
            logger.error(
                "failed to delete spec for preview %s code=EXEC-RECOVERY-001 error=%s",
                execution_id,
                safe_exception_summary(exc),
            )

    async def _recover_one(
        self,
        execution_id: uuid.UUID,
        *,
        attempts: int = 1,
        spec: dict[str, Any] | None = None,
    ) -> str:
        """尝试恢复一个执行；租约被占时返回 DEFERRED，绝不原地长睡眠。

        只有还有下一次尝试（attempts > 1）时才按当前租约到期时间挂起重试；
        最后一次尝试直接交给下一轮周期扫描。
        """
        if spec is None:
            spec = await self._store.get_spec(execution_id)
        if spec is None:
            logger.error("open execution %s has no spec; skipping", execution_id)
            return "MISSING"
        if spec.get("preview") is True:
            logger.info("preview execution %s is not recoverable; forcing terminal", execution_id)
            await self.finalize_preview(execution_id)
            return "PREVIEW"
        result = await self.submit(ExecuteRequest.model_validate(spec))
        if "note" not in result:
            logger.info("recovered execution %s (resumed=%s)", execution_id, result.get("resumed"))
            return "RECOVERED"
        if attempts > 1 and not self._stopping:
            ttl_ms = await self._lease_ttl_ms(execution_id)
            self._schedule_recovery(
                execution_id, ttl_ms if ttl_ms > 0 else 50, attempts=attempts - 1
            )
            logger.info(
                "execution %s still leased elsewhere; retry scheduled in ~%dms",
                execution_id,
                ttl_ms,
            )
            return "DEFERRED"
        logger.warning("execution %s still leased elsewhere; next sweep will retry", execution_id)
        return "DEFERRED"

    async def resolve_gate(
        self,
        execution_id: uuid.UUID,
        node_key: str,
        decision: str,
        resolved_by: str,
        comment: str | None = None,
    ) -> dict[str, Any]:
        """裁决 human_gate 并续跑执行。

        幂等语义：节点已终态（重复点击/outbox 重投）返回 ALREADY_RESOLVED；
        仍在等别的裁决返回 NOT_SUSPENDED；租约被占返回 BUSY（调用方可重试）。
        """
        decision = (decision or "").upper()
        if decision not in ("APPROVED", "REJECTED", "TIMEOUT"):
            return {"ok": False, "status": "INVALID_DECISION"}
        events = await hydrate_events(
            self._store, execution_id, await self._store.read_all(execution_id)
        )
        if not events:
            return {"ok": False, "status": "NOT_FOUND"}
        state = await rebuild_state_hydrated(execution_id, events, self._store)
        if state.status in ("SUCCEEDED", "FAILED", "CANCELLED", "TIMED_OUT"):
            return {"ok": True, "status": "ALREADY_TERMINAL", "executionStatus": state.status}
        gate = _gate_for(events, node_key)
        if gate is None:
            return {"ok": False, "status": "NOT_SUSPENDED"}
        if gate["resolved"]:
            # 半截裁决恢复也走统一 submit 修复路径，避免重复点击只得到
            # ALREADY_RESOLVED 而执行仍停在 SUSPENDED。
            spec = await self._store.get_spec(execution_id)
            resumed = False
            if spec is not None and state.nodes.get(node_key) is not None:
                if state.nodes[node_key].status == "SUSPENDED":
                    await self.submit(ExecuteRequest.model_validate(spec))
                    resumed = True
            return {
                "ok": True,
                "status": "ALREADY_RESOLVED",
                "branch": gate["payload"].get("branch"),
                "resumed": resumed,
            }

        lease = Lease(
            self._redis,
            f"af:lease:{execution_id}",
            self._settings.lease_ttl_ms,
            f"{self._worker_id}:gate:{uuid.uuid4().hex[:8]}",
        )
        if not await self._acquire_with_retry(
            lease, floor=await self._durable_fencing_floor(execution_id)
        ):
            return {"ok": False, "status": "BUSY"}
        try:
            # 租约到手后重新折叠：可能与上面读到的事件不同（并发裁决 / 超时扫描）
            events = await hydrate_events(
                self._store, execution_id, await self._store.read_all(execution_id)
            )
            state = await rebuild_state_hydrated(execution_id, events, self._store)
            state.fencing_token = lease.fencing_token
            gate = _gate_for(events, node_key)
            if gate is None:
                return {"ok": False, "status": "NOT_SUSPENDED"}
            if gate["resolved"]:
                return {"ok": True, "status": "ALREADY_RESOLVED"}
            branch = _branch_of(decision, gate["payload"])
            runtime = state.nodes.get(node_key)
            attempt = runtime.attempt if runtime and runtime.attempt else 1
            output: dict[str, Any] = {
                "branch": branch,
                "decision": branch,
                "resolution": decision,
                "resolvedBy": resolved_by,
            }
            if comment:
                output["comment"] = comment
            await self._event_log.append(
                execution_id,
                EventType.GATE_RESOLVED,
                {"decision": decision, "resolvedBy": resolved_by, "comment": comment},
                node_key=node_key,
                fencing_token=state.fencing_token,
                apply=state.apply,
            )
            await self._event_log.append(
                execution_id,
                EventType.NODE_COMPLETED,
                {
                    "attempt": attempt,
                    "output": output,
                    "outputDigest": digest_of(output),
                    "tokenUsed": 0,
                    "latencyMs": 0,
                },
                node_key=node_key,
                fencing_token=state.fencing_token,
                apply=state.apply,
            )
        finally:
            await lease.release()

        spec = await self._store.get_spec(execution_id)
        if spec is None:
            logger.error("execution %s has no spec; gate resolved without resume", execution_id)
            return {"ok": True, "status": "RESOLVED", "branch": branch, "resumed": False}
        await self.submit(ExecuteRequest.model_validate(spec))
        return {"ok": True, "status": "RESOLVED", "branch": branch, "resumed": True}

    async def _acquire_with_retry(
        self, lease: Lease, floor: int = 0, attempts: int = 4, delay_s: float = 0.25
    ) -> bool:
        # 兼容旧测试替身：`_acquire_with_retry(lease)` 无需 floor 时按 0 处理。
        for i in range(attempts):
            if await lease.acquire(floor=floor):
                return True
            if i < attempts - 1:
                await asyncio.sleep(delay_s)  # 上一轮执行器可能刚释放租约
        return False

    async def _durable_fencing_floor(self, execution_id: uuid.UUID) -> int:
        """终态事件库里的 fencing 水位；Redis 丢数据后据此抬升 epoch。

        事件库是 fencing 的唯一持久真相。测试替身未实现该方法时返回 0，
        行为与改动前一致（仍依赖 Redis 单调 epoch）。
        """
        getter = getattr(self._store, "max_fencing_token", None)
        if getter is None:
            return 0
        try:
            return int(await getter(execution_id))
        except Exception:  # 读水位失败不阻塞租约，单调性仍由 Redis epoch 保证
            logger.warning("durable fencing floor unavailable for %s", execution_id)
            return 0

    async def sweep_gates(self) -> int:
        """超时扫描：按事件流里的 timeoutAt 自动裁决（TIMEOUT）。"""
        try:
            gates = await self._store.suspended_gates()
        except Exception as exc:
            # 依赖抖动时每轮扫描都会失败：只留一行脱敏摘要，不写堆栈。
            logger.warning(
                "gate sweep scan failed code=EXEC-GATE_SWEEP-001 error=%s",
                safe_exception_summary(exc),
            )
            return 0
        now = datetime.now(UTC)
        handled = 0
        for execution_id, node_key, payload in gates:
            deadline = _parse_iso(payload.get("timeoutAt"))
            if deadline is None or deadline > now:
                continue
            result = await self.resolve_gate(
                execution_id, node_key, "TIMEOUT", "system:timeout", "gate timeout"
            )
            if result.get("ok"):
                handled += 1
                logger.info(
                    "gate %s/%s timed out → %s", execution_id, node_key, result.get("branch")
                )
        return handled

    def start_gate_sweeper(self, interval_s: int | None = None) -> None:
        interval = interval_s or self._settings.gate_sweep_interval_s

        async def loop() -> None:
            while True:
                await asyncio.sleep(interval)
                if self._stopping:
                    return
                try:
                    await self.sweep_gates()
                except Exception as exc:
                    logger.warning(
                        "gate sweeper failed code=EXEC-GATE_SWEEP-001 error=%s",
                        safe_exception_summary(exc),
                    )

        self._gate_task = asyncio.create_task(loop())

    def start_sweep(self, interval_s: int = 60) -> None:
        async def loop() -> None:
            while True:
                await asyncio.sleep(interval_s)
                if self._stopping:
                    return
                try:
                    for eid in await self._store.open_executions():
                        if eid in self._tasks:
                            # 在跑的执行不会被重新 submit，账本丢失时没人替它重建。
                            # 「事件流里发过 Command，但预算键查不到」说明 Redis
                            # 换过一轮：让租约失效，续约循环会静默停止并按事件流
                            # 重建，下一轮扫描再接管续跑。全新执行还没发过
                            # Command，本来就没有预算键，不在此列。
                            if await self._budget.exists(eid):
                                continue
                            events = await self._store.read_all(eid)
                            if any(e.event_type == EventType.COMMAND_ISSUED for e in events):
                                logger.warning(
                                    "budget ledger missing for running execution %s; "
                                    "invalidating lease for recovery",
                                    eid,
                                )
                                await self._redis.delete(f"af:lease:{eid}")
                        else:
                            await self._recover_one(eid, attempts=1)
                except Exception as exc:
                    logger.warning(
                        "recovery sweep failed code=EXEC-RECOVERY-001 error=%s",
                        safe_exception_summary(exc),
                    )

        self._sweep_task = asyncio.create_task(loop())

    async def shutdown(self) -> None:
        """三级收口：停止接收 → drain 在途 → 停后台 → 调用方关连接池。

        main 的 lifespan 在 store.close()/redis.aclose() 之前调用它；_tasks 里的
        执行与续约循环必须先全部结束，否则下一个事件写入会撞已关闭的连接池，
        租约还要等 30s TTL 才被接管（误导性 "worker crashed" 刷屏）。
        """
        self._stopping = True  # 第一级：submit / 扫描不再派发新任务

        # 第二级：cancel 在途执行并等它们收口（带上限，绝不永久阻塞）
        running = [t for t in self._tasks.values() if not t.done()]
        for task in running:
            task.cancel()
        if running:
            drain = asyncio.gather(*running, return_exceptions=True)
            try:
                await asyncio.wait_for(drain, timeout=self._settings.shutdown_drain_timeout_s)
            except TimeoutError:
                drain.cancel()
                logger.warning(
                    "%d execution task(s) did not drain within %.1fs; closing dependencies anyway",
                    len(running),
                    self._settings.shutdown_drain_timeout_s,
                )
        # 兜底：即使某个任务超时未收口，也不把幽灵条目留给恢复扫描判断。
        self._tasks.clear()

        # 第三级：停后台扫描 / 后台恢复，不能留下悬挂任务
        tasks = [
            t for t in (self._sweep_task, self._gate_task, self._recovery_task) if t is not None
        ]
        for task in tasks:
            task.cancel()
        if tasks:
            await asyncio.gather(*tasks, return_exceptions=True)
        self._sweep_task = None
        self._gate_task = None
        self._recovery_task = None
        self._recovery_pending.clear()


def _gate_for(events: list[Any], node_key: str) -> dict[str, Any] | None:
    """取某节点当前的 gate 状态：挂起载荷 + 是否已裁决。

    以事件顺序为准（aggregate_version 已排序）：只有「最后一次 GateSuspended
    之后没有 GateResolved」才算仍在挂起。
    """
    payload: dict[str, Any] | None = None
    resolved = False
    for e in events:
        if e.node_key != node_key:
            continue
        if e.event_type == EventType.GATE_SUSPENDED:
            payload = dict(e.payload)
            resolved = False
        elif e.event_type == EventType.GATE_RESOLVED:
            resolved = True
            if payload is not None:
                payload = {
                    **payload,
                    "branch": _branch_of(str(e.payload.get("decision", "")), payload),
                }
    if payload is None:
        return None
    return {"payload": payload, "resolved": resolved}


def _unresolved_gate(events: list[Any]) -> tuple[str, dict[str, Any]] | None:
    """第一个仍挂起的 gate（用于 submit 短路）。"""
    keys = []
    for e in events:
        if e.event_type == EventType.GATE_SUSPENDED and e.node_key not in keys:
            keys.append(e.node_key)
    for node_key in keys:
        gate = _gate_for(events, node_key)
        if gate is not None and not gate["resolved"]:
            return node_key, gate["payload"]
    return None


def _branch_of(decision: str, gate_payload: dict[str, Any]) -> str:
    """裁决 → 分支名。TIMEOUT 按 DSL 的 onTimeout 决定（默认拒绝）。"""
    if decision == "APPROVED":
        return "approved"
    if decision == "TIMEOUT" and gate_payload.get("onTimeout") == "DEFAULT_BRANCH":
        return str(gate_payload.get("defaultBranch") or "rejected")
    return "rejected"


def _parse_iso(value: Any) -> datetime | None:
    if not isinstance(value, str):
        return None
    try:
        parsed = datetime.fromisoformat(value.replace("Z", "+00:00"))
    except ValueError:
        return None
    return parsed if parsed.tzinfo else parsed.replace(tzinfo=UTC)


def _digest(obj: Any) -> str:
    return hashlib.sha256(
        json.dumps(obj, ensure_ascii=False, sort_keys=True, default=str).encode()
    ).hexdigest()


def _json_size(obj: Any) -> int:
    return len(json.dumps(obj, ensure_ascii=False, default=str).encode("utf-8"))


def _mask_variables(value: Any) -> Any:
    """递归应用 pii-v2 第一层脱敏（与控制面同口径），保留非字符串值类型。"""
    if isinstance(value, str):
        masked = mask_text(value)
        return masked.masked if masked.count else value
    if isinstance(value, dict):
        return {k: _mask_variables(v) for k, v in value.items()}
    if isinstance(value, list):
        return [_mask_variables(v) for v in value]
    return value
