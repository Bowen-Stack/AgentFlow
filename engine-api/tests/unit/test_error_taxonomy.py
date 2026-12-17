"""错误分类与源码逐点对账。

三条不变量：
1. 任何 ``TransientNodeError("X")`` 的 X 必须登记为瞬时；否则重试策略与分类表冲突。
2. 任何 ``PermanentNodeError("X")`` 的 X 不得同时是瞬时；同码双义让审计无法判断。
3. ``app.errors`` 里每个具体错误类的实例，其 ``transient`` 必须与分类表一致。
"""

from __future__ import annotations

import ast
import inspect
import pathlib
from typing import Any

import pytest

from app import errors as app_errors
from app.error_taxonomy import (
    PERMANENT_CODES,
    TRANSIENT_CODES,
    classify,
    is_retryable,
)

APP_ROOT = pathlib.Path(__file__).resolve().parents[2] / "app"


def _iter_raises() -> list[tuple[str, str, str]]:
    """返回 (code, kind, 文件:行)，kind ∈ {transient, permanent}。"""
    found: list[tuple[str, str, str]] = []
    for path in sorted(APP_ROOT.rglob("*.py")):
        tree = ast.parse(path.read_text(encoding="utf-8"))
        for node in ast.walk(tree):
            if not isinstance(node, ast.Call) or not isinstance(node.func, ast.Name):
                continue
            kind = None
            if "Transient" in node.func.id and node.func.id.endswith("Error"):
                kind = "transient"
            elif "Permanent" in node.func.id and node.func.id.endswith("Error"):
                kind = "permanent"
            if kind is None or not node.args:
                continue
            first = node.args[0]
            if not (isinstance(first, ast.Constant) and isinstance(first.value, str)):
                continue
            found.append((first.value, kind, f"{path.relative_to(APP_ROOT)}:{node.lineno}"))
    return found


def _all_source_text() -> str:
    return "\n".join(p.read_text(encoding="utf-8") for p in APP_ROOT.rglob("*.py"))


def test_transient_raises_are_registered_as_transient() -> None:
    unregistered = [item for item in _iter_raises() if item[1] == "transient"]
    bad = [(code, where) for code, _, where in unregistered if not is_retryable(code)]
    assert not bad, f"抛了瞬时错误但分类表未登记：{bad}"


def test_permanent_raises_never_use_a_transient_code() -> None:
    permanent = [item for item in _iter_raises() if item[1] == "permanent"]
    bad = [(code, where) for code, _, where in permanent if is_retryable(code)]
    assert not bad, f"同码双义（永久抛出但登记为瞬时）：{bad}"


def test_transient_and_permanent_sets_are_disjoint() -> None:
    assert TRANSIENT_CODES.isdisjoint(PERMANENT_CODES)


def test_every_classified_code_actually_appears_in_source() -> None:
    """僵尸条目会让分类表变成没人读的注释。"""
    text = _all_source_text()
    missing = [code for code in TRANSIENT_CODES | PERMANENT_CODES if f'"{code}"' not in text]
    assert not missing, f"分类表里的码在源码中已不存在：{missing}"


def _concrete_engine_errors() -> list[type[app_errors.EngineError]]:
    return [
        obj
        for _, obj in inspect.getmembers(app_errors, inspect.isclass)
        if issubclass(obj, app_errors.EngineError)
        and obj.__module__ == app_errors.__name__
        and obj not in {app_errors.EngineError, app_errors.PermanentNodeError}
        and not obj.__name__.startswith("Transient")
    ]


def _instantiate(cls: type[app_errors.EngineError]) -> Any:
    try:
        return cls()
    except TypeError:
        return cls("unit-test")


def test_error_class_transient_flag_matches_the_taxonomy() -> None:
    classes = _concrete_engine_errors()
    assert len(classes) >= 10, "错误类没被收集到，检查模块结构"
    for cls in classes:
        error = _instantiate(cls)
        expected = classify(error.code)
        assert expected != "unknown", f"{cls.__name__} 的码 {error.code} 未归类"
        if expected == "transient":
            assert error.transient is True, f"{cls.__name__} 应是瞬时错误"
        else:
            assert error.transient is False, f"{cls.__name__} 应是永久错误"


@pytest.mark.parametrize("code", ["NODE-TIMEOUT", "LLM-UPSTREAM-001", "CONN-TIMEOUT"])
def test_retryable_codes(code: str) -> None:
    assert is_retryable(code) is True
    assert classify(code) == "transient"


@pytest.mark.parametrize("code", ["LLM-RESPONSE-001", "LLM-AUTH-001", "PII-BLOCKED-001"])
def test_permanent_codes(code: str) -> None:
    assert is_retryable(code) is False
    assert classify(code) == "permanent"


def test_unknown_code_is_not_retried_by_default() -> None:
    """没登记的码不能靠「看起来像 5xx」去猜：fail-closed 不重试。"""
    assert is_retryable("SOMETHING-NEW-999") is False
    assert classify("SOMETHING-NEW-999") == "unknown"
