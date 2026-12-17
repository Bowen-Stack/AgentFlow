"""Agent 基准集：数据完整性、匹配器与自测回放。"""

from __future__ import annotations

import pytest

from app.eval.agent_bench import (
    ScriptedToolProvider,
    args_match,
    evaluate_case,
    expected_sequence,
    load_dataset,
    match_value,
    run_benchmark,
    sample_from_regex,
    validate_dataset,
    validate_samples,
)


def test_dataset_has_at_least_50_valid_cases_covering_all_categories() -> None:
    data = load_dataset()
    assert len(data["cases"]) >= 50
    validate_dataset(data)
    validate_samples(data)
    categories = {c["category"] for c in data["cases"]}
    assert categories == {"single_tool", "multi_tool", "no_tool"}
    tools_used = {s["tool"] for c in data["cases"] for s in expected_sequence(c["expected"])}
    assert tools_used == {t["name"] for t in data["tools"]}


@pytest.mark.parametrize(
    ("matcher", "actual", "expected"),
    [
        ("北京", " 北京 ", True),
        ("high", "HIGH", True),
        (5, "5", True),
        (5, "6", False),
        ({"any": ["北京", "北京市"]}, "北京市", True),
        ({"any": ["北京", "北京市"]}, "上海", False),
        ({"regex": r"23\s*\*\s*47"}, "23 * 47", True),
        ({"regex": r"23\s*\*\s*47"}, "47 * 23", False),
        ({"unknown": 1}, "anything", False),
    ],
)
def test_match_value(matcher, actual, expected) -> None:
    assert match_value(matcher, actual) is expected


def test_args_match_requires_expected_keys_but_ignores_extra_arguments() -> None:
    assert args_match({"city": "北京"}, {"city": "北京", "date": "2026-12-17"}) is True
    assert args_match({"city": "北京"}, {"city": "上海"}) is False
    assert args_match({"city": "北京"}, {"date": "2026-12-17"}) is False
    assert args_match({}, "not-a-dict") is True
    assert args_match({"city": "北京"}, "not-a-dict") is False


def test_evaluate_case_strict_sequence_and_no_tool() -> None:
    case = {
        "id": "x",
        "input": "q",
        "expected": {
            "sequence": [
                {"tool": "get_weather", "arguments": {"city": "北京"}},
                {"tool": "calculator", "arguments": {"expression": {"regex": r"1\s*\+\s*1"}}},
            ]
        },
    }
    ok = evaluate_case(
        case,
        [
            {"name": "get_weather", "arguments": {"city": "北京市"}},
            {"name": "calculator", "arguments": {"expression": "1+1"}},
        ],
    )
    assert ok["success"] is False  # city 期望精确「北京」，北京市不匹配
    ok = evaluate_case(
        case,
        [
            {"name": "get_weather", "arguments": {"city": "北京"}},
            {"name": "calculator", "arguments": {"expression": "1 + 1"}},
        ],
    )
    assert ok["success"] is True

    no_tool = {"id": "n", "input": "hi", "expected": {"tool": None}}
    assert evaluate_case(no_tool, [])["success"] is True
    assert evaluate_case(no_tool, [{"name": "calculator", "arguments": {}}])["success"] is False
    # 顺序颠倒算失败：benchmark 按给定序列严格比较
    swapped = evaluate_case(
        case,
        [
            {"name": "calculator", "arguments": {"expression": "1+1"}},
            {"name": "get_weather", "arguments": {"city": "北京"}},
        ],
    )
    assert swapped["success"] is False


def test_sample_from_regex_matches_its_own_pattern() -> None:
    for pattern in [
        r"23\s*\*\s*47",
        r"\(128\s*\+\s*72\)\s*/\s*8|200\s*/\s*8",
        r"1234\s*\*\s*0?\.15",
        r"2\s*\*\*\s*10",
        r"\*\s*1\.8.*\+\s*32",
        r"差旅.*报销|报销.*标准",
        r"数据库.*变更|变更.*审批",
    ]:
        sample = sample_from_regex(pattern)
        import re

        assert re.search(pattern, sample, re.IGNORECASE), (pattern, sample)


@pytest.mark.asyncio
async def test_self_test_scripted_provider_scores_100_percent() -> None:
    data = load_dataset()
    report = await run_benchmark(ScriptedToolProvider(data), data, model="scripted-self-test")
    assert report["summary"]["cases"] == 50
    assert report["summary"]["taskSuccessRate"] == 1.0
    assert report["summary"]["selectionAccuracy"] == 1.0
    assert report["summary"]["argumentAccuracy"] == 1.0
    assert set(report["byCategory"]) == {"single_tool", "multi_tool", "no_tool"}


def test_malformed_datasets_are_rejected() -> None:
    with pytest.raises(ValueError, match="duplicate tool names"):
        validate_dataset(
            {
                "tools": [
                    {
                        "name": "a",
                        "description": "d",
                        "connectorId": "c",
                        "operation": "o",
                        "parametersSchema": {},
                    },
                    {
                        "name": "a",
                        "description": "d",
                        "connectorId": "c",
                        "operation": "o",
                        "parametersSchema": {},
                    },
                ],
                "cases": [],
            }
        )
    with pytest.raises(ValueError, match="unknown tool"):
        validate_dataset(
            {
                "tools": [
                    {
                        "name": "a",
                        "description": "d",
                        "connectorId": "c",
                        "operation": "o",
                        "parametersSchema": {},
                    }
                ],
                "cases": [{"id": "1", "input": "q", "expected": {"tool": "b"}}],
            }
        )
    with pytest.raises(ValueError, match="duplicate case id"):
        validate_dataset(
            {
                "tools": [
                    {
                        "name": "a",
                        "description": "d",
                        "connectorId": "c",
                        "operation": "o",
                        "parametersSchema": {},
                    }
                ],
                "cases": [
                    {"id": "1", "input": "q", "expected": {"tool": None}},
                    {"id": "1", "input": "q2", "expected": {"tool": None}},
                ],
            }
        )
