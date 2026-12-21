"""tool 节点：参数渲染 → 授权校验 → ToolCommand（经连接器，稳定键幂等）。

连接器只有一条来源：gateway → connector-service。凭据只在 connector-service 解密，
引擎拿不到明文；未授权的 connectorId 在授权校验处直接拒绝。

幂等键改为稳定 (operationId, fingerprint)，attempt 级 callId 降级为诊断。
外部调用发出前先写 SIDE_EFFECT_INTENDED（write-ahead intent），成功/失败分别落
SIDE_EFFECT_COMPLETED / SIDE_EFFECT_UNKNOWN。崩溃恢复时按账本决策：已完成复用
结果不重放；非幂等且结果未知则硬停转人工；同键异参拒绝。
"""

from __future__ import annotations

from collections.abc import Callable
from typing import Any, Protocol

from ..commands.base import (
    CommandKind,
    CommandResult,
    IdempotencyCapability,
    digest_of,
    idempotency_key,
    make_attempt_id,
    make_call_id,
    make_fingerprint,
    make_operation_id,
)
from ..commands.idempotency import recovery_decision
from ..dsl.models import ToolNode
from ..errors import NeedsReconciliationError, PermanentNodeError, TransientNodeError
from ..events.types import EventType
from ..expression.template import render_mapping
from .base import NodeContext, NodeResult


class ToolConnector(Protocol):
    connector_id: str

    async def invoke(
        self,
        *,
        call_id: str,
        operation: str,
        params: dict[str, Any],
        timeout_ms: int,
        trace_id: str,
        space_id: str = "",
        mcp_method: str | None = None,
        capability: str | None = None,
    ) -> CommandResult: ...


class ConnectorRegistry:
    """按 connectorId 解析连接器，全部交给远端连接器服务。"""

    def __init__(
        self,
        remote_factory: Callable[[str], ToolConnector] | None = None,
    ) -> None:
        self._remote_factory = remote_factory
        # 缓存已创建的连接器实例：避免每次 resolve 新建 AsyncClient 造成句柄泄漏，
        # 并在关停时统一释放底层资源。
        self._cache: dict[str, ToolConnector] = {}

    def resolve(self, connector_id: str, authorized: frozenset[str]) -> ToolConnector:
        if connector_id not in authorized:
            raise PermanentNodeError(
                "CONN-FORBIDDEN-001",
                f"connector '{connector_id}' is not authorized for this execution",
            )
        cached = self._cache.get(connector_id)
        if cached is not None:
            return cached
        if self._remote_factory is not None:
            connector = self._remote_factory(connector_id)
        else:
            raise PermanentNodeError("CONN-NOT_FOUND-001", f"connector '{connector_id}' not found")
        self._cache[connector_id] = connector
        return connector

    async def aclose(self) -> None:
        """释放所有持有底层连接资源的连接器（如 httpx.AsyncClient）。"""
        for connector in self._cache.values():
            closer = getattr(connector, "aclose", None)
            if closer is not None:
                await closer()
        self._cache.clear()


class ToolExecutor:
    node_type = "tool"

    def __init__(self, connectors: ConnectorRegistry) -> None:
        self._connectors = connectors

    async def aclose(self) -> None:
        await self._connectors.aclose()

    async def execute(self, node: ToolNode, ctx: NodeContext) -> NodeResult:
        cfg = node.config
        params = render_mapping(cfg.params_mapping, ctx.template_context())
        connector = self._connectors.resolve(cfg.connector_id, ctx.authorized_connector_ids)

        # 身份分层：稳定 operationId + 参数 fingerprint 才是幂等键；
        # callId / attemptId 降级为诊断标识，与 attempt 绑定，不参与去重。
        operation_id = make_operation_id(ctx.execution_id, ctx.node_key)
        fingerprint = make_fingerprint(cfg.connector_id, cfg.operation, params)
        stable_key = idempotency_key(ctx.execution_id, ctx.node_key, fingerprint)
        call_id = make_call_id(ctx.execution_id, ctx.node_key, ctx.attempt)
        attempt_id = make_attempt_id(operation_id, ctx.attempt)
        capability = IdempotencyCapability(getattr(cfg, "idempotency", "KEY_BASED"))

        ledger = ctx.idempotency_ledger
        # 同键异参：同一 operationId 出现不同参数摘要，拒绝并告警（绝不复用错误结果）
        if ledger is not None:
            ledger.check_no_conflict(operation_id, fingerprint)
            decision = recovery_decision(ledger.lookup(stable_key), capability)
            if decision == "REUSE_RESULT":
                cached = ledger.lookup(stable_key)
                if cached is None or cached.result is None:
                    # 账本与决策不自洽：宁可硬失败，也不要把「无结果」当成成功返回
                    raise RuntimeError("REUSE_RESULT without a cached result")
                await ctx.emit_side_effect(
                    EventType.SIDE_EFFECT_COMPLETED,
                    {
                        "operationId": operation_id,
                        "fingerprint": fingerprint,
                        "idempotencyKey": stable_key,
                        "status": "REUSED",
                        "attempt": ctx.attempt,
                    },
                )
                return NodeResult(
                    output={
                        "result": cached.result,
                        "callId": call_id,
                        "idempotencyKey": stable_key,
                        "replayed": True,
                        "latencyMs": 0,
                    },
                    input_snapshot={
                        "connectorId": cfg.connector_id,
                        "operation": cfg.operation,
                        "params": params,
                        "idempotencyKey": stable_key,
                    },
                )
            if decision == "HALT":
                record = ledger.lookup(stable_key)
                status = record.status if record else "UNKNOWN"
                raise NeedsReconciliationError(
                    operation_id,
                    f"capability={capability.value}, status={status}",
                )
            if decision == "QUERY_FIRST":
                # 当前没有独立 resultQuery 协议：这里只完成「重放前检查事件账本」，
                # 随后以稳定键调用；connector-service 命中稳定键时返回首次结果，
                # 未命中仍可能执行。因此这不是完整的远端 query-first，文档不得再
                # 把它宣称为已实现的独立查询能力。
                pass

        # 意图先行（write-ahead intent）：落库成功后才允许发出外部调用。
        # 这是「任何已发生的外部调用都有稳定意图记录」的关键保证。
        await ctx.emit_side_effect(
            EventType.SIDE_EFFECT_INTENDED,
            {
                "operationId": operation_id,
                "fingerprint": fingerprint,
                "idempotencyKey": stable_key,
                "connectorId": cfg.connector_id,
                "tool": cfg.operation,
                "paramsHash": digest_of(params),
                "capability": capability.value,
                "callId": call_id,
                "attemptId": attempt_id,
                "attempt": ctx.attempt,
                "status": "INTENDED",
            },
        )
        await ctx.emit(
            EventType.COMMAND_ISSUED,
            {
                "callId": call_id,
                "idempotencyKey": stable_key,
                "operationId": operation_id,
                "fingerprint": fingerprint,
                "kind": str(CommandKind.TOOL),
                "connectorId": cfg.connector_id,
                "operation": cfg.operation,
                "requestDigest": digest_of(params),
                "attempt": ctx.attempt,
            },
        )
        timeout_ms = node.timeout_ms or 30_000
        try:
            # 传稳定键给连接器：即便 attempt 递增，服务端仍按同一键去重。
            result = await connector.invoke(
                call_id=stable_key,
                operation=cfg.operation,
                params=params,
                timeout_ms=timeout_ms,
                trace_id=ctx.trace_id,
                space_id=ctx.space_id,
                capability=capability.value,
            )
        except TransientNodeError as exc:
            await ctx.emit_side_effect(
                EventType.SIDE_EFFECT_UNKNOWN,
                {
                    "operationId": operation_id,
                    "fingerprint": fingerprint,
                    "idempotencyKey": stable_key,
                    "reason": exc.code,
                    "attempt": ctx.attempt,
                },
            )
            await ctx.emit(EventType.COMMAND_FAILED, {"callId": call_id, "errorCode": exc.code})
            raise

        if not result.ok:
            error_code = result.error_code or "TOOL-UNKNOWN"
            await ctx.emit_side_effect(
                EventType.SIDE_EFFECT_UNKNOWN if result.transient else EventType.COMMAND_FAILED,
                {
                    "operationId": operation_id,
                    "fingerprint": fingerprint,
                    "idempotencyKey": stable_key,
                    "reason": error_code,
                    "callId": call_id,
                    "errorCode": error_code,
                    "attempt": ctx.attempt,
                },
            )
            error_cls = TransientNodeError if result.transient else PermanentNodeError
            raise error_cls(error_code, "tool command failed")

        await ctx.emit_side_effect(
            EventType.SIDE_EFFECT_COMPLETED,
            {
                "operationId": operation_id,
                "fingerprint": fingerprint,
                "idempotencyKey": stable_key,
                "result": result.data,
                "resultRef": f"node_io://{ctx.node_key}/OUT",
                "status": "COMPLETED",
                "attempt": ctx.attempt,
            },
        )
        await ctx.emit(
            EventType.COMMAND_COMPLETED,
            {
                "callId": call_id,
                "idempotencyKey": stable_key,
                "responseDigest": digest_of(result.data),
                "latencyMs": result.latency_ms,
            },
        )
        return NodeResult(
            output={
                "result": result.data,
                "callId": call_id,
                "idempotencyKey": stable_key,
                "latencyMs": result.latency_ms,
            },
            input_snapshot={
                "connectorId": cfg.connector_id,
                "operation": cfg.operation,
                "params": params,
                "idempotencyKey": stable_key,
            },
        )
