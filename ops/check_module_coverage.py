"""核心模块分支覆盖率门禁。

为什么不用「全局 50%」：全局数字会被低风险的 api/DTO/启动装配稀释，无法阻止
engine/nodes 这些真正决定正确性的模块退化。本脚本按目录设**分模块分支覆盖率**
下限。

为什么不直接读 pytest-cov 写的 coverage.json：那份报告在「Python 3.14 + 多个
--cov-report 组合 + 大量测试」时会早于全部覆盖率数据落盘（实测同一份数据
terminal 报告与 json 相差 20pt 以上），门禁读它等于抛硬币。这里改为在项目目录里
用 coverage 自己的 `json` 命令从 .coverage **重新渲染**一份报告再解析。

另外两个口径细节：
- 只统计 branches（行覆盖作为参考，不设独立门槛）——分支覆盖更难被「无断言测试」蒙过去。
- 必须跑真实 PG/Redis 集成测试：events/rag 的 SQL 路径在替身上覆盖不到，只跑单测
  会低于门槛，这是刻意的（契约未运行就不算已验证）。

用法：python ops/check_module_coverage.py engine-api [--min-ratio 1.0]
"""

from __future__ import annotations

import json
import subprocess
import sys
import tempfile
from pathlib import Path

# 模块前缀 → 分支覆盖率下限（百分数）。
# 基线取自 2026-12-14 Linux（unit + integration + COVERAGE_CORE=ctrace）实测 74.48%，
# 逐模块向下取整后留 1~2pt 余量。
TARGETS: dict[str, float] = {
    "app/engine/": 72.0,
    "app/nodes/": 71.0,
    "app/commands/": 75.0,
    "app/dsl/": 88.0,
    "app/eval/": 70.0,
    "app/events/": 83.0,
    "app/governance/": 84.0,
    "app/rag/": 61.0,
}
OVERALL_BRANCH = 73.0


def _pct(covered: int, total: int) -> float:
    return 100.0 * covered / total if total else 0.0


def _render_report(target: Path) -> dict:
    """target 是 .coverage 所在目录时重新渲染；是 json 文件时直接读（调试用）。"""
    if target.suffix == ".json":
        return json.loads(target.read_text(encoding="utf-8"))
    with tempfile.NamedTemporaryFile(suffix=".json", delete=False) as handle:
        out = Path(handle.name)
    try:
        subprocess.run(
            [sys.executable, "-m", "coverage", "json", "-o", str(out)],
            cwd=str(target),
            check=True,
            capture_output=True,
        )
        return json.loads(out.read_text(encoding="utf-8"))
    finally:
        out.unlink(missing_ok=True)


def main(argv: list[str]) -> int:
    target = Path(argv[1] if len(argv) > 1 else ".")
    report = _render_report(target)
    totals = report["totals"]
    overall = _pct(totals["covered_branches"], totals["num_branches"])
    ok = overall >= OVERALL_BRANCH
    print(f"{'ok  ' if ok else 'FAIL'} overall branch: {overall:.2f}% (min {OVERALL_BRANCH}%)")

    files = {name.replace("\\", "/"): data for name, data in report["files"].items()}
    for prefix, minimum in TARGETS.items():
        matched = [d for n, d in files.items() if n.startswith(prefix)]
        covered = sum(d["summary"]["covered_branches"] for d in matched)
        total = sum(d["summary"]["num_branches"] for d in matched)
        pct = _pct(covered, total)
        # 匹配为空说明路径改了 / 报告口径变了：必须失败，否则门禁静默失效。
        good = bool(matched) and total > 0 and pct >= minimum
        print(
            f"{'ok  ' if good else 'FAIL'} {prefix:18s} {pct:6.2f}% branch "
            f"(min {minimum}%) [{total} branches]"
        )
        ok = ok and good
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main(sys.argv))
