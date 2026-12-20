"""节点内部并发原语：首个失败出现即取消其余分支/迭代。"""

from __future__ import annotations

import asyncio
from typing import Any


async def drain_cancel_on_error(tasks: list[asyncio.Task[Any]]) -> list[Any]:
    """按原顺序返回任务结果；任一任务抛出异常时取消其余仍在运行的任务。

    外层的取消（如执行总超时 / 租约丢失触发的 task.cancel）同样会进入
    finally 取消所有子任务，不会留下后台孤儿协程继续调用外部服务。
    """
    if not tasks:
        return []
    pending: set[asyncio.Task[Any]] = set(tasks)
    results: list[Any] = [None] * len(tasks)
    index = {task: i for i, task in enumerate(tasks)}
    failure: BaseException | None = None
    try:
        while pending:
            done, pending = await asyncio.wait(pending, return_when=asyncio.FIRST_COMPLETED)
            for task in done:
                try:
                    value = task.result()
                except BaseException as exc:
                    if failure is None:
                        failure = exc
                    continue
                results[index[task]] = value
            if failure is not None:
                break
    finally:
        if pending:
            for task in pending:
                task.cancel()
            await asyncio.gather(*pending, return_exceptions=True)
    if failure is not None:
        raise failure
    return results
