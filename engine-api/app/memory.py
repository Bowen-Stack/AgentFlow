"""Agent 会话记忆：短期滑动窗口，跨执行按会话键读写。

设计边界：
- 只持久化「用户消息 + 助手最终回答」两类轮次，不保存 tool 中间消息（体积大、
  且工具结果本就可重新获取），窗口按消息条数截断（memoryWindow 轮 = 2*window 条）。
- 存储 key 用会话键的 sha256，Redis 里不出现原始会话 id / 用户输入，避免 PII 落键名。
- 写入用 RPUSH + LTRIM + EXPIRE 单条 pipeline，天然只保留最近 N 条；
  记忆是「尽力而为」的体验增强，读取失败降级为空历史，不阻断主流程。
"""

from __future__ import annotations

import hashlib
import json
import logging
from typing import Any, Protocol

from .governance.redact import safe_exception_summary

logger = logging.getLogger(__name__)

_ALLOWED_ROLES = frozenset({"user", "assistant"})


class ConversationMemory(Protocol):
    async def load(self, session_key: str, *, max_messages: int) -> list[dict[str, Any]]: ...

    async def append(
        self,
        session_key: str,
        messages: list[dict[str, Any]],
        *,
        max_messages: int,
        ttl_s: int = 7 * 24 * 3600,
    ) -> None: ...


def _memory_key(prefix: str, session_key: str) -> str:
    digest = hashlib.sha256(session_key.encode("utf-8")).hexdigest()
    return f"{prefix}{digest}"


class RedisConversationMemory:
    """Redis List 实现的滑动窗口会话记忆。"""

    def __init__(self, redis: Any, *, prefix: str = "af:mem:", ttl_s: int = 7 * 24 * 3600) -> None:
        self._redis = redis
        self._prefix = prefix
        self._ttl_s = ttl_s

    async def load(self, session_key: str, *, max_messages: int) -> list[dict[str, Any]]:
        if max_messages <= 0:
            return []
        key = _memory_key(self._prefix, session_key)
        try:
            raw_items = await self._redis.lrange(key, -max_messages, -1)
        except Exception as exc:  # 记忆是增强能力：读取失败降级为空历史
            logger.warning("conversation memory load failed error=%s", safe_exception_summary(exc))
            return []
        out: list[dict[str, Any]] = []
        for raw in raw_items or []:
            if isinstance(raw, bytes):
                raw = raw.decode("utf-8", errors="replace")
            try:
                item = json.loads(raw)
            except (TypeError, ValueError):
                continue
            if not isinstance(item, dict):
                continue
            role = item.get("role")
            content = item.get("content")
            if role in _ALLOWED_ROLES and isinstance(content, str):
                out.append({"role": role, "content": content})
        return out

    async def append(
        self,
        session_key: str,
        messages: list[dict[str, Any]],
        *,
        max_messages: int,
        ttl_s: int | None = None,
    ) -> None:
        if max_messages <= 0 or not messages:
            return
        key = _memory_key(self._prefix, session_key)
        clean = [
            {"role": m["role"], "content": m["content"]}
            for m in messages
            if m.get("role") in _ALLOWED_ROLES and isinstance(m.get("content"), str)
        ]
        if not clean:
            return
        try:
            pipe = self._redis.pipeline()
            for item in clean:
                pipe.rpush(key, json.dumps(item, ensure_ascii=False))
            pipe.ltrim(key, -max_messages, -1)
            pipe.expire(key, ttl_s or self._ttl_s)
            await pipe.execute()
        except Exception as exc:
            logger.warning(
                "conversation memory append failed error=%s", safe_exception_summary(exc)
            )


class InMemoryConversationMemory:
    """单进程内存实现，供单测与未配置 Redis 的本地装配使用。"""

    def __init__(self) -> None:
        self._sessions: dict[str, list[dict[str, Any]]] = {}

    async def load(self, session_key: str, *, max_messages: int) -> list[dict[str, Any]]:
        if max_messages <= 0:
            return []
        return [dict(m) for m in self._sessions.get(session_key, [])[-max_messages:]]

    async def append(
        self,
        session_key: str,
        messages: list[dict[str, Any]],
        *,
        max_messages: int,
        ttl_s: int = 7 * 24 * 3600,
    ) -> None:
        if max_messages <= 0 or not messages:
            return
        bucket = self._sessions.setdefault(session_key, [])
        bucket.extend(
            {"role": m["role"], "content": m["content"]}
            for m in messages
            if m.get("role") in _ALLOWED_ROLES and isinstance(m.get("content"), str)
        )
        if len(bucket) > max_messages:
            del bucket[: len(bucket) - max_messages]
