# 性能与质量实测（AgentFlow）

本文只记录可复现的真实测量：机器规格、命令、口径、原始数字。未实测的项列在最后，
不用推测值填充。

## 测量环境

| 项 | 值 |
|---|---|
| CPU | 13th Gen Intel Core i7-13620H（10 核 / 16 线程） |
| 内存 | 16 GB |
| 操作系统 | Windows 11 家庭版 10.0.26300 |
| 运行时 | Python 3.13（`engine-api/.venv`）、JDK 17 + Maven 3.9+（离线 `-o`） |
| 测量日期 | 2026-12-17 |

## 1. 测试与覆盖率（本机实测）

| 项 | 数值 | 口径 |
|---|---|---|
| Python 单测 | 442 passed, 3 skipped（约 24 s） | `pytest -q`（全量，离线，不依赖 PG / Redis / Docker；跳过的是需要真 PG / Redis 的用例） |
| Python 覆盖率 | 81.09%（行 + 分支） | 同一次运行，`--cov-fail-under=75`；coverage 统计 5830 语句 / 1796 分支 |
| Python CI 分模块分支覆盖门禁 | 整体 ≥ 73%，engine ≥ 72%、nodes ≥ 71%、commands ≥ 75%、dsl ≥ 88%、eval ≥ 70%、events ≥ 83%、governance ≥ 84%、rag ≥ 61% | `ops/check_module_coverage.py`，CI 在带 Docker 的 Linux runner 上跑 unit + integration |
| Java 单测 | 429 passed | `mvn -o -B -ntp test`：common 35、workflow-service 232、agent-gateway 38、audit-service 12、connector-service 112 |
| Java 行覆盖率 | 59.53%（3664 / 6155） | 同上一次运行的 JaCoCo 报告汇总 |
| 前端单测 / E2E | Vitest 346 passed；Playwright E2E 3 passed（含 axe 扫描 0 serious/critical） | `npm test` / `npm run test:e2e`（Chromium） |

Java 模块门禁（`pom.xml` 的 `jacoco.line.minimum`，按当前实测值留余量，只升不降）：

| 模块 | 行覆盖（实测） | 门禁 |
|---|---|---|
| agent-gateway | 76.01% | 0.70 |
| connector-service | 63.77% | 0.60 |
| workflow-service | 58.39% | 0.55 |
| common | 45.62% | 0.42 |
| audit-service | 38.46% | 0.35 |

类型门禁：`engine-api/pyproject.toml` 新增 `[tool.mypy]`（`files = ["app"]`，`ignore_missing_imports`），
当前基线 54 处错误（16 个文件）登记在 `scripts/mypy_baseline.json`，CI 以基线门禁运行：错误总数或
单文件错误数超出基线即失败；
清零后去掉非阻断并收紧严格度。

## 2. 热路径组件微基准

脚本：`engine-api/benchmarks/bench_core_ops.py`（离线、无外部依赖、无网络）。

```bash
cd engine-api
python benchmarks/bench_core_ops.py --iterations 300
```

| 组件 | 中位数 | p95 | 采样 |
|---|---|---|---|
| `validate_dsl`（5 节点演示工作流，含环检测/引用检查/checksum） | 0.174 ms | 0.299 ms | 300 |
| `build_context`（20 块 × 800 字符，含 `<untrusted>` 转义与 32KB 上限裁剪） | 0.136 ms | 0.269 ms | 300 |
| `rrf_fuse`（50 + 50 候选） | 0.054 ms | 0.098 ms | 300 |
| `JsonFormatter.format`（单条日志记录） | 0.005 ms | 0.008 ms | 300 |

说明：这些是纯 CPU 组件耗时，不含数据库与模型调用；用于证明横切改造（不可信边界转义、
JSON 日志格式化、RRF 融合）没有引入可观开销。

## 3. 离线评测基线

```bash
cd engine-api
python -m app.eval --check-baseline
# 基线校验通过：10 个场景一致
```

基线文件 `engine-api/app/eval/baseline.json` 覆盖 checkpoint 续跑、重试、分支、人工审批、
副作用幂等、预算等 10 个工作流语义场景，无网络无密钥，CI 每次必跑。

## 4. 真实模型评测（2026-12-17，DashScope qwen-plus）

环境：通过系统环境变量注入 `DASHSCOPE_API_KEY`，OpenAI 兼容端点
`https://dashscope.aliyuncs.com/compatible-mode/v1`，模型 `qwen-plus`；其余同「测量环境」。

### 4.1 50 题 agent 工具选择基准

脚本：`engine-api/app/eval/agent_bench.py`（原生 tool calling；50 题，覆盖 single_tool / multi_tool / no_tool）。

| 指标 | 数值 |
|---|---|
| 工具选择准确率 | 96.0%（48/50） |
| 参数准确率 | 96.0% |
| 任务成功率 | 96.0% |
| 平均步数 / 平均 tokens | 1.9 / 1233.4 |
| 延迟 P50 / P95 | 2534 ms / 4560 ms |

分类：single_tool 23/24（95.8%）、multi_tool 17/18（94.4%）、no_tool 8/8（100%）。

### 4.2 分层评测 live（模型任务层）

`python -m app.eval --live`：11 个用例，阈值 0.85；确定性判分子集 7/8 = 0.875（gate 通过），
judge 子集 3/3（均分 0.9667），judge 与确定性判定一致率 6/8（0.75），token 用量 1289。
引擎语义层仍由 `baseline.json` 的 10 个离线场景覆盖，与本报告指标不混算。

## 5. 尚未测量的项

- **全栈端到端 P50/P95 与并发吞吐**：需要 Docker 启动 PG / Redis / MySQL / RocketMQ 与 5 个 Java 服务；
  本机 Docker daemon 不可用，未跑压测。
- **检索向量路径（vector / hybrid + rerank）端到端延迟**：需要 `AF_EMBEDDING_*` / `AF_RERANK_*` 凭据与 pgvector。
- **浏览器 E2E 业务全流程**：当前 Playwright 套件覆盖登录、工作流列表与 axe 可访问性扫描，
  未覆盖画布编辑、运行调度等完整交互链路。
