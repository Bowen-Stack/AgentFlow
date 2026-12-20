"""执行聚合的内存状态。事件是唯一真相，状态只是事件的有序折叠。"""

from __future__ import annotations

import time
import uuid
from dataclasses import dataclass, field
from datetime import UTC, datetime
from typing import Any

from ..events.types import Event, EventType


def deadline_at_monotonic(
    state: ExecutionState,
    policy: Any,
    *,
    now_wall: datetime | None = None,
    now_mono: float | None = None,
) -> float | None:
    """把绝对截止时刻换算成本进程的 monotonic 时间点。

    基于 ExecutionCreated 的落库时间而非本次运行起点，并扣除审批挂起时长
    （已结束区间 + 尚未 GateResolved 的进行中区间）：崩溃恢复、审批回填后的
    续跑都不应重置/消耗总超时预算，挂起等待本身也不消耗预算。
    """
    deadline_ms = getattr(policy, "deadline_ms", None)
    if not deadline_ms:
        return None
    now_wall = now_wall or datetime.now(UTC)
    now_mono = time.monotonic() if now_mono is None else now_mono
    created = state.created_at
    if created is None:
        return now_mono + deadline_ms / 1000
    if created.tzinfo is None:
        created = created.replace(tzinfo=UTC)
    suspended_ms = state.suspended_total_ms(now_wall)
    elapsed_ms = (now_wall - created).total_seconds() * 1000 - suspended_ms
    remaining_ms = deadline_ms - max(elapsed_ms, 0.0)
    return now_mono + max(remaining_ms, 0) / 1000


@dataclass
class NodeRuntime:
    status: str = "PENDING"
    attempt: int = 0
    output: dict[str, Any] | None = None
    token_used: int = 0
    error_code: str | None = None
    retry_count: int = 0
    node_type: str | None = None


@dataclass
class ExecutionState:
    execution_id: uuid.UUID
    seed: str
    status: str = "PENDING"
    version: int = 0
    variables: dict[str, Any] = field(default_factory=dict)
    nodes: dict[str, NodeRuntime] = field(default_factory=dict)
    token_used: int = 0
    steps_used: int = 0
    result: dict[str, Any] | None = None
    error_code: str | None = None
    events_since_checkpoint: int = 0
    lease_lost: bool = False  # 租约丢失标记：置位后禁止再写事件
    # 仅本轮 writer 的运行时字段，不从历史事件折叠；每次取得租约后重新赋值。
    fencing_token: int | None = None
    # ExecutionCreated 的落库时间。deadline 必须按「执行创建」而非「本次 worker 启动」
    # 计算，否则崩溃恢复会把总超时窗口重置，长跑流程可被无限续命。
    created_at: datetime | None = None
    # 兼容旧事件流：ExecutionCreated 尚未携带 initialVariables 时，恢复入口把
    # ExecuteRequest.initial_variables 作为折叠起点，后续 CheckpointCreated 仍会覆盖。
    _initial_variables_fallback: dict[str, Any] | None = field(default=None, repr=False)
    # 人工审批挂起累计时长（毫秒）：执行总时限只计算实际运行时间，不把等待审批
    # 的时间算进去。由 GateSuspended/GateResolved 事件时间戳折叠得到。
    suspended_ms: float = 0.0
    _gate_suspended_at: dict[str, datetime] = field(default_factory=dict, repr=False)
    # 步数账本的进程内预定/已计数节点集合。steps_used 由 NODE_STARTED
    # 事件折叠（每节点只计一次），不再依赖 checkpoint 快照；预定集合仅用于在
    # NodeStarted 落库前同步扣减，避免并行节点同时通过 maxSteps 检查。
    _step_reserved_nodes: set[str] = field(default_factory=set)
    _step_counted_nodes: set[str] = field(default_factory=set)

    def reserve_step(self, node_key: str, limit: int) -> bool:
        """NodeStarted 之前原子预占一步；重入/恢复已计数的节点不重复占用。

        调用方不得在检查与登记之间 await（单事件循环下即原子）。
        """
        if node_key in self._step_counted_nodes or node_key in self._step_reserved_nodes:
            return True
        if self.steps_used >= limit:
            return False
        self.steps_used += 1
        self._step_reserved_nodes.add(node_key)
        return True

    def suspended_total_ms(self, now_wall: datetime | None = None) -> float:
        """累计挂起时长（毫秒）：已结束区间 + 尚未 GateResolved 的进行中区间。

        进程在审批等待期间重启时，事件流里只有 GateSuspended；这段挂起仍在
        消耗「时间」，但不应该消耗执行预算，因此按到当前时刻计入。
        """
        total = max(self.suspended_ms, 0.0)
        now = now_wall or datetime.now(UTC)
        if now.tzinfo is None:
            now = now.replace(tzinfo=UTC)
        for started in self._gate_suspended_at.values():
            start_at = started if started.tzinfo is not None else started.replace(tzinfo=UTC)
            delta_ms = (now - start_at).total_seconds() * 1000
            if delta_ms > 0:
                total += delta_ms
        return total

    def node(self, key: str) -> NodeRuntime:
        return self.nodes.setdefault(key, NodeRuntime())

    def completed_outputs(self) -> dict[str, dict[str, Any]]:
        return {
            k: n.output
            for k, n in self.nodes.items()
            if n.status == "SUCCEEDED" and n.output is not None
        }

    def node_statuses(self) -> dict[str, str]:
        return {k: n.status for k, n in self.nodes.items()}

    def apply(self, event: Event) -> None:
        self.version = event.aggregate_version
        if event.event_type == EventType.CHECKPOINT_CREATED:
            self.events_since_checkpoint = 0
            # 恢复时变量必须从 checkpoint 快照复原：transform/loop 改过的变量
            # 不能因为「只重放事件类型」而丢失（否则续跑会静默用回初始值）。
            # 就地更新而非重新绑定：NodeContext 持有 self.variables 的引用，
            # 重新绑定会让进行中的节点把结果写进旧字典（子工作流映射会丢）。
            snapshot = event.payload.get("variablesSnapshot")
            # snapshot is self.variables 的兜底：payload 若与聚合状态共享同一字典，
            # clear() 会先清空快照本身，复原就变成「把变量抹成空」。
            if isinstance(snapshot, dict) and snapshot is not self.variables:
                self.variables.clear()
                self.variables.update(snapshot)
            # steps_used 不再从 checkpoint 快照覆盖（旧实现崩溃在
            # 预占与 checkpoint 之间会丢计数，落在「已预占未完成」时又会重复计数）。
            # 它完全由 NODE_STARTED 事件折叠而来；checkpoint 里的 stepsUsed 仅作观测。
        elif event.event_type != EventType.OUTPUT_DELTA:
            # OUTPUT_DELTA 是纯展示层流式片段：每个 token 都可能落一条事件，
            # 不得计入检查点触发计数，否则流式输出会频繁写 checkpoint 与预算对账。
            self.events_since_checkpoint += 1

        et, p = event.event_type, event.payload
        if et == EventType.EXECUTION_CREATED:
            self.status = "PENDING"
            self.seed = p.get("executionSeed", self.seed)
            self.created_at = event.created_at
            initial_vars = p.get("initialVariables")
            if isinstance(initial_vars, dict):
                self.variables.clear()
                self.variables.update(initial_vars)
            elif self._initial_variables_fallback is not None:
                self.variables.clear()
                self.variables.update(self._initial_variables_fallback)
        elif et == EventType.EXECUTION_STARTED:
            self.status = "RUNNING"
        elif et == EventType.EXECUTION_COMPLETED:
            self.status = "SUCCEEDED"
            self.result = p.get("result")
            self.token_used = p.get("tokenUsed", self.token_used)
            self.steps_used = p.get("stepsUsed", self.steps_used)
        elif et == EventType.EXECUTION_FAILED:
            self.status = "FAILED"
            self.error_code = p.get("errorCode")
            self.token_used = p.get("tokenUsed", self.token_used)
            self.steps_used = p.get("stepsUsed", self.steps_used)
        elif et == EventType.EXECUTION_TIMED_OUT:
            self.status = "TIMED_OUT"
            self.error_code = "EXEC-DEADLINE_EXCEEDED"
            self.token_used = p.get("tokenUsed", self.token_used)
            self.steps_used = p.get("stepsUsed", self.steps_used)
        elif et == EventType.EXECUTION_CANCELLED:
            self.status = "CANCELLED"
            self.token_used = p.get("tokenUsed", self.token_used)
            self.steps_used = p.get("stepsUsed", self.steps_used)
        elif event.node_key is not None:
            if et == EventType.GATE_SUSPENDED:
                self._gate_suspended_at[event.node_key] = event.created_at
            elif et == EventType.GATE_RESOLVED:
                started = self._gate_suspended_at.pop(event.node_key, None)
                if started is not None:
                    start_at = (
                        started if started.tzinfo is not None else started.replace(tzinfo=UTC)
                    )
                    end_at = (
                        event.created_at
                        if event.created_at.tzinfo is not None
                        else event.created_at.replace(tzinfo=UTC)
                    )
                    delta_ms = (end_at - start_at).total_seconds() * 1000
                    if delta_ms > 0:
                        self.suspended_ms += delta_ms
            nr = self.node(event.node_key)
            if et == EventType.NODE_SCHEDULED:
                nr.status = "SCHEDULED"
                nr.attempt = p.get("attempt", 1)
                if isinstance(p.get("nodeType"), str):
                    nr.node_type = p["nodeType"]
            elif et == EventType.NODE_STARTED:
                nr.status = "RUNNING"
                nr.attempt = p.get("attempt", nr.attempt)
                # 步数以顶层节点的 NODE_STARTED 事件为准（每节点唯一计一次）；
                # 子图节点 key 形如 "<parent>#<idx>#<child>"（含 #）不占步数，与旧语义一致。
                # 实时路径的 reserve_step 已同步计入时，这里只消解预定，不再加一。
                had_reservation = event.node_key in self._step_reserved_nodes
                self._step_reserved_nodes.discard(event.node_key)
                if "#" not in event.node_key and event.node_key not in self._step_counted_nodes:
                    self._step_counted_nodes.add(event.node_key)
                    if not had_reservation:
                        self.steps_used += 1
            elif et == EventType.NODE_COMPLETED:
                nr.status = "SUCCEEDED"
                nr.output = p.get("output")
                nr.token_used += p.get("tokenUsed", 0)
                self.token_used += p.get("tokenUsed", 0)
                # 顶层 start/transform/subworkflow 会写变量；重放时从完成输出补回，
                # 这样「开始节点后、首个 checkpoint 前」崩溃也能恢复默认值与中间变量。
                if "#" not in event.node_key and nr.node_type in (
                    "start",
                    "transform",
                    "subworkflow",
                ):
                    out = p.get("output")
                    if isinstance(out, dict):
                        if nr.node_type == "start":
                            merged = out.get("variables")
                            if isinstance(merged, dict):
                                self.variables.update(merged)
                        else:
                            self.variables.update(out)
                # steps_used 已在 Scheduler._run_one 预占，此处不再重复计数
            elif et == EventType.NODE_FAILED:
                nr.status = "FAILED"
                nr.error_code = p.get("errorCode")
            elif et == EventType.NODE_RETRY_SCHEDULED:
                nr.retry_count += 1
            elif et == EventType.NODE_SKIPPED:
                nr.status = "SKIPPED"
            elif et in (EventType.NODE_SUSPENDED, EventType.GATE_SUSPENDED):
                nr.status = "SUSPENDED"
