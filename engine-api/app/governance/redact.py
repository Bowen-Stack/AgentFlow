"""日志与持久化错误信息的脱敏/截断工具（与 pii-v2 同口径）。"""

from __future__ import annotations

from .pii import mask_text


def redact_text(text: object, *, limit: int = 300) -> str:
    """脱敏 PII 并截断，供持久化的节点/执行失败信息使用。"""
    masked = mask_text(str(text)).masked
    return masked[: max(0, limit)]


def safe_exception_summary(exc: BaseException, *, limit: int = 200) -> str:
    """异常的单行脱敏摘要：只有异常类型 + 脱敏后的信息，不含堆栈。"""
    detail = redact_text(exc, limit=limit)
    return f"{type(exc).__name__}: {detail}" if detail else type(exc).__name__


def safe_exc_info_summary(exc_info: object, *, limit: int = 200) -> str:
    """把 sys.exc_info() 三元组压成与日志红线一致的单行摘要。"""
    if not isinstance(exc_info, tuple) or len(exc_info) < 2:
        return ""
    exc_type, exc_value = exc_info[0], exc_info[1]
    if exc_value is None:
        return ""
    name = getattr(exc_type, "__name__", type(exc_value).__name__)
    detail = redact_text(exc_value, limit=limit)
    return f"{name}: {detail}" if detail else name
