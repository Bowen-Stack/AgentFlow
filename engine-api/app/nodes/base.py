"""节点执行上下文与结果。节点执行器只发 Command、返回 NodeResult，不直接做副作用。"""

from __future__ import annotations

import hashlib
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


async def settle_budget_quietly(
    budget: Any,
    execution_id: uuid.UUID,
    grant: int | None,
    actual: int,
    *,
    node_key: str = "",
) -> None:
    """结算预占并把账本异常降级为告警。

    清理逻辑（取消、超时、节点失败）不得因为 Redis 抖动覆盖真正的失败/取消原因。
    """
    if budget is None or grant is None:
        return
    try:
        await budget.settle(execution_id, grant, actual)
    except Exception as exc:
        logger.warning(
            "budget settle failed execution=%s node=%s grant=%s actual=%s: %s",
            execution_id,
            node_key,
            grant,
            actual,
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
