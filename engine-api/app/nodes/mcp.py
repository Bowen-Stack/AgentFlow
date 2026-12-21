"""mcp 节点：MCP 非工具能力（resources/read、prompts/get），经连接器出网。

与 tool 节点同一条治理链路：授权校验 → 稳定 (operationId, fingerprint) 幂等 →
意图先行 → 事件成对 → 瞬时/永久分类。区别只在下发帧：mcpMethod 显式声明方法，
定位参数（uri / name+arguments）由配置渲染。tools/call 仍归 tool 节点，避免一个
节点类型承载两种语义。
"""

from __future__ import annotations

from typing import Any

from ..commands.base import (
    CommandKind,
    IdempotencyCapability,
    digest_of,
    idempotency_key,
    make_attempt_id,
    make_call_id,
    make_fingerprint,
    make_operation_id,
)
from ..commands.idempotency import recovery_decision
from ..dsl.models import McpNode
from ..errors import (
    BudgetExhaustedError,
    NeedsReconciliationError,
    PermanentNodeError,
    TransientNodeError,
)
from ..events.types import EventType
from ..expression.template import render_mapping
from .base import NodeContext, NodeResult, reserve_budget, settle_budget_quietly
from .tool import ConnectorRegistry


def _as_nonnegative_int(value: Any) -> int:
    if isinstance(value, bool):
        return 0
    try:
        parsed = int(value)
    except (TypeError, ValueError):
        return 0
    return max(parsed, 0)


def _sampling_usage(data: Any) -> tuple[dict[str, int] | None, int]:
    """解析 connector-service 回传的 MCP sampling 计量元数据。

    Java 侧在 `data.sampling` 中给出 {requests, promptTokens, completionTokens}；
    月度账本按 promptTokens + completionTokens 记 token（见 SamplingBudgetRecorder），
    引擎按同一口径计入节点/执行 tokenUsed，避免两边口径不一致。
    """
    if not isinstance(data, dict):
        return None, 0
    raw = data.get("sampling")
    if not isinstance(raw, dict):
        return None, 0
    requests = _as_nonnegative_int(raw.get("requests"))
    prompt = _as_nonnegative_int(raw.get("promptTokens"))
    completion = _as_nonnegative_int(raw.get("completionTokens"))
    total = prompt + completion
    if total == 0:
        total = _as_nonnegative_int(raw.get("totalTokens")) or _as_nonnegative_int(
            raw.get("tokens")
        )
    return {"requests": requests, "prompt": prompt, "completion": completion, "total": total}, total


# MCP server 发起 sampling 时连接器侧的单次调用上限（maxRequests × maxTokens，见
# McpConnectorClient）。节点在外呼前按这个上限预占执行预算，结束后按实际 sampling
# 用量结算：此前只在完成后 charge，既可能突破执行预算也未预占。
SAMPLING_RESERVE_TOKENS = 8 * 4096


class McpExecutor:
    node_type = "mcp"

    def __init__(self, connectors: ConnectorRegistry) -> None:
        self._connectors = connectors

    async def aclose(self) -> None:
        await self._connectors.aclose()

    async def execute(self, node: McpNode, ctx: NodeContext) -> NodeResult:
        cfg = node.config
        connector = self._connectors.resolve(cfg.connector_id, ctx.authorized_connector_ids)
        if cfg.capability == "resource":
            params = {"uri": render_mapping({"uri": cfg.uri or ""}, ctx.template_context())["uri"]}
            method = "resources/read"
            operation = params["uri"]
        else:
            arguments = render_mapping(cfg.arguments_mapping, ctx.template_context())
            params = {"name": cfg.prompt_name or "", "arguments": arguments}
            method = "prompts/get"
            operation = params["name"]

        # 稳定身份与 tool 节点同构：重试/恢复时 attempt 递增不改变发给连接器的
        # callId（连接器按它去重），attempt 级 callId 只用于诊断事件。
        operation_id = make_operation_id(ctx.execution_id, ctx.node_key)
        fingerprint = make_fingerprint(cfg.connector_id, f"mcp:{method}:{operation}", params)
        stable_key = idempotency_key(ctx.execution_id, ctx.node_key, fingerprint)
        call_id = make_call_id(ctx.execution_id, ctx.node_key, ctx.attempt)
        attempt_id = make_attempt_id(operation_id, ctx.attempt)
        capability = IdempotencyCapability(getattr(cfg, "idempotency", "KEY_BASED"))

        ledger = ctx.idempotency_ledger
        if ledger is not None:
            ledger.check_no_conflict(operation_id, fingerprint)
            decision = recovery_decision(ledger.lookup(stable_key), capability)
            if decision == "REUSE_RESULT":
                cached = ledger.lookup(stable_key)
                if cached is None or cached.result is None:
                    raise RuntimeError("REUSE_RESULT without a cached result")
                usage, tokens = _sampling_usage(cached.result)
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
                reused_output: dict[str, Any] = {
                    "result": cached.result,
                    "callId": call_id,
                    "idempotencyKey": stable_key,
                    "replayed": True,
                    "latencyMs": 0,
                    "tokenUsage": {
                        "prompt": usage["prompt"] if usage is not None else 0,
                        "completion": usage["completion"] if usage is not None else 0,
                        "total": tokens,
                    },
                }
                return NodeResult(
                    output=reused_output,
                    input_snapshot={
                        "connectorId": cfg.connector_id,
                        "capability": cfg.capability,
                        "params": params,
                        "idempotencyKey": stable_key,
                    },
                    token_used=tokens,
                    unreserved_tokens=tokens > 0,
                    sampling_token_used=tokens,
                )
            if decision == "HALT":
                record = ledger.lookup(stable_key)
                status = record.status if record else "UNKNOWN"
                raise NeedsReconciliationError(
                    operation_id, f"capability={capability.value}, status={status}"
                )

        #  / MCP 调用可能触发 server 侧 sampling（外部计费）。外呼前按单次
        # 上限预占执行预算，额度不足直接硬停止；调用结束后按实际 sampling 用量结算。
        sampling_grant: int | None = None
        if ctx.policy.token_budget is not None and ctx.budget is not None:
            sampling_grant = await reserve_budget(
                ctx.budget,
                ctx.execution_id,
                ctx.policy.token_budget,
                SAMPLING_RESERVE_TOKENS,
                generation=ctx.fencing_token,
            )
            if sampling_grant < 0:
                raise BudgetExhaustedError(
                    f"token budget {ctx.policy.token_budget} exhausted before "
                    f"node '{ctx.node_key}'"
                )
        await ctx.emit_side_effect(
            EventType.SIDE_EFFECT_INTENDED,
            {
                "operationId": operation_id,
                "fingerprint": fingerprint,
                "idempotencyKey": stable_key,
                "connectorId": cfg.connector_id,
                "tool": f"mcp:{method}",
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
                "operation": operation,
                "mcpMethod": method,
                "requestDigest": digest_of(params),
                "attempt": ctx.attempt,
            },
        )
        timeout_ms = node.timeout_ms or 30_000
        try:
            result = await connector.invoke(
                call_id=stable_key,
                operation=operation,
                params=params,
                timeout_ms=timeout_ms,
                trace_id=ctx.trace_id,
                space_id=ctx.space_id,
                mcp_method=method,
                capability=capability.value,
            )
        except TransientNodeError as exc:
            await settle_budget_quietly(
                ctx.budget,
                ctx.execution_id,
                sampling_grant,
                0,
                node_key=ctx.node_key,
                generation=ctx.fencing_token,
            )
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
        except BaseException:
            await settle_budget_quietly(
                ctx.budget,
                ctx.execution_id,
                sampling_grant,
                0,
                node_key=ctx.node_key,
                generation=ctx.fencing_token,
            )
            raise

        if not result.ok:
            await settle_budget_quietly(
                ctx.budget,
                ctx.execution_id,
                sampling_grant,
                0,
                node_key=ctx.node_key,
                generation=ctx.fencing_token,
            )
            error_code = result.error_code or "MCP-UNKNOWN"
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
            raise error_cls(error_code, "mcp command failed")

        usage, tokens = _sampling_usage(result.data)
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
        completed_payload: dict[str, Any] = {
            "callId": call_id,
            "idempotencyKey": stable_key,
            "responseDigest": digest_of(result.data),
            "latencyMs": result.latency_ms,
            "tokenUsed": tokens,
        }
        if usage is not None:
            completed_payload["samplingRequests"] = usage["requests"]
        await ctx.emit(
            EventType.COMMAND_COMPLETED,
            completed_payload,
        )
        # 结算必须在 COMMAND_COMPLETED 之后（与 llm 节点同序）：COMMAND_COMPLETED 的
        # emit 可能触发 checkpoint 的 reconcile，而 reconcile 在「无在途预占」时会用
        # state.token_used 覆盖 Redis 键。若先 settle 再 emit，inflight 已归零而
        # state.token_used 尚未累加 NODE_COMPLETED 的 token，键会被错误清零。
        await settle_budget_quietly(
            ctx.budget,
            ctx.execution_id,
            sampling_grant,
            tokens,
            node_key=ctx.node_key,
            generation=ctx.fencing_token,
        )
        output: dict[str, Any] = {
            "result": result.data,
            "callId": call_id,
            "idempotencyKey": stable_key,
            "latencyMs": result.latency_ms,
            "tokenUsage": {
                "prompt": usage["prompt"] if usage is not None else 0,
                "completion": usage["completion"] if usage is not None else 0,
                "total": tokens,
            },
        }
        return NodeResult(
            output=output,
            input_snapshot={
                "connectorId": cfg.connector_id,
                "capability": cfg.capability,
                "params": params,
            },
            token_used=tokens,
            unreserved_tokens=False,
            sampling_token_used=tokens,
        )
