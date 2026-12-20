"""派发契约：控制面 → 引擎的唯一请求模型（信任边界）。

请求只含 executionId / 不可变版本快照 / 租户坐标 / 授权连接器列表 /
脱敏后的初始变量 / 预算政策 —— 不得包含任何用户凭据。

参数边界：控制面（Java）已负责把 policy 钳制到租户上限；引擎收到不合法参数
（负数/零 policy、超长标识、超大变量/快照）时返回明确的请求校验错误，不静默修正。
"""

from __future__ import annotations

import json
import uuid
from typing import Annotated, Any

from pydantic import Field, field_validator

from ..dsl.models import CamelModel

MAX_TOKEN_BUDGET = 10_000_000
MAX_STEPS = 10_000
MAX_DEADLINE_MS = 86_400_000  # 24h
MAX_AUTHORIZED_CONNECTORS = 200
MAX_INITIAL_VARIABLES_BYTES = 512 * 1024
MAX_VERSION_SNAPSHOT_BYTES = 2 * 1024 * 1024


class PolicyIn(CamelModel):
    # 负数/0 不再被静默归一为 1：边界不合法直接由请求校验返回 COM-VALIDATION-001。
    token_budget: int | None = Field(default=None, ge=1, le=MAX_TOKEN_BUDGET)
    max_steps: int | None = Field(default=None, ge=1, le=MAX_STEPS)
    deadline_ms: int | None = Field(default=None, ge=1, le=MAX_DEADLINE_MS)


class ExecuteRequest(CamelModel):
    execution_id: uuid.UUID
    definition_id: str = Field(min_length=1, max_length=128)
    version_id: str = Field(min_length=1, max_length=128)
    tenant_id: str = Field(min_length=1, max_length=128)
    space_id: str = Field(min_length=1, max_length=128)
    triggered_by: str = Field(min_length=1, max_length=128)
    idempotency_key: str = Field(min_length=1, max_length=256)
    version_snapshot: dict[str, Any]
    authorized_connector_ids: list[Annotated[str, Field(min_length=1, max_length=128)]] = Field(
        default_factory=list, max_length=MAX_AUTHORIZED_CONNECTORS
    )
    initial_variables: dict[str, Any] = Field(default_factory=dict)
    policy: PolicyIn = PolicyIn()
    trace_id: str = Field(min_length=1, max_length=128)
    execution_seed: str | None = Field(default=None, max_length=256)
    # 试跑与真实执行共用 dispatcher，但绝不能被崩溃恢复扫描当成
    # 「未跑完的业务执行」续跑（会重复调用模型、重复计费）。该标记随 spec
    # 一起持久化，恢复扫描据此直接强制落终态并清理，不派发任何节点。
    preview: bool = False

    @field_validator("definition_id", "version_id", "tenant_id", "space_id", "triggered_by")
    @classmethod
    def _not_blank(cls, value: str) -> str:
        if not value.strip():
            raise ValueError("must not be blank")
        return value

    @field_validator("idempotency_key", "trace_id", "execution_seed")
    @classmethod
    def _not_blank_optional(cls, value: str | None) -> str | None:
        if value is not None and not value.strip():
            raise ValueError("must not be blank")
        return value

    @field_validator("initial_variables")
    @classmethod
    def _variables_size(cls, value: dict[str, Any]) -> dict[str, Any]:
        size = len(json.dumps(value, ensure_ascii=False, default=str).encode("utf-8"))
        if size > MAX_INITIAL_VARIABLES_BYTES:
            raise ValueError(
                f"initialVariables size {size} exceeds limit {MAX_INITIAL_VARIABLES_BYTES} bytes"
            )
        return value

    @field_validator("version_snapshot")
    @classmethod
    def _snapshot_size(cls, value: dict[str, Any]) -> dict[str, Any]:
        size = len(json.dumps(value, ensure_ascii=False, default=str).encode("utf-8"))
        if size > MAX_VERSION_SNAPSHOT_BYTES:
            raise ValueError(
                f"versionSnapshot size {size} exceeds limit {MAX_VERSION_SNAPSHOT_BYTES} bytes"
            )
        return value
