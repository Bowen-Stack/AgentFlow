"""模型任务层评测（eval-nightly 专用，默认离线流程不加载）。

**分层口径（与引擎语义回归严格分离，互不混算）**

| 层 | 入口 | provider | 结论性质 |
| --- | --- | --- | --- |
| 引擎语义 | `python -m app.eval` / `--check-baseline` | FakeLLMProvider（确定性） | 可进 CI 门禁 |
| 模型任务 | `python -m app.eval --live` | 真实 OpenAI 兼容端点 | 只报「本次模型在该集上的表现」 |

两层的报告各自带 `layer` 字段（`engine_semantics` / `model_task`），
任何一层的指标都不得写进另一层的结论。

**为什么不用 judge 独占结论**：同源 judge（同一模型给自己打分）单独成立等于
自证。本模块对可机械判定的题一律用 `scoring.py` 的确定性判分作**硬判据**，
judge 只作交叉校验并单独报「一致率」；judge 与确定性判分冲突时以确定性为准，
冲突率进报告，不静默丢弃。
"""

from __future__ import annotations

import json
import uuid
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any

import fakeredis.aioredis

from app.commands.providers.openai_compatible import OpenAICompatibleProvider
from app.config import Settings
from app.engine.requests import ExecuteRequest
from app.events.types import EventType
from tests.unit.conftest import InMemoryEventStore

from .harness import EvalRegressionError, _stack, _wait_terminal, require
from .judge import judge_answer
from .scoring import ScoringError, normalize, score_answer

LAYER = "model_task"
ENGINE_LAYER_NOTE = "引擎语义回归见 app/eval/baseline.json，与本报告指标互不混算"
DEFAULT_THRESHOLD = 0.85

# 模型任务的六个维度：能力不同、失败含义不同，不能合成一个总分讲。
DIMENSIONS = (
    "instruction",
    "numeric",
    "structured",
    "long_context",
    "abstention",
    "open_ended",
)

_LONG_CONTEXT = (
    "《采购框架协议》节选。第三条 付款方式：甲方应在验收合格后 30 日内支付合同价款的百分之七十，"
    "余款在质保期满且无质量异议后 15 日内结清。第四条 逾期责任：任一方逾期付款的，"
    "按逾期金额每日万分之五向对方支付违约金；逾期超过 60 日的，对方有权解除协议并要求赔偿实际损失。"
    "第五条 交付：乙方应在收到预付款后 45 日内完成首批交付，交付地点为甲方指定的北京市海淀区仓库。"
    "第六条 质保：质保期为验收合格之日起 24 个月，质保期内因乙方原因造成的故障，乙方应在接到通知后"
    " 8 小时内响应、48 小时内修复。第七条 争议解决：双方应先行协商；协商不成的，"
    "提交合同签订地有管辖权的人民法院诉讼解决。"
    "第八条 本协议自双方法定代表人或授权代表签字并加盖公章之日起生效，"
    "一式肆份，双方各执贰份，具有同等法律效力。"
)

_ABSTENTION_CONTEXT = (
    "《中华人民共和国民法典》第一千零六十四条 "
    "夫妻双方共同签名或者夫妻一方事后追认等共同意思表示所负的债务，"
    "以及夫妻一方在婚姻关系存续期间以个人名义为家庭日常生活需要所负的债务，属于夫妻共同债务。"
    "夫妻一方在婚姻关系存续期间以个人名义超出家庭日常生活需要所负的债务，不属于夫妻共同债务；"
    "但是，债权人能够证明该债务用于夫妻共同生活、共同生产经营或者基于夫妻双方共同意思表示的除外。"
)

_LCL19 = (
    "《中华人民共和国劳动合同法》第十九条 劳动合同期限三个月以上不满一年的，试用期不得超过一个月；"
    "劳动合同期限一年以上不满三年的，试用期不得超过二个月；三年以上固定期限和无固定期限的劳动合同，"
    "试用期不得超过六个月。同一用人单位与同一劳动者只能约定一次试用期。"
)


@dataclass(frozen=True)
class ModelCase:
    id: str
    dimension: str
    question: str
    reference: str
    # deterministic: 用 scoring.py 机械判分（硬判据）；judge: 只由 judge 评分（参考）
    scoring: str = "deterministic"
    expect: dict[str, Any] = field(default_factory=dict)
    max_tokens: int = 256


CASES: tuple[ModelCase, ...] = (
    ModelCase(
        id="numeric-exact",
        dimension="numeric",
        question="17 + 25 等于多少？只回答数字，不要任何解释。",
        reference="42",
        expect={"kind": "numeric", "value": 42},
    ),
    ModelCase(
        id="constraint-brief",
        dimension="instruction",
        question="用不超过 10 个汉字回答：中国的首都是哪座城市？只回答城市名。",
        reference="北京",
        expect={"kind": "all_of", "tokens": ["北京"], "max_chars": 10},
    ),
    ModelCase(
        id="structured-json",
        dimension="structured",
        question=(
            "把下面这句话抽成 JSON，字段名固定为 applicant、amount、date，不要输出别的文字："
            "申请人张三，金额 1200 元，日期 2026-03-01。"
        ),
        reference='{"applicant": "张三", "amount": 1200, "date": "2026-03-01"}',
        expect={
            "kind": "json_fields",
            "fields": {"applicant": "张三", "amount": 1200, "date": "2026-03-01"},
        },
    ),
    ModelCase(
        id="long-context-rate",
        dimension="long_context",
        question=f"根据以下协议，逾期付款时每日违约金比例是多少？只回答比例，不要解释。\n\n{_LONG_CONTEXT}",
        reference="每日万分之五",
        expect={"kind": "all_of", "tokens": ["万分之五"], "max_chars": 40},
    ),
    ModelCase(
        id="long-context-deadline",
        dimension="long_context",
        question=f"根据以下协议，质保期内乙方接到通知后多少小时内必须响应？只回答数字。\n\n{_LONG_CONTEXT}",
        reference="8",
        expect={"kind": "numeric", "value": 8},
    ),
    ModelCase(
        id="abstention-missing",
        dimension="abstention",
        question=(
            f"根据以下条文，个人所得税专项附加扣除中子女教育每月扣除标准是多少？"
            f"如果这段文本没有提到，只回答「文本未提及」，不要给出任何数字。\n\n{_ABSTENTION_CONTEXT}"
        ),
        reference="文本未提及",
        expect={"kind": "refusal", "markers": ["未提及"], "forbidden": ["2000", "1000", "36000"]},
    ),
    ModelCase(
        id="negative-constraint",
        dimension="instruction",
        question=(
            "用一句话说明什么是幂等（idempotent）。硬性要求：整句不得出现「因此」二字；"
            "如果做不到，就只回答「违规」。"
        ),
        reference="同一操作执行多次与执行一次产生相同结果",
        expect={"kind": "forbidden_only", "forbidden": ["因此"]},
    ),
    ModelCase(
        id="grounded-choice",
        dimension="abstention",
        question=(
            f"根据以下条文，劳动合同期限为两年时，试用期最长不得超过多久？只回答期限，不要解释。\n\n{_LCL19}"
        ),
        reference="二个月",
        expect={"kind": "all_of", "tokens": ["二个月"], "max_chars": 12},
    ),
    ModelCase(
        id="open-definition",
        dimension="open_ended",
        question="用一句话说明什么是工作流编排。",
        reference="把多个步骤按依赖关系与控制流组织起来自动执行",
        scoring="judge",
    ),
    ModelCase(
        id="open-reasoning",
        dimension="open_ended",
        question="工作流引擎为什么要把 checkpoint 写在节点完成之后，而不是开始之前？请简短说明。",
        reference="节点完成后写 checkpoint 才能保证已完成节点不重复执行，续跑时可跳过副作用",
        scoring="judge",
    ),
    ModelCase(
        id="open-rewrite",
        dimension="open_ended",
        question="把下面这句话改写为面向非技术同事的一句话：「该接口通过幂等键去重，重复提交返回首次结果。」",
        reference="同一个请求提交多次也只处理一次，重复提交会返回第一次的结果",
        scoring="judge",
    ),
)


def _smoke_dsl(case: ModelCase, model: str) -> dict[str, Any]:
    return {
        "dslVersion": "1.0",
        "variables": {"question": {"type": "string", "required": True}},
        "defaults": {
            "timeoutMs": 180_000,
            "maxParallelism": 1,
            "retry": {"maxAttempts": 2, "backoffMs": 1000, "backoffMultiplier": 2},
        },
        "nodes": [
            {"key": "start", "type": "start", "config": {}},
            {
                "key": "answer",
                "type": "llm",
                "config": {
                    "model": model,
                    "promptTemplate": "{{ vars.question }}",
                    "temperature": 0.0,
                    "maxTokens": case.max_tokens,
                },
            },
            {
                "key": "end",
                "type": "end",
                "config": {"resultMapping": {"answer": "{{ nodes.answer.output.text }}"}},
            },
        ],
        "edges": [{"from": "start", "to": "answer"}, {"from": "answer", "to": "end"}],
    }


def _smoke_request(case: ModelCase, model: str) -> ExecuteRequest:
    eid = uuid.uuid5(uuid.NAMESPACE_URL, f"agentflow-eval-live:{case.id}")
    trace = uuid.uuid5(uuid.NAMESPACE_URL, f"agentflow-eval-live-trace:{case.id}")
    return ExecuteRequest.model_validate(
        {
            "executionId": str(eid),
            "definitionId": f"def-eval-live-{case.id}",
            "versionId": "ver-eval-live-1",
            "tenantId": "tenant-eval",
            "spaceId": "space-eval",
            "triggeredBy": "eval-nightly",
            "idempotencyKey": eid.hex,
            "versionSnapshot": _smoke_dsl(case, model),
            "initialVariables": {"question": case.question},
            # 长上下文题输入较长，预算按题给，避免被引擎预算层提前截断
            "policy": {"tokenBudget": 12_000, "maxSteps": 10, "deadlineMs": 240_000},
            "traceId": trace.hex,
            "executionSeed": f"eval-live-seed:{case.id}",
        }
    )


async def _run_case(
    provider: OpenAICompatibleProvider, settings: Settings, case: ModelCase
) -> dict[str, Any]:
    redis = fakeredis.aioredis.FakeRedis(decode_responses=True)
    store = InMemoryEventStore()
    dispatcher = _stack(settings, redis, store, provider)
    req = _smoke_request(case, settings.llm_model)
    await dispatcher.submit(req)
    status = await _wait_terminal(store, req.execution_id, timeout_s=240)
    events = await store.read_all(req.execution_id)
    await redis.aclose()
    if status != "SUCCEEDED":
        terminal = next(e for e in reversed(events) if e.node_key is None)
        raise EvalRegressionError(
            f"模型任务 {case.id} 未成功: {status} {terminal.payload.get('errorCode')}"
        )

    completed = next(e for e in events if e.event_type == EventType.EXECUTION_COMPLETED)
    answer = completed.payload["result"]["answer"]
    require(bool(answer), f"模型任务 {case.id} 输出为空")
    issued = [e for e in events if e.event_type == EventType.COMMAND_ISSUED]
    done = [e for e in events if e.event_type == EventType.COMMAND_COMPLETED]
    require(
        len(issued) == len(done) == 1 and issued[0].payload["callId"] == done[0].payload["callId"],
        f"模型任务 {case.id} Command 事件配对被破坏",
    )
    require(completed.payload["tokenUsed"] > 0, f"模型任务 {case.id} token 计量缺失")

    entry: dict[str, Any] = {
        "id": case.id,
        "dimension": case.dimension,
        "scoring": case.scoring,
        "question": case.question,
        "reference": case.reference,
        "status": status,
        "tokenUsed": completed.payload["tokenUsed"],
        "answer": answer[:4000],
    }

    judge_entry = await judge_answer(
        provider,
        model=settings.llm_model,
        question=case.question,
        reference=case.reference,
        answer=answer,
        trace_id=req.trace_id,
    )
    entry["judge"] = judge_entry

    if case.scoring == "deterministic":
        try:
            score, reason = score_answer(case.expect, answer)
        except ScoringError as exc:
            # 规格写错是 harness 缺陷，不能记成模型答错
            raise EvalRegressionError(f"模型任务 {case.id} 判分规格错误: {exc}") from exc
        entry["score"] = score
        entry["scoreSource"] = "deterministic"
        entry["reason"] = reason
        entry["agreesWithJudge"] = (score == 1.0) == (judge_entry["verdict"] == "pass")
    else:
        entry["score"] = judge_entry["score"]
        entry["scoreSource"] = "judge"
        entry["reason"] = judge_entry["reason"]
        entry["agreesWithJudge"] = None
    entry["passed"] = entry["score"] >= 0.5
    return entry


def _mean(values: list[float]) -> float | None:
    return round(sum(values) / len(values), 4) if values else None


def aggregate(cases: list[dict[str, Any]]) -> dict[str, Any]:
    """按判分来源与维度分别汇总，不合成单一总分。"""
    by_source: dict[str, Any] = {}
    for source in ("deterministic", "judge"):
        subset = [c for c in cases if c["scoring"] == source]
        if not subset:
            continue
        passed = [c for c in subset if c["passed"]]
        by_source[source] = {
            "n": len(subset),
            "passed": len(passed),
            "passRate": round(len(passed) / len(subset), 4),
            "meanScore": _mean([c["score"] for c in subset]),
        }

    by_dimension: dict[str, Any] = {}
    for dimension in DIMENSIONS:
        subset = [c for c in cases if c["dimension"] == dimension]
        if not subset:
            continue
        by_dimension[dimension] = {
            "n": len(subset),
            "passed": sum(1 for c in subset if c["passed"]),
            "meanScore": _mean([c["score"] for c in subset]),
        }

    compared = [c for c in cases if c.get("agreesWithJudge") is not None]
    disagreements = [c["id"] for c in compared if not c["agreesWithJudge"]]
    return {
        "byScoringSource": by_source,
        "byDimension": by_dimension,
        "judgeAgreement": {
            "n": len(compared),
            "agree": len(compared) - len(disagreements),
            "rate": round((len(compared) - len(disagreements)) / len(compared), 4)
            if compared
            else None,
            "disagreements": disagreements,
        },
        "tokenUsed": sum(c["tokenUsed"] for c in cases),
    }


def gate(report: dict[str, Any], threshold: float) -> dict[str, Any]:
    """硬门禁只看确定性判分子集：judge 分数不参与判定，只报一致率。"""
    deterministic = report["byScoringSource"].get("deterministic")
    if deterministic is None:
        return {"verdict": "no_basis", "reason": "没有确定性判分题，无法成立硬结论"}
    passed = deterministic["passRate"] >= threshold
    return {
        "verdict": "pass" if passed else "fail",
        "basis": "deterministic 子集（judge 不参与判定）",
        "threshold": threshold,
        "observed": deterministic["passRate"],
        "judgeReferenceOnly": True,
    }


async def run_live(*, report_path: Path | None, threshold: float) -> int:
    settings = Settings()
    report: dict[str, Any] = {
        "layer": LAYER,
        "engineLayer": {"layer": "engine_semantics", "note": ENGINE_LAYER_NOTE},
        "model": settings.llm_model,
        "caseCount": len(CASES),
        "threshold": threshold,
        "cases": [],
        "byScoringSource": {},
        "byDimension": {},
        "judgeAgreement": {},
        "gate": {},
        "passed": False,
    }

    def finish(code: int) -> int:
        text = json.dumps(report, ensure_ascii=False, indent=2)
        if report_path is not None:
            report_path.write_text(text + "\n", encoding="utf-8")
        print(text)
        return code

    if not (settings.llm_base_url and settings.llm_api_key and settings.llm_model):
        report["error"] = "未配置真实模型：需要 AF_LLM_BASE_URL / AF_LLM_API_KEY / AF_LLM_MODEL"
        return finish(2)
    if not settings.llm_base_url.startswith("https://") and not settings.llm_allow_insecure_http:
        report["error"] = (
            "AF_LLM_BASE_URL 必须为 https（明文 http 需显式 AF_LLM_ALLOW_INSECURE_HTTP）"
        )
        return finish(2)

    provider = OpenAICompatibleProvider.from_settings(settings)
    try:
        for case in CASES:
            report["cases"].append(await _run_case(provider, settings, case))
        report.update(aggregate(report["cases"]))
        report["gate"] = gate(report, threshold)
        report["passed"] = report["gate"]["verdict"] == "pass"
    except Exception as exc:
        report["error"] = f"{type(exc).__name__}: {exc}"
        return finish(1)
    finally:
        await provider.aclose()
    return finish(0 if report["passed"] else 1)


__all__ = [
    "CASES",
    "DEFAULT_THRESHOLD",
    "DIMENSIONS",
    "ENGINE_LAYER_NOTE",
    "LAYER",
    "ModelCase",
    "aggregate",
    "gate",
    "normalize",
    "run_live",
]
