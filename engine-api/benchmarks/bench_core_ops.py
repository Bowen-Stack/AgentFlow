"""engine-api 组件级微基准（离线，无外部依赖）。

覆盖三个在热路径上反复执行、且与外部服务无关的组件：
1. `validate_dsl`：工作流发布/试跑前的 DSL 校验；
2. `build_context`：检索命中切片拼装（含不可信边界转义与 32KB 上限裁剪）；
3. `rrf_fuse`：向量与词法两路召回融合。
另附 JSON 日志格式化单条耗时（结构化日志不应成为显著开销）。

用法（在 engine-api 目录下）：
    python benchmarks/bench_core_ops.py --iterations 300
"""

from __future__ import annotations

import argparse
import logging
import statistics
import time

from app.config import Settings
from app.dsl.validate import validate_dsl
from app.nodes.retrieval import build_context
from app.observability.logging import JsonFormatter
from app.rag.fusion import rrf_fuse


def _demo_dsl() -> dict:
    return {
        "dslVersion": "1.0",
        "variables": {"question": {"type": "string", "required": True, "pii": True}},
        "defaults": {
            "timeoutMs": 5000,
            "maxParallelism": 4,
            "retry": {"maxAttempts": 3, "backoffMs": 100, "backoffMultiplier": 2},
        },
        "nodes": [
            {"key": "start", "type": "start", "config": {}},
            {
                "key": "draft",
                "type": "llm",
                "config": {
                    "model": "mock-large",
                    "promptTemplate": "请根据问题起草答案要点：{{ vars.question }}",
                    "maxTokens": 64,
                },
            },
            {
                "key": "enrich",
                "type": "tool",
                "config": {
                    "connectorId": "test.search",
                    "operation": "search",
                    "paramsMapping": {"q": "{{ vars.question }}"},
                },
            },
            {
                "key": "final",
                "type": "llm",
                "config": {
                    "model": "mock-large",
                    "promptTemplate": "要点：{{ nodes.draft.output.text }}\n"
                    "检索：{{ nodes.enrich.output.result }}\n"
                    "问题：{{ vars.question }}",
                    "maxTokens": 64,
                },
            },
            {
                "key": "end",
                "type": "end",
                "config": {"resultMapping": {"answer": "{{ nodes.final.output.text }}"}},
            },
        ],
        "edges": [
            {"from": "start", "to": "draft"},
            {"from": "draft", "to": "enrich"},
            {"from": "enrich", "to": "final"},
            {"from": "final", "to": "end"},
        ],
    }


def _hits(count: int, chars: int) -> list[dict]:
    return [
        {
            "documentTitle": f"文档{i}",
            "ordinal": i,
            "score": 0.9 - i * 0.01,
            "content": ("检索片段内容 <tag> & 注入文本 " * (chars // 20))[:chars],
        }
        for i in range(count)
    ]


def _bench(fn, iterations: int, warmup: int = 5) -> tuple[float, float]:
    for _ in range(warmup):
        fn()
    samples: list[float] = []
    for _ in range(iterations):
        started = time.perf_counter()
        fn()
        samples.append((time.perf_counter() - started) * 1000)
    ordered = sorted(samples)
    p95 = ordered[max(0, min(len(ordered) - 1, int(len(ordered) * 0.95) - 1))]
    return statistics.median(samples), p95


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--iterations", type=int, default=300)
    args = parser.parse_args()

    settings = Settings()
    dsl = _demo_dsl()
    hits = _hits(20, 800)
    lexical = [{"chunkId": f"c{i}", "content": "内容", "score": 0.5} for i in range(50)]
    vector = [{"chunkId": f"c{i}", "content": "内容", "score": 0.8} for i in range(50, 100)]
    formatter = JsonFormatter()
    record = logging.LogRecord(
        "bench",
        logging.INFO,
        __file__,
        1,
        "http_request method=GET path=/internal/health",
        (),
        None,
    )
    record.traceId = "trace-123"

    checks: list[tuple[str, object]] = [
        ("validate_dsl（5 节点演示工作流）", lambda: validate_dsl(dsl, settings)),
        ("build_context（20 块 × 800 字符）", lambda: build_context(hits)),
        ("rrf_fuse（50 + 50 候选）", lambda: rrf_fuse(lexical, vector, 10)),
        ("JsonFormatter.format（单条日志）", lambda: formatter.format(record)),
    ]
    for name, fn in checks:
        median_ms, p95_ms = _bench(fn, args.iterations)
        print(f"{name}: median={median_ms:.3f} ms, p95={p95_ms:.3f} ms, n={args.iterations}")


if __name__ == "__main__":
    main()
