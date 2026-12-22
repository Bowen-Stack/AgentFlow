# 本地验证记录（AgentFlow）

> 最近更新：2026-12-20（GMT+8；第二轮修复更新前端测试与覆盖率）
> 环境：Windows 11 / Python 3.13（`engine-api/.venv`）/ JDK 17 / Maven 3.9.16 / Node 22 / Docker 29.8.0

本文件记录本机实际执行过的命令与结果，以及未执行项与常见故障排查。所有数字均为本机实测。

## 1. 结果总览

| 范围 | 命令 | 结果 |
|---|---|---|
| 引擎单元测试 | `cd engine-api && .venv/Scripts/python.exe -m pytest tests/unit -q -p no:cacheprovider --no-cov` | 477 passed（25.1s） |
| 引擎集成测试（真 PG / Redis） | `.venv/Scripts/python.exe -m pytest tests/integration -q -p no:cacheprovider --no-cov` | 20 passed（13.0s，testcontainers 自动拉起 pgvector 与 Redis） |
| 归档脚本 dry-run（真 PG） | `.venv/Scripts/python.exe -m app.db.archive --months 6 --dsn <PG DSN>` | `{"mode":"dry-run","olderThanMonths":6,"batches":1,"executions":1,"events":2,"nodeIo":0}` |
| Java 全量测试（5 模块） | `mvn -o test` | BUILD SUCCESS，472 tests，0 failures / 0 errors / 0 skipped（1m32s） |
| 前端单元测试 | `cd frontend && npm run test` | 60 files / 503 tests passed |
| 前端覆盖率 | `cd frontend && npm run test:coverage` | 行 75.39% / 语句 73.38% / 分支 71.54% / 函数 64.58%（V8；阈值 lines·statements 60% / branches 60% / functions 45%） |
| 前端静态检查与构建 | `cd frontend && npm run typecheck && npm run lint && npm run build` | 通过（第二轮修复后复跑） |
| 前端 E2E | `cd frontend && npx playwright test` | 3 passed（9.3s） |
| Docker Compose 全栈 | `docker compose -f ops/docker-compose.infra.yml -f ops/docker-compose.app.yml up -d` | 11 个容器全部 healthy/started，exit 0，约 35–40 s |
| Python 静态检查 | `cd engine-api && .venv/Scripts/python.exe -m ruff check app tests` | All checks passed |

## 2. 主要改动与对应回归测试

- **租约 fencing 下界**：`Lease.acquire` 以事件库 `MAX(fencing_token)` 为下限抬升 epoch，Redis 丢数据后新 writer 仍可写入且 token 单调；`tests/unit/test_lease.py` 覆盖 Redis 键缺失场景，`app/events/store.py` 新增 `max_fencing_token()`。
- **副作用冲突错误码**：同槽位换参数时按工具能力决定派生新 operationId 或显式抛 `SIDE-EFFECT-CONFLICT-001`（不再泛化为 `NODE-INTERNAL-001`）；`tests/unit/test_agent_node.py` 两个用例覆盖。
- **步数账本事件派生**：`steps_used` 改为由顶层节点 `NODE_STARTED` 事件折叠，checkpoint 不再覆盖；`test_checkpoint.py` 覆盖，`app/eval/baseline.json` 的 `checkpoint-resume.stepsUsed` 同步为 5。
- **事件归档**：新增 `db/postgres/migration/V005__event_archive.sql` 与 `app/db/archive.py`（批事务归档终态超期执行），`EventStore.read_page/read_all` 键集分页；单测 `tests/unit/test_event_archive.py` + 真库 `tests/integration/test_event_archive_pg.py`。
- **投影器指标**：`EventProjector` 注册 6 个积压/延迟/错误指标，`EventProjectorTraceTest` 断言。
- **ConnectorInvoker 拆分**：1259 行拆为 `ConnectorInvoker`（编排/HTTP）、`McpConnectorClient`（MCP 协议）、`ConnectorAuthApplier`（凭据注入与刷新）、`ModelCatalogParser`（`/models` 解析）、`RedisCallCache`（缓存与锁）；公共 API 与静态入口不变，`connector-service` 117 tests 通过。
- **Compose 镜像名修正**：`ghcr.io/Bowen-Stack/...` 含大写字母会被 Docker 拒绝，统一改为小写 `ghcr.io/bowen-stack/...`。

## 3. 本地最小验证步骤

```powershell
cd engine-api
.venv\Scripts\python.exe -m pytest tests\unit -q --no-cov          # 477 passed，约 25s
.venv\Scripts\python.exe -m pytest tests\integration -q --no-cov   # 20 passed，约 15s（需 Docker）
.venv\Scripts\python.exe -m ruff check app tests

cd ..
mvn -o test                                                        # 472 tests，约 1.5 分钟

cd frontend
npm run test                                                       # 503 passed
npm run test:coverage                                              # 覆盖率阈值检查
npm run typecheck && npm run lint && npm run build                 # 类型 / 规范 / 构建
npx playwright test                                                # 3 passed，约 10s
```

Compose 全栈：`AF_IMAGE_TAG=0.7.1 docker compose -f ops/docker-compose.infra.yml -f ops/docker-compose.app.yml up -d`，
随后 `http://127.0.0.1:8081/` 返回 200；网关 `http://127.0.0.1:8080/api/v1/auth/me` 返回 401（受保护路由，预期）。

## 4. 常见故障排查

- **Compose 报 `invalid reference format: repository name must be lowercase`**：镜像名带大写字母；使用小写 `ghcr.io/bowen-stack/...`。
- **connector 启动报 `Illegal base64 character`** / **workflow 报 `Access denied for user 'root'`**：不要直接 `source ops/env/local.env`；模板里含 `CHANGE_ME_*` 占位符和带空格值（如 `AF_AUDIT_PURGE_CRON`），不注入这些变量时 compose 默认值即可启动。
- **Docker 引擎 500 / `docker ps` 卡住**：同时运行大量容器内存吃紧时偶发；`wsl --shutdown` 后重试即可，建议验证完 `compose down`。
- **端口占用**：MySQL 3307 / PG 5433 / Redis 6379 / RocketMQ 9876·10911·10909 / 网关 8080 / 前端 8081。
- **引擎 401 / `AGT-AUTH-001`**：本地联调需 `AF_ENV=dev` 或与网关一致的 `AF_INTERNAL_TOKEN` / `AF_ENGINE_INTERNAL_TOKEN`。
- **LLM 节点 `LLM-NOT-CONFIGURED-001`**：未注入 `AF_LLM_BASE_URL` / `AF_LLM_API_KEY` / `AF_LLM_MODEL`，属有意 fail-fast。
- **Redis 重启后旧执行卡住**：新租约已以事件库 `MAX(fencing_token)` 为下限；若仍异常查 `stale fencing token` 日志与 `af:lease:{executionId}:epoch`。
- **投影不前进**：查看 `af_projector_poll_errors_total`、`af_projector_backlog_suspected` 及 workflow-service 的 `projector poll failed` 日志，并确认 leader 未被其它副本持有。
- **归档脚本误操作**：默认 dry-run（不加 `--apply` 不移动数据）；先核对 `executions/events/nodeIo` 计数再执行 `--apply`。

## 5. 未在本机执行

- 未从源码重新 `docker compose build`（使用本机已有 0.6.0 镜像重打 tag 起栈）。
- 未做 Compose 全栈之上的浏览器端到端数据流回归（Playwright 跑的是前端 + 本地 mock/独立后端）。
- 第二轮修复后已在本分支复跑前端 `npm run typecheck`、`npm run lint`、`npm run test:coverage`、`npm run build`（全部通过）；未在本轮复跑引擎 / Java 测试（后端由其他修复分支负责）。
- 文档截图已于 2026-12-22 按当前界面版本（蓝图主题）在本地演示栈重新采集（README 与 product-guide 共用 docs/images/ 下截图），采集时执行了 1 次真实示例工作流（wf-demo-triage）用于执行详情与审批截图。
