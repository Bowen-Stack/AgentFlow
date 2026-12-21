"""节点执行上下文与结果。节点执行器只发 Command、返回 NodeResult，不直接做副作用。"""

from __future__ import annotations

import hashlib
import inspect
import logging
import random
import time
import uuid
from collections.abc import Awaitable, Callable
from dataclasses import dataclass, field
from typing import TYPE_CHECKING, Any

if TYPE_CHECKING:
    from ..commands.idempotency import IdempotencyLedger
    from ..dsl.models import VariableSpec
    from ..events.types import Event
    from ..governance.budget import BudgetLedger
    from .subgraph import SubgraphRunner

logger = logging.getLogger(__name__)

EmitFn = Callable[..., Awaitable["Event"]]  # (event_type, payload, *, node_key=None)


def _accepts_kwarg(fn: Any, name: str) -> bool:
    try:
        params = inspect.signature(fn).parameters
    except (TypeError, ValueError):
        return False
    if name in params:
        return True
    return any(p.kind is inspect.Parameter.VAR_KEYWORD for p in params.values())


async def reserve_budget(
    budget: Any,
    execution_id: uuid.UUID,
    limit: int,
    requested: int,
    *,
    generation: int | None = None,
) -> int:
    """调用预算预占；预算实现支持 generation 时带上当前租约代次（兼容测试替身）。"""
    if generation is not None and _accepts_kwarg(budget.reserve, "generation"):
        return await budget.reserve(execution_id, limit, requested, generation=generation)
    return await budget.reserve(execution_id, limit, requested)


async def reconcile_budget(
    budget: Any,
    execution_id: uuid.UUID,
    used: int,
    *,
    generation: int | None = None,
    reset_inflight: bool = False,
) -> Any:
    """调用预算对账；预算实现支持 generation 时带上当前租约代次。"""
    kwargs: dict[str, Any] = {}
    if reset_inflight:
        kwargs["reset_inflight"] = True
    if generation is not None and _accepts_kwarg(budget.reconcile, "generation"):
        kwargs["generation"] = generation
    return await budget.reconcile(execution_id, used, **kwargs)


async def charge_budget_quietly(
    budget: Any,
    execution_id: uuid.UUID,
    tokens: int,
    *,
    node_key: str = "",
    generation: int | None = None,
    limit: int | None = None,
) -> None:
    """把已在外部发生、未预先预占的用量（如 MCP sampling）记入执行预算账本。

    预算实现没有 charge 方法时跳过（兼容测试替身）；失败记 ERROR，不阻断已成功的节点，
    事件流里的 tokenUsed 会在后续 checkpoint / 接管对账时收敛。
    """
    if budget is None or tokens <= 0:
        return
    charge = getattr(budget, "charge", None)
    if not callable(charge):
        return
    try:
        kwargs: dict[str, Any] = {}
        if generation is not None and _accepts_kwarg(charge, "generation"):
            kwargs["generation"] = generation
        if limit is not None and _accepts_kwarg(charge, "limit"):
            kwargs["limit"] = limit
        await charge(execution_id, tokens, **kwargs)
    except Exception as exc:
        logger.error(
            "budget charge failed execution=%s node=%s tokens=%s error=%s: %s",
            execution_id,
            node_key,
            tokens,
            type(exc).__name__,
            exc,
        )


async def settle_budget_quietly(
    budget: Any,
    execution_id: uuid.UUID,
    grant: int | None,
    actual: int,
    *,
    node_key: str = "",
    generation: int | None = None,
) -> None:
    """结算预占；账本异常显式记为 ERROR，不覆盖真正的失败/取消原因。

    结算失败不能再静默降级为一行 warning：过期代次的写入由 BudgetLedger 丢弃，
    真正的基础设施失败在这里留下 ERROR（事件流里的 tokenUsed 仍会在后续
    checkpoint / 接管对账时收敛）。
    """
    if budget is None or grant is None:
        return
    try:
        if generation is not None and _accepts_kwarg(budget.settle, "generation"):
            await budget.settle(execution_id, grant, actual, generation=generation)
        else:
            await budget.settle(execution_id, grant, actual)
    except Exception as exc:
        logger.error(
            "budget settle failed execution=%s node=%s grant=%s actual=%s error=%s: %s",
            execution_id,
            node_key,
            grant,
            actual,
            type(exc).__name__,
            exc,
        )


@dataclass(frozen=True)
class Policy:
    token_budget: int | None = None
    max_steps: int | None = None
    deadline_ms: int | None = None


@dataclass
class NodeResult:
    output: dict[str, Any]
    input_snapshot: dict[str, Any] | None = None
    token_used: int = 0
    # True 表示 token_used 来自外部已发生但引擎未预先预占的用量（如 MCP sampling）：
    # NodeRunner 会在 NodeCompleted 落库、状态计入后再补记到执行预算账本。
    unreserved_tokens: bool = False
    # 节点 token_used 中属于 MCP sampling 的部分（promptTokens + completionTokens）：
    # NodeRunner 写入 NodeCompleted 顶层字段 samplingTokenUsed，供控制面投影/账本排除
    # 连接器侧已直接记账的 sampling 用量。None 表示该节点类型无此字段。
    sampling_token_used: int | None = None


@dataclass
class NodeContext:
    execution_id: uuid.UUID
    node_key: str
    attempt: int
    seed: str
    trace_id: str
    variables: dict[str, Any]
    variables_spec: dict[str, VariableSpec]
    outputs: dict[str, dict[str, Any]]  # 已完成节点 key → output
    node_statuses: dict[str, str]
    policy: Policy
    budget: BudgetLedger | None
    emit: EmitFn
    authorized_connector_ids: frozenset[str] = field(default_factory=frozenset)
    space_id: str = ""
    now: Callable[[], float] = time.monotonic
    # 子图执行入口（loop/parallel/subworkflow 用）；由 NodeRunner 装配，普通节点为 None
    subgraph: SubgraphRunner | None = None
    # 幂等账本：由 NodeRunner 在恢复时从事件流折叠装配；节点据此决定是否重放副作用。
    # None 表示未启用（例如直接调用节点的旧测试），此时节点退化为原有行为。
    idempotency_ledger: IdempotencyLedger | None = None
    # 是否为崩溃恢复后的执行（决定要不要在调用外部副作用前查账本）
    resumed: bool = False
    # 当前执行器租约代次（fencing token），用于预算写入防旧进程覆盖；None 表示不启用
    fencing_token: int | None = None

    def template_context(self) -> dict[str, Any]:
        return {
            "vars": self.variables,
            "nodes": {
                k: {"output": v, "status": self.node_statuses.get(k, "UNKNOWN")}
                for k, v in self.outputs.items()
            },
        }

    async def emit_side_effect(
        self,
        event_type: Any,
        payload: dict[str, Any],
        *,
        node_key: str | None = None,
    ) -> Any:
        """落副作用事件，成功后同步更新进程内幂等账本（同一进程重试也能识别）。"""
        if node_key is None:
            event = await self.emit(event_type, payload)
        else:
            event = await self.emit(event_type, payload, node_key=node_key)
        apply_payload = getattr(self.idempotency_ledger, "apply_payload", None)
        if callable(apply_payload):
            apply_payload(event_type, payload)
        return event

    def derived_seed(self) -> str:
        """确定性随机种子：executionSeed + nodeKey + attempt。"""
        return hashlib.sha256(f"{self.seed}|{self.node_key}|{self.attempt}".encode()).hexdigest()

    def rng(self) -> random.Random:
        return random.Random(self.derived_seed())  # noqa: S311
