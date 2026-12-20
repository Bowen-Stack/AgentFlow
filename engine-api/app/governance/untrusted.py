"""不可信内容隔离：所有进入模型提示词的外部数据统一包裹并转义。

边界约定：
- 外部数据（用户变量、会话记忆、工具/MCP/检索结果、子工作流输出）只能作为
  数据被模型读取，不能闭合 <untrusted> 结构或伪造新的边界标签。
- source 属性只允许安全字符并限长，防止模型返回的工具名等破坏包裹结构。
"""

from __future__ import annotations

import re
from collections.abc import Mapping
from typing import Any

_SOURCE_UNSAFE = re.compile(r"[^A-Za-z0-9_.:-]+")
_MAX_SOURCE_LEN = 64


def escape_untrusted(value: str) -> str:
    """转义会破坏 <untrusted> 包裹结构的字符。"""
    return str(value).replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")


def sanitize_untrusted_source(source: str) -> str:
    """把 source 标签值收敛到安全字符集，杜绝引号/尖括号逃逸。"""
    cleaned = _SOURCE_UNSAFE.sub("_", str(source or ""))[:_MAX_SOURCE_LEN]
    return cleaned or "unknown"


def wrap_untrusted(content: str, *, source: str) -> str:
    """把不可信内容包裹在 <untrusted> 边界内并转义。"""
    safe_source = sanitize_untrusted_source(source)
    return f'<untrusted source="{safe_source}">\n{escape_untrusted(content)}\n</untrusted>'


def _wrap_value(value: Any, *, source: str) -> Any:
    if isinstance(value, str):
        return wrap_untrusted(value, source=source)
    if isinstance(value, Mapping):
        return {key: _wrap_value(item, source=f"{source}.{key}") for key, item in value.items()}
    if isinstance(value, list):
        return [_wrap_value(item, source=f"{source}[]") for item in value]
    return value


def prompt_template_context(template_context: Mapping[str, Any]) -> dict[str, Any]:
    """构造用于提示词渲染的模板上下文：vars 与节点输出全部按不可信内容包裹。

    仅用于 llm / agent 提示词渲染；transform、tool 参数、条件表达式等非提示词
    场景继续使用原始上下文，避免改变数据语义。
    """
    raw_vars = template_context.get("vars")
    wrapped_vars = (
        {key: _wrap_value(value, source=f"var:{key}") for key, value in raw_vars.items()}
        if isinstance(raw_vars, Mapping)
        else raw_vars
    )
    raw_nodes = template_context.get("nodes")
    wrapped_nodes: dict[str, Any] = {}
    if isinstance(raw_nodes, Mapping):
        for node_key, node_view in raw_nodes.items():
            if isinstance(node_view, Mapping):
                wrapped_nodes[node_key] = {
                    **node_view,
                    "output": _wrap_value(node_view.get("output"), source=f"node:{node_key}"),
                }
            else:
                wrapped_nodes[node_key] = _wrap_value(node_view, source=f"node:{node_key}")
    return {**template_context, "vars": wrapped_vars, "nodes": wrapped_nodes}
