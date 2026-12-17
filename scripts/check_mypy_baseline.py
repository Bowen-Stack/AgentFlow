#!/usr/bin/env python3
"""mypy 基线门禁：错误总数或单文件错误数超出登记基线即失败。

为什么用基线门禁
----------------
存量代码的类型错误清到一半时，直接把 mypy 提成硬门禁会长期红灯；而完全旁路
又拦不住新增错误。这里把当前每文件错误数登记在 scripts/mypy_baseline.json，
每次只与基线比对：总数不涨、单文件错误数不涨才算通过。

用法（在 engine-api 目录）：
    python ../scripts/check_mypy_baseline.py                 # 比对，超基线 exit 1
    python ../scripts/check_mypy_baseline.py --write-baseline # 重构后刷新基线（需评审 diff）
"""

from __future__ import annotations

import json
import re
import subprocess
import sys
from collections import Counter
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
PY_DIR = ROOT / "engine-api"
BASELINE = Path(__file__).resolve().parent / "mypy_baseline.json"
ERROR_RE = re.compile(r"^(?P<file>[^:\n]+):\d+(?::\d+)?: error: ")


def _run_mypy() -> tuple[int, str]:
    proc = subprocess.run(
        [sys.executable, "-m", "mypy", "--no-color-output"],
        cwd=PY_DIR,
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
        check=False,
    )
    return proc.returncode, proc.stdout + proc.stderr


def _counts(output: str) -> Counter[str]:
    counter: Counter[str] = Counter()
    for line in output.splitlines():
        match = ERROR_RE.match(line)
        if match:
            counter[match.group("file").replace("\\", "/")] += 1
    return counter


def _write_baseline(counter: Counter[str]) -> int:
    payload = {"total": sum(counter.values()), "files": dict(sorted(counter.items()))}
    BASELINE.write_text(json.dumps(payload, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(f"已写入基线：{payload['total']} 处错误，{len(counter)} 个文件 -> {BASELINE.relative_to(ROOT)}")
    return 0


def main() -> int:
    returncode, output = _run_mypy()
    if returncode not in (0, 1):
        print(f"mypy 执行失败（退出码 {returncode}）：\n{output[-2000:]}", file=sys.stderr)
        return 2

    counter = _counts(output)
    if "--write-baseline" in sys.argv:
        return _write_baseline(counter)

    if not BASELINE.exists():
        print(f"缺少基线文件：{BASELINE.relative_to(ROOT)}", file=sys.stderr)
        return 1
    baseline = json.loads(BASELINE.read_text(encoding="utf-8"))
    base_total = int(baseline.get("total", 0))
    base_files: dict[str, int] = baseline.get("files", {})
    total = sum(counter.values())
    increased = {
        name: count - int(base_files.get(name, 0))
        for name, count in counter.items()
        if count > int(base_files.get(name, 0))
    }
    if total > base_total or increased:
        print(f"mypy 错误数 {total} 超过基线 {base_total}：", file=sys.stderr)
        for name, delta in sorted(increased.items(), key=lambda item: -item[1])[:10]:
            print(f"  +{delta}  {name}", file=sys.stderr)
        return 1
    print(f"mypy 基线门禁通过：当前 {total} 处错误 <= 基线 {base_total}（{len(counter)} 个文件有错误）")
    return 0


if __name__ == "__main__":
    sys.exit(main())
