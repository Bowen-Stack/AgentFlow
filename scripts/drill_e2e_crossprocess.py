#!/usr/bin/env python3
"""Executable cross-process AgentFlow drill.

Default mode is a side-effect-free dry-run. ``--execute`` uses the real gateway and
engine routes, waits for the event stream and MySQL projection, and exercises terminal
immutability and preview recovery. Execute only against a disposable environment.

A terminal-event replay requires --allow-event-injection because it inserts one synthetic
late event for the drill execution into PostgreSQL. Preview restart verification requires
--restart-engine and a container name; without it the preview stage fails explicitly rather
than claiming restart coverage. No credentials are printed or written to the report.
"""

from __future__ import annotations

import argparse
import json
import subprocess
import time
import urllib.error
import urllib.request
import uuid
from dataclasses import dataclass, field
from typing import Any

PATH_SUBMIT = "/api/v1/workflows/{definition_id}/executions"
PATH_EXECUTION = "/api/v1/executions/{execution_id}"
PATH_EVENTS = "/api/v1/executions/{execution_id}/events"
PATH_ENGINE_READY = "/internal/health/ready"
PATH_GATEWAY_PROBE = "/engine/internal/metrics"

STAGES = [
    "preflight",
    "gateway_whitelist",
    "submit_execution",
    "engine_event_stream",
    "projection_terminal",
    "terminal_immutable",
    "preview_no_resume",
    "report",
]

TERMINAL_STATUS = {
    "ExecutionCompleted": "SUCCEEDED",
    "ExecutionFailed": "FAILED",
    "ExecutionCancelled": "CANCELLED",
    "ExecutionTimedOut": "TIMED_OUT",
}


@dataclass
class Result:
    execute: bool
    checks: list[dict[str, Any]] = field(default_factory=list)
    started: float = field(default_factory=time.time)

    def add(self, stage: str, ok: bool | None, detail: str) -> None:
        self.checks.append({"stage": stage, "ok": ok, "detail": detail})
        label = "SKIP" if ok is None else "PASS" if ok else "FAIL"
        print(f" [{label}] {stage}: {detail}")

    def dump(self, path: str) -> dict[str, Any]:
        passed = sum(1 for check in self.checks if check["ok"] is True)
        skipped = sum(1 for check in self.checks if check["ok"] is None)
        report = {
            "kind": "drill-crossprocess-e2e",
            "project": "AgentFlow",
            "executed": self.execute,
            "note": (
                "dry-run registration only; no request or database assertion executed"
                if not self.execute
                else "real API/database drill; credentials omitted"
            ),
            "passed": passed,
            "skipped": skipped,
            "total": len(self.checks),
            "checks": self.checks,
            "elapsed_s": round(time.time() - self.started, 3),
        }
        if path:
            with open(path, "w", encoding="utf-8") as handle:
                json.dump(report, handle, ensure_ascii=False, indent=2)
        return report


def http_json(
    method: str,
    url: str,
    body: dict[str, Any] | None,
    headers: dict[str, str],
    timeout: float,
) -> tuple[int, dict[str, Any]]:
    data = json.dumps(body).encode("utf-8") if body is not None else None
    request = urllib.request.Request(url, data=data, method=method, headers=headers)
    try:
        with urllib.request.urlopen(request, timeout=timeout) as response:
            raw = response.read().decode("utf-8", "replace")
            parsed = json.loads(raw) if raw.strip() else {}
            return response.status, parsed if isinstance(parsed, dict) else {
                "data": parsed
            }
    except urllib.error.HTTPError as exc:
        raw = exc.read().decode("utf-8", "replace")
        try:
            parsed = json.loads(raw)
        except ValueError:
            parsed = {"error": raw[:500]}
        return exc.code, parsed if isinstance(parsed, dict) else {"error": parsed}
    except (urllib.error.URLError, TimeoutError, OSError) as exc:
        return -1, {"error": type(exc).__name__}


def data_of(body: dict[str, Any]) -> dict[str, Any]:
    data = body.get("data")
    return data if isinstance(data, dict) else body


def pg_sql(container: str, sql: str) -> tuple[bool, str]:
    command = [
        "docker",
        "exec",
        container,
        "psql",
        "-U",
        "agentflow",
        "-d",
        "agentflow_events",
        "-At",
        "-c",
        sql,
    ]
    try:
        completed = subprocess.run(
            command, capture_output=True, text=True, timeout=30, check=False
        )
    except (OSError, TimeoutError, subprocess.SubprocessError) as exc:
        return False, type(exc).__name__
    if completed.returncode != 0:
        return False, (completed.stderr or completed.stdout).strip()[:500]
    return True, completed.stdout.strip()


def wait_ready(
    url: str, headers: dict[str, str], timeout: float, deadline_s: float
) -> bool:
    deadline = time.monotonic() + deadline_s
    while time.monotonic() < deadline:
        code, _ = http_json("GET", url, None, headers, timeout)
        if code == 200:
            return True
        time.sleep(1)
    return False


def run(args: argparse.Namespace) -> int:
    result = Result(execute=args.execute)
    print("=" * 72)
    print("AgentFlow cross-process drill | execute =", args.execute)
    if not args.execute:
        print(
            "DRY-RUN: registrations only; no request or database assertion is executed."
        )
        for stage in STAGES:
            result.add(stage, None, "dry-run registration only; not executed")
        report = result.dump(args.report)
        print(f"\nDry-run registrations: {report['skipped']}/{report['total']} skipped, 0 passed")
        return 0

    missing = [
        name
        for name, value in [
            ("--access-token", args.access_token),
            ("--version-id", args.version_id),
            ("--internal-token", args.internal_token),
        ]
        if not value
    ]
    if missing:
        for stage in STAGES:
            result.add(stage, False, "missing required " + ", ".join(missing))
        result.dump(args.report)
        return 1

    auth = {
        "Content-Type": "application/json",
        "Authorization": f"Bearer {args.access_token}",
        "X-Space-Id": args.tenant,
    }
    engine_auth = {"X-Internal-Token": args.internal_token}
    gateway_ok = wait_ready(args.gateway_url + "/health", {}, args.timeout, 10)
    engine_ok = wait_ready(
        args.engine_url + PATH_ENGINE_READY, engine_auth, args.timeout, 10
    )
    result.add(
        "preflight",
        gateway_ok and engine_ok,
        f"gateway health={gateway_ok}, engine PG+Redis readiness={engine_ok}",
    )

    code, _ = http_json(
        "GET",
        args.gateway_url + PATH_GATEWAY_PROBE,
        None,
        dict(auth, **{"X-Internal-Token": "client-supplied"}),
        args.timeout,
    )
    whitelist_ok = code == 404
    result.add(
        "gateway_whitelist",
        whitelist_ok,
        f"non-allowlisted /engine/internal/metrics returned HTTP {code} (expected 404)",
    )

    idempotency_key = "drill-" + uuid.uuid4().hex
    submit_path = PATH_SUBMIT.format(definition_id=args.definition_id)
    code, body = http_json(
        "POST",
        args.gateway_url + submit_path,
        {
            "versionId": args.version_id,
            "idempotencyKey": idempotency_key,
            "variables": {},
        },
        auth,
        args.timeout,
    )
    execution_id = str(data_of(body).get("executionId") or "")
    try:
        uuid.UUID(execution_id)
    except ValueError:
        execution_id = ""
    submit_ok = code == 200 and body.get("code") == "OK" and bool(execution_id)
    result.add(
        "submit_execution",
        submit_ok,
        f"HTTP {code}, valid executionId={bool(execution_id)}, idempotency key generated",
    )
    if not execution_id:
        for stage in STAGES[3:-1]:
            result.add(
                stage, False, "cannot execute stage without a submitted execution"
            )
        result.add("report", True, "failure report written")
        result.dump(args.report)
        return 1

    # An allowlisted engine call must succeed even when the client supplies a bogus token;
    # the gateway strips it and injects the server-side credential.
    code, _ = http_json(
        "GET",
        args.gateway_url + f"/engine/internal/executions/{execution_id}/state",
        None,
        dict(auth, **{"X-Internal-Token": "client-supplied"}),
        args.timeout,
    )
    if code != 200:
        result.checks[1]["ok"] = False
        result.checks[1]["detail"] += (
            f"; allowlisted token replacement returned HTTP {code}"
        )
    else:
        result.checks[1]["detail"] += (
            "; allowlisted call replaced client token successfully"
        )

    events: list[dict[str, Any]] = []
    terminal_status = ""
    last_seq = 0
    monotonic = True
    deadline = time.monotonic() + args.wait_timeout
    events_url = args.gateway_url + PATH_EVENTS.format(execution_id=execution_id)
    while time.monotonic() < deadline and not terminal_status:
        code, body = http_json(
            "GET",
            events_url + f"?afterSeq={last_seq}&limit=500",
            None,
            auth,
            args.timeout,
        )
        page = data_of(body)
        batch = page.get("events")
        if code != 200 or not isinstance(batch, list):
            monotonic = False
            break
        for event in batch:
            if not isinstance(event, dict) or not isinstance(event.get("seq"), int):
                monotonic = False
                continue
            if event["seq"] <= last_seq:
                monotonic = False
            last_seq = event["seq"]
            events.append(event)
            terminal_status = TERMINAL_STATUS.get(str(event.get("eventType")), "")
        if not terminal_status:
            time.sleep(1)
    stream_ok = monotonic and bool(events) and bool(terminal_status)
    result.add(
        "engine_event_stream",
        stream_ok,
        f"events={len(events)}, lastSeq={last_seq}, strictlyMonotonic={monotonic}, "
        f"terminal={terminal_status or 'missing'}",
    )

    projected_status = ""
    deadline = time.monotonic() + args.wait_timeout
    execution_url = args.gateway_url + PATH_EXECUTION.format(execution_id=execution_id)
    while time.monotonic() < deadline:
        code, body = http_json("GET", execution_url, None, auth, args.timeout)
        execution = data_of(body).get("execution")
        if code == 200 and isinstance(execution, dict):
            projected_status = str(execution.get("status") or "")
            if projected_status and projected_status == terminal_status:
                break
        time.sleep(1)
    projection_ok = bool(terminal_status) and projected_status == terminal_status
    result.add(
        "projection_terminal",
        projection_ok,
        f"engine terminal={terminal_status or 'missing'}, MySQL projection={projected_status or 'missing'}",
    )

    if not args.allow_event_injection:
        result.add(
            "terminal_immutable",
            False,
            "refusing synthetic late-event write without --allow-event-injection",
        )
    elif not projection_ok:
        result.add(
            "terminal_immutable",
            False,
            "projection has no consistent terminal baseline",
        )
    else:
        late_type = (
            "ExecutionCancelled"
            if terminal_status == "SUCCEEDED"
            else "ExecutionCompleted"
        )
        sql = (
            "INSERT INTO execution_event "
            "(execution_id,event_type,node_key,payload,aggregate_version) "
            f"SELECT '{execution_id}','{late_type}',NULL,"
            '\'{"drill":"late-terminal-replay"}\'::jsonb,'
            "COALESCE(MAX(aggregate_version),0)+1 FROM execution_event "
            f"WHERE execution_id='{execution_id}' RETURNING seq"
        )
        ok, output = pg_sql(args.pg_container, sql)
        injected_seq = int(output.splitlines()[-1]) if ok and output.isdigit() else -1
        observed = False
        if injected_seq > 0:
            deadline = time.monotonic() + args.wait_timeout
            while time.monotonic() < deadline:
                code, body = http_json(
                    "GET",
                    events_url + f"?afterSeq={last_seq}&limit=500",
                    None,
                    auth,
                    args.timeout,
                )
                batch = data_of(body).get("events")
                if code == 200 and isinstance(batch, list):
                    observed = any(event.get("seq") == injected_seq for event in batch)
                    if observed:
                        break
                time.sleep(1)
        time.sleep(3)  # allow the projector to consume the observed late event
        code, body = http_json("GET", execution_url, None, auth, args.timeout)
        execution = data_of(body).get("execution")
        after = str(execution.get("status")) if isinstance(execution, dict) else ""
        tracker_ok, tracker = pg_sql(
            args.pg_container,
            f"SELECT status FROM execution_tracker WHERE execution_id='{execution_id}'",
        )
        immutable_ok = (
            ok
            and observed
            and code == 200
            and after == terminal_status
            and tracker_ok
            and tracker == "TERMINAL"
        )
        result.add(
            "terminal_immutable",
            immutable_ok,
            f"lateEventSeq={injected_seq}, observed={observed}, before={terminal_status}, "
            f"after={after or 'unknown'}, tracker={tracker if tracker_ok else 'query failed'}",
        )

    preview_dsl = {
        "dslVersion": "1.0",
        "nodes": [{"key": "start", "type": "start", "config": {}}],
        "edges": [],
    }
    code, preview = http_json(
        "POST",
        args.engine_url + "/internal/nodes/preview",
        {
            "dsl": preview_dsl,
            "nodeKey": "start",
            "variables": {},
            "tenantId": args.tenant,
            "spaceId": args.tenant,
            "requestedBy": "crossprocess-drill",
            "timeoutMs": 1,
        },
        dict(engine_auth, **{"Content-Type": "application/json"}),
        args.timeout + 5,
    )
    preview_id = str(preview.get("executionId") or "")
    try:
        uuid.UUID(preview_id)
    except ValueError:
        preview_id = ""
    if code != 200 or not preview_id:
        result.add(
            "preview_no_resume", False, f"preview request failed with HTTP {code}"
        )
    else:
        tracker_ok, tracker = pg_sql(
            args.pg_container,
            f"SELECT status FROM execution_tracker WHERE execution_id='{preview_id}'",
        )
        spec_ok, spec_count = pg_sql(
            args.pg_container,
            f"SELECT COUNT(*) FROM execution_spec WHERE execution_id='{preview_id}'",
        )
        count_ok, event_count = pg_sql(
            args.pg_container,
            f"SELECT COUNT(*) FROM execution_event WHERE execution_id='{preview_id}'",
        )
        finalized = (
            tracker_ok
            and tracker == "TERMINAL"
            and spec_ok
            and spec_count == "0"
            and count_ok
            and event_count.isdigit()
            and int(event_count) > 0
        )
        restarted = False
        stable = False
        if finalized and args.restart_engine:
            restarted = (
                subprocess.run(
                    ["docker", "restart", args.engine_container],
                    capture_output=True,
                    text=True,
                    timeout=60,
                    check=False,
                ).returncode
                == 0
            )
            ready = restarted and wait_ready(
                args.engine_url + PATH_ENGINE_READY,
                engine_auth,
                args.timeout,
                args.wait_timeout,
            )
            if ready:
                time.sleep(3)  # allow startup and periodic recovery scans to run
                tracker2_ok, tracker2 = pg_sql(
                    args.pg_container,
                    f"SELECT status FROM execution_tracker WHERE execution_id='{preview_id}'",
                )
                spec2_ok, spec2_count = pg_sql(
                    args.pg_container,
                    f"SELECT COUNT(*) FROM execution_spec WHERE execution_id='{preview_id}'",
                )
                count2_ok, event_count2 = pg_sql(
                    args.pg_container,
                    f"SELECT COUNT(*) FROM execution_event WHERE execution_id='{preview_id}'",
                )
                stable = (
                    tracker2_ok
                    and tracker2 == "TERMINAL"
                    and spec2_ok
                    and spec2_count == "0"
                    and count2_ok
                    and event_count2 == event_count
                )
        preview_ok = finalized and args.restart_engine and stable
        result.add(
            "preview_no_resume",
            preview_ok,
            f"previewId={preview_id}, finalized={finalized}, restartRequested={args.restart_engine}, "
            f"restarted={restarted}, stableAfterRecovery={stable}"
            + (
                ""
                if args.restart_engine
                else " (use --restart-engine for restart coverage)"
            ),
        )

    result.add("report", True, args.report or "in-memory report")
    report = result.dump(args.report)
    print(f"\nCross-process drill result: {report['passed']}/{report['total']}")
    return 0 if report["passed"] == report["total"] else 1


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--execute", action="store_true")
    parser.add_argument("--gateway-url", default="http://127.0.0.1:8080")
    parser.add_argument("--engine-url", default="http://127.0.0.1:8000")
    parser.add_argument(
        "--access-token", default="", help="control-plane JWT; never logged"
    )
    parser.add_argument(
        "--internal-token", default="", help="engine ingress token; never logged"
    )
    parser.add_argument("--tenant", default="11111111-1111-1111-1111-111111111111")
    parser.add_argument("--definition-id", required=False, default="")
    parser.add_argument("--version-id", default="")
    parser.add_argument(
        "--timeout", type=float, default=5.0, help="single HTTP request timeout"
    )
    parser.add_argument("--wait-timeout", type=float, default=120.0)
    parser.add_argument("--report", default="")
    parser.add_argument("--pg-container", default="agentflow-postgres")
    parser.add_argument("--allow-event-injection", action="store_true")
    parser.add_argument("--restart-engine", action="store_true")
    parser.add_argument("--engine-container", default="agentflow-engine")
    args = parser.parse_args(argv)
    if args.execute and not args.definition_id:
        parser.error("--definition-id is required with --execute")
    return run(args)


if __name__ == "__main__":
    raise SystemExit(main())
