"""执行租约的原子性：renew / release 只作用于仍属于自己的租约。"""

from __future__ import annotations

import asyncio

import pytest

from app.engine import lease as lease_module
from app.engine.lease import Lease
from app.errors import EventConcurrencyError


async def test_renew_extends_ttl_for_owner(fake_redis) -> None:
    lease = Lease(fake_redis, "af:lease:e1", ttl_ms=1000, owner="worker-a")
    assert await lease.acquire() is True

    assert await lease.renew() is True
    ttl = await fake_redis.pttl("af:lease:e1")
    assert 0 < ttl <= 1000


async def test_renew_refuses_when_owner_changed(fake_redis) -> None:
    """租约被新 worker 抢占后，旧持有者续约必须失败，且不得改写新租约。"""
    old = Lease(fake_redis, "af:lease:e2", ttl_ms=1000, owner="worker-a")
    assert await old.acquire() is True
    await fake_redis.set("af:lease:e2", "worker-b", px=1000)

    assert await old.renew() is False
    assert await fake_redis.get("af:lease:e2") == "worker-b"


async def test_release_does_not_delete_others_lease(fake_redis) -> None:
    old = Lease(fake_redis, "af:lease:e3", ttl_ms=1000, owner="worker-a")
    assert await old.acquire() is True
    await fake_redis.set("af:lease:e3", "worker-b", px=1000)

    await old.release()

    assert await fake_redis.get("af:lease:e3") == "worker-b"


async def test_release_deletes_own_lease(fake_redis) -> None:
    lease = Lease(fake_redis, "af:lease:e4", ttl_ms=1000, owner="worker-a")
    assert await lease.acquire() is True

    await lease.release()

    assert await fake_redis.get("af:lease:e4") is None


async def test_fencing_epoch_increases_across_owners(fake_redis) -> None:
    old = Lease(fake_redis, "af:lease:epoch", ttl_ms=1000, owner="worker-a")
    assert await old.acquire()
    await old.release()
    new = Lease(fake_redis, "af:lease:epoch", ttl_ms=1000, owner="worker-b")
    assert await new.acquire()
    assert new.fencing_token > old.fencing_token
    assert await fake_redis.ttl("af:lease:epoch:epoch") == -1


async def test_acquire_raises_epoch_above_durable_floor_after_redis_loss(fake_redis) -> None:
    """Redis 丢失 epoch 键后，新租约必须以事件库水位（floor）为下限抬升。"""
    # 模拟 Redis 丢数据：epoch 键不存在，INCR 从 1 开始
    lease = Lease(fake_redis, "af:lease:lost", ttl_ms=1000, owner="worker-new")
    assert await lease.acquire(floor=5) is True
    assert lease.fencing_token == 6
    assert await fake_redis.ttl("af:lease:lost:epoch") == -1


async def test_acquire_never_lowers_epoch_when_redis_ahead(fake_redis) -> None:
    lease = Lease(fake_redis, "af:lease:ahead", ttl_ms=1000, owner="worker-a")
    assert await lease.acquire(floor=2)
    first = lease.fencing_token
    assert first is not None and first > 2
    await lease.release()
    again = Lease(fake_redis, "af:lease:ahead", ttl_ms=1000, owner="worker-b")
    assert await again.acquire(floor=2)
    assert again.fencing_token is not None and again.fencing_token > first


async def test_new_writer_can_append_after_redis_data_loss(fake_redis, mem_store) -> None:
    """端到端：已写入 token=2 的执行在 Redis 丢数据后仍可由新 writer(3) 写入。"""
    import uuid

    from app.events.types import EventType

    execution_id = uuid.uuid4()
    await mem_store.append(execution_id, EventType.EXECUTION_CREATED, {}, fencing_token=2)
    # 模拟 Redis 丢数据：租约与 epoch 键全部消失
    await fake_redis.flushall()

    floor = await mem_store.max_fencing_token(execution_id)
    assert floor == 2
    lease = Lease(fake_redis, f"af:lease:{execution_id}", ttl_ms=1000, owner="worker-new")
    assert await lease.acquire(floor=floor) is True
    assert lease.fencing_token == 3
    # 新 writer 写入成功（旧实现 token 从 1 重来会被事件库永久拒绝）
    event = await mem_store.append(
        execution_id, EventType.EXECUTION_STARTED, {}, fencing_token=lease.fencing_token
    )
    assert event.fencing_token == 3
    # 旧 writer(token=2) 仍被 fencing 拒绝
    with pytest.raises(EventConcurrencyError):
        await mem_store.append(
            execution_id, EventType.NODE_STARTED, {}, node_key="n1", fencing_token=2
        )


class _HangingRedis:
    """模拟 Redis TCP 半开：调用既不返回也不抛（故障形态）。"""

    async def get(self, *args, **kwargs):
        await asyncio.Event().wait()

    def pipeline(self):
        return _HangingPipeline()


class _HangingPipeline:
    async def __aenter__(self):
        return self

    async def __aexit__(self, *args):
        return False

    async def watch(self, *args, **kwargs):
        await asyncio.Event().wait()


async def test_lease_ops_time_out_on_half_open_redis(monkeypatch):
    """Redis 半开时 renew / held_by_me 必须超时返回，而不是永久阻塞。"""
    monkeypatch.setattr(lease_module, "OP_TIMEOUT_S", 0.05)
    lease = Lease(_HangingRedis(), "af:lease:hang", ttl_ms=1000, owner="worker-a")

    with pytest.raises(TimeoutError):
        await lease.renew()
    with pytest.raises(TimeoutError):
        await lease.held_by_me()
