# API 契约

> 本文件由 `docs/architecture.md` 按主题拆分归档，正文保持原文（含原章节编号）。
> 章节索引与 `§` 交叉引用对照见 [docs/README.md](../README.md)。

## 4. API 契约

### 4.1 对外（gateway `/api/v1`，ProblemDetail 统一错误体含 `traceId`，列表统一 `?cursor=&limit=`）

| 方法 | 路径 | 说明 | 鉴权 |
|---|---|---|---|
| POST | `/auth/login` `/auth/register` `/auth/refresh` `/auth/logout` | JWT + refresh 轮换；`/auth/register` 凭邀请码注册并自动登录 | 公开 |
| GET | `/auth/config` | 登录页配置：是否开放邀请码注册、是否演示模式（不含任何口令） | 公开 |
| GET | `/auth/bootstrap` | 演示账号名（仅非生产演示模式；不再回显口令） | 公开 |
| GET/POST | `/admin/invites` | 邀请码列表 / 生成（生成响应一次性返回明文邀请码） | 平台 ADMIN 或目标空间 OWNER/ADMIN |
| POST | `/admin/invites/{id}/revoke` | 吊销邀请码 | 平台 ADMIN 或目标空间 OWNER/ADMIN |
| POST/GET/PATCH/DELETE | `/workflows[/{id}]` | 定义 CRUD（DELETE 为软删除） | EDITOR+ |
| PUT | `/workflows/{id}/draft` | 保存草稿（可覆盖，服务端校验 DSL） | EDITOR+ |
| POST | `/workflows/{id}/versions` | 冻结草稿为版本（校验 + checksum） | EDITOR+ |
| POST | `/workflows/{id}/publish` `{versionId}` | 发布为 current | ADMIN+ |
| POST | `/workflows/{id}/rollback` `{versionId}` | current 指向历史版本 | ADMIN+ |
| POST | `/workflows/{id}/executions` | 触发执行（幂等键必需）→ `executionId` + SSE 地址 | EDITOR+（VIEWER 403） |
| GET | `/executions/{id}` | 详情（状态/token/节点列表） | 租户成员 |
| GET | `/executions/{id}/events?afterSeq=` | 事件流（catch-up） | 租户成员 |
| GET | `/executions/{id}/events/stream` | SSE 实时推送 | 租户成员 |
| GET | `/executions/{id}/nodes/{key}/io` | 节点 I/O 原文（node_io） | 租户成员 |
| POST | `/executions/{id}/cancel` | 取消 | EDITOR+ |
| POST | `/executions/{id}/gates/{nodeKey}/resolve` | 审批 approve/reject（P3） | 审批人 |
| GET | `/executions` | 列表（状态/时间/触发人筛选） | 租户成员 |
| CRUD | `/connectors` | 连接器增删改查（列表对成员可见，敏感请求头与认证配置字段不返回，写操作 ADMIN+） | ADMIN+ |
| PUT | `/connectors/{id}/authorize` | 保存凭据密文（API_KEY/BASIC/OAUTH2 client_secret） | ADMIN+ |
| POST | `/connectors/{id}/oauth/authorize-url` `/oauth/callback` | OAuth2 授权码流程（state 防伪 10 分钟） | ADMIN+ |
| POST | `/connectors/{id}/models/probe` `/connectors/{id}/mcp/tools` `/mcp/resources` `/mcp/prompts` | 模型清单 / MCP 工具·资源·提示清单探测（服务端解密凭据后出网） | EDITOR+ |
| GET/POST | `/internal/connectors` `/internal/connectors/{id}/invoke` | 引擎侧目录与调用（X-Internal-Token） | 服务间 |
| GET | `/admin/usage` `/admin/audit` | 复用 DocQA 管理端 | 平台 ADMIN |
| GET | `/auth/account/export` | 导出当前用户自己的数据（账号、成员关系、工作流/版本、执行、触发器、知识库、评测、试跑、审计元数据，JSON） | 登录用户本人 |
| DELETE | `/auth/account` | 注销账号：资源转移给同空间其他 OWNER/ADMIN；唯一平台管理员或唯一空间管理员返回 409 并说明原因；成功后吊销令牌并清 Cookie | 登录用户本人 |
| PUT | `/admin/tenants/{tenantId}/limits` | 修改租户月度限额 `{callLimit, tokenLimit}`（0 表示不限），写 `tenant_limit` 并同步当月账本行 | 平台 ADMIN |
| GET/POST | `/admin/knowledge/cleanup` `/admin/knowledge/cleanup/{id}/retry` | 查询知识库向量清理 outbox / 重试 FAILED 任务 | 平台 ADMIN |
| POST | `/admin/retention/run` | 手动触发一轮执行/节点保留期归档清理 | 平台 ADMIN |
| GET | `/admin/connectors/side-effects?tenantId=&status=&limit=` | 查询外部调用幂等账本（`connector_side_effect`） | 平台 ADMIN |
| POST | `/admin/connectors/side-effects/mark-unknown` | 把记录标为 UNKNOWN，体 `{"idempotencyKey": "..."}`（幂等键形如 `executionId/nodeKey#fingerprint`，含 `/` `#`，必须走请求体不能放路径） | 平台 ADMIN |
| POST | `/admin/connectors/side-effects/delete` | 删除幂等记录以允许重新调用（副作用可能重复执行），体 `{"idempotencyKey": "..."}` | 平台 ADMIN |

连接器更新（PATCH `/connectors/{id}`）的 `config` 合并规则：`config.headers` 按键合并——请求中出现的键覆盖对应请求头，值为 `null` 或空字符串表示显式删除该请求头；请求中未出现但库内存在的敏感请求头自动保留（前端回传脱敏配置不会清掉隐藏凭据头），非敏感头以请求为准（未给出即删除）。顶层认证相关字段（`auth`/`oauth`/`apiKey` 等名称命中敏感词的字段）同理：请求缺省时沿用库内值，传 `null` 或空字符串表示显式删除，传其他值则以请求为准。请求完全省略 `config.headers` 时沿用库内整张表（保持向后兼容）。

横切规则：跨租户访问一律 404 `WF-NOT_FOUND-001`；`policy.tokenBudget` / `maxSteps` / `deadlineMs` 必须为正数（0 或负数返回 400 `COM-VALIDATION-001`，与引擎一致），超出租户上限时钳制到上限并写审计 `WF-POLICY-CLAMPED`（请求被下调）；Kill Switch 开启时执行类请求 503 `AGT-UPSTREAM-003`。

> OpenAPI 基线（`docs/openapi/java-*.json`）中每个操作使用全局唯一 `operationId`，新增接口使用带资源前缀的名称（如 `adminKnowledgeCleanupList`、`adminRetentionRun`、`deleteAccount`、`adminSideEffectDelete`），供前端 `npm run gen:api-types` 生成类型。

#### 4.1.1 Webhook 触发与签名（V026 口径）

触发入口 `POST /api/v1/hooks/<token>`（以及只读自检 `POST /api/v1/hooks/<token>/probe`）
走网关免认证前缀 `/api/v1/hooks/`，**路径里的 token 是入口凭据**。

| 项 | 行为（以当前实现为准） |
|---|---|
| 新触发器 | 创建触发器（`POST /api/v1/workflows/{id}/triggers`）时 `requireSignature` 缺省为 `true`：**必须携带 `X-AF-Signature`** 才能调用 webhook，否则拒绝（`WF-FORBIDDEN-001`，`X-AF-Signature is required for this trigger`）。创建时显式传 `requireSignature: false` 才允许无签名调用 |
| 存量触发器 | V026 迁移之前已存在的触发器保持「签名可选」：`require_signature` 列在首次加列时对存量行置 `0`，webhook 不带签名仍可触发；如需强制签名，通过 `PATCH /api/v1/triggers/{triggerId}` 传 `requireSignature: true` 启用（之后可用 `false` 关闭） |
| 带签名但未强制 | `requireSignature=false` 时如果请求**带了** `X-AF-Signature`，仍按下面的完整规则验签；验签失败直接拒绝，不会降级为不校验 |
| 签名格式 | `X-AF-Signature: sha256=<hex>`（服务端也接受不带 `sha256=` 前缀的 hex；比较为常量时间，hex 不区分大小写） |
| 签名算法 | `HMAC-SHA256(trigger.secret, timestamp + "." + nonce + "." + rawBody)`，其中 `rawBody` 是原始请求体字节串，`timestamp` 是 `X-AF-Timestamp` 原值，`nonce` 是 `X-AF-Nonce` 原值；三段缺一不可 |
| `X-AF-Timestamp` | 带签名时必填；Unix 秒级时间戳；与服务器时间偏差超过 **300 秒** 直接拒绝（`invalid X-AF-Timestamp` / `signature timestamp expired`） |
| `X-AF-Nonce` | 带签名时必填；8–128 位，字符集 `[A-Za-z0-9._~-]`；验签通过后写入 Redis 一次性记录（TTL 600 秒，覆盖 ±300 秒窗口），同一 nonce 在窗口内再次使用返回 `WF-FORBIDDEN-001`（`nonce already used`）；无效签名不会消耗 nonce；Redis 不可用时 fail-closed（`WF-STATE-001`，`cannot verify webhook nonce; retry later`） |
| `X-AF-Idempotency-Key` | 同一触发器作用域内幂等；重复投递只执行一次，返回 `idempotentReplay: true` |
| 限流 / 停用 | 每触发器 60 次/分钟（Redis 固定窗口，超限 `AGT-RATE-LIMIT-001`）；停用后入口返回 409 `WF-STATE-001` |

签名示例（`BODY` 必须与实际发送的原始请求体逐字节一致，不要在校验前后重新序列化）：

```bash
TS=$(date +%s)
NONCE=$(openssl rand -hex 16)   # 32 位，满足 [A-Za-z0-9._~-]{8,128}
BODY='{"question":"退款怎么申请"}'
SIG=$(printf '%s.%s.%s' "$TS" "$NONCE" "$BODY" \
  | openssl dgst -sha256 -hmac "$SECRET" -hex | cut -d' ' -f2)
curl -X POST 'http://127.0.0.1:8080/api/v1/hooks/<token>' \
  -H 'Content-Type: application/json' \
  -H "X-AF-Signature: sha256=$SIG" \
  -H "X-AF-Timestamp: $TS" \
  -H "X-AF-Nonce: $NONCE" \
  -H 'X-AF-Idempotency-Key: order-2024-0001' \
  -d "$BODY"
```

> 仍允许无签名的只有两类：创建/更新时**显式** `requireSignature=false` 的触发器，以及
> V026 之前创建的存量触发器（在未被 PATCH 开启之前）。新集成不应依赖无签名模式。

### 4.2 内部契约（gateway `/engine/**` → engine-api，全部要求 `X-Internal-Token` + `traceparent`）

| 方法 | 路径 | 说明 |
|---|---|---|
| POST | `/internal/executions` | 派发执行。体：`{executionId, versionSnapshot, tenantId, spaceId, authorizedConnectorIds[], initialVariables(已脱敏), policy(已钳制), traceId}` → 202 |
| POST | `/internal/executions/{id}/cancel` | 取消 |
| POST | `/internal/executions/{id}/gates/{key}/resolve` | 审批回调（P3，另走 MQ 兜底） |
| GET | `/internal/events?afterSeq=&limit=` | 全局事件尾读（Projector 用） |
| GET | `/internal/executions/{id}/events?afterSeq=` | 单执行事件（SSE catch-up 用） |
| GET | `/internal/executions/{id}/nodes/{key}/io` | 节点 I/O（gateway 已做权限） |
| POST | `/internal/knowledge/vectors/delete` | 清理知识库向量（供 workflow-service 删除文档/知识库后调用）。体：`{tenantId, knowledgeBaseId, documentId?}`；`documentId` 省略时按「租户+知识库」删除该库全部向量，提供时按「租户+知识库+文档」精确删除。`tenantId` 必填且始终作为删除谓词，不跨租户删除。响应：`{deleted: <删除行数>}` |
| GET | `/internal/health` `/internal/metrics` | 健康/指标 |
| POST | `/internal/knowledge/vectors/delete` | 删除知识库/文档后清理引擎侧向量（幂等，AF3-16）：体 `{tenantId, knowledgeBaseId, documentId?}`；省略 `documentId` 清整库，提供时按租户+知识库+文档精确删除；200 `{deleted:n}`。由 workflow-service 的 `knowledge_cleanup_outbox` relay 经网关 `/engine/internal/knowledge/vectors/delete` 调用并失败重试。 |

知识库向量清理契约（AF3-16）：控制面 MySQL 是切片权威源，引擎侧 PostgreSQL
`knowledge_chunk_embedding` 是懒索引。删除文档/知识库时 workflow-service 在删除事务里
写入 `knowledge_cleanup_outbox`，由 relay 调用 `POST /internal/knowledge/vectors/delete`；
失败按 5s 起指数退避重试（上限 300s，默认最多 10 次后置 FAILED，可在
`GET /api/v1/admin/knowledge/cleanup` 查询并用 `POST /api/v1/admin/knowledge/cleanup/{id}/retry`
手动重试）。该接口必须幂等：重复投递不得误删其它文档/知识库的数据；`tenantId` 必填且始终作为删除谓词，
不跨租户删除。引擎不可用时删除接口本身仍成功（只落 outbox），relay 持续重试并保留任务记录。

**知识库向量清理（engine 内部接口，配合控制面删除文档/知识库）**

- 路径：`POST /internal/knowledge/vectors/delete`，需 `X-Internal-Token`（网关注入的引擎内部凭据）。
- 请求体（camelCase）：`{"tenantId": "<必填>", "knowledgeBaseId": "<必填>", "documentId": "<可选>"}`
  - 带 `documentId`：删除该租户指定知识库下该文档的全部向量（含所有向量化模型）；
  - 省略 `documentId`：删除该租户指定知识库下全部向量。
- 响应：`200 {"deleted": <删除行数>}`；`tenantId`/documentId 为空或参数越界返回 `400 COM-VALIDATION-001`。
- 隔离：`tenantId` 始终作为删除谓词，跨租户记录不会被删除；向量表主键为 `(tenant_id, chunk_id, model)`，重新写入同一 chunk 时同步更新 `kb_id`/`document_id` 归属。

Java 侧四个服务统一暴露 `GET /health`（不走 `/api/v1` 前缀，免认证）：网关探 Redis，workflow / connector 探 MySQL + Redis，audit 探 MySQL。200 为 `UP`，503 为 `DEGRADED`；生产守护下不回依赖明细。探针实现留在各服务内，`common` 只提供 `HealthProbe` 抽象——保持 common 不依赖 `java.sql`（§13.1 架构门禁）。

---

