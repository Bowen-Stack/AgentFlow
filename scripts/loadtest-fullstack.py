"""AgentFlow 全栈负载测试（需先起全栈：基础设施 + 四个 Java 服务 + 引擎）。

只依赖 httpx（engine-api 虚拟环境已装），不需要额外压测工具。
测量口径：
- trigger_ms：POST /api/v1/workflows/{id}/executions 的 HTTP 往返耗时；
- e2e_ms：从发起触发到轮询看到终态的墙钟时间，覆盖网关、workflow-service、
  引擎调度、模型调用（本地为 e2e/support/fake_openai.py 替身）、事件回写与审计链路；
- read_ms：GET /api/v1/executions?limit=20 的 HTTP 往返耗时；
- throughput：完成的执行数 / 并发执行阶段墙钟时间。

用法（仓库根执行，服务见 scripts/start-dev.sh / CI e2e 步骤）：
    engine-api/.venv/Scripts/python scripts/loadtest-fullstack.py \
        --concurrency 10 --executions 50 --read-requests 200
"""

from __future__ import annotations

import argparse
import json
import math
import queue
import sys
import threading
import time
import uuid
from concurrent.futures import ThreadPoolExecutor
from typing import Any

import httpx

DEMO_DSL: dict[str, Any] = {
    "dslVersion": "1.0",
    "variables": {"question": {"type": "string", "required": True, "pii": True}},
    "defaults": {"timeoutMs": 60000, "maxParallelism": 4},
    "nodes": [
        {"key": "start", "type": "start", "config": {}},
        {
            "key": "draft",
            "type": "llm",
            "config": {
                "provider": "openai-compatible",
                "model": "deepseek-chat",
                "promptTemplate": "请简要回答：{{ vars.question }}",
                "maxTokens": 256,
            },
        },
        {
            "key": "end",
            "type": "end",
            "config": {"resultMapping": {"answer": "{{ nodes.draft.output.text }}"}},
        },
    ],
    "edges": [
        {"from": "start", "to": "draft"},
        {"from": "draft", "to": "end"},
    ],
}

TERMINAL = ("SUCCEEDED", "FAILED", "CANCELLED", "TIMED_OUT")


def percentile(samples: list[float], pct: float) -> float:
    if not samples:
        return 0.0
    ordered = sorted(samples)
    rank = max(1, math.ceil(pct / 100 * len(ordered)))
    return round(ordered[rank - 1], 2)


def summarize(samples: list[float]) -> dict[str, float]:
    return {
        "samples": len(samples),
        "p50": percentile(samples, 50),
        "p95": percentile(samples, 95),
        "p99": percentile(samples, 99),
        "mean": round(sum(samples) / len(samples), 2) if samples else 0.0,
    }


def headers(token: str, space: str) -> dict[str, str]:
    return {"Authorization": f"Bearer {token}", "X-Space-Id": space}


def login(client: httpx.Client, email: str, password: str) -> str:
    resp = client.post("/api/v1/auth/login", json={"email": email, "password": password})
    resp.raise_for_status()
    return str(resp.json()["data"]["accessToken"])


def prepare_workflow(
    client: httpx.Client,
    admin_token: str,
    editor_token: str,
    space: str,
) -> str:
    editor = headers(editor_token, space)
    admin = headers(admin_token, space)
    resp = client.post(
        "/api/v1/workflows",
        json={"name": f"loadtest-{uuid.uuid4().hex[:8]}"},
        headers=editor,
    )
    resp.raise_for_status()
    workflow_id = resp.json()["data"]["id"]
    resp = client.put(
        f"/api/v1/workflows/{workflow_id}/draft", json=DEMO_DSL, headers=editor
    )
    resp.raise_for_status()
    resp = client.post(f"/api/v1/workflows/{workflow_id}/versions", headers=editor)
    resp.raise_for_status()
    version_id = resp.json()["data"]["id"]
    resp = client.post(
        f"/api/v1/workflows/{workflow_id}/publish",
        json={"versionId": version_id},
        headers=admin,
    )
    resp.raise_for_status()
    return workflow_id


def trigger_and_wait(
    client: httpx.Client,
    hdrs: dict[str, str],
    workflow_id: str,
    timeout_s: float,
    poll_interval_s: float,
) -> tuple[float, float, str]:
    started = time.perf_counter()
    payload = {
        "idempotencyKey": uuid.uuid4().hex,
        "variables": {"question": "全栈负载测试：一句话说明 AgentFlow 的作用"},
        "policy": {"tokenBudget": 8000, "maxSteps": 30, "deadlineMs": 60000},
    }
    resp = client.post(
        f"/api/v1/workflows/{workflow_id}/executions",
        json=payload,
        headers=hdrs,
    )
    resp.raise_for_status()
    trigger_ms = (time.perf_counter() - started) * 1000
    execution_id = resp.json()["data"]["executionId"]
    status = str(resp.json()["data"]["status"])
    while status not in TERMINAL:
        if time.perf_counter() - started > timeout_s:
            status = "TIMEOUT"
            break
        time.sleep(poll_interval_s)
        detail = client.get(
            f"/api/v1/executions/{execution_id}", headers=hdrs
        )
        detail.raise_for_status()
        status = str(detail.json()["data"]["execution"]["status"])
    e2e_ms = (time.perf_counter() - started) * 1000
    return trigger_ms, e2e_ms, status


def run_execution_phase(
    args: argparse.Namespace,
    editor_token: str,
    workflow_id: str,
    tasks: queue.Queue[int],
) -> dict[str, Any]:
    hdrs = headers(editor_token, args.space)
    trigger_ms: list[float] = []
    e2e_ms: list[float] = []
    statuses: dict[str, int] = {}
    errors: list[str] = []
    lock = threading.Lock()

    def worker() -> None:
        client = httpx.Client(base_url=args.base_url, timeout=args.request_timeout)
        try:
            while True:
                try:
                    tasks.get_nowait()
                except queue.Empty:
                    return
                try:
                    trig, total, status = trigger_and_wait(
                        client,
                        hdrs,
                        workflow_id,
                        args.exec_timeout,
                        args.poll_interval,
                    )
                    with lock:
                        trigger_ms.append(round(trig, 2))
                        e2e_ms.append(round(total, 2))
                        statuses[status] = statuses.get(status, 0) + 1
                except Exception as exc:  # noqa: BLE001 - 压测需收集全部失败样本
                    with lock:
                        errors.append(f"{type(exc).__name__}: {exc}")
        finally:
            client.close()

    started = time.perf_counter()
    with ThreadPoolExecutor(max_workers=args.concurrency) as pool:
        list(pool.map(lambda _: worker(), range(args.concurrency)))
    wall = time.perf_counter() - started
    succeeded = statuses.get("SUCCEEDED", 0)
    return {
        "requested": args.executions,
        "succeeded": succeeded,
        "statuses": statuses,
        "errors": errors[:5],
        "error_count": len(errors),
        "wall_seconds": round(wall, 3),
        "throughput_per_s": round(succeeded / wall, 2) if wall > 0 else 0.0,
        "trigger_ms": summarize(trigger_ms),
        "e2e_ms": summarize(e2e_ms),
    }


def run_read_phase(
    args: argparse.Namespace,
    editor_token: str,
    tasks: queue.Queue[int],
) -> dict[str, Any]:
    hdrs = headers(editor_token, args.space)
    read_ms: list[float] = []
    errors: list[str] = []
    lock = threading.Lock()

    def worker() -> None:
        client = httpx.Client(base_url=args.base_url, timeout=args.request_timeout)
        try:
            while True:
                try:
                    tasks.get_nowait()
                except queue.Empty:
                    return
                t0 = time.perf_counter()
                try:
                    resp = client.get(
                        "/api/v1/executions", params={"limit": 20}, headers=hdrs
                    )
                    resp.raise_for_status()
                    elapsed = (time.perf_counter() - t0) * 1000
                    with lock:
                        read_ms.append(round(elapsed, 2))
                except Exception as exc:  # noqa: BLE001
                    with lock:
                        errors.append(f"{type(exc).__name__}: {exc}")
        finally:
            client.close()

    started = time.perf_counter()
    with ThreadPoolExecutor(max_workers=args.concurrency) as pool:
        list(pool.map(lambda _: worker(), range(args.concurrency)))
    wall = time.perf_counter() - started
    ok = len(read_ms)
    return {
        "requested": args.read_requests,
        "succeeded": ok,
        "error_count": len(errors),
        "errors": errors[:5],
        "wall_seconds": round(wall, 3),
        "requests_per_s": round(ok / wall, 2) if wall > 0 else 0.0,
        "latency_ms": summarize(read_ms),
    }


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base-url", default="http://127.0.0.1:8080")
    parser.add_argument("--concurrency", type=int, default=10)
    parser.add_argument("--executions", type=int, default=50)
    parser.add_argument("--read-requests", type=int, default=200)
    parser.add_argument("--warmup", type=int, default=5)
    parser.add_argument("--read-warmup", type=int, default=20)
    parser.add_argument("--space", default="t-space-a")
    parser.add_argument("--admin-email", default="admin@agentflow.dev")
    parser.add_argument("--editor-email", default="editor@agentflow.dev")
    parser.add_argument("--password", default="agentflow123")
    parser.add_argument("--poll-interval", type=float, default=0.2)
    parser.add_argument("--exec-timeout", type=float, default=60.0)
    parser.add_argument("--request-timeout", type=float, default=30.0)
    parser.add_argument("--json", action="store_true", help="只输出 JSON")
    args = parser.parse_args()

    with httpx.Client(base_url=args.base_url, timeout=args.request_timeout) as client:
        admin_token = login(client, args.admin_email, args.password)
        editor_token = login(client, args.editor_email, args.password)
        workflow_id = prepare_workflow(client, admin_token, editor_token, args.space)

        hdrs = headers(editor_token, args.space)
        for _ in range(args.warmup):
            _, _, status = trigger_and_wait(
                client, hdrs, workflow_id, args.exec_timeout, args.poll_interval
            )
            if status != "SUCCEEDED":
                print(f"warmup execution ended with {status}", file=sys.stderr)
                return 1
        for _ in range(args.read_warmup):
            resp = client.get("/api/v1/executions", params={"limit": 20}, headers=hdrs)
            resp.raise_for_status()

    exec_queue: queue.Queue[int] = queue.Queue()
    for i in range(args.executions):
        exec_queue.put(i)
    read_queue: queue.Queue[int] = queue.Queue()
    for i in range(args.read_requests):
        read_queue.put(i)

    execution_result = run_execution_phase(args, editor_token, workflow_id, exec_queue)
    read_result = run_read_phase(args, editor_token, read_queue)
    report = {
        "base_url": args.base_url,
        "concurrency": args.concurrency,
        "warmup": args.warmup,
        "executions": execution_result,
        "reads": read_result,
    }
    if args.json:
        print(json.dumps(report, ensure_ascii=False, indent=2))
    else:
        ex = execution_result
        rd = read_result
        print(f"full-stack load test @ {args.base_url} (concurrency={args.concurrency})")
        print(
            f"executions: ok={ex['succeeded']}/{ex['requested']} "
            f"errors={ex['error_count']} wall={ex['wall_seconds']}s "
            f"throughput={ex['throughput_per_s']}/s statuses={ex['statuses']}"
        )
        for label, key in (("trigger", "trigger_ms"), ("e2e", "e2e_ms")):
            s = ex[key]
            print(
                f"  {label}: p50={s['p50']}ms p95={s['p95']}ms "
                f"p99={s['p99']}ms mean={s['mean']}ms n={s['samples']}"
            )
        print(
            f"reads: ok={rd['succeeded']}/{rd['requested']} "
            f"errors={rd['error_count']} rps={rd['requests_per_s']}/s"
        )
        s = rd["latency_ms"]
        print(
            f"  read: p50={s['p50']}ms p95={s['p95']}ms "
            f"p99={s['p99']}ms mean={s['mean']}ms n={s['samples']}"
        )
        if ex["errors"]:
            print("execution errors: " + "; ".join(ex["errors"]), file=sys.stderr)
        if rd["errors"]:
            print("read errors: " + "; ".join(rd["errors"]), file=sys.stderr)

    if execution_result["error_count"] or execution_result["succeeded"] != args.executions:
        return 1
    if read_result["error_count"] or read_result["succeeded"] != args.read_requests:
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
