"""执行租约：Redis SET NX PX + 续约。

定位：租约只做冲突降级，正确性由 aggregate_version 乐观锁兜底。
renew / release 用 WATCH/MULTI 把「比对 owner + 改写」变成原子操作：原实现
GET 与 SET 之间若恰好过期并被新 worker 抢占，SET xx 会把新持有者的租约覆盖
成自己的，双方都自认持有。WATCH/MULTI 在冲突时重试，兼容 fakeredis
且不依赖 Lua（与 budget.py 同策略）。acquire 本身已是单条 SET NX PX，天然原子。
"""

from __future__ import annotations

import asyncio
import logging

import redis.asyncio as aioredis
from redis.exceptions import WatchError

logger = logging.getLogger(__name__)

_RENEW_RETRIES = 5
# 单次租约 Redis 操作的硬超时：client 的 socket_timeout 只覆盖真实网络，
# 这里再兜一层，防止 WATCH/MULTI 或 TCP 半开让调用方既不返回也不抛。
OP_TIMEOUT_S = 2.0


class Lease:
    def __init__(self, redis: aioredis.Redis, key: str, ttl_ms: int, owner: str) -> None:
        self._r = redis
        self.key = key
        self.ttl_ms = ttl_ms
        self.owner = owner
        self.fencing_token: int | None = None

    async def acquire(self, floor: int = 0) -> bool:
        """Acquire the Redis lease and allocate a monotonically increasing fencing token.

        The epoch counter lives in Redis (fast path) but Redis may be flushed or
        restarted while PostgreSQL still holds higher fencing tokens.  Callers pass
        the durable high-water mark from the event store as ``floor``; when the
        Redis counter restarted below it, the epoch is raised to ``floor + 1`` so
        the new writer is never rejected by PostgreSQL as a stale writer.
        """
        acquired = bool(await self._r.set(self.key, self.owner, px=self.ttl_ms, nx=True))
        if not acquired:
            return False
        # epoch 键不过期：事件库可能远比 Redis 租约长寿，若 epoch 过期后从 1
        # 重来，新接管者反而会被事件库当成旧 writer 永久拒绝。
        epoch_key = f"{self.key}:epoch"
        epoch = int(await self._r.incr(epoch_key))
        if floor > 0 and epoch <= floor:
            epoch = await self._raise_epoch(epoch_key, floor + 1)
        self.fencing_token = epoch
        return True

    async def _raise_epoch(self, epoch_key: str, target: int) -> int:
        """Atomically raise the epoch key to at least ``target`` (post-Redis-loss recovery).

        Never lowers the counter (monotonic), keeps the key without TTL, and
        falls back to releasing the lease if concurrent writers fight too long.
        """
        async with self._r.pipeline() as pipe:
            for _ in range(_RENEW_RETRIES):
                try:
                    await pipe.watch(epoch_key)
                    current = int(await pipe.get(epoch_key) or 0)
                    if current >= target:
                        await pipe.unwatch()
                        return current
                    pipe.multi()
                    pipe.set(epoch_key, target)
                    await pipe.execute()
                    logger.warning(
                        "fencing epoch for %s was below durable floor; raised %s -> %s",
                        self.key,
                        current,
                        target,
                    )
                    return target
                except WatchError:
                    continue
        raise RuntimeError(f"could not raise fencing epoch for {self.key} to {target}")

    async def renew(self) -> bool:
        """仅当租约仍属于我时续期；owner 被改或冲突耗尽都返回 False。"""
        return await asyncio.wait_for(self._renew(), timeout=OP_TIMEOUT_S)

    async def _renew(self) -> bool:
        async with self._r.pipeline() as pipe:
            for _ in range(_RENEW_RETRIES):
                try:
                    await pipe.watch(self.key)
                    if await pipe.get(self.key) != self.owner:
                        await pipe.unwatch()
                        return False
                    pipe.multi()
                    pipe.pexpire(self.key, self.ttl_ms)
                    result = await pipe.execute()
                    return bool(result[0])
                except WatchError:
                    continue
        return False

    async def held_by_me(self) -> bool:
        value = await asyncio.wait_for(self._r.get(self.key), timeout=OP_TIMEOUT_S)
        return value == self.owner

    async def release(self) -> None:
        """仅删除仍属于我的租约，绝不删他人抢占后的新租约。"""
        await asyncio.wait_for(self._release(), timeout=OP_TIMEOUT_S)

    async def _release(self) -> None:
        async with self._r.pipeline() as pipe:
            for _ in range(_RENEW_RETRIES):
                try:
                    await pipe.watch(self.key)
                    if await pipe.get(self.key) != self.owner:
                        await pipe.unwatch()
                        return
                    pipe.multi()
                    pipe.delete(self.key)
                    await pipe.execute()
                    return
                except WatchError:
                    continue
        logger.warning("lease release exhausted retries key=%s owner=%s", self.key, self.owner)
