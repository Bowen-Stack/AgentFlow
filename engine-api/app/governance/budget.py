"""预算账本（Redis）：预算硬停止机制。

- 发出 Command 前 reserve：remaining<=0 → -1（预算耗尽，禁止发出）；
  否则 grant=min(requested, remaining) 并把该 Command 的 maxTokens 钳到 grant。
- 完成后 settle 回冲未用部分。
- 用 WATCH/MULTI 乐观事务保证同执行内并行节点的原子性（兼容 fakeredis，不依赖 Lua）。

对账纪律：事件流只记录「已完成节点」的实际用量，Redis 键里还包含
「已 reserve、未 settle」的在途预占。checkpoint 按事件计数触发，完全可能落在
reserve 与 NODE_COMPLETED 之间；若这时用事件流汇总额无条件覆盖 Redis，在途
预占就被抹掉，紧接着 settle 再回冲一次，键可被减成负数，后续 reserve 把剩余
额度算大 —— 对账动作反倒制造了超发。因此用 inflight 计数标记在途：只要还有
未结算的预占，reconcile 就什么都不做；只有接管/恢复（旧执行器已不在，重放会
重新 reserve）才显式 reset_inflight 清零，再按事件流重算。

代次（generation）纪律：每个执行器租约持有者带 fencing 代次。reserve/settle
带上代次时，账本记录当前最高代次；接管对账会把代次抬到新值，此后旧进程迟到的
reserve/settle 一律视为过期写入丢弃，不会把新执行器已用额度扣成负数。
"""

from __future__ import annotations

import logging
import uuid

import redis.asyncio as aioredis
from redis.exceptions import WatchError

logger = logging.getLogger(__name__)

INFLIGHT_TTL_SECONDS = 7 * 24 * 3600
"""在途计数的兜底过期时间：正常由 settle 递减，异常残留时不要让 key 永久驻留。"""

BUDGET_KEY_TTL_SECONDS = 7 * 24 * 3600
"""预算主键的兜底过期时间：执行终态后该键已无消费者，避免每个执行留下永久键。

与 INFLIGHT_TTL 同为 7 天：远大于任何执行的合法窗口，正常执行不会活到 TTL 到期；
只在「执行永远没走到终态」的异常残留下才由它兜底回收。每次 reserve/settle 都会
刷新，等价于滑动过期——长执行只要还在推进就不会因 TTL 到期而丢预算。
"""

_OPTIMISTIC_RETRIES = 8


class BudgetLedger:
    def __init__(self, redis: aioredis.Redis, prefix: str = "af:budget") -> None:
        self._r = redis
        self._prefix = prefix

    def _key(self, execution_id: uuid.UUID | str) -> str:
        return f"{self._prefix}:{execution_id}"

    def _inflight_key(self, execution_id: uuid.UUID | str) -> str:
        return f"{self._prefix}:{execution_id}:inflight"

    def _epoch_key(self, execution_id: uuid.UUID | str) -> str:
        return f"{self._prefix}:{execution_id}:epoch"

    async def exists(self, execution_id: uuid.UUID | str) -> bool:
        """预算键是否还在。Redis 整体丢失后，恢复扫描据此判断是否需要重建。"""
        return bool(await self._r.exists(self._key(execution_id)))

    async def reserve(
        self,
        execution_id: uuid.UUID | str,
        budget: int,
        requested: int,
        *,
        generation: int | None = None,
    ) -> int:
        """返回实际预占额度；-1 表示预算耗尽（或本次写入代次已过期）。

        成功预占同时登记一笔在途。WATCH 冲突重试耗尽后降级为原子 INCRBY，
        不让正常预占被假阳性打成预算耗尽。
        """
        key = self._key(execution_id)
        inflight = self._inflight_key(execution_id)
        epoch_key = self._epoch_key(execution_id)
        async with self._r.pipeline() as pipe:
            for _ in range(5):
                try:
                    await pipe.watch(key, epoch_key)
                    if generation is not None:
                        current_epoch = int(await pipe.get(epoch_key) or 0)
                        if current_epoch > generation:
                            await pipe.unwatch()
                            logger.info(
                                "stale budget reserve discarded execution=%s generation=%s<%s",
                                execution_id,
                                generation,
                                current_epoch,
                            )
                            return -1
                    used = int(await pipe.get(key) or 0)
                    remaining = budget - used
                    if remaining <= 0:
                        await pipe.unwatch()
                        return -1
                    grant = min(requested, remaining)
                    pipe.multi()
                    if generation is not None:
                        pipe.set(epoch_key, generation)
                        pipe.expire(epoch_key, BUDGET_KEY_TTL_SECONDS)
                    pipe.set(key, used + grant)
                    pipe.expire(key, BUDGET_KEY_TTL_SECONDS)
                    pipe.incr(inflight)
                    pipe.expire(inflight, INFLIGHT_TTL_SECONDS)
                    await pipe.execute()
                    return grant
                except WatchError:
                    continue
        # WATCH 冲突兜底：原子 INCRBY 不会丢预占，最坏情况超出剩余额度一部分，
        # 由 settle 追扣/对账收敛；此处绝不返回 -1（那会把正常执行打成硬停）。
        try:
            if generation is not None:
                current_epoch = int(await self._r.get(epoch_key) or 0)
                if current_epoch > generation:
                    return -1
            used = int(await self._r.get(key) or 0)
            grant = min(requested, max(0, budget - used))
            if grant <= 0:
                return -1
            async with self._r.pipeline() as pipe:
                if generation is not None:
                    pipe.set(epoch_key, generation)
                    pipe.expire(epoch_key, BUDGET_KEY_TTL_SECONDS)
                pipe.incrby(key, grant)
                pipe.expire(key, BUDGET_KEY_TTL_SECONDS)
                pipe.incr(inflight)
                pipe.expire(inflight, INFLIGHT_TTL_SECONDS)
                await pipe.execute()
            logger.warning(
                "budget reserve degraded to non-atomic incrby execution=%s grant=%s",
                execution_id,
                grant,
            )
            return grant
        except Exception as exc:
            logger.error("budget reserve fallback failed execution=%s: %s", execution_id, exc)
            return -1

    async def settle(
        self,
        execution_id: uuid.UUID | str,
        grant: int,
        actual: int,
        *,
        generation: int | None = None,
    ) -> None:
        """结算一笔预占：回冲未用额度，并注销对应的在途登记。

        - 带 generation 时校验代次：账本当前代次更高说明执行已被接管，本次过期
          写入直接丢弃（不再扣减新执行器的已用额度）。
        - 已用额度被钳在 >= 0，任何异常序列都不会把键扣成负数。
        - 乐观冲突重试耗尽后走非原子兜底，兜底也失败则抛出异常交给调用方
          显式告警/重试，绝不静默丢弃。
        """
        refund = grant - actual
        key = self._key(execution_id)
        inflight = self._inflight_key(execution_id)
        epoch_key = self._epoch_key(execution_id)
        async with self._r.pipeline() as pipe:
            for _ in range(_OPTIMISTIC_RETRIES):
                try:
                    await pipe.watch(key, inflight, epoch_key)
                    if generation is not None:
                        current_epoch = int(await pipe.get(epoch_key) or 0)
                        if current_epoch > generation:
                            await pipe.unwatch()
                            logger.info(
                                "stale budget settle discarded execution=%s generation=%s<%s",
                                execution_id,
                                generation,
                                current_epoch,
                            )
                            return
                    current_raw = await pipe.get(key)
                    current_used = int(current_raw or 0)
                    pending = int(await pipe.get(inflight) or 0)
                    new_used = max(0, current_used - refund)
                    pipe.multi()
                    if generation is not None:
                        pipe.set(epoch_key, generation)
                        pipe.expire(epoch_key, BUDGET_KEY_TTL_SECONDS)
                    if new_used != current_used or current_raw is not None:
                        pipe.set(key, new_used)
                        pipe.expire(key, BUDGET_KEY_TTL_SECONDS)
                    if pending > 0:
                        pipe.decr(inflight)
                    await pipe.execute()
                    return
                except WatchError:
                    continue
        logger.warning(
            "budget settle optimistic retries exhausted; falling back execution=%s",
            execution_id,
        )
        await self._settle_unconditional(
            key,
            inflight,
            epoch_key,
            refund,
            generation=generation,
        )

    async def _settle_unconditional(
        self,
        key: str,
        inflight: str,
        epoch_key: str,
        refund: int,
        *,
        generation: int | None,
    ) -> None:
        """乐观重试耗尽后的兜底：原子增减额度，绝不静默丢弃结算。

        失败时异常向上抛出（由 settle_budget_quietly 记录 ERROR 并保留原始
        失败原因；事件流里的 tokenUsed 仍会在 checkpoint/接管对账时收敛）。
        """
        if generation is not None:
            current_epoch = int(await self._r.get(epoch_key) or 0)
            if current_epoch > generation:
                logger.info("stale budget settle discarded in fallback")
                return
        delta = -refund
        pending = int(await self._r.get(inflight) or 0)
        async with self._r.pipeline() as pipe:
            pipe.incrby(key, delta)
            pipe.expire(key, BUDGET_KEY_TTL_SECONDS)
            if generation is not None:
                pipe.set(epoch_key, generation)
                pipe.expire(epoch_key, BUDGET_KEY_TTL_SECONDS)
            if pending > 0:
                pipe.decr(inflight)
            result = await pipe.execute()
        new_used = int(result[0])
        if new_used < 0:
            # 兜底路径无法在 INCRBY 内做条件钳制：发现负数立即纠正回 0。
            await self._r.set(key, 0, ex=BUDGET_KEY_TTL_SECONDS)
            logger.warning("budget settle fallback clamped negative used key=%s", key)
        logger.warning("budget settle degraded to non-atomic execution_key=%s", key)

    async def charge(
        self,
        execution_id: uuid.UUID | str,
        tokens: int,
        *,
        generation: int | None = None,
        limit: int | None = None,
    ) -> None:
        """记入一笔已发生但未预占的实际用量（如 MCP sampling），不触碰 inflight。

        带 generation 时同样丢弃旧代次写入；乐观冲突重试耗尽后退化为原子 INCRBY，
        失败向上抛出（由调用方记录 ERROR 或重试，不静默丢失）。

        传入 {@code limit} 时写入值被钳在 [0, limit]，补记不会再让执行预算
        键超过上限（此前是 current + amount 无条件累加，可突破 tokenBudget）。
        """
        amount = int(tokens)
        if amount <= 0:
            return
        key = self._key(execution_id)
        epoch_key = self._epoch_key(execution_id)
        async with self._r.pipeline() as pipe:
            for _ in range(_OPTIMISTIC_RETRIES):
                try:
                    await pipe.watch(key, epoch_key)
                    if generation is not None:
                        current_epoch = int(await pipe.get(epoch_key) or 0)
                        if current_epoch > generation:
                            await pipe.unwatch()
                            logger.info(
                                "stale budget charge discarded execution=%s generation=%s<%s",
                                execution_id,
                                generation,
                                current_epoch,
                            )
                            return
                    current = int(await pipe.get(key) or 0)
                    target = current + amount
                    if limit is not None and limit >= 0:
                        target = min(target, limit)
                    pipe.multi()
                    if generation is not None:
                        pipe.set(epoch_key, generation)
                        pipe.expire(epoch_key, BUDGET_KEY_TTL_SECONDS)
                    pipe.set(key, max(current, target))
                    pipe.expire(key, BUDGET_KEY_TTL_SECONDS)
                    await pipe.execute()
                    return
                except WatchError:
                    continue
        logger.warning(
            "budget charge optimistic retries exhausted; falling back execution=%s",
            execution_id,
        )
        if generation is not None:
            current_epoch = int(await self._r.get(epoch_key) or 0)
            if current_epoch > generation:
                logger.info("stale budget charge discarded in fallback")
                return
        if limit is not None and limit >= 0:
            current = int(await self._r.get(key) or 0)
            target = min(current + amount, limit)
            await self._r.set(key, max(current, target), ex=BUDGET_KEY_TTL_SECONDS)
        else:
            async with self._r.pipeline() as pipe:
                if generation is not None:
                    pipe.set(epoch_key, generation)
                    pipe.expire(epoch_key, BUDGET_KEY_TTL_SECONDS)
                pipe.incrby(key, amount)
                pipe.expire(key, BUDGET_KEY_TTL_SECONDS)
                await pipe.execute()
        logger.warning("budget charge degraded to non-atomic execution_key=%s", key)

    async def used(self, execution_id: uuid.UUID | str) -> int:
        return int(await self._r.get(self._key(execution_id)) or 0)

    async def reconcile(
        self,
        execution_id: uuid.UUID | str,
        used: int,
        *,
        reset_inflight: bool = False,
        generation: int | None = None,
    ) -> int:
        """以事件流的 tokenUsed 为准校准 Redis 预占（对账）。

        checkpoint 与恢复共用这一入口，但语义不同：

        - checkpoint（默认）：只要还有在途预占就直接跳过。事件流汇总额不含
          在途部分，此时覆盖会抹掉预占并导致超发；
        - 恢复/接管（reset_inflight=True）：旧执行器已不在，未完成节点重放时
          会重新 reserve，因此先清空在途计数，再把键重设为事件流汇总额，
          回收「COMMAND_COMPLETED 已落、settle 未执行」的泄漏。带 generation
          时同时把代次抬到新租约代次，旧进程后续的结算会被丢弃。
        """
        key = self._key(execution_id)
        inflight = self._inflight_key(execution_id)
        epoch_key = self._epoch_key(execution_id)
        async with self._r.pipeline() as pipe:
            for _ in range(5):
                try:
                    await pipe.watch(key, inflight, epoch_key)
                    if generation is not None:
                        current_epoch = int(await pipe.get(epoch_key) or 0)
                        if current_epoch > generation:
                            await pipe.unwatch()
                            logger.info(
                                "stale budget reconcile discarded execution=%s generation=%s<%s",
                                execution_id,
                                generation,
                                current_epoch,
                            )
                            return 0
                    if reset_inflight:
                        current_raw = await pipe.get(key)
                        current = int(current_raw or 0)
                        pipe.multi()
                        if generation is not None:
                            pipe.set(epoch_key, generation)
                            pipe.expire(epoch_key, BUDGET_KEY_TTL_SECONDS)
                        pipe.delete(inflight)
                        if used > 0:
                            pipe.set(key, used)
                            pipe.expire(key, BUDGET_KEY_TTL_SECONDS)
                        elif current_raw is not None:
                            pipe.delete(key)
                        await pipe.execute()
                        return max(current - used, 0) if current_raw is not None else 0
                    pending = int(await pipe.get(inflight) or 0)
                    if pending > 0:
                        await pipe.unwatch()
                        return 0
                    current_raw = await pipe.get(key)
                    if current_raw is None:
                        if used > 0:
                            pipe.multi()
                            if generation is not None:
                                pipe.set(epoch_key, generation)
                                pipe.expire(epoch_key, BUDGET_KEY_TTL_SECONDS)
                            pipe.set(key, used)
                            pipe.expire(key, BUDGET_KEY_TTL_SECONDS)
                            await pipe.execute()
                        else:
                            await pipe.unwatch()
                        return 0
                    reserved = int(current_raw)
                    if reserved == used:
                        await pipe.unwatch()
                        return 0
                    pipe.multi()
                    pipe.set(key, used)
                    pipe.expire(key, BUDGET_KEY_TTL_SECONDS)
                    await pipe.execute()
                    return reserved - used
                except WatchError:
                    continue
        raise RuntimeError(f"budget reconcile exhausted retries execution={execution_id}")
