# AgentFlow 可观测性与告警（Prometheus / Alertmanager 最小部署）

本目录把原先无法被 Prometheus 加载的 `scripts/drill_slo_alerts.yaml`（自定义 `slo:`
顶层键 + 虚构指标名）替换为**可被 Prometheus 直接加载、只引用代码真实指标**的配置。

## 目录

| 路径 | 作用 |
|---|---|
| `prometheus/prometheus.yml` | 全容器模式抓取配置（共享 `agentflow_default` 网络，按 compose 服务名抓取） |
| `prometheus/prometheus.dev-host.yml` | 宿主机 dev 模式抓取配置（抓 `host.docker.internal` 上的宿主机进程） |
| `prometheus/rules/agentflow.rules.yml` | 记录/告警规则（顶层标准 `groups:`，可 `promtool check rules`） |
| `alertmanager/alertmanager.yml` | 最小 Alertmanager 配置（占位 webhook，部署前替换为真实通知地址） |
| `nginx/engine-metrics.conf.template` | 为 `engine-api /internal/metrics` 注入 `X-Internal-Token` 的抓取代理 |
| `docker-compose.monitoring.yml` | Prometheus + Alertmanager + engine 指标代理 |
| `validate_rules.py` | 本地校验脚本（PyYAML，检查结构、expr 与真实指标白名单） |

## 启动

### 全容器模式（应用层 `AF_CONTAINERS=1 scripts/start-dev.sh` 或 prod compose 已启动）

```bash
export AF_ENGINE_INTERNAL_TOKEN='<与 app.yml 注入 engine-api 的值一致>'
docker compose -f ops/monitoring/docker-compose.monitoring.yml up -d
```

监控栈通过 external 网络 `agentflow_default` 加入应用编排（应用编排顶层 `name: agentflow`），
因此需要先启动应用编排。Prometheus UI：`http://127.0.0.1:9090`，Alertmanager：
`http://127.0.0.1:9093`。

### 宿主机 dev 模式（`bash scripts/start-dev.sh`，进程监听 8080/8084/8085/8086/8000）

```bash
export AF_PROMETHEUS_CONFIG=./prometheus/prometheus.dev-host.yml
export AF_ENGINE_METRICS_UPSTREAM=host.docker.internal:8000
export AF_ENGINE_INTERNAL_TOKEN=dev-internal-token
docker compose -f ops/monitoring/docker-compose.monitoring.yml up -d
```

> 这里 `AF_PROMETHEUS_CONFIG` 相对路径是相对于 `ops/monitoring/`（compose 文件所在目录）
> 解析的；如需绝对路径可直接写绝对路径。

### 指标端点与访问控制

| 服务 | 端口 | 指标端点 | 当前访问控制 |
|---|---|---|---|
| agent-gateway | 8080 | `/actuator/prometheus` | 受 `MetricsAccessFilter`（AF-15）保护：默认只允许内网来源 CIDR（`AF_METRICS_ALLOWED_CIDRS`，默认含 `127.0.0.1`、RFC1918、IPv6 ULA/link-local）或持有平台 `ADMIN` 角色的 Bearer JWT；`AF_METRICS_EXPOSE_PUBLIC=true` 才会公开（不推荐）。`/actuator/health` 保持匿名可用。**容器模式仅 gateway/frontend 映射宿主机端口** |
| workflow-service | 8084 | `/actuator/prometheus` | 当前**仅靠网络隔离**：容器模式不映射宿主机端口，只能在共享内网抓取（如后续加同类访问过滤，需同步调整抓取配置） |
| connector-service | 8085 | `/actuator/prometheus` | 同上 |
| audit-service | 8086 | `/actuator/prometheus` | 同上 |
| engine-api | 8000 | `/internal/metrics` | 受 `X-Internal-Token` 保护（不是 3 个免鉴权 health 路径之一），且网关 `/engine/**` 白名单不放行该路径；由 `engine-metrics-proxy` 在服务端注入请求头后抓取 |

**边界说明**：当前四个 Java 服务通过 Spring Boot Actuator 暴露 `health,info,prometheus`。
网关的 `/actuator/prometheus` 已按内网 CIDR / 平台 ADMIN 保护（`AF_METRICS_EXPOSE_PUBLIC=false`
默认；Prometheus 在共享网络内抓取时源地址属于默认 RFC1918 范围，若部署网络不在默认列表，
请把监控出口 CIDR 加入 `AF_METRICS_ALLOWED_CIDRS`，或在对应 scrape job 配置 `authorization`
Bearer 管理端 token）。workflow / connector / audit 的 actuator 目前依赖「不映射宿主机端口 +
仅内网可达」；生产环境不要把 8084/8085/8086/actuator 暴露到公网，若必须跨网段抓取请配置
mTLS 反代或为这些服务补上同等访问控制并在 `prometheus*.yml` 同步凭据配置。nginx 代理只转发
`/metrics` 到引擎的 `/internal/metrics`，本身不映射宿主机端口。

## 规则覆盖与诚实边界

`prometheus/rules/agentflow.rules.yml` 的告警只基于真实指标：

- 抓取目标存活：`up{job=~"agentflow-.+"} == 0`
- 投影器：`af_projector_lag_seconds`、`af_projector_last_success_timestamp_seconds`、
  `af_projector_backlog_suspected`、`af_projector_poll_errors_total`
- 引擎：`af_execution_total`（`status="succeeded"` 以外视为失败终态）、
  `af_node_failed_total`、`af_budget_stop_total`、`af_lease_contention_total`、`af_replay_total`
- Java HTTP/JVM/进程：`http_server_requests_seconds_*`、`jvm_memory_*`、
  `process_start_time_seconds`

**尚未有运行时指标、因此没有对应告警的 SLO/红线**（旧样例里的
`agentflow_dispatch_lost_total`、`agentflow_terminal_guard_checks_total`、
`agentflow_lease_takeover_seconds_bucket`、`agentflow_projection_lag_seconds`、
`agentflow_quota_period_checks_total`、`agentflow_engine_ready_status`、
`agentflow_preview_resumed_total`、`agentflow_gateway_whitelist_*` 均不存在）：

| 主题 | 当前保障方式 | 说明 |
|---|---|---|
| 派发丢失（控制面已触发但引擎无执行） | 执行看护 + e2e / 单测 | 没有计数器指标；告警只能覆盖引擎失败率与节点失败 |
| 终态不可逆 / 投影不变量 | 单测 + 迁移触发器 + `scripts/check_migrations_idempotent.py` | 未暴露运行时检查计数器 |
| 租约接管时延 | 单测 / 演练脚本观察 | `af_lease_contention_total` 只计竞争次数，不是接管时延直方图 |
| 月度账期一致性 | 压测脚本 `scripts/drill_loadtest_monthly_quota.py` + 单测 | 未暴露 `quota_period_checks` 指标 |
| 引擎 readiness | 容器 healthcheck（Dockerfile 探 `/internal/health/ready`）+ `up` 抓取 | 没有 `agentflow_engine_ready_status` 指标；依赖 down 时抓取目标 `up==0` 或 `/internal/metrics` 仍可能 200（metrics 不受依赖影响），需结合容器 healthcheck |
| preview 续跑 / 网关白名单 | e2e / 单测 | 未暴露运行时计数器 |

如果后续需要把这些 SLO 纳入真实告警，应先在对应服务增加 Micrometer / prometheus_client
指标并补测试，再在 `agentflow.rules.yml` 增加规则；不要伪造指标名写入规则文件。

## 本地校验

```bash
python -m pip install pyyaml   # 一次即可
python ops/monitoring/validate_rules.py
# 若有 promtool：
promtool check rules ops/monitoring/prometheus/rules/agentflow.rules.yml
# 校验 compose 可解析：
docker compose -f ops/monitoring/docker-compose.monitoring.yml config -q
```

`validate_rules.py` 会拒绝：非 `groups:` 顶层结构、空 `expr`、引用旧样例虚构的
`agentflow_*` 指标、以及未引用任何已知真实指标的规则。

## 投影死信

`af_projector_dead_lettered_events_total`（workflow-service）在单条事件投影失败并写入 `projector_dead_letter` 时递增；规则 `AgentFlowProjectorDeadLetters` 在 10 分钟内有新增时告警。查询死信：`SELECT * FROM projector_dead_letter ORDER BY created_at DESC`。
