"""引擎侧数据保留期后台任务（AF3-38）。

配置与 Java workflow-service `agentflow.retention` 对齐（环境变量同名）：
- AF_RETENTION_ENABLED（默认 true）
- AF_RETENTION_EVENT_DAYS（默认 90，0 = 事件/溢出事件/副作用账本不清理）
- AF_RETENTION_NODE_IO_DAYS（默认 90，0 = node_io 不清理）
- AF_RETENTION_BATCH_SIZE（默认 500）
- AF_RETENTION_SWEEP_INTERVAL_S（默认 21600 秒，每 6 小时扫一次；Java 侧为每日 cron）

只归档已终态且超过保留期的执行，未完成/挂起执行不会被处理，仍可正常恢复。
"""

from __future__ import annotations

import asyncio
import logging
from typing import Any

import asyncpg

from ..config import Settings
from ..governance.redact import safe_exception_summary
from .archive import archive_retention

logger = logging.getLogger(__name__)


class RetentionWorker:
    def __init__(self, pool: asyncpg.Pool, settings: Settings) -> None:
        self._pool = pool
        self._settings = settings
        self._task: asyncio.Task[None] | None = None
        self._stop = asyncio.Event()

    @property
    def task(self) -> asyncio.Task[None] | None:
        return self._task

    def active(self) -> bool:
        return self._task is not None and not self._task.done()

    async def run_once(self) -> dict[str, Any]:
        """执行一次保留期归档；未启用时直接返回 skipped 报告。"""
        if not self._settings.retention_enabled:
            return {"enabled": False, "skipped": True}
        report = await archive_retention(
            self._pool,
            event_days=self._settings.retention_event_days,
            node_io_days=self._settings.retention_node_io_days,
            batch_size=self._settings.retention_batch_size,
            apply=True,
        )
        report["enabled"] = True
        return report

    def start(self, *, run_immediately: bool = True) -> asyncio.Task[None] | None:
        """启动定期清理后台任务；未启用/保留期为 0 时返回 None。"""
        if not self._settings.retention_enabled:
            return None
        if self._settings.retention_event_days <= 0 and self._settings.retention_node_io_days <= 0:
            return None
        if self._task is not None and not self._task.done():
            return self._task
        self._stop = asyncio.Event()
        self._task = asyncio.create_task(self._loop(run_immediately=run_immediately))
        return self._task

    async def _loop(self, *, run_immediately: bool) -> None:
        interval = max(1.0, float(self._settings.retention_sweep_interval_s))
        first = True
        while not self._stop.is_set():
            if not (first and not run_immediately):
                try:
                    report = await self.run_once()
                    if any(
                        int(report.get(key, 0) or 0) > 0
                        for key in (
                            "events",
                            "eventOverflow",
                            "sideEffectLedger",
                            "nodeIo",
                            "specs",
                            "trackers",
                        )
                    ):
                        logger.info("retention sweep finished %s", report)
                except asyncio.CancelledError:
                    raise
                except Exception as exc:
                    logger.warning(
                        "retention sweep failed code=EXEC-RETENTION-001 error=%s",
                        safe_exception_summary(exc),
                    )
            first = False
            try:
                await asyncio.wait_for(self._stop.wait(), timeout=interval)
                return
            except TimeoutError:
                continue

    async def stop(self) -> None:
        self._stop.set()
        task = self._task
        self._task = None
        if task is not None and not task.done():
            task.cancel()
            await asyncio.gather(task, return_exceptions=True)
