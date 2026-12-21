"""AgentFlow 原生 tool-calling 基准（50 条中文任务）。

与 harness.py 的确定性回归不同：这里评测的是「模型能否正确使用 Agent 循环」
——工具选择、参数抽取、多步链路与无需调用时的静默。每个 case 走真实
AgentExecutor（同一套 tool calling 循环、授权校验、事件与幂等），仅模型与
连接器可替换：

- 默认真实运行：读取 AF_LLM_* 配置，直连 OpenAI 兼容端点；
- --self-test：用脚本化 provider 按标准答案回放，验证数据集与打分器自洽（CI 用）。

用法（engine-api 目录）：
    python -m app.eval.agent_bench --report eval-agent-report.json
    python -m app.eval.agent_bench --self-test
"""

from __future__ import annotations

import argparse
import ast
import asyncio
import json
import operator
import re
import sys
import time
import uuid
from datetime import UTC, datetime
from pathlib import Path
from typing import Any

from ..commands.base import CommandResult
from ..config import get_settings
from ..dsl.models import AgentConfig, AgentNode, AgentToolSpec
from ..nodes.agent import AgentExecutor
from ..nodes.base import NodeContext, Policy
from ..nodes.tool import ConnectorRegistry

DATASET_PATH = Path(__file__).with_name("agent_cases.json")

SYSTEM_PROMPT = (
    "你是一个严谨的任务型 Agent。只能使用提供的工具完成用户请求；"
    "不需要工具时直接回答。调用工具时参数必须严格符合 schema，不要编造工具不存在的参数。"
)


# ---------------------------------------------------------------- dataset


def load_dataset(path: Path | None = None) -> dict[str, Any]:
    data = json.loads((path or DATASET_PATH).read_text(encoding="utf-8"))
    validate_dataset(data)
    return data


def validate_dataset(data: dict[str, Any]) -> None:
    if not isinstance(data, dict):
        raise ValueError("dataset must be a JSON object")
    tools = data.get("tools")
    cases = data.get("cases")
    if not isinstance(tools, list) or not tools:
        raise ValueError("dataset.tools must be a non-empty list")
    names = [t.get("name") for t in tools]
    if len(names) != len(set(names)):
        raise ValueError("duplicate tool names in dataset")
    for tool in tools:
        for key in ("name", "description", "connectorId", "operation"):
            if not tool.get(key):
                raise ValueError(f"tool {tool.get('name')} missing {key}")
        if not isinstance(tool.get("parametersSchema"), dict):
            raise ValueError(f"tool {tool.get('name')} missing parametersSchema")
    if not isinstance(cases, list) or not cases:
        raise ValueError("dataset.cases must be a non-empty list")
    seen: set[str] = set()
    for case in cases:
        cid = case.get("id")
        if not cid or cid in seen:
            raise ValueError(f"missing or duplicate case id: {cid}")
        seen.add(cid)
        if not case.get("input"):
            raise ValueError(f"case {cid} missing input")
        expected = case.get("expected")
        if not isinstance(expected, dict):
            raise ValueError(f"case {cid} missing expected")
        seq = expected_sequence(expected)
        for step in seq:
            if step.get("tool") not in names:
                raise ValueError(f"case {cid} references unknown tool {step.get('tool')}")


def expected_sequence(expected: dict[str, Any]) -> list[dict[str, Any]]:
    if "sequence" in expected:
        seq = expected.get("sequence")
        if not isinstance(seq, list):
            raise ValueError("expected.sequence must be a list")
        return seq
    if expected.get("tool") is None:
        return []
    return [{"tool": expected["tool"], "arguments": expected.get("arguments") or {}}]


# ---------------------------------------------------------------- matching


def _norm(value: Any) -> str:
    return re.sub(r"\s+", " ", str(value)).strip().lower()


def match_value(matcher: Any, actual: Any) -> bool:
    if isinstance(matcher, dict):
        if "regex" in matcher:
            return re.search(str(matcher["regex"]), str(actual), re.IGNORECASE) is not None
        if "any" in matcher:
            return _norm(actual) in {_norm(x) for x in matcher["any"]}
        return False
    if _norm(actual) == _norm(matcher):
        return True
    try:
        return float(actual) == float(matcher)
    except (TypeError, ValueError):
        return False


def args_match(expected: dict[str, Any] | None, actual: Any) -> bool:
    if not expected:
        return True
    if not isinstance(actual, dict):
        return False
    for key, matcher in expected.items():
        if key not in actual:
            return False
        if not match_value(matcher, actual[key]):
            return False
    return True


def evaluate_case(case: dict[str, Any], tool_trace: list[dict[str, Any]]) -> dict[str, Any]:
    """按实际工具调用序列评估一条 case；返回逐项判定。"""
    seq = expected_sequence(case["expected"])
    actual = [
        {"name": t.get("name"), "arguments": t.get("arguments")}
        for t in tool_trace
        if isinstance(t, dict)
    ]
    selection_ok = len(actual) == len(seq) and all(
        a["name"] == e.get("tool") for a, e in zip(actual, seq, strict=False)
    )
    args_ok = selection_ok and all(
        args_match(e.get("arguments") or {}, a["arguments"])
        for a, e in zip(actual, seq, strict=False)
    )
    return {
        "selectionOk": selection_ok,
        "argumentsOk": args_ok,
        "success": bool(selection_ok and args_ok),
        "expected": [{"tool": e.get("tool"), "arguments": e.get("arguments") or {}} for e in seq],
        "actual": actual,
    }


# ---------------------------------------------------------------- connectors


def _safe_calc(expr: str) -> int | float:
    ops = {
        ast.Add: operator.add,
        ast.Sub: operator.sub,
        ast.Mult: operator.mul,
        ast.Div: operator.truediv,
        ast.Pow: operator.pow,
        ast.USub: operator.neg,
        ast.UAdd: operator.pos,
    }

    def ev(node: ast.AST) -> int | float:
        if isinstance(node, ast.Expression):
            return ev(node.body)
        if isinstance(node, ast.Constant) and isinstance(node.value, (int, float)):
            return node.value
        if isinstance(node, ast.BinOp) and type(node.op) in ops:
            return ops[type(node.op)](ev(node.left), ev(node.right))
        if isinstance(node, ast.UnaryOp) and type(node.op) in ops:
            return ops[type(node.op)](ev(node.operand))
        raise ValueError("unsupported expression")

    value = ev(ast.parse(expr, mode="eval"))
    if isinstance(value, float) and value.is_integer():
        return int(value)
    return round(value, 6) if isinstance(value, float) else value


class _BenchConnector:
    def __init__(self, connector_id: str) -> None:
        self.connector_id = connector_id

    async def invoke(
        self,
        *,
        call_id: str,
        operation: str,
        params: dict[str, Any],
        timeout_ms: int,
        trace_id: str,
        space_id: str = "",
        mcp_method: str | None = None,
        capability: str | None = None,
    ) -> CommandResult:
        started = time.monotonic()
        try:
            data = self._execute(operation, params)
        except Exception:  # 参数格式错误按永久失败返回给模型
            return CommandResult(
                ok=False,
                error_code="BENCH-BAD-ARGS",
                transient=False,
                latency_ms=int((time.monotonic() - started) * 1000),
            )
        return CommandResult(
            ok=True, data=data, latency_ms=int((time.monotonic() - started) * 1000)
        )

    @staticmethod
    def _execute(operation: str, params: dict[str, Any]) -> dict[str, Any]:
        if operation == "weather.query":
            city = str(params.get("city") or "未知城市")
            return {"city": city, "temperature": 26, "condition": "多云", "precipitation": "20%"}
        if operation == "docs.search":
            query = str(params.get("query") or "")
            return {"results": [{"title": f"{query} 制度说明", "snippet": "相关制度条款摘要。"}]}
        if operation == "calc.eval":
            expr = str(params.get("expression") or "")
            return {"expression": expr, "value": _safe_calc(expr)}
        if operation == "ticket.create":
            return {
                "ticketId": "INC-1001",
                "title": params.get("title"),
                "priority": params.get("priority"),
                "status": "open",
            }
        raise ValueError(f"unknown bench operation {operation}")


# ---------------------------------------------------------------- runner


def _node_for(dataset: dict[str, Any], model: str, max_steps: int, max_tokens: int) -> AgentNode:
    tools = [
        AgentToolSpec(
            name=t["name"],
            description=t["description"],
            connector_id=t["connectorId"],
            operation=t["operation"],
            parameters_schema=t["parametersSchema"],
        )
        for t in dataset["tools"]
    ]
    return AgentNode(
        key="agent",
        type="agent",
        config=AgentConfig(
            provider="openai-compatible",
            model=model,
            system_prompt=SYSTEM_PROMPT,
            user_prompt_template="{{ vars.question }}",
            tools=tools,
            tool_choice="auto",
            max_steps=max_steps,
            temperature=0.0,
            max_tokens=max_tokens,
        ),
    )


async def _run_case(
    executor: AgentExecutor,
    node: AgentNode,
    case: dict[str, Any],
    node_key: str = "agent",
) -> dict[str, Any]:
    emitted: list[tuple[str, str]] = []

    async def emit(event_type: Any, payload: dict[str, Any], *, node_key: str | None = None):
        emitted.append((str(event_type), ""))
        return None

    ctx = NodeContext(
        execution_id=uuid.uuid5(uuid.NAMESPACE_URL, f"agent-bench:{case['id']}"),
        node_key=node_key,
        attempt=1,
        seed=f"bench-seed:{case['id']}",
        trace_id=uuid.uuid5(uuid.NAMESPACE_URL, f"agent-bench-trace:{case['id']}").hex,
        variables={"question": case["input"]},
        variables_spec={},
        outputs={},
        node_statuses={},
        policy=Policy(token_budget=None, max_steps=None),
        budget=None,
        emit=emit,
        authorized_connector_ids=frozenset(t.connector_id for t in node.config.tools),
    )
    started = time.monotonic()
    error: str | None = None
    output: dict[str, Any] = {}
    tokens = 0
    try:
        result = await executor.execute(node, ctx)
        output = result.output
        tokens = int(result.token_used)
    except Exception as exc:  # 记录为失败 case，不中断整轮
        error = f"{type(exc).__name__}: {str(exc)[:200]}"
    latency_ms = int((time.monotonic() - started) * 1000)
    trace = output.get("toolCalls") or []
    scored = evaluate_case(case, trace if isinstance(trace, list) else [])
    return {
        "id": case["id"],
        "category": case["category"],
        "input": case["input"],
        "output": str(output.get("text") or "")[:500],
        "steps": int(output.get("steps") or 0),
        "tokens": tokens,
        "latencyMs": latency_ms,
        "error": error,
        **scored,
        "success": bool(scored["success"] and error is None),
    }


def _percentile(sorted_values: list[int], pct: float) -> int:
    if not sorted_values:
        return 0
    index = min(len(sorted_values) - 1, max(0, round((len(sorted_values) - 1) * pct)))
    return sorted_values[index]


async def run_benchmark(
    provider: Any,
    dataset: dict[str, Any],
    *,
    model: str,
    max_steps: int = 8,
    max_tokens: int = 512,
) -> dict[str, Any]:
    connectors = ConnectorRegistry(lambda cid: _BenchConnector(cid))
    executor = AgentExecutor({"openai-compatible": provider}, None, connectors, memory=None)
    node = _node_for(dataset, model, max_steps, max_tokens)
    results: list[dict[str, Any]] = []
    for case in dataset["cases"]:
        results.append(await _run_case(executor, node, case))

    total = len(results)
    success = sum(1 for r in results if r["success"])
    selection = sum(1 for r in results if r["selectionOk"])
    arguments = sum(1 for r in results if r["argumentsOk"])
    latencies = sorted(int(r["latencyMs"]) for r in results)
    by_category: dict[str, dict[str, Any]] = {}
    for r in results:
        bucket = by_category.setdefault(r["category"], {"cases": 0, "success": 0})
        bucket["cases"] += 1
        bucket["success"] += 1 if r["success"] else 0
    for bucket in by_category.values():
        bucket["successRate"] = (
            round(bucket["success"] / bucket["cases"], 4) if bucket["cases"] else 0.0
        )
    return {
        "benchmark": dataset.get("name"),
        "version": dataset.get("version"),
        "provider": getattr(provider, "name", "unknown"),
        "model": model,
        "generatedAt": datetime.now(UTC).isoformat(),
        "summary": {
            "cases": total,
            "selectionAccuracy": round(selection / total, 4) if total else 0.0,
            "argumentAccuracy": round(arguments / total, 4) if total else 0.0,
            "taskSuccessRate": round(success / total, 4) if total else 0.0,
            "avgSteps": round(sum(r["steps"] for r in results) / total, 2) if total else 0.0,
            "avgTokens": round(sum(r["tokens"] for r in results) / total, 1) if total else 0.0,
            "latencyP50Ms": _percentile(latencies, 0.5),
            "latencyP95Ms": _percentile(latencies, 0.95),
        },
        "byCategory": by_category,
        "cases": results,
    }


# ---------------------------------------------------------------- scripted self-test


def sample_from_regex(pattern: str) -> str:
    """从本数据集的受限正则里构造一个可匹配样例（仅用于 --self-test 回放）。"""
    first = pattern.split("|")[0]
    sample = first
    for token in (r"\s*", r"\s+", r"\s"):
        sample = sample.replace(token, "")
    sample = sample.replace(r"\*\*", "**")
    sample = sample.replace(r"\*", "*").replace(r"\.", ".").replace(r"\(", "(").replace(r"\)", ")")
    sample = sample.replace(r"\+", "+")
    sample = sample.replace(".*", "")
    sample = re.sub(r"(.)\?", r"\1", sample)
    return sample


def materialize(matcher: Any) -> Any:
    if isinstance(matcher, dict):
        if "any" in matcher:
            return matcher["any"][0]
        if "regex" in matcher:
            return sample_from_regex(str(matcher["regex"]))
        return ""
    return matcher


class ScriptedToolProvider:
    """按标准答案逐轮回放工具调用：验证数据集/打分器/AgentExecutor 自洽。"""

    name = "scripted-self-test"

    def __init__(self, dataset: dict[str, Any]) -> None:
        # AgentExecutor 对用户输入过一层 PII 脱敏，会把全角问号/逗号等规范成半角，
        # 回放时按同样口径建索引，避免脚本 provider 因标点归一化匹配不上。
        from ..governance.pii import mask_text
        from ..governance.untrusted import wrap_untrusted

        # Agent 先把用户变量包进 <untrusted> 再做 PII 规范化，回放键按同一顺序构造。
        self._by_input = {
            wrap_untrusted(mask_text(c["input"]).masked, source="var:question"): c
            for c in dataset["cases"]
        }

    async def chat_with_tools(
        self, *, messages: list[dict[str, Any]], **kwargs: Any
    ) -> CommandResult:
        user = next((m["content"] for m in messages if m.get("role") == "user"), "")
        case = self._by_input.get(user)
        model = str(kwargs.get("model") or "scripted")
        if case is None:
            return CommandResult(
                ok=True,
                data={"content": "unknown input", "toolCalls": [], "finishReason": "stop"},
                token_usage=1,
                latency_ms=0,
                extra={"model": model},
            )
        seq = expected_sequence(case["expected"])
        done = sum(1 for m in messages if m.get("role") == "tool")
        if done < len(seq):
            step = seq[done]
            args = {k: materialize(v) for k, v in (step.get("arguments") or {}).items()}
            return CommandResult(
                ok=True,
                data={
                    "content": "",
                    "toolCalls": [
                        {
                            "id": f"call_{done}",
                            "type": "function",
                            "name": step["tool"],
                            "arguments": json.dumps(args, ensure_ascii=False),
                        }
                    ],
                    "finishReason": "tool_calls",
                },
                token_usage=5,
                latency_ms=1,
                extra={"model": model},
            )
        return CommandResult(
            ok=True,
            data={"content": "已完成。", "toolCalls": [], "finishReason": "stop"},
            token_usage=5,
            latency_ms=1,
            extra={"model": model},
        )


def validate_samples(dataset: dict[str, Any]) -> None:
    """确认每个正则样例确实能命中自身正则，避免自测回放掩盖数据集错误。"""
    for case in dataset["cases"]:
        for step in expected_sequence(case["expected"]):
            for key, matcher in (step.get("arguments") or {}).items():
                if isinstance(matcher, dict) and "regex" in matcher:
                    sample = sample_from_regex(str(matcher["regex"]))
                    if re.search(str(matcher["regex"]), sample, re.IGNORECASE) is None:
                        raise ValueError(
                            f"case {case['id']} arg {key}: sample {sample!r} does not match "
                            f"regex {matcher['regex']!r}"
                        )


# ---------------------------------------------------------------- CLI


async def _run_cli(args: argparse.Namespace) -> int:
    dataset = load_dataset(args.dataset)
    validate_samples(dataset)
    if args.self_test:
        report = await run_benchmark(
            ScriptedToolProvider(dataset), dataset, model=args.model or "scripted-self-test"
        )
        _print_summary(report)
        if report["summary"]["taskSuccessRate"] != 1.0:
            failing = [c["id"] for c in report["cases"] if not c["success"]]
            print(f"self-test failed cases: {failing}", file=sys.stderr)
            return 1
        print(f"self-test OK: {report['summary']['cases']} cases, all passed")
        return 0

    settings = get_settings()
    if not settings.llm_base_url or not settings.llm_api_key:
        print(
            "AF_LLM_BASE_URL / AF_LLM_API_KEY 未配置：真实基准需要 OpenAI 兼容端点；"
            "离线自检请使用 --self-test",
            file=sys.stderr,
        )
        return 2
    from ..commands.providers.openai_compatible import OpenAICompatibleProvider

    provider = OpenAICompatibleProvider.from_settings(settings)
    try:
        model = args.model or settings.llm_model
        report = await run_benchmark(provider, dataset, model=model)
    finally:
        await provider.aclose()
    _print_summary(report)
    if args.report:
        args.report.write_text(
            json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
        )
        print(f"report written: {args.report}")
    return 0 if report["summary"]["taskSuccessRate"] >= args.threshold else 1


def _print_summary(report: dict[str, Any]) -> None:
    s = report["summary"]
    print(
        f"[{report['benchmark']}] model={report['model']} cases={s['cases']} "
        f"selection={s['selectionAccuracy']:.1%} args={s['argumentAccuracy']:.1%} "
        f"success={s['taskSuccessRate']:.1%} avgSteps={s['avgSteps']} "
        f"avgTokens={s['avgTokens']} p50={s['latencyP50Ms']}ms p95={s['latencyP95Ms']}ms"
    )
    for category, bucket in sorted(report["byCategory"].items()):
        print(f"  {category}: {bucket['success']}/{bucket['cases']} ({bucket['successRate']:.1%})")


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        prog="app.eval.agent_bench", description="AgentFlow 原生 tool-calling 基准"
    )
    parser.add_argument("--dataset", type=Path, default=DATASET_PATH)
    parser.add_argument("--model", default=None)
    parser.add_argument("--report", type=Path, default=None)
    parser.add_argument("--self-test", action="store_true", help="脚本化回放自检（无需模型）")
    parser.add_argument("--threshold", type=float, default=0.6, help="任务成功率门禁")
    args = parser.parse_args(argv)
    return asyncio.run(_run_cli(args))


if __name__ == "__main__":
    raise SystemExit(main())
