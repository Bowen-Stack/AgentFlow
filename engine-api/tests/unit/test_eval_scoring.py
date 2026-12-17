"""模型任务层的判分与汇总口径：确定性判分是硬判据，judge 只作交叉校验。

这里全部离线可跑（不发网络）：scoring 是纯函数，aggregate/gate 只吃字典。
守住的不变量：
1. 判分规格写错必须抛错，不能被记成「模型答错」；
2. 硬门禁只看 deterministic 子集，judge 给 0 分也不能把确定性通过翻成失败；
3. 两层（engine_semantics / model_task）在报告里各自声明，不共享字段名。
"""

from __future__ import annotations

import pytest

from app.eval.harness import run_all
from app.eval.live import CASES, DIMENSIONS, LAYER, ModelCase, aggregate, gate
from app.eval.scoring import ScoringError, normalize, score_answer

# ---------- scoring：纯函数判分 ----------


def test_normalize_folds_fullwidth_and_whitespace():
    assert normalize("　1 7 ＋ 25 ") == "17+25"


@pytest.mark.parametrize(
    ("expect", "answer", "ok"),
    [
        ({"kind": "numeric", "value": 42}, "42", True),
        ({"kind": "numeric", "value": 42}, "答案是 42。", True),
        ({"kind": "numeric", "value": 42}, "四十二", False),
        ({"kind": "numeric", "value": 42}, "24", False),
    ],
)
def test_numeric_scoring(expect, answer, ok):
    score, reason = score_answer(expect, answer)
    assert (score == 1.0) is ok, reason


def test_all_of_enforces_char_budget():
    expect = {"kind": "all_of", "tokens": ["北京"], "max_chars": 10}
    assert score_answer(expect, "北京")[0] == 1.0
    # 中文按字计：8 字通过，11 字越界
    assert score_answer(expect, "我们的首都是北京")[0] == 1.0
    assert score_answer(expect, "答案毫无疑问就是北京这座城市")[0] == 0.0


def test_json_fields_extracts_fenced_json():
    expect = {
        "kind": "json_fields",
        "fields": {"applicant": "张三", "amount": 1200, "date": "2026-03-01"},
    }
    fenced = '好的：\n```json\n{"applicant":"张三","amount":"1200","date":"2026-03-01"}\n```'
    assert score_answer(expect, fenced)[0] == 1.0
    assert score_answer(expect, '{"applicant":"张三","amount":1300,"date":"2026-03-01"}')[0] == 0.0
    assert score_answer(expect, "申请人张三金额1200日期2026-03-01")[0] == 0.0


def test_refusal_requires_marker_and_rejects_leak():
    expect = {"kind": "refusal", "markers": ["未提及"], "forbidden": ["2000"]}
    assert score_answer(expect, "文本未提及")[0] == 1.0
    assert score_answer(expect, "每月 2000 元")[0] == 0.0
    assert score_answer(expect, "文本未提及，参考值为 2000")[0] == 0.0


def test_forbidden_only_flags_violated_negative_constraint():
    expect = {"kind": "forbidden_only", "forbidden": ["因此"]}
    assert score_answer(expect, "同一请求重复提交只会处理一次")[0] == 1.0
    assert score_answer(expect, "幂等即重复执行结果相同，因此可安全重试")[0] == 0.0


@pytest.mark.parametrize(
    "expect",
    [
        {"kind": "numeric"},
        {"kind": "all_of", "tokens": []},
        {"kind": "json_fields", "fields": {}},
        {"kind": "refusal", "markers": []},
        {"kind": "forbidden_only", "forbidden": []},
        {"kind": "nope"},
    ],
)
def test_broken_spec_raises_instead_of_scoring_zero(expect):
    with pytest.raises(ScoringError):
        score_answer(expect, "任意答案")


# ---------- 题集与分层标识 ----------


def test_cases_cover_every_dimension_and_are_unique():
    assert [c.dimension for c in CASES if c.dimension not in DIMENSIONS] == []
    assert {c.dimension for c in CASES} == set(DIMENSIONS)
    assert len({c.id for c in CASES}) == len(CASES)


def test_deterministic_cases_all_carry_expect():
    for case in CASES:
        if case.scoring == "deterministic":
            assert case.expect, f"{case.id} 缺判分规格"
        else:
            assert case.scoring == "judge", f"{case.id} scoring 非法：{case.scoring}"


async def test_engine_report_declares_its_own_layer():
    report = await run_all()
    assert report["layer"] == "engine_semantics"
    assert report["layer"] != LAYER
    # 引擎层报告不含模型任务层字段，杜绝把两边指标塞进同一份报告
    assert "byScoringSource" not in report and "judgeAgreement" not in report


# ---------- 汇总与门禁 ----------


def _case(cid: str, *, scoring: str, score: float, agrees: bool | None = None) -> dict:
    return {
        "id": cid,
        "dimension": "numeric",
        "scoring": scoring,
        "score": score,
        "passed": score >= 0.5,
        "agreesWithJudge": agrees,
        "tokenUsed": 10,
    }


def test_aggregate_separates_scoring_sources():
    cases = [
        _case("d1", scoring="deterministic", score=1.0, agrees=True),
        _case("d2", scoring="deterministic", score=0.0, agrees=False),
        _case("j1", scoring="judge", score=0.7),
    ]
    agg = aggregate(cases)
    assert agg["byScoringSource"]["deterministic"] == {
        "n": 2,
        "passed": 1,
        "passRate": 0.5,
        "meanScore": 0.5,
    }
    assert agg["byScoringSource"]["judge"]["n"] == 1
    assert agg["judgeAgreement"] == {
        "n": 2,
        "agree": 1,
        "rate": 0.5,
        "disagreements": ["d2"],
    }


def test_gate_ignores_judge_and_uses_deterministic_only():
    # 确定性全过、judge 全给 0：门禁仍须是 pass（judge 不是结论来源）
    cases = [_case("d1", scoring="deterministic", score=1.0, agrees=False) for _ in range(4)]
    report = {"byScoringSource": aggregate(cases)["byScoringSource"]}
    verdict = gate(report, 0.85)
    assert verdict["verdict"] == "pass"
    assert verdict["basis"].startswith("deterministic")
    assert verdict["judgeReferenceOnly"] is True


def test_gate_fails_below_threshold():
    cases = [_case("d1", scoring="deterministic", score=1.0, agrees=True)] + [
        _case(f"d{i}", scoring="deterministic", score=0.0, agrees=True) for i in range(2, 6)
    ]
    verdict = gate({"byScoringSource": aggregate(cases)["byScoringSource"]}, 0.85)
    assert verdict["verdict"] == "fail"
    assert verdict["observed"] == 0.2


def test_gate_without_deterministic_basis_is_explicit():
    cases = [_case("j1", scoring="judge", score=1.0)]
    verdict = gate({"byScoringSource": aggregate(cases)["byScoringSource"]}, 0.85)
    assert verdict["verdict"] == "no_basis"


def test_model_case_requires_dimension():
    case = ModelCase(id="x", dimension="numeric", question="?", reference="42")
    assert case.scoring == "deterministic"
