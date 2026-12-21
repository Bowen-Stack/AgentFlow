"""agent 节点：原生 tool calling 多步自治循环（模型自己决定调用哪个工具、调用几次）。

与 llm 节点（单次补全 + JSON schema）和 tool 节点（DAG 写死调用）的本质区别：
- 工具清单以 OpenAI `tools` 规范随请求下发，模型返回 `tool_calls`；
- 引擎按授权集合校验并真正调用对应连接器，把结果作为 `tool` 消息回灌；
- 循环直到模型给出最终文本（无 tool_calls）或达到 maxSteps；
- 每一步都受预算/超时/步数硬边界约束，工具调用走稳定键幂等与事件审计。

安全边界：
- 模型只能看到工具名/描述/参数 schema，看不到 connectorId 与 operation；
- 工具调用前必须通过授权校验（authorizedConnectorIds），越权是永久失败而非回给模型；
- 工具结果回灌前再过一遍 PII 脱敏；对话提示词沿用 llm 节点的 L2 脱敏与硬拒绝；
- 跨执行记忆按会话键哈希存 Redis，只保留 user/assistant 文本轮次。
"""

from __future__ import annotations

import asyncio
import json
import logging
import time
from functools import lru_cache
from typing import Any

import jsonschema

from ..commands.base import (
    CommandKind,
    CommandResult,
    IdempotencyCapability,
    digest_of,
    make_call_id,
    make_fingerprint,
    make_operation_id,
)
from ..commands.idempotency import (
    SideEffectConflict,
    idempotency_key_from_op,
    recovery_decision,
)
from ..commands.providers.model_capabilities import (
    REASONING_MIN_OUTPUT_TOKENS,
    is_reasoning_model,
)
from ..dsl.models import AgentNode
from ..errors import (
    BudgetExhaustedError,
    NeedsReconciliationError,
    PermanentNodeError,
    PiiBlockedError,
    TransientNodeError,
)
from ..events.types import EventType
from ..expression.template import render_template
from ..governance.pii import contains_pii, mask_text
from ..governance.tokenmeter import estimate_tokens
from ..governance.untrusted import prompt_template_context, wrap_untrusted
from ..memory import ConversationMemory
from .base import NodeContext, NodeResult, reserve_budget, settle_budget_quietly
from .tool import ConnectorRegistry

logger = logging.getLogger(__name__)

_TOOL_CONTENT_MAX_CHARS = 10_000


@lru_cache(maxsize=64)
def _compiled_validator(schema_json: str) -> jsonschema.Draft202012Validator | None:
    """Compile one tool argument schema once; invalid/non-object schemas are ignored."""

    try:
        schema = json.loads(schema_json)
    except (TypeError, ValueError):
        return None
    if not isinstance(schema, dict) or schema.get("type", "object") != "object":
        return None
    try:
        jsonschema.Draft202012Validator.check_schema(schema)
    except jsonschema.SchemaError:
        return None
    return jsonschema.Draft202012Validator(schema)


def _schema_error(
    schema: dict[str, Any] | None, args: dict[str, Any], *, fail_open: bool = False
) -> str | None:
    """校验模型工具参数；schema 非法默认拒绝，避免把声明错误 silently 当成无约束。"""

    if not schema:
        return None
    try:
        key = json.dumps(schema, sort_keys=True, ensure_ascii=False, default=str)
    except (TypeError, ValueError):
        return "invalid parametersSchema" if not fail_open else None
    validator = _compiled_validator(key)
    if validator is None:
        return "invalid parametersSchema" if not fail_open else None
    error = next(iter(validator.iter_errors(args)), None)
    if error is None:
        return None
    path = "/".join(str(part) for part in error.absolute_path) or "$"
    return f"tool arguments do not match parametersSchema at {path}"


class AgentExecutor:
    node_type = "agent"

    def __init__(
        self,
        providers: dict[str, Any],
        connector_llms: Any | None = None,
        connectors: ConnectorRegistry | None = None,
        memory: ConversationMemory | None = None,
        schema_fail_open: bool = False,
        max_parallel_tool_calls: int = 4,
        max_total_tool_calls: int = 32,
    ) -> None:
        self._providers = providers
        self._connector_llms = connector_llms
        self._connectors = connectors
        self._memory = memory
        self._schema_fail_open = schema_fail_open
        self._max_parallel_tool_calls = max(1, int(max_parallel_tool_calls))
        self._max_total_tool_calls = max(1, int(max_total_tool_calls))

    def _provider_for(self, cfg: Any, authorized: frozenset[str]) -> Any:
        if cfg.connection_id:
            if cfg.connection_id not in authorized:
                raise PermanentNodeError(
                    "CONN-FORBIDDEN-001",
                    f"connector '{cfg.connection_id}' is not authorized for this execution",
                )
            if self._connector_llms is None:
                raise PermanentNodeError(
                    "LLM-CONNECTION-001", "connector-backed models are not enabled"
                )
            provider = self._connector_llms.for_connection(cfg.connection_id)
        else:
            provider = self._providers.get(cfg.provider)
            if provider is None:
                raise PermanentNodeError("LLM-PROVIDER-001", f"unknown provider '{cfg.provider}'")
        if not callable(getattr(provider, "chat_with_tools", None)):
            # 连接器代理路径只支持单轮 chat；静默降级为单轮会悄悄丢掉 Agent 能力，
            # 这里显式失败并指向可用配置。
            raise PermanentNodeError(
                "AGENT-TOOLCALL-UNSUPPORTED-001",
                "provider does not support native tool calling; use a direct openai-compatible "
                "provider for agent nodes",
            )
        return provider

    async def aclose(self) -> None:
        for provider in self._providers.values():
            closer = getattr(provider, "aclose", None)
            if closer is not None:
                await closer()
        closer = getattr(self._connector_llms, "aclose", None)
        if closer is not None:
            await closer()

    async def execute(self, node: AgentNode, ctx: NodeContext) -> NodeResult:
        cfg = node.config
        tctx = ctx.template_context()
        prompt_tctx = prompt_template_context(tctx)
        user_prompt = render_template(cfg.user_prompt_template, prompt_tctx)
        # 会话记忆里存脱敏后的原始用户文本（不存包裹标签），注入下一轮提示词时再统一包裹。
        memory_user_prompt = mask_text(render_template(cfg.user_prompt_template, tctx)).masked
        system = render_template(cfg.system_prompt, prompt_tctx) if cfg.system_prompt else None

        # 与 llm 节点同口径的 PII 第二层：先脱敏，再硬检残留。
        masked = mask_text(user_prompt)
        user_prompt = masked.masked
        if system is not None:
            system = mask_text(system).masked
        if masked.count:
            logger.info(
                "agent pii layer-2 masked categories=%s count=%d execution=%s",
                ",".join(masked.categories),
                masked.count,
                ctx.execution_id,
            )
        if contains_pii(user_prompt) or (system is not None and contains_pii(system)):
            raise PiiBlockedError()

        provider = self._provider_for(cfg, ctx.authorized_connector_ids)
        tool_specs = [
            {
                "type": "function",
                "function": {
                    "name": spec.name,
                    "description": spec.description,
                    "parameters": spec.parameters_schema,
                },
            }
            for spec in cfg.tools
        ]
        tools_by_name = {spec.name: spec for spec in cfg.tools}

        session_key = render_template(cfg.memory_key, tctx).strip() if cfg.memory_key else ""
        if session_key:
            # 会话键必须带租户坐标：不同 space 用同一 memoryKey 模板也不能共用记忆；
            # 缺失 space_id 时保守禁用记忆（fail-closed），不退化成全局共享键。
            session_key = f"{ctx.space_id}:{session_key}" if ctx.space_id else ""
        history: list[dict[str, Any]] = []
        if session_key and self._memory is not None and cfg.memory_window > 0:
            history = await self._memory.load(session_key, max_messages=cfg.memory_window * 2)
            # 历史也过一遍脱敏，并按会话记忆不可信内容包裹，防止旧数据或外部写入绕过 L2。
            history = [
                {
                    "role": m["role"],
                    "content": wrap_untrusted(
                        mask_text(m["content"]).masked, source=f"memory:{m['role']}"
                    ),
                }
                for m in history
                if m.get("role") in ("user", "assistant") and isinstance(m.get("content"), str)
            ]

        messages: list[dict[str, Any]] = []
        if system:
            messages.append({"role": "system", "content": system})
        messages.extend(history)
        messages.append({"role": "user", "content": user_prompt})

        started = time.monotonic()
        total_tokens = 0
        tool_trace: list[dict[str, Any]] = []
        total_tool_calls = 0
        tool_sem = asyncio.Semaphore(self._max_parallel_tool_calls)
        final_text = ""
        resolved_model = cfg.model
        finish_reason = ""
        steps = 0

        for step in range(1, cfg.max_steps + 1):
            steps = step
            reasoning_adjusted = (
                is_reasoning_model(cfg.model) and cfg.max_tokens < REASONING_MIN_OUTPUT_TOKENS
            )
            configured_max = (
                min(REASONING_MIN_OUTPUT_TOKENS, 32_000) if reasoning_adjusted else cfg.max_tokens
            )
            call_max_tokens = configured_max

            # 每步独立预占/结算，预算不足时在调用模型之前硬停。
            grant: int | None = None
            prompt_est = estimate_tokens(json.dumps(messages, ensure_ascii=False))
            if ctx.policy.token_budget is not None and ctx.budget is not None:
                grant = await reserve_budget(
                    ctx.budget,
                    ctx.execution_id,
                    ctx.policy.token_budget,
                    prompt_est + call_max_tokens,
                    generation=ctx.fencing_token,
                )
                if grant < 0:
                    raise BudgetExhaustedError(
                        f"token budget {ctx.policy.token_budget} exhausted before agent "
                        f"'{ctx.node_key}' step {step}"
                    )
                call_max_tokens = min(call_max_tokens, grant - prompt_est)
                if call_max_tokens < 1:
                    await settle_budget_quietly(
                        ctx.budget,
                        ctx.execution_id,
                        grant,
                        0,
                        node_key=ctx.node_key,
                        generation=ctx.fencing_token,
                    )
                    raise BudgetExhaustedError(
                        f"token budget {ctx.policy.token_budget} cannot cover prompt "
                        f"for agent '{ctx.node_key}' step {step}"
                    )

            call_id = f"{make_call_id(ctx.execution_id, ctx.node_key, ctx.attempt)}/s{step}"
            # 外部模型调用标识跨 attempt 稳定（同一节点同一步骤），重试/恢复不改 identity。
            provider_call_id = f"{make_operation_id(ctx.execution_id, ctx.node_key)}/s{step}"
            await ctx.emit(
                EventType.COMMAND_ISSUED,
                {
                    "callId": call_id,
                    "kind": str(CommandKind.LLM),
                    "model": cfg.model,
                    "step": step,
                    "messageCount": len(messages),
                    "toolCount": len(tool_specs),
                    "maxTokens": call_max_tokens,
                    "attempt": ctx.attempt,
                    "requestDigest": digest_of(
                        {"messages": messages, "tools": [s.name for s in cfg.tools]}
                    ),
                },
            )
            seed = f"{ctx.derived_seed()}:{step}"
            try:
                result: CommandResult = await provider.chat_with_tools(
                    model=cfg.model,
                    messages=messages,
                    tools=tool_specs,
                    tool_choice=cfg.tool_choice,
                    temperature=cfg.temperature,
                    max_tokens=call_max_tokens,
                    seed=seed,
                    trace_id=ctx.trace_id,
                    call_id=provider_call_id,
                    space_id=ctx.space_id,
                )
            except TransientNodeError as exc:
                await settle_budget_quietly(
                    ctx.budget,
                    ctx.execution_id,
                    grant,
                    0,
                    node_key=ctx.node_key,
                    generation=ctx.fencing_token,
                )
                await ctx.emit(
                    EventType.COMMAND_FAILED,
                    {"callId": call_id, "step": step, "errorCode": exc.code},
                )
                raise
            except Exception as exc:
                await settle_budget_quietly(
                    ctx.budget,
                    ctx.execution_id,
                    grant,
                    0,
                    node_key=ctx.node_key,
                    generation=ctx.fencing_token,
                )
                await ctx.emit(
                    EventType.COMMAND_FAILED,
                    {"callId": call_id, "step": step, "errorCode": "LLM-UPSTREAM-001"},
                )
                raise TransientNodeError("LLM-UPSTREAM-001", str(exc)[:200]) from exc
            except BaseException:
                await settle_budget_quietly(
                    ctx.budget,
                    ctx.execution_id,
                    grant,
                    0,
                    node_key=ctx.node_key,
                    generation=ctx.fencing_token,
                )
                raise

            if not result.ok:
                await settle_budget_quietly(
                    ctx.budget,
                    ctx.execution_id,
                    grant,
                    0,
                    node_key=ctx.node_key,
                    generation=ctx.fencing_token,
                )
                code = result.error_code or "LLM-UNKNOWN"
                await ctx.emit(
                    EventType.COMMAND_FAILED,
                    {"callId": call_id, "step": step, "errorCode": code},
                )
                error_cls = TransientNodeError if result.transient else PermanentNodeError
                raise error_cls(code, "agent model call failed")

            await settle_budget_quietly(
                ctx.budget,
                ctx.execution_id,
                grant,
                result.token_usage,
                node_key=ctx.node_key,
                generation=ctx.fencing_token,
            )
            total_tokens += result.token_usage
            resolved_model = str(result.extra.get("model") or cfg.model)
            data = result.data or {}
            content = str(data.get("content") or "")
            raw_calls = data.get("toolCalls") if isinstance(data.get("toolCalls"), list) else []
            finish_reason = str(data.get("finishReason") or "")
            await ctx.emit(
                EventType.COMMAND_COMPLETED,
                {
                    "callId": call_id,
                    "step": step,
                    "responseDigest": digest_of(data),
                    "tokenUsed": result.token_usage,
                    "latencyMs": result.latency_ms,
                    "model": resolved_model,
                    "toolCallCount": len(raw_calls),
                },
            )

            if not raw_calls:
                final_text = content
                break

            # 模型请求工具：先把 assistant(tool_calls) 原样入历史，再并行执行同一步的多个
            # 工具调用；结果按原调用顺序回灌，保证消息序列确定且可复现。
            pending = [
                (
                    idx,
                    str(tc.get("id") or f"call_{idx}"),
                    str(tc.get("name") or ""),
                    tc.get("arguments") or "{}",
                )
                for idx, tc in enumerate(raw_calls)
                if isinstance(tc, dict)
            ]
            messages.append(
                {
                    "role": "assistant",
                    "content": content,
                    "tool_calls": [
                        {
                            "id": call_ref,
                            "type": "function",
                            "function": {"name": name, "arguments": str(raw_args)},
                        }
                        for _idx, call_ref, name, raw_args in pending
                    ],
                }
            )
            total_tool_calls += len(pending)
            if total_tool_calls > self._max_total_tool_calls:
                raise PermanentNodeError(
                    "AGENT-TOOL_LIMIT-001",
                    f"agent '{ctx.node_key}' exceeded max total tool calls "
                    f"({self._max_total_tool_calls})",
                )

            async def _bounded_tool_call(
                idx: int,
                name: str,
                raw_args: Any,
                *,
                _step: int = step,
                _sem: asyncio.Semaphore = tool_sem,
            ) -> tuple[dict[str, Any], str]:
                async with _sem:
                    return await self._run_tool_call(
                        name=name,
                        raw_args=raw_args,
                        tools_by_name=tools_by_name,
                        ctx=ctx,
                        step=_step,
                        index=idx,
                        node_timeout_ms=node.timeout_ms,
                    )

            outcomes = await asyncio.gather(
                *(
                    _bounded_tool_call(idx, name, raw_args)
                    for idx, _call_ref, name, raw_args in pending
                ),
                return_exceptions=True,
            )
            failure: BaseException | None = None
            for (_idx, call_ref, name, raw_args), outcome in zip(pending, outcomes, strict=True):
                if isinstance(outcome, BaseException):
                    # 所有调用都已跑完再上抛，避免兄弟调用留下半截事件；
                    # 保留首个异常（通常是授权/对账类硬失败）作为节点失败原因。
                    failure = failure or outcome
                    continue
                trace_item, tool_content = outcome
                trace_entry = {"step": step, "toolCallId": call_ref, **trace_item}
                if "arguments" not in trace_entry:
                    try:
                        parsed_args = (
                            json.loads(raw_args) if isinstance(raw_args, str) else raw_args
                        )
                    except (TypeError, ValueError):
                        parsed_args = None
                    trace_entry["arguments"] = (
                        parsed_args if isinstance(parsed_args, dict) else None
                    )
                tool_trace.append(trace_entry)
                # 工具结果回灌模型前再次脱敏，并包进统一不可信边界：外部内容只能当数据读。
                # 工具名来自模型返回，wrap_untrusted 会清洗 source 属性，不能破坏包裹结构。
                masked_tool_text = mask_text(tool_content).masked[:_TOOL_CONTENT_MAX_CHARS]
                messages.append(
                    {
                        "role": "tool",
                        "tool_call_id": call_ref,
                        "content": wrap_untrusted(masked_tool_text, source=f"tool:{name}"),
                    }
                )
            if failure is not None:
                raise failure
        else:
            raise PermanentNodeError(
                "AGENT-MAX_STEPS-001",
                f"agent '{ctx.node_key}' exceeded maxSteps={cfg.max_steps} without a final answer",
            )

        if session_key and self._memory is not None and cfg.memory_window > 0:
            await self._memory.append(
                session_key,
                [
                    {"role": "user", "content": memory_user_prompt},
                    {"role": "assistant", "content": final_text},
                ],
                max_messages=cfg.memory_window * 2,
            )

        latency_ms = int((time.monotonic() - started) * 1000)
        output = {
            "text": final_text,
            "steps": steps,
            "toolCalls": tool_trace,
            "finishReason": finish_reason,
            "tokenUsage": {"total": total_tokens},
            "model": resolved_model,
            "latencyMs": latency_ms,
        }
        if resolved_model != cfg.model:
            output["requestedModel"] = cfg.model
        return NodeResult(
            output=output,
            input_snapshot={
                "model": cfg.model,
                "system": system,
                "prompt": user_prompt,
                "toolNames": [s.name for s in cfg.tools],
                "maxSteps": cfg.max_steps,
                "memorySession": bool(session_key),
            },
            token_used=total_tokens,
        )

    async def _run_tool_call(
        self,
        *,
        name: str,
        raw_args: Any,
        tools_by_name: dict[str, Any],
        ctx: NodeContext,
        step: int,
        index: int,
        node_timeout_ms: int | None,
    ) -> tuple[dict[str, Any], str]:
        """执行模型选定的一个工具调用，返回 (审计摘要, 回灌给模型的工具消息内容)。"""
        spec = tools_by_name.get(name)
        if spec is None:
            # 不认识的工具名是模型幻觉：作为工具错误回灌让它自行纠正，不升级为节点失败。
            return (
                {"name": name, "ok": False, "errorCode": "AGENT-UNKNOWN-TOOL-001"},
                json.dumps({"ok": False, "error": f"unknown tool '{name}'"}, ensure_ascii=False),
            )
        if isinstance(raw_args, dict):
            args: Any = raw_args
        else:
            try:
                args = json.loads(raw_args if isinstance(raw_args, str) else "{}")
            except (TypeError, ValueError):
                return (
                    {"name": name, "ok": False, "errorCode": "AGENT-BAD-ARGS-001"},
                    json.dumps(
                        {"ok": False, "error": "tool arguments are not valid JSON"},
                        ensure_ascii=False,
                    ),
                )
        if not isinstance(args, dict):
            return (
                {"name": name, "ok": False, "errorCode": "AGENT-BAD-ARGS-001"},
                json.dumps(
                    {"ok": False, "error": "tool arguments must be a JSON object"},
                    ensure_ascii=False,
                ),
            )
        schema_error = _schema_error(spec.parameters_schema, args, fail_open=self._schema_fail_open)
        if schema_error is not None:
            # 参数不符合 DSL 声明的 parametersSchema：作为工具错误回灌，不发起外部调用。
            return (
                {"name": name, "ok": False, "errorCode": "AGENT-BAD-ARGS-001"},
                json.dumps({"ok": False, "error": schema_error}, ensure_ascii=False),
            )
        if self._connectors is None:
            raise PermanentNodeError("CONN-NOT_FOUND-001", "connector runtime is not configured")
        # 授权校验必须发生在任何外部调用之前；越权直接硬失败，绝不回给模型。
        connector = self._connectors.resolve(spec.connector_id, ctx.authorized_connector_ids)

        # 操作身份与 stage_call_id 同粒度（step/index）：同一工具在同一步被多次调用时，
        # 若仍按「节点+工具名」折叠成一个 operationId，恢复时不同参数的第二次调用会被
        # check_no_conflict 判成同键异参，或账本里只剩第一条结果。
        slot_operation_id = make_operation_id(
            ctx.execution_id, f"{ctx.node_key}:agent:{spec.name}:s{step}:t{index}"
        )
        fingerprint = make_fingerprint(spec.connector_id, spec.operation, args)
        capability = IdempotencyCapability(spec.idempotency)
        ledger = ctx.idempotency_ledger
        operation_id = slot_operation_id
        if ledger is not None:
            # 重试时模型是非确定性的：同一个 step/index 可能重新规划出不同参数。
            # 若槽位首次登记的 fp 与本次不同：
            # - 非幂等工具且旧意图结果未落定（INTENDED/IN_PROGRESS/UNKNOWN）：
            #   旧副作用可能已发生、新参数又是另一笔操作 → 显式冲突（独立错误码）
            #   交给人工对账，绝不静默放行或重放；
            # - 其他情况（旧操作已 COMPLETED，或工具天然可安全重放）：
            #   按参数派生一个确定性的新 operationId，作为一次新的逻辑操作继续，
            #   而不是让 SideEffectConflict 冒泡成 NODE-INTERNAL-001。
            conflict_fp = ledger.fingerprint_conflict(slot_operation_id, fingerprint)
            if conflict_fp is not None:
                prior = ledger.lookup(idempotency_key_from_op(slot_operation_id, conflict_fp))
                unresolved = prior is not None and prior.status in (
                    "INTENDED",
                    "IN_PROGRESS",
                    "UNKNOWN",
                )
                if unresolved and capability is IdempotencyCapability.NONE:
                    raise SideEffectConflict(slot_operation_id, conflict_fp, fingerprint)
                operation_id = make_operation_id(
                    ctx.execution_id,
                    f"{ctx.node_key}:agent:{spec.name}:s{step}:t{index}:fp:{fingerprint[:16]}",
                )
        # NONE / QUERYABLE 工具结果 UNKNOWN 后，模型换 step/index 槽位重放
        # 同一参数会生成新槽位 key，绕过 NONE→HALT 保护再次出网。这里按参数指纹
        # 反查同参的 UNKNOWN 记录，命中即硬停转人工对账（不重复副作用）。
        if ledger is not None and capability in (
            IdempotencyCapability.NONE,
            IdempotencyCapability.QUERYABLE,
        ):
            prior_unknown = ledger.unknown_key_for_fingerprint(fingerprint)
            if prior_unknown is not None:
                raise NeedsReconciliationError(
                    operation_id,
                    f"capability={capability.value}; prior unknown for same arguments",
                )
        # stableKey 必须与 operationId 同粒度：同一步里同参的两次独立调用
        # 仍是两个逻辑操作，不能退化成「节点+参数」级去重。
        stable_key = idempotency_key_from_op(operation_id, fingerprint)
        stage_call_id = (
            f"{make_call_id(ctx.execution_id, ctx.node_key, ctx.attempt)}/s{step}/t{index}"
        )
        if ledger is not None:
            ledger.check_no_conflict(operation_id, fingerprint)
            decision = recovery_decision(ledger.lookup(stable_key), capability)
            if decision == "REUSE_RESULT":
                record = ledger.lookup(stable_key)
                if record is None or record.result is None:
                    raise RuntimeError("REUSE_RESULT without a cached result")
                await ctx.emit_side_effect(
                    EventType.SIDE_EFFECT_COMPLETED,
                    {
                        "operationId": operation_id,
                        "fingerprint": fingerprint,
                        "idempotencyKey": stable_key,
                        "status": "REUSED",
                        "step": step,
                        "attempt": ctx.attempt,
                    },
                )
                return (
                    {
                        "name": name,
                        "connectorId": spec.connector_id,
                        "operation": spec.operation,
                        "ok": True,
                        "reused": True,
                    },
                    json.dumps(
                        {"ok": True, "result": record.result}, ensure_ascii=False, default=str
                    ),
                )
            if decision == "HALT":
                raise NeedsReconciliationError(operation_id, f"capability={capability.value}")

        await ctx.emit_side_effect(
            EventType.SIDE_EFFECT_INTENDED,
            {
                "operationId": operation_id,
                "fingerprint": fingerprint,
                "idempotencyKey": stable_key,
                "connectorId": spec.connector_id,
                "tool": spec.operation,
                "paramsHash": digest_of(args),
                "capability": capability.value,
                "callId": stage_call_id,
                "step": step,
                "attempt": ctx.attempt,
                "status": "INTENDED",
            },
        )
        await ctx.emit(
            EventType.COMMAND_ISSUED,
            {
                "callId": stage_call_id,
                "idempotencyKey": stable_key,
                "operationId": operation_id,
                "fingerprint": fingerprint,
                "kind": str(CommandKind.TOOL),
                "connectorId": spec.connector_id,
                "operation": spec.operation,
                "step": step,
                "requestDigest": digest_of(args),
                "attempt": ctx.attempt,
            },
        )
        timeout_ms = node_timeout_ms or 30_000
        try:
            result = await connector.invoke(
                call_id=stable_key,
                operation=spec.operation,
                params=args,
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
                    "step": step,
                    "attempt": ctx.attempt,
                },
            )
            await ctx.emit(
                EventType.COMMAND_FAILED,
                {"callId": stage_call_id, "step": step, "errorCode": exc.code},
            )
            return (
                {
                    "name": name,
                    "connectorId": spec.connector_id,
                    "operation": spec.operation,
                    "ok": False,
                    "errorCode": exc.code,
                },
                json.dumps({"ok": False, "errorCode": exc.code}, ensure_ascii=False),
            )
        except Exception as exc:
            await ctx.emit_side_effect(
                EventType.SIDE_EFFECT_UNKNOWN,
                {
                    "operationId": operation_id,
                    "fingerprint": fingerprint,
                    "idempotencyKey": stable_key,
                    "reason": "TOOL-UPSTREAM-001",
                    "step": step,
                    "attempt": ctx.attempt,
                },
            )
            await ctx.emit(
                EventType.COMMAND_FAILED,
                {"callId": stage_call_id, "step": step, "errorCode": "TOOL-UPSTREAM-001"},
            )
            return (
                {
                    "name": name,
                    "connectorId": spec.connector_id,
                    "operation": spec.operation,
                    "ok": False,
                    "errorCode": "TOOL-UPSTREAM-001",
                },
                json.dumps(
                    {"ok": False, "errorCode": "TOOL-UPSTREAM-001", "detail": str(exc)[:200]},
                    ensure_ascii=False,
                ),
            )

        if not result.ok:
            code = result.error_code or "TOOL-UNKNOWN"
            await ctx.emit_side_effect(
                EventType.SIDE_EFFECT_UNKNOWN if result.transient else EventType.COMMAND_FAILED,
                {
                    "operationId": operation_id,
                    "fingerprint": fingerprint,
                    "idempotencyKey": stable_key,
                    "reason": code,
                    "callId": stage_call_id,
                    "errorCode": code,
                    "step": step,
                    "attempt": ctx.attempt,
                },
            )
            return (
                {
                    "name": name,
                    "connectorId": spec.connector_id,
                    "operation": spec.operation,
                    "ok": False,
                    "errorCode": code,
                    "latencyMs": result.latency_ms,
                },
                json.dumps({"ok": False, "errorCode": code}, ensure_ascii=False),
            )

        await ctx.emit_side_effect(
            EventType.SIDE_EFFECT_COMPLETED,
            {
                "operationId": operation_id,
                "fingerprint": fingerprint,
                "idempotencyKey": stable_key,
                "result": result.data,
                "resultRef": f"node_io://{ctx.node_key}/OUT",
                "status": "COMPLETED",
                "step": step,
                "attempt": ctx.attempt,
            },
        )
        await ctx.emit(
            EventType.COMMAND_COMPLETED,
            {
                "callId": stage_call_id,
                "step": step,
                "idempotencyKey": stable_key,
                "responseDigest": digest_of(result.data),
                "latencyMs": result.latency_ms,
            },
        )
        return (
            {
                "name": name,
                "connectorId": spec.connector_id,
                "operation": spec.operation,
                "ok": True,
                "latencyMs": result.latency_ms,
            },
            json.dumps({"ok": True, "result": result.data}, ensure_ascii=False, default=str),
        )
