"""按月归档 AgentFlow 事件库（）。

用法（默认只统计、不移动数据）::

    python -m app.db.archive --months 6            # dry-run：只统计候选执行数与事件数
    python -m app.db.archive --months 6 --apply    # 真正搬迁归档

归档范围：``execution_tracker.status = 'TERMINAL'`` 且 ``updated_at`` 早于保留期的
执行。每个批次在**单事务**内把该批执行从主表迁往 ``*_archive`` 表：
side_effect_ledger → event_overflow → execution_event → node_io → execution_spec →
execution_tracker。
归档是幂等的：已归档执行不再出现在候选查询里；失败批次整体回滚，不影响主表。

按天数保留（与 Java agentflow.retention 配置对齐）::

    python -m app.db.archive --event-days 90 --node-io-days 90 --apply

events 与 node_io 可分别设置保留期，0 表示该项不清理；只处理
``execution_tracker.status = 'TERMINAL'`` 且已超过保留期的执行，未完成执行
（OPEN / 挂起审批）不会被碰，之后仍可正常恢复。
"""

from __future__ import annotations

import argparse
import asyncio
import json
import uuid
from datetime import UTC, datetime, timedelta
from typing import Any

import asyncpg

_CANDIDATES_SQL = (
    "SELECT execution_id FROM execution_tracker"
    " WHERE status = 'TERMINAL' AND updated_at < now() - make_interval(months => $1)"
    " ORDER BY updated_at"
)
_COUNTS_SQL = (
    "SELECT"
    " (SELECT count(*) FROM execution_event WHERE execution_id = ANY($1::uuid[])) AS events,"
    " (SELECT count(*) FROM node_io WHERE execution_id = ANY($1::uuid[])) AS node_io,"
    " (SELECT count(*) FROM event_overflow WHERE execution_id = ANY($1::uuid[])) AS overflow"
)
_MOVE_SIDE_EFFECTS_SQL = (
    "WITH moved AS (DELETE FROM side_effect_ledger"
    " WHERE execution_id = ANY($1::uuid[]) RETURNING *)"
    " INSERT INTO side_effect_ledger_archive"
    " (operation_id, fingerprint, execution_id, first_event_seq, created_at)"
    " SELECT operation_id, fingerprint, execution_id, first_event_seq, created_at FROM moved"
)
_MOVE_OVERFLOW_SQL = (
    "WITH moved AS (DELETE FROM event_overflow WHERE execution_id = ANY($1::uuid[]) RETURNING *)"
    " INSERT INTO event_overflow_archive"
    " (execution_id, event_seq, payload, content_hash, created_at)"
    " SELECT execution_id, event_seq, payload, content_hash, created_at FROM moved"
)
_MOVE_EVENTS_SQL = (
    "WITH moved AS (DELETE FROM execution_event WHERE execution_id = ANY($1::uuid[]) RETURNING *)"
    " INSERT INTO execution_event_archive"
    " (seq, execution_id, event_type, node_key, payload, aggregate_version,"
    " created_at, fencing_token)"
    " SELECT seq, execution_id, event_type, node_key, payload, aggregate_version, created_at,"
    " fencing_token FROM moved"
)
_MOVE_NODE_IO_SQL = (
    "WITH moved AS (DELETE FROM node_io WHERE execution_id = ANY($1::uuid[]) RETURNING *)"
    " INSERT INTO node_io_archive"
    " (execution_id, node_key, direction, payload, content_hash, created_at)"
    " SELECT execution_id, node_key, direction, payload, content_hash, created_at FROM moved"
)
_MOVE_SPECS_SQL = (
    "WITH moved AS (DELETE FROM execution_spec WHERE execution_id = ANY($1::uuid[]) RETURNING *)"
    " INSERT INTO execution_spec_archive (execution_id, spec, created_at)"
    " SELECT execution_id, spec, created_at FROM moved"
)
_MOVE_TRACKERS_SQL = (
    "WITH moved AS (DELETE FROM execution_tracker WHERE execution_id = ANY($1::uuid[]) RETURNING *)"
    " INSERT INTO execution_tracker_archive (execution_id, status, last_seq, updated_at)"
    " SELECT execution_id, status, last_seq, updated_at FROM moved"
)


async def archive_executions(
    pool: asyncpg.Pool,
    *,
    older_than_months: int = 6,
    batch_size: int = 200,
    apply: bool = False,
) -> dict[str, Any]:
    """把超期的终态执行批量迁入归档表；返回统计信息。"""
    if older_than_months < 1:
        raise ValueError("older_than_months must be >= 1")
    if batch_size < 1:
        raise ValueError("batch_size must be positive")
    candidates = [
        uuid.UUID(str(row["execution_id"]))
        for row in await pool.fetch(_CANDIDATES_SQL, older_than_months)
    ]
    report: dict[str, Any] = {
        "mode": "apply" if apply else "dry-run",
        "olderThanMonths": older_than_months,
        "batches": 0,
        "executions": 0,
        "events": 0,
        "nodeIo": 0,
        "eventOverflow": 0,
    }
    for offset in range(0, len(candidates), batch_size):
        batch = candidates[offset : offset + batch_size]
        counts = await pool.fetchrow(_COUNTS_SQL, batch)
        report["events"] += int(counts["events"])
        report["nodeIo"] += int(counts["node_io"])
        report["eventOverflow"] += int(counts["overflow"])
        report["executions"] += len(batch)
        report["batches"] += 1
        if not apply:
            continue
        async with pool.acquire() as conn, conn.transaction():
            await conn.execute(_MOVE_SIDE_EFFECTS_SQL, batch)
            await conn.execute(_MOVE_OVERFLOW_SQL, batch)
            await conn.execute(_MOVE_EVENTS_SQL, batch)
            await conn.execute(_MOVE_NODE_IO_SQL, batch)
            await conn.execute(_MOVE_SPECS_SQL, batch)
            await conn.execute(_MOVE_TRACKERS_SQL, batch)
    return report


# ---------------------------------------------------------- 按保留期归档（天）

_SELECT_EVENT_CANDIDATES_SQL = (
    "SELECT t.execution_id FROM execution_tracker t"
    " WHERE t.status = 'TERMINAL' AND t.updated_at < $1"
    " AND (EXISTS (SELECT 1 FROM execution_event e WHERE e.execution_id = t.execution_id)"
    "      OR EXISTS (SELECT 1 FROM event_overflow o WHERE o.execution_id = t.execution_id)"
    "      OR EXISTS (SELECT 1 FROM side_effect_ledger s"
    "                 WHERE s.execution_id = t.execution_id))"
    " ORDER BY t.updated_at LIMIT $2"
)
_SELECT_NODE_IO_CANDIDATES_SQL = (
    "SELECT t.execution_id FROM execution_tracker t"
    " WHERE t.status = 'TERMINAL' AND t.updated_at < $1"
    " AND EXISTS (SELECT 1 FROM node_io n WHERE n.execution_id = t.execution_id)"
    " ORDER BY t.updated_at LIMIT $2"
)
_SELECT_METADATA_CANDIDATES_SQL = (
    "SELECT t.execution_id FROM execution_tracker t"
    " WHERE t.status = 'TERMINAL' AND t.updated_at < $1"
    " AND NOT EXISTS (SELECT 1 FROM execution_event e WHERE e.execution_id = t.execution_id)"
    " AND NOT EXISTS (SELECT 1 FROM event_overflow o WHERE o.execution_id = t.execution_id)"
    " AND NOT EXISTS (SELECT 1 FROM side_effect_ledger s"
    "                 WHERE s.execution_id = t.execution_id)"
    " AND NOT EXISTS (SELECT 1 FROM node_io n WHERE n.execution_id = t.execution_id)"
    " ORDER BY t.updated_at LIMIT $2"
)

_EVENT_COUNT_SQL = (
    "SELECT"
    " (SELECT count(*) FROM execution_event e JOIN execution_tracker t"
    "    ON t.execution_id = e.execution_id"
    "    WHERE t.status = 'TERMINAL' AND t.updated_at < $1) AS events,"
    " (SELECT count(*) FROM event_overflow o JOIN execution_tracker t"
    "    ON t.execution_id = o.execution_id"
    "    WHERE t.status = 'TERMINAL' AND t.updated_at < $1) AS overflow,"
    " (SELECT count(*) FROM side_effect_ledger s JOIN execution_tracker t"
    "    ON t.execution_id = s.execution_id"
    "    WHERE t.status = 'TERMINAL' AND t.updated_at < $1) AS side_effects"
)
_NODE_IO_COUNT_SQL = (
    "SELECT count(*) AS node_io FROM node_io n JOIN execution_tracker t"
    " ON t.execution_id = n.execution_id"
    " WHERE t.status = 'TERMINAL' AND t.updated_at < $1"
)
_METADATA_COUNT_SQL = (
    "SELECT"
    " (SELECT count(*) FROM execution_tracker t"
    "    WHERE t.status = 'TERMINAL' AND t.updated_at < $1"
    "    AND NOT EXISTS (SELECT 1 FROM execution_event e"
    "                    WHERE e.execution_id = t.execution_id)"
    "    AND NOT EXISTS (SELECT 1 FROM event_overflow o"
    "                    WHERE o.execution_id = t.execution_id)"
    "    AND NOT EXISTS (SELECT 1 FROM side_effect_ledger s"
    "                    WHERE s.execution_id = t.execution_id)"
    "    AND NOT EXISTS (SELECT 1 FROM node_io n"
    "                    WHERE n.execution_id = t.execution_id)) AS trackers,"
    " (SELECT count(*) FROM execution_spec sp JOIN execution_tracker t"
    "    ON t.execution_id = sp.execution_id"
    "    WHERE t.status = 'TERMINAL' AND t.updated_at < $1"
    "    AND NOT EXISTS (SELECT 1 FROM execution_event e"
    "                    WHERE e.execution_id = t.execution_id)"
    "    AND NOT EXISTS (SELECT 1 FROM event_overflow o"
    "                    WHERE o.execution_id = t.execution_id)"
    "    AND NOT EXISTS (SELECT 1 FROM side_effect_ledger s"
    "                    WHERE s.execution_id = t.execution_id)"
    "    AND NOT EXISTS (SELECT 1 FROM node_io n"
    "                    WHERE n.execution_id = t.execution_id)) AS specs"
)

_MAX_RETENTION_ROUNDS = 200


def _affected(status: str) -> int:
    try:
        return int(str(status).split()[-1])
    except (ValueError, IndexError):
        return 0


def _cutoff(days: int, now: datetime | None) -> datetime:
    base = now or datetime.now(UTC)
    if base.tzinfo is None:
        base = base.replace(tzinfo=UTC)
    return base - timedelta(days=days)


async def archive_retention(
    pool: asyncpg.Pool,
    *,
    event_days: int,
    node_io_days: int,
    batch_size: int = 500,
    apply: bool = True,
    now: datetime | None = None,
) -> dict[str, Any]:
    """按保留天数归档事件/节点 I/O/溢出事件（以及全部清空后的 spec/tracker）。

    只选中 ``execution_tracker.status = 'TERMINAL'`` 且终态时间（tracker.updated_at）
    早于保留期的执行；未完成/挂起执行永远不在候选里，可继续恢复。
    event_days 与 node_io_days 独立生效（0 = 该项不清理）。
    """
    if event_days < 0 or node_io_days < 0:
        raise ValueError("retention days must be >= 0")
    if batch_size < 1:
        raise ValueError("batch_size must be positive")
    report: dict[str, Any] = {
        "mode": "apply" if apply else "dry-run",
        "eventDays": event_days,
        "nodeIoDays": node_io_days,
        "batches": 0,
        "executions": 0,
        "events": 0,
        "eventOverflow": 0,
        "sideEffectLedger": 0,
        "nodeIo": 0,
        "specs": 0,
        "trackers": 0,
    }
    if event_days == 0 and node_io_days == 0:
        return report
    touched: set[uuid.UUID] = set()
    event_cutoff = _cutoff(event_days, now) if event_days > 0 else None
    node_cutoff = _cutoff(node_io_days, now) if node_io_days > 0 else None

    if not apply:
        if event_cutoff is not None:
            row = await pool.fetchrow(_EVENT_COUNT_SQL, event_cutoff)
            report["events"] = int(row["events"])
            report["eventOverflow"] = int(row["overflow"])
            report["sideEffectLedger"] = int(row["side_effects"])
        if node_cutoff is not None:
            row = await pool.fetchrow(_NODE_IO_COUNT_SQL, node_cutoff)
            report["nodeIo"] = int(row["node_io"])
        enabled = [c for c in (event_cutoff, node_cutoff) if c is not None]
        meta_cutoff = max(enabled) if enabled else None
        if meta_cutoff is not None:
            row = await pool.fetchrow(_METADATA_COUNT_SQL, meta_cutoff)
            report["specs"] = int(row["specs"])
            report["trackers"] = int(row["trackers"])
        return report

    # 1) 事件 + 溢出事件 + 副作用账本
    if event_cutoff is not None:
        for _ in range(_MAX_RETENTION_ROUNDS):
            rows = await pool.fetch(_SELECT_EVENT_CANDIDATES_SQL, event_cutoff, batch_size)
            batch = [uuid.UUID(str(r["execution_id"])) for r in rows]
            if not batch:
                break
            async with pool.acquire() as conn, conn.transaction():
                side = _affected(await conn.execute(_MOVE_SIDE_EFFECTS_SQL, batch))
                overflow = _affected(await conn.execute(_MOVE_OVERFLOW_SQL, batch))
                events = _affected(await conn.execute(_MOVE_EVENTS_SQL, batch))
            report["sideEffectLedger"] += side
            report["eventOverflow"] += overflow
            report["events"] += events
            report["batches"] += 1
            touched.update(batch)
            if len(batch) < batch_size:
                break

    # 2) 节点输入输出
    if node_cutoff is not None:
        for _ in range(_MAX_RETENTION_ROUNDS):
            rows = await pool.fetch(_SELECT_NODE_IO_CANDIDATES_SQL, node_cutoff, batch_size)
            batch = [uuid.UUID(str(r["execution_id"])) for r in rows]
            if not batch:
                break
            async with pool.acquire() as conn, conn.transaction():
                node_io = _affected(await conn.execute(_MOVE_NODE_IO_SQL, batch))
            report["nodeIo"] += node_io
            report["batches"] += 1
            touched.update(batch)
            if len(batch) < batch_size:
                break

    # 3) 元数据：只有所有保留的数据集都已清空且超过最晚保留期时才移除 spec/tracker，
    #    这样某数据集配置为 0（不清理）时仍保留 tracker 供后续清理与恢复扫描判断。
    enabled = [c for c in (event_cutoff, node_cutoff) if c is not None]
    meta_cutoff = max(enabled) if enabled else None
    if meta_cutoff is not None:
        for _ in range(_MAX_RETENTION_ROUNDS):
            rows = await pool.fetch(_SELECT_METADATA_CANDIDATES_SQL, meta_cutoff, batch_size)
            batch = [uuid.UUID(str(r["execution_id"])) for r in rows]
            if not batch:
                break
            async with pool.acquire() as conn, conn.transaction():
                specs = _affected(await conn.execute(_MOVE_SPECS_SQL, batch))
                trackers = _affected(await conn.execute(_MOVE_TRACKERS_SQL, batch))
            report["specs"] += specs
            report["trackers"] += trackers
            report["batches"] += 1
            touched.update(batch)
            if len(batch) < batch_size:
                break

    report["executions"] = len(touched)
    return report


def _parse_args(argv: list[str] | None = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        description="Archive terminal executions/events/node_io past retention (days or months)"
    )
    parser.add_argument("--months", type=int, default=None, help="legacy: move whole executions")
    parser.add_argument("--days", type=int, default=None, help="set both event/node_io days")
    parser.add_argument("--event-days", type=int, default=None, help="event retention in days")
    parser.add_argument("--node-io-days", type=int, default=None, help="node_io retention in days")
    parser.add_argument("--batch-size", type=int, default=None, help="executions per batch")
    parser.add_argument("--apply", action="store_true", help="actually move rows (default dry-run)")
    parser.add_argument("--dsn", default="", help="override AF_PG_DSN / default DSN")
    return parser.parse_args(argv)


async def _main(args: argparse.Namespace) -> dict[str, Any]:
    from ..config import get_settings

    settings = get_settings()
    dsn = args.dsn or settings.pg_dsn
    if args.days is not None:
        if args.event_days is None:
            args.event_days = args.days
        if args.node_io_days is None:
            args.node_io_days = args.days
    use_days = args.event_days is not None or args.node_io_days is not None
    months = args.months if args.months is not None else (None if use_days else 6)
    batch_size = args.batch_size or (settings.retention_batch_size if use_days else 200)
    pool = await asyncpg.create_pool(dsn, min_size=1, max_size=2)
    try:
        if months is not None:
            return await archive_executions(
                pool,
                older_than_months=months,
                batch_size=batch_size,
                apply=args.apply,
            )
        return await archive_retention(
            pool,
            event_days=(
                args.event_days if args.event_days is not None else settings.retention_event_days
            ),
            node_io_days=(
                args.node_io_days
                if args.node_io_days is not None
                else settings.retention_node_io_days
            ),
            batch_size=batch_size,
            apply=args.apply,
        )
    finally:
        await pool.close()


def main(argv: list[str] | None = None) -> int:
    args = _parse_args(argv)
    report = asyncio.run(_main(args))
    print(json.dumps(report, ensure_ascii=False))
    return 0


if __name__ == "__main__":  # pragma: no cover - CLI entry
    raise SystemExit(main())
