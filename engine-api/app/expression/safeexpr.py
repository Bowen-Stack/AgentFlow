"""受限表达式引擎（安全约束）。

- 基于 simpleeval：默认禁 import、禁下划线属性访问、无内建危险名。
- 白名单函数是唯一可用能力扩展点。
- 绝不使用 eval/exec（CI 以 Ruff S307/S102 双重拦截）。
"""

from __future__ import annotations

import ast
import json
from collections.abc import Mapping
from typing import Any

from simpleeval import EvalWithCompoundTypes

from ..errors import ExpressionError


def _json_get(obj: Any, path: str) -> Any:
    """极简 JSONPath：$.a.b[0].c。

    路径段以下划线开头（如 _data / __class__）一律拒绝：它们可能命中对象
    内部属性而不是用户数据，不能通过 json_get 绕过属性访问限制。
    """
    if not path.startswith("$"):
        raise ExpressionError(f"json_get path must start with '$': {path!r}")
    cur = obj
    token = ""
    i = 1
    parts: list[Any] = []
    while i < len(path):
        ch = path[i]
        if ch == ".":
            if token:
                parts.append(token)
                token = ""
        elif ch == "[":
            if token:
                parts.append(token)
                token = ""
            try:
                j = path.index("]", i)
            except ValueError as exc:
                raise ExpressionError(f"json_get path is malformed: {path!r}") from exc
            try:
                parts.append(int(path[i + 1 : j]))
            except ValueError as exc:
                raise ExpressionError(f"json_get path is malformed: {path!r}") from exc
            i = j
        else:
            token += ch
        i += 1
    if token:
        parts.append(token)
    for part in parts:
        if isinstance(part, str) and part.startswith("_"):
            raise ExpressionError(f"json_get path segment must not start with '_': {path!r}")
    try:
        for p in parts:
            cur = (
                cur[p]
                if isinstance(p, int)
                else cur[p]
                if isinstance(cur, dict)
                else getattr(cur, p)
            )
        return cur
    except (KeyError, IndexError, TypeError, AttributeError) as exc:
        raise ExpressionError(f"json_get {path!r} failed: {exc}") from exc


ALLOWED_FUNCTIONS: dict[str, Any] = {
    "len": len,
    "upper": lambda s: str(s).upper(),
    "lower": lambda s: str(s).lower(),
    "contains": lambda haystack, needle: needle in haystack,
    "startsWith": lambda s, p: str(s).startswith(str(p)),
    "endsWith": lambda s, p: str(s).endswith(str(p)),
    "int": int,
    "float": float,
    "str": str,
    "bool": bool,
    "abs": abs,
    "min": min,
    "max": max,
    "round": round,
    "json_get": lambda obj, path: _json_get(unwrap_value(obj), path),
    "to_json": lambda v: json.dumps(unwrap_value(v), ensure_ascii=False),
}


class _Scope:
    """dict 的属性视图：让 `vars.items` 取到变量的值而不是 `dict.items` 方法。

    simpleeval 解析 `a.b` 走 getattr；如果 a 是原生 dict，`items` / `keys` / `values` /
    `get` 这类名字会命中 dict 自带方法，表达式静默取到方法对象：
    变量叫 items 时 loop 直接报 "items_expression must evaluate to a list"，
    condition 则把一个方法当成真值。这里用一个没有这些属性的包装对象避开同名冲突。
    """

    __slots__ = ("_data",)

    def __init__(self, data: Mapping[str, Any]) -> None:
        object.__setattr__(self, "_data", data)

    def __getattr__(self, name: str) -> Any:
        if name.startswith("_"):
            raise AttributeError(name)
        data = object.__getattribute__(self, "_data")
        if name in data:
            return wrap_context(data[name])
        raise AttributeError(name)

    def __getitem__(self, key: str) -> Any:
        if isinstance(key, str) and key.startswith("_"):
            raise KeyError(key)
        return wrap_context(self._data[key])

    def __contains__(self, key: str) -> bool:
        return key in self._data

    def __iter__(self) -> Any:
        return iter(self._data)

    def __len__(self) -> int:
        return len(self._data)

    def __bool__(self) -> bool:
        return bool(self._data)

    def __repr__(self) -> str:
        return repr(self._data)


def wrap_context(value: Any) -> Any:
    """把 dict 递归包成 _Scope，供表达式与模板共用。"""
    if isinstance(value, Mapping):
        return _Scope(value)
    if isinstance(value, list):
        return [wrap_context(v) for v in value]
    return value


def unwrap_value(value: Any) -> Any:
    if isinstance(value, _Scope):
        return object.__getattribute__(value, "_data")
    if isinstance(value, list):
        return [unwrap_value(v) for v in value]
    return value


_LITERAL_ALIASES: dict[str, Any] = {"true": True, "false": False, "null": None, "none": None}


def _check_expression_ast(expression: str) -> None:
    """显式 AST 守卫：禁止双下划线属性与以下划线开头的下标路径段。

    simpleeval 自身也拦下划线属性，但这里不依赖第三方库的默认策略，且把
    「下标访问以 _ 开头的键」一并拦下（_Scope/普通 dict 都可能暴露内部键）。
    """
    try:
        tree = ast.parse(expression, mode="eval")
    except SyntaxError as exc:
        raise ExpressionError(f"expression {expression!r} rejected: {exc.msg}") from exc
    for node in ast.walk(tree):
        if isinstance(node, ast.Attribute) and node.attr.startswith("_"):
            raise ExpressionError(
                f"expression {expression!r} rejected: attribute {node.attr!r} is not allowed"
            )
        if (
            isinstance(node, ast.Subscript)
            and isinstance(node.slice, ast.Constant)
            and isinstance(node.slice.value, str)
            and node.slice.value.startswith("_")
        ):
            raise ExpressionError(
                f"expression {expression!r} rejected: path segment "
                f"{node.slice.value!r} is not allowed"
            )


def evaluate(expression: str, names: dict[str, Any]) -> Any:
    _check_expression_ast(expression)
    scoped = {k: wrap_context(v) for k, v in names.items()}
    # `true` / `false` / `null` 是 Jinja 与 JSON 共有的写法。simpleeval 默认只认 Python 的
    # True / False / None，用户按 JSON 习惯写 `vars.urgent == true` 会拿到 EXPR-EVAL-001。
    scoped = {**_LITERAL_ALIASES, **scoped}
    evaluator = EvalWithCompoundTypes(names=scoped, functions=dict(ALLOWED_FUNCTIONS))
    try:
        return unwrap_value(evaluator.eval(expression))
    except ExpressionError:
        raise
    except Exception as exc:  # simpleeval 各类拒绝统一归一
        raise ExpressionError(f"expression {expression!r} rejected: {exc}") from exc
