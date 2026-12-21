"""llm 节点：模板渲染 → PII 第二层 → 预算预占 → LLMCommand。

纪律：
- PII 第二层：渲染后的 prompt 再过一遍 pii-v2 mask；命中只记类别与数量，
  若二次脱敏后仍检出 PII（不应发生）则 PII-BLOCKED-001 永久失败。
- 预算硬停止：reserve 失败即 BudgetExhaustedError，Command 绝不发出；
  发出的 Command maxTokens 被钳到预占额度，保证 tokenUsed ≤ budget。
- 崩溃恢复：callId 确定性派生；外部模型调用是非确定性的，重放需防重复计费，
  重发安全。
"""

from __future__ import annotations

import logging
from typing import Any, Protocol

from ..commands.base import (
    CommandKind,
    CommandResult,
    IdempotencyCapability,
    digest_of,
    idempotency_key,
    make_call_id,
    make_fingerprint,
    make_operation_id,
)
from ..commands.idempotency import recovery_decision
from ..commands.providers.model_capabilities import (
    REASONING_MIN_OUTPUT_TOKENS,
    is_reasoning_model,
)
from ..dsl.models import LlmNode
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
from ..governance.untrusted import prompt_template_context
from .base import NodeContext, NodeResult, reserve_budget, settle_budget_quietly

logger = logging.getLogger(__name__)


class LLMProvider(Protocol):
    name: str

    async def complete(
        self,
        *,
        model: str,
        prompt: str,
        system: str | None,
        temperature: float,
        max_tokens: int,
        output_mode: str,
        output_schema: dict[str, Any] | None,
        seed: str,
        trace_id: str,
        call_id: str = "",
        space_id: str = "",
    ) -> CommandResult: ...


class LlmExecutor:
    node_type = "llm"

    def __init__(
        self,
        providers: dict[str, LLMProvider],
        connector_llms: Any | None = None,
    ) -> None:
        self._providers = providers
        # 连接器托管的模型：按 connectionId 懒加载 provider。为 None 表示当前部署未接连接器
        # （例如只跑离线单测），此时引用模型的节点会给出明确错误而不是静默回落。
        self._connector_llms = connector_llms

    def _provider_for(self, cfg: Any, authorized: frozenset[str]) -> LLMProvider:
        if cfg.connection_id:
            # 与 tool 节点同口径：connectionId 必须在本执行授权集合内，
            # 否则跨空间引用连接器完全依赖 connector-service 内部校验，双路径强度不一致。
            if cfg.connection_id not in authorized:
                raise PermanentNodeError(
                    "CONN-FORBIDDEN-001",
                    f"connector '{cfg.connection_id}' is not authorized for this execution",
                )
            if self._connector_llms is None:
                raise PermanentNodeError(
                    "LLM-CONNECTION-001", "connector-backed models are not enabled"
                )
            return self._connector_llms.for_connection(cfg.connection_id)
        provider = self._providers.get(cfg.provider)
        if provider is None:
            raise PermanentNodeError("LLM-PROVIDER-001", f"unknown provider '{cfg.provider}'")
        return provider

    async def aclose(self) -> None:
        """释放真实 provider 持有的 httpx 连接池。"""
        for provider in self._providers.values():
            closer = getattr(provider, "aclose", None)
            if closer is not None:
                await closer()
        closer = getattr(self._connector_llms, "aclose", None)
        if closer is not None:
            await closer()

    async def execute(self, node: LlmNode, ctx: NodeContext) -> NodeResult:
        cfg = node.config
        # 用户变量与上游节点输出拼入提示词前统一按不可信数据包裹转义。
        tctx = prompt_template_context(ctx.template_context())
        prompt = render_template(cfg.prompt_template, tctx)
        system = render_template(cfg.system_prompt, tctx) if cfg.system_prompt else None

        # PII 第二层
        l2 = mask_text(prompt)
        prompt = l2.masked
        if system is not None:
            system = mask_text(system).masked
        if l2.count:
            logger.info(
                "pii layer-2 masked categories=%s count=%d execution=%s",
                ",".join(l2.categories),
                l2.count,
                ctx.execution_id,
            )
        if contains_pii(prompt) or (system is not None and contains_pii(system)):
            raise PiiBlockedError()

        provider = self._provider_for(cfg, ctx.authorized_connector_ids)
        # 开启语义缓存时每次文本补全会先做一次 query embedding（未命中还会
        # 再写一次缓存），这部分外部计费此前既未预占也不计入用量。这里按 prompt
        # 估算 2 倍 token 并入预占与结算（缓存关闭时为 0）。
        cache_overhead = (
            2 * estimate_tokens(prompt)
            if cfg.output_mode == "text" and bool(getattr(provider, "cache_enabled", False))
            else 0
        )

        # 推理型模型的思维链与正文共用 max_tokens：DSL 默认的 1024 常被思考吃光，
        # 上游回一个空 content，节点以 LLM-RESPONSE-001 失败。下发前抬到下限，
        # 预算预占的请求量同步放大。不改写 DSL 配置 —— 实际下发值与抬升标记都
        # 记进事件和 input_snapshot，事后能解释为什么不是配置里的那个数。
        reasoning_adjusted = (
            is_reasoning_model(cfg.model) and cfg.max_tokens < REASONING_MIN_OUTPUT_TOKENS
        )
        max_tokens = (
            min(REASONING_MIN_OUTPUT_TOKENS, 32_000) if reasoning_adjusted else cfg.max_tokens
        )
        if reasoning_adjusted:
            logger.info(
                "reasoning model %s raises maxTokens %d -> %d execution=%s node=%s",
                cfg.model,
                cfg.max_tokens,
                max_tokens,
                ctx.execution_id,
                ctx.node_key,
            )

        # 预算预占：预留 = promptTokens + maxTokens，生成上限钳到剩余额度
        grant: int | None = None
        prompt_tokens = estimate_tokens(prompt + (system or "")) + cache_overhead
        if ctx.policy.token_budget is not None and ctx.budget is not None:
            grant = await reserve_budget(
                ctx.budget,
                ctx.execution_id,
                ctx.policy.token_budget,
                prompt_tokens + max_tokens,
                generation=ctx.fencing_token,
            )
            if grant < 0:
                raise BudgetExhaustedError(
                    f"token budget {ctx.policy.token_budget} exhausted before node '{ctx.node_key}'"
                )
            max_tokens = grant - prompt_tokens
            if max_tokens < 1:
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
                    f"for node '{ctx.node_key}'"
                )

        call_id = make_call_id(ctx.execution_id, ctx.node_key, ctx.attempt)
        request_digest = digest_of({"prompt": prompt, "system": system, "model": cfg.model})

        # 身份分层：LLM 调用同样有外部计费副作用。用稳定键
        # (operationId, fingerprint) 做崩溃恢复去重；attempt 级 callId 仅作诊断。
        # fingerprint 取语义输入（provider/model/prompt/system/采样参数），
        # 不含 attempt 等诊断字段，重放时同一次调用摘要稳定。
        operation_id = make_operation_id(ctx.execution_id, ctx.node_key)
        fingerprint = make_fingerprint(
            "llm",
            cfg.model,
            {
                "prompt": prompt,
                "system": system,
                "temperature": cfg.temperature,
                "outputMode": cfg.output_mode,
            },
        )
        stable_key = idempotency_key(ctx.execution_id, ctx.node_key, fingerprint)
        capability = IdempotencyCapability.KEY_BASED  # 连接器按 callId 去重；见下方 intent
        ledger = ctx.idempotency_ledger
        if ledger is not None:
            ledger.check_no_conflict(operation_id, fingerprint)
            decision = recovery_decision(ledger.lookup(stable_key), capability)
            if decision == "REUSE_RESULT":
                cached = ledger.lookup(stable_key)
                if cached is None or cached.result is None:
                    # 账本与决策不自洽：宁可硬失败，也不要把「无结果」当成成功返回
                    raise RuntimeError("REUSE_RESULT without a cached result")
                if grant is not None and ctx.budget is not None:
                    # 复用发生在 provider 调用之前，已预占的额度必须立即结算；
                    # 否则每次恢复都会留下一个永不清零的 inflight。
                    await settle_budget_quietly(
                        ctx.budget,
                        ctx.execution_id,
                        grant,
                        0,
                        node_key=ctx.node_key,
                        generation=ctx.fencing_token,
                    )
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
                    output=cached.result,
                    input_snapshot={
                        "model": cfg.model,
                        "prompt": prompt,
                        "idempotencyKey": stable_key,
                    },
                    token_used=int(cached.result.get("tokenUsed", 0) or 0),
                )
            if decision == "HALT":
                raise NeedsReconciliationError(operation_id, f"capability={capability.value}")

        # 意图先行：外部调用发出前先落 SIDE_EFFECT_INTENDED（write-ahead intent）。
        if ledger is not None:
            await ctx.emit_side_effect(
                EventType.SIDE_EFFECT_INTENDED,
                {
                    "operationId": operation_id,
                    "fingerprint": fingerprint,
                    "idempotencyKey": stable_key,
                    "tool": cfg.model,
                    "requestDigest": request_digest,
                    "capability": capability.value,
                    "callId": call_id,
                    "attempt": ctx.attempt,
                    "status": "INTENDED",
                },
            )
        await ctx.emit(
            EventType.COMMAND_ISSUED,
            {
                "callId": call_id,
                "idempotencyKey": stable_key,
                "kind": str(CommandKind.LLM),
                "model": cfg.model,
                "requestDigest": request_digest,
                "attempt": ctx.attempt,
                **({"piiL2Categories": list(l2.categories)} if l2.count else {}),
                **(
                    {"reasoningAdjusted": True, "configuredMaxTokens": cfg.max_tokens}
                    if reasoning_adjusted
                    else {}
                ),
            },
        )

        # 将稳定键传给 provider：经 connector-service 的 LLM 调用按此键去重，
        # 直连路径也用它作为 X-Call-Id；同一逻辑调用在重试/恢复时标识保持稳定。
        provider_call_id = stable_key

        result: CommandResult | None = None
        # 流式只对纯文本模式有意义：JSON 模式必须一次性拿到完整结果做 schema 校验，
        # condition/下游变量引用同理依赖 COMMAND_COMPLETED 的完整结果。
        # 文本模式下是否流式由 provider 的配置（AF_LLM_STREAM）决定，这里显式传
        # stream=False 只在 JSON 模式强制关闭，其余交给 provider 内部判断。
        kwargs: dict[str, Any] = {
            "model": cfg.model,
            "prompt": prompt,
            "system": system,
            "temperature": cfg.temperature,
            "max_tokens": max_tokens,
            "output_mode": cfg.output_mode,
            "output_schema": cfg.output_schema,
            "seed": ctx.derived_seed(),
            "trace_id": ctx.trace_id,
            "call_id": provider_call_id,
            "space_id": ctx.space_id,
        }
        if cfg.output_mode != "text" and _accepts_stream_kwarg(provider):
            kwargs["stream"] = False
        # 真实时流式：stream-capable provider 在 text 模式下边读边回调 emit OUTPUT_DELTA，
        # 客户端看到逐 token 打字机而非完整响应到达后批量回放。
        # deltas_emitted 记录已实时推送的数量；provider 未走流式（或未回调）时为 0，
        # 下面的补发循环再按 extra["deltas"] 顺序推送，行为与改造前一致。
        deltas_emitted = 0

        async def _on_delta(text: str) -> None:
            nonlocal deltas_emitted
            if not isinstance(text, str) or not text:
                return
            await ctx.emit(
                EventType.OUTPUT_DELTA,
                {"callId": call_id, "index": deltas_emitted, "text": text},
            )
            deltas_emitted += 1

        if _accepts_stream_kwarg(provider):
            kwargs["on_delta"] = _on_delta
        try:
            result = await provider.complete(**kwargs)
        except TransientNodeError as exc:
            await self._side_effect_unknown(ctx, operation_id, fingerprint, stable_key, exc.code)
            await self._command_failed(ctx, call_id, exc.code)
            # provider 抛异常时未走到成功/失败结果分支，已 reserve 的 grant 必须在这里
            # 回冲，否则 pending 永远 > 0，reconcile 跳过，同执行后续节点预算被虚减。
            await settle_budget_quietly(
                ctx.budget,
                ctx.execution_id,
                grant,
                0,
                node_key=ctx.node_key,
                generation=ctx.fencing_token,
            )
            raise
        except Exception as exc:  # provider 未分类异常按瞬时处理（网络/5xx 类）
            await self._side_effect_unknown(
                ctx, operation_id, fingerprint, stable_key, "LLM-UPSTREAM-001"
            )
            await self._command_failed(ctx, call_id, "LLM-UPSTREAM-001")
            await settle_budget_quietly(
                ctx.budget,
                ctx.execution_id,
                grant,
                0,
                node_key=ctx.node_key,
                generation=ctx.fencing_token,
            )
            raise TransientNodeError("LLM-UPSTREAM-001", str(exc)) from exc
        except BaseException:
            # asyncio.timeout 超时在 await provider.complete() 处抛 CancelledError，
            # 它继承 BaseException 而非 Exception，上面的分支都捕获不到。若不回冲，
            # 每次超时都会泄漏一笔 grant、:inflight +1，导致同执行后续节点被虚减的
            # 余额提前触发预算硬停止。注意此处只回冲、不吞异常。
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
            error_code = result.error_code or "LLM-UNKNOWN"
            if result.transient:
                await self._side_effect_unknown(
                    ctx, operation_id, fingerprint, stable_key, error_code
                )
            await self._command_failed(ctx, call_id, error_code)
            await settle_budget_quietly(
                ctx.budget,
                ctx.execution_id,
                grant,
                0,
                node_key=ctx.node_key,
                generation=ctx.fencing_token,
            )
            error_cls = TransientNodeError if result.transient else PermanentNodeError
            detail = (result.extra or {}).get("detail") or ""
            message = f"llm command failed ({error_code})"
            if detail:
                message += f": {detail}"
            raise error_cls(error_code, message)

        # provider 可能把占位模型名回落到服务端默认模型；审计需记录真实下发的模型名
        resolved_model = str(result.extra.get("model") or cfg.model)

        # 流式增量作为展示层事件推送：严格落在 COMMAND_COMPLETED 之前，
        # 且绝不影响 NodeResult —— 下游只消费完整结果。
        # 真实时路径（on_delta 已边读边 emit）下 deltas_emitted > 0，这里跳过避免重复推送；
        # provider 未走流式 / 未回调时 deltas_emitted == 0，按 extra["deltas"] 顺序补发，
        # 行为与改造前一致。
        if deltas_emitted == 0:
            deltas = result.extra.get("deltas")
            if isinstance(deltas, list):
                for idx, delta in enumerate(deltas):
                    if not isinstance(delta, str) or not delta:
                        continue
                    await ctx.emit(
                        EventType.OUTPUT_DELTA,
                        {
                            "callId": call_id,
                            "index": idx,
                            "text": delta,
                        },
                    )

        await ctx.emit(
            EventType.COMMAND_COMPLETED,
            {
                "callId": call_id,
                "responseDigest": digest_of(result.data),
                "tokenUsed": result.token_usage,
                "latencyMs": result.latency_ms,
                "model": resolved_model,
                **({"requestedModel": cfg.model} if resolved_model != cfg.model else {}),
            },
        )
        actual_tokens = result.token_usage + cache_overhead
        await settle_budget_quietly(
            ctx.budget,
            ctx.execution_id,
            grant,
            actual_tokens,
            node_key=ctx.node_key,
            generation=ctx.fencing_token,
        )

        if result.data is None:
            # 空响应是「上游返回了非法结果」，属永久错误；不能沿用 LLM-UPSTREAM-001
            # ——那个码表示 5xx/网络异常，是瞬时可重试的。同码双义会让审计与重试
            # 决策互相矛盾（详见 app/error_taxonomy.py）。
            raise PermanentNodeError("LLM-RESPONSE-001", "provider returned empty data")
        usage = result.extra.get("usage") or {
            "prompt": None,
            "completion": None,
            "total": result.token_usage,
        }
        output = {
            "text": result.data.get("text", ""),
            "parsed": result.data.get("parsed"),
            "tokenUsage": usage,
            "model": resolved_model,
            "latencyMs": result.latency_ms,
        }
        if resolved_model != cfg.model:
            output["requestedModel"] = cfg.model
        # 成功结果落幂等账本：崩溃恢复时若 NODE_COMPLETED 未落库，
        # 用 SIDE_EFFECT_COMPLETED 的结果直接复用，避免重复计费。
        if ledger is not None:
            await ctx.emit_side_effect(
                EventType.SIDE_EFFECT_COMPLETED,
                {
                    "operationId": operation_id,
                    "fingerprint": fingerprint,
                    "idempotencyKey": stable_key,
                    "result": {**output, "tokenUsed": result.token_usage},
                    "resultRef": f"node_io://{ctx.node_key}/OUT",
                    "status": "COMPLETED",
                    "attempt": ctx.attempt,
                },
            )
        return NodeResult(
            output=output,
            input_snapshot={
                "model": cfg.model,
                "prompt": prompt,
                "system": system,
                "temperature": cfg.temperature,
                "maxTokens": max_tokens,
                **(
                    {"reasoningAdjusted": True, "configuredMaxTokens": cfg.max_tokens}
                    if reasoning_adjusted
                    else {}
                ),
            },
            token_used=actual_tokens,
        )

    @staticmethod
    async def _command_failed(ctx: NodeContext, call_id: str, code: str) -> None:
        await ctx.emit(EventType.COMMAND_FAILED, {"callId": call_id, "errorCode": code})

    @staticmethod
    async def _side_effect_unknown(
        ctx: NodeContext,
        operation_id: str,
        fingerprint: str,
        stable_key: str,
        reason: str,
    ) -> None:
        """外部结果未知（超时/断连/5xx）：落账本供恢复决策，绝不在此自动重放。"""
        if ctx.idempotency_ledger is None:
            return
        await ctx.emit_side_effect(
            EventType.SIDE_EFFECT_UNKNOWN,
            {
                "operationId": operation_id,
                "fingerprint": fingerprint,
                "idempotencyKey": stable_key,
                "reason": reason,
                "attempt": ctx.attempt,
            },
        )


def _accepts_stream_kwarg(provider: LLMProvider) -> bool:
    """探测 provider 是否接受 stream 关键字。

    只有直连 openai-compatible 提供该参数；连接器路径（connector_llm）经
    connector-service 单跳代理，拿不到 SSE 增量，签名里没有 stream。
    探测用函数签名而非 name 字符串，避免 future provider 引入 stream 时漏判。
    """
    import inspect

    try:
        return "stream" in inspect.signature(provider.complete).parameters
    except (TypeError, ValueError):
        return False
