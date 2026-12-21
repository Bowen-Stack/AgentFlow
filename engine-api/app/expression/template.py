"""模板渲染：Jinja2 沙箱。

- SandboxedEnvironment：禁内部属性访问与不安全操作。
- StrictUndefined：引用不存在的变量即 EXPR-EVAL-001（宁错不静默）。
- autoescape=False：渲染目标是提示词/参数等数据文本，HTML 转义会破坏内容；
  提示词注入的防线在沙箱与「变量内容按不可信数据处理」的约定上，不在转义。
- 渲染结果长度封顶：`{{ }}` 内可写循环表达式，上游若塞入超大变量会把单个节点
  的输出放大到内存与下游模型都承受不了，这里直接判为表达式错误。
"""

from __future__ import annotations

from typing import Any

from jinja2 import StrictUndefined, nodes
from jinja2.sandbox import SandboxedEnvironment

from ..errors import ExpressionError
from .safeexpr import wrap_context

# 与事件 payload 上限（256KB）对齐：渲染结果本就是节点输出的来源
MAX_RENDERED_CHARS = 256 * 1024
# 模板源与字面量上限。渲染是整段求值，`{{ "a"*500000000 }}` 会先在内存
# 构造 500MB 字符串再做长度检查，因此必须在渲染前拦截——限制模板里的数字/字符串
# 字面量大小，从源头掐断「小模板放大成大对象」的攻击面。
MAX_TEMPLATE_CHARS = 64 * 1024
MAX_INT_LITERAL = 10_000_000
MAX_STR_LITERAL = 256 * 1024

_env = SandboxedEnvironment(undefined=StrictUndefined, autoescape=False)


def _validate_template(template: str) -> None:
    """渲染前校验：拒绝超大模板源与超大数字/字符串字面量。

    Jinja 先 parse 成 AST，遍历 Const 节点即可在真正求值前发现 `"a"*500000000`
    这类「短模板、大输出」的放大；字符串乘法/拼接的乘数同样以 Const 出现。
    """
    if len(template) > MAX_TEMPLATE_CHARS:
        raise ExpressionError(f"template source too large: {len(template)} chars")
    try:
        ast = _env.parse(template)
    except Exception as exc:
        raise ExpressionError(f"template parse failed: {exc}") from exc
    for node in ast.find_all(nodes.Const):
        if isinstance(node.value, int) and abs(node.value) > MAX_INT_LITERAL:
            raise ExpressionError(
                f"template literal too large: integer {node.value} exceeds {MAX_INT_LITERAL}"
            )
        if isinstance(node.value, str) and len(node.value) > MAX_STR_LITERAL:
            raise ExpressionError(
                f"template literal too large: string of {len(node.value)} chars"
            )


def render_template(template: str, context: dict[str, Any]) -> str:
    _validate_template(template)
    # 上下文包一层 _Scope：Jinja 的 `a.b` 先走 getattr，原生 dict 的 items/keys/values
    # 会命中文档方法而不是变量值（nodes.x.output.items[0] 直接渲染失败）。
    scoped = {k: wrap_context(v) for k, v in context.items()}
    try:
        rendered = _env.from_string(template).render(**scoped)
    except Exception as exc:
        raise ExpressionError(f"template render failed: {exc}") from exc
    if len(rendered) > MAX_RENDERED_CHARS:
        raise ExpressionError(
            f"template output too large: {len(rendered)} chars > {MAX_RENDERED_CHARS}"
        )
    return rendered


def render_mapping(mapping: dict[str, str], context: dict[str, Any]) -> dict[str, Any]:
    return {k: render_template(v, context) for k, v in mapping.items()}
