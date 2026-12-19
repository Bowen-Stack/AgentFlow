"""测试进程的默认环境声明。

生产守护改为 fail-closed（与 Java ProductionGuard 一致：未声明环境按生产处理）。
Java surefire 与 e2e 流水线都显式声明 AF_ENV=test；这里为 pytest 进程补上同样的
默认值，避免单元/集成测试在导入 app.main 时被生产守护拒绝。需要覆盖判定语义的
用例仍用 monkeypatch 显式删除/改写 AF_ENV。
"""

from __future__ import annotations

import os

os.environ.setdefault("AF_ENV", "test")
