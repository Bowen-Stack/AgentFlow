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

连接器更新（PATCH `/connectors/{id}`）的 `config` 合并规则：`config.headers` 按键合并——请求中出现的键覆盖对应请求头，值为 `null` 或空字符串表示显式删除该请求头；请求中未出现但库内存在的敏感请求头自动保留（前端回传脱敏配置不会清掉隐藏凭据头），非敏感头以请求为准（未给出即删除）。顶层认证相关字段（`auth`/`oauth`/`apiKey` 等名称命中敏感词的字段）同理：请求缺省时沿用库内值，传 `null` 或空字符串表示显式删除，传其他值则以请求为准。请求完全省略 `config.headers` 时沿用库内整张表（保持向后兼容）。

横切规则：跨租户访问一律 404 `WF-NOT_FOUND-001`；`policy` 超租户上限时 gateway 钳制到上限并写审计 `WF-POLICY-CLAMPED`（请求被下调）；Kill Switch 开启时执行类请求 503 `AGT-UPSTREAM-003`。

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

**知识库向量清理（engine 内部接口，配合控制面删除文档/知识库）**

- 路径：`POST /internal/knowledge/vectors/delete`，需 `X-Internal-Token`（网关注入的引擎内部凭据）。
- 请求体（camelCase）：`{"tenantId": "<必填>", "knowledgeBaseId": "<必填>", "documentId": "<可选>"}`
  - 带 `documentId`：删除该租户指定知识库下该文档的全部向量（含所有向量化模型）；
  - 省略 `documentId`：删除该租户指定知识库下全部向量。
- 响应：`200 {"deleted": <删除行数>}`；`tenantId`/documentId 为空或参数越界返回 `400 COM-VALIDATION-001`。
- 隔离：`tenantId` 始终作为删除谓词，跨租户记录不会被删除；向量表主键为 `(tenant_id, chunk_id, model)`，重新写入同一 chunk 时同步更新 `kb_id`/`document_id` 归属。

Java 侧四个服务统一暴露 `GET /health`（不走 `/api/v1` 前缀，免认证）：网关探 Redis，workflow / connector 探 MySQL + Redis，audit 探 MySQL。200 为 `UP`，503 为 `DEGRADED`；生产守护下不回依赖明细。探针实现留在各服务内，`common` 只提供 `HealthProbe` 抽象——保持 common 不依赖 `java.sql`（§13.1 架构门禁）。

---

