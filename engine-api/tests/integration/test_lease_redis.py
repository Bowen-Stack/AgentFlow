"""执行租约真库契约：Redis SET NX PX + WATCH/MULTI 语义。

为什么必须是真库：`Lease.renew/release` 的正确性依赖 WATCH 的**冲突重试**与
PEXPIRE 的**真实到期**——fakeredis 虽然实现了 WATCH，但它不会真的让键过期，
「过期后被他人抢占，老持有者不得续约/删除」这条最危险的路径在替身上永远跑不到。
租约是冲突降级件，一旦这里退化，两个 worker 会同时自认持有并各自续跑同一执行。
"""

from __future__ import annotations

import asyncio
import shutil
import subprocess
import uuid

import pytest
import redis.asyncio as aioredis

from app.engine.lease import Lease

pytestmark = pytest.mark.integration


def _docker_available() -> bool:
    if not shutil.which("docker"):
        return False
    try:
        subprocess.run(  # noqa: S603 —— 固定命令探测本机 docker，非外部输入
            [shutil.which("docker") or "docker", "info"],
            capture_output=True,
            check=True,
            timeout=10,
        )
    except Exception:
        return False
    return True


if not _docker_available():
    pytest.skip("docker unavailable", allow_module_level=True)


@pytest.fixture(scope="module")
def redis_url():
    from testcontainers.community.redis import RedisContainer

    with RedisContainer("redis:7-alpine") as redis:
        host = redis.get_container_host_ip()
        port = redis.get_exposed_port(6379)
        yield f"redis://{host}:{port}/0"


@pytest.fixture
async def client(redis_url):
    c = aioredis.from_url(redis_url, decode_responses=True)
    await c.flushdb()
    yield c
    await c.flushdb()
    await c.aclose()


def _key() -> str:
    return f"af:test:lease:{uuid.uuid4()}"


async def test_acquire_is_exclusive_under_concurrency(client):
    """同一把锁 20 个并发 acquire：只能有一个成功（SET NX 原子性）。"""
    key = _key()
    leases = [Lease(client, key, 5000, f"owner-{i}") for i in range(20)]
    results = await asyncio.gather(*[lease.acquire() for lease in leases])
    assert sum(results) == 1, results
    # 持有者与成功的那个一致，而不是「都成功但只有一个值」
    winner = leases[results.index(True)]
    assert await client.get(key) == winner.owner


async def test_renew_extends_ttl_only_for_owner(client):
    key = _key()
    holder = Lease(client, key, 1500, "owner-a")
    other = Lease(client, key, 1500, "owner-b")
    assert await holder.acquire()
    before = await client.pttl(key)
    assert before > 0  # TTL 真实存在（PEXPIRE 生效）

    assert await holder.renew() is True
    after = await client.pttl(key)
    assert after > 0
    # 非持有者续约必须失败，且不能改写 value
    assert await other.renew() is False
    assert await client.get(key) == "owner-a"


async def test_expired_lease_cannot_be_renewed_or_released_by_old_owner(client):
    """最危险的路径：租约过期 → 新 worker 抢占 → 老 worker 的 renew/release 不得动新租约。

    这是真库才能验证的语义（fakeredis 不会真的到期）。若 release 退化成无条件 DEL，
    老 worker 收尾时会把新持有者的锁删掉，第三个 worker 立刻又能进来。
    """
    key = _key()
    old = Lease(client, key, 300, "old-worker")
    new = Lease(client, key, 5000, "new-worker")
    assert await old.acquire()

    await asyncio.sleep(0.6)  # 等过 PX 300ms：键真实消失
    assert await client.get(key) is None
    assert await old.held_by_me() is False

    assert await new.acquire() is True
    assert await old.renew() is False
    await old.release()  # 不得删除新持有者的租约
    assert await client.get(key) == "new-worker"


async def test_release_only_deletes_own_lease(client):
    key = _key()
    lease = Lease(client, key, 5000, "owner-a")
    assert await lease.acquire()
    await lease.release()
    assert await client.get(key) is None
    # 重复 release 是幂等的，不抛错
    await lease.release()
