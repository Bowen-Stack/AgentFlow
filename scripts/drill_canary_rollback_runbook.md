# 灰度与回滚演练 runbook — AgentFlow（可执行步骤骨架）

> **诚实边界**：本机**没有真实生产环境、没有真实业务数据、没有真实凭据**，
> **未做真实灰度 / 真实回滚演练**，没有产生可归档的演练记录。本文件只交付可执行步骤
> 骨架与判据模板；真跑需在预发/生产由有权限的人执行并填写第 7 节。
>
> 口径已按当前仓库校准：镜像名 `ghcr.io/bowen-stack/agentflow-<service>:<version>@sha256:...`，
> 编排文件为 `ops/docker-compose.infra.yml` + `ops/docker-compose.app.yml`（+
> `ops/docker-compose.prod.yml`），容器名 `agentflow-{gateway,workflow,connector,audit,engine,frontend}`，
> 端口 gateway `8080`、frontend `8081`（宿主机）/ `8080`（容器内）、workflow `8084`、
> connector `8085`、audit `8086`、engine `8000`。**全容器模式只有 gateway 8080 与
> frontend 8081 映射到宿主机**，其余服务只能在共享内网或容器内探测。

---

## 0. 前置条件（缺一不启动）

| # | 检查 | 依据 |
| --- | --- | --- |
| P1 | 目标版本已走完 `.github/workflows/release.yml`，Release 上存在 `digests.txt`（六个服务 `repo:tag@sha256:...`），且镜像已可 `docker pull` | `release.yml` 的 `images` job；无已发布 digest 制品时此项为**阻断** |
| P2 | 版本单一来源：`pom.xml` / `frontend/package.json` / `CHANGELOG` / tag 一致 | 版本策略 CI |
| P3 | 四个 Java 服务 `ProductionGuard` 通过：生产显式 DB 账号、两个内部 token 不同且为强值 | `ops/docker-compose.prod.yml` 必填变量 |
| P4 | 存在可回退的**上一版本 digest**（`digests.txt`）与可回退的配置/密钥（不把配置带回 dev 默认值） | 第 1 / 5 节；当前代码库**没有** `execution_outbox` 双写/切流开关（`grep OUTBOX_CUTOVER` 无匹配），不要按旧方案的开关假设操作 |
| P5 | 监控与告警已加载、错误预算基线已取 | `ops/monitoring/README.md`、`ops/monitoring/prometheus/rules/agentflow.rules.yml`（已替换原 `scripts/drill_slo_alerts.yaml`） |
| P6 | 观测就绪：引擎 readiness、投影延迟、HTTP 5xx/延迟、引擎失败/竞争/重放计数、MQ 堆积 | `af_projector_*`、`af_execution_total`、`af_node_failed_total`、`http_server_requests_seconds_*` 等真实指标 |
| P7 | 回滚窗口、审批人、当前各服务 digest 已记录 | 第 1 节 |

> **部署粒度说明**：仓库自带的 compose 每个服务只有一个实例，**没有内置按百分比切流**。
> 真实的 5%/25%/50%/100% 权重切流需要外部负载均衡/反向代理（不在本仓库内）；在只有
> compose 的单机环境里，可执行的是**按服务逐个替换 digest + 健康门禁**：先引擎，再
> 控制面服务，最后网关与前端。下面第 2 节的权重表保留为「有外部 LB 时的晋级判据」，
> 单机 compose 按第 2.2 节的可执行步骤执行并在演练记录中如实注明。

---

## 1. 记录基线

```bash
mkdir -p /var/log/agentflow/drill-canary
# 全容器模式：记录当前各容器使用的镜像串（含 tag，若由 override 固定则含 @sha256:digest）
for c in agentflow-gateway agentflow-workflow agentflow-connector agentflow-audit agentflow-engine agentflow-frontend; do
  img="$(docker inspect --format '{{.Config.Image}}' "$c")"
  printf '%-22s %s\n' "$c" "$img" | tee -a /var/log/agentflow/drill-canary/images-before.txt
  if repo_digest="$(docker image inspect --format '{{index .RepoDigests 0}}' "$img" 2>/dev/null)"; then
    printf '%-22s RepoDigest=%s\n' "$c" "$repo_digest" | tee -a /var/log/agentflow/drill-canary/images-before.txt
  fi
done
# 将上一版本 digests.txt 归档到同一目录（来源：gh release download <PREV_TAG> --pattern digests.txt）
# 记录：QPS、执行成功率、HTTP p99、投影延迟、租约竞争、账期一致性、MQ 堆积、错误预算余量
```

数值基线从 `ops/monitoring` 的 Prometheus（`http://127.0.0.1:9090`）读取；没有部署监控时
至少记录容器健康状态与业务抽样结果。

---

## 2. 灰度步骤

### 2.1 有外部负载均衡时的流量晋级判据（模板）

| 级别 | 动作 | 停留 | 晋级判据 |
| --- | --- | --- | --- |
| C0 5% | LB 将 5% 流量导向新 digest 的服务实例 | ≥ 15 min | 第 3 节全部指标；`up` 正常、5xx 不升高 |
| C1 25% | 扩到 25% | ≥ 30 min | 投影延迟与失败率不劣化；无终态回写 |
| C2 50% | 扩到 50% | ≥ 30 min | 同上 + 租约竞争不异常升高、跨月账期一致 |
| C3 100% | 全量切到新 digest，旧实例热备 1 个 | ≥ 1 h | 同上 |

### 2.2 单机 compose 可执行步骤（按服务替换 digest）

1. 生成目标版本 override（六服务按 `digests.txt` 固定，见 `ops/rollback-runbook.md` 第 3 节），
   先验证 compose 可解析：

```bash
docker compose --env-file ops/env/prod.env \
  -f ops/docker-compose.infra.yml -f ops/docker-compose.app.yml \
  -f ops/docker-compose.prod.yml -f ops/rollback/prev-version.override.yml config --quiet
```

2. 逐个服务替换并等待健康（以引擎为例）：

```bash
COMPOSE_ARGS=(--env-file ops/env/prod.env \
  -f ops/docker-compose.infra.yml -f ops/docker-compose.app.yml \
  -f ops/docker-compose.prod.yml -f ops/rollback/prev-version.override.yml)
docker compose "${COMPOSE_ARGS[@]}" up -d --no-deps engine-api
# 容器模式 engine 不发布宿主机端口：看容器 Health（镜像内置 /internal/health/ready）或容器内 curl
docker inspect --format '{{.State.Health.Status}}' agentflow-engine
docker compose "${COMPOSE_ARGS[@]}" exec -T engine-api \
  curl -fsS http://127.0.0.1:8000/internal/health/ready
```

3. 依次替换 `workflow-service`、`connector-service`、`audit-service`，每个都等待
   `docker inspect --format '{{.State.Health.Status}}' agentflow-<name>` 为 `healthy`
   后（需要时可 `docker compose ... exec -T <service> curl -fsS http://127.0.0.1:<port>/health`）：

```bash
for svc in workflow-service:agentflow-workflow:8084 connector-service:agentflow-connector:8085 audit-service:agentflow-audit:8086; do
  name="${svc%%:*}"; rest="${svc#*:}"; c="${rest%%:*}"; port="${rest#*:}"
  docker compose "${COMPOSE_ARGS[@]}" up -d --no-deps "$name"
  for i in $(seq 1 30); do
    state="$(docker inspect --format '{{.State.Health.Status}}' "$c" 2>/dev/null || echo pending)"
    [ "$state" = "healthy" ] && break
    sleep 2
  done
  [ "$state" = "healthy" ] || { echo "$c 未在 60s 内 healthy"; exit 1; }
done
```

4. 最后替换 `agent-gateway` 与 `frontend`，用宿主机端口验证：

```bash
docker compose "${COMPOSE_ARGS[@]}" up -d --no-deps agent-gateway frontend
curl -fsS http://127.0.0.1:8080/health
curl -fsS -o /dev/null -w '%{http_code}\n' http://127.0.0.1:8081/
```

> 如需在 compose 环境里起一个隔离的 canary 引擎容器做新镜像冒烟（**不改网关路由**，
> 因此不会接收线上流量）：使用应用编排同一网络，并在当前 shell 中导出生产变量后执行
> （`$NEW_IMAGE` 为 `digests.txt` 中的引擎镜像全串；`AF_PG_PASSWORD` 等来自受控环境，
> 不要把明文口令写进命令历史）：
>
> ```bash
> docker run -d --name agentflow-engine-canary --network agentflow_default \
>   -e AF_ENV=production -e AF_PRODUCTION=true \
>   -e "AF_PG_DSN=postgresql://agentflow:${AF_PG_PASSWORD}@postgres:5432/agentflow_events" \
>   -e AF_REDIS_URL -e AF_INTERNAL_TOKEN -e AF_ENGINE_INTERNAL_TOKEN \
>   -e AF_MQ_ENABLED=true -e AF_MQ_NAMESRV=rocketmq-namesrv:9876 \
>   "$NEW_IMAGE"
> docker exec agentflow-engine-canary curl -fsS http://127.0.0.1:8000/internal/health/ready
> ```
>
> 注意 `ops/env/prod.env` 是给 compose 做插值的变量文件，`engine-api` 容器实际需要的是
> `AF_PG_DSN` / `AF_REDIS_URL` / `AF_INTERNAL_TOKEN` / `AF_ENGINE_INTERNAL_TOKEN` 等展开后的
> 变量名；不要把 `prod.env` 直接 `--env-file` 传给 `docker run`。该容器没有接入网关流量，
> 仅用于冒烟探活。

---

## 3. 每级必看的观测与判据

- **提交语义**：`submitExecution` 返回体 `status/note` 被校验；引擎「接受但未派发」返回
  409/5xx，不是 202。
- **终态不可逆**：乱序/重放事件不把 CANCELLED 改回 SUCCEEDED；`execution_tracker` 终态后不回写 OPEN。
- **preview**：preview 打标、finally 强制终态、恢复扫描不续跑、不重复计费。
- **账期**：`PeriodClock` 统一算 period，Java 与 SQL 账期一致；跨月窗口账本 1 行、不超发、不少算。
- **关停**：滚动关停在途任务先 drain，store/redis 在任务结束后才关闭。
- **网关**：`/engine/**` 白名单外 404，客户端 `X-Internal-Token` 被剥离、改服务端注入。
- **健康检查**：readiness 探 PG+Redis，依赖 down 返回 503 并被摘除；容器模式下各服务看
  `docker inspect` 的 `Health.Status`，不能直接 curl 宿主机 8084/8085/8086/8000（未发布）。
- **错误预算**：任一级消耗超阈值立即停止晋级。

可用的真实 Prometheus 指标与告警见 `ops/monitoring/prometheus/rules/agentflow.rules.yml`
（`af_projector_*`、`af_execution_total`、`af_node_failed_total`、`af_lease_contention_total`、
`af_replay_total`、`af_budget_stop_total`、`http_server_requests_seconds_*`、`up` 等）；
没有运行时指标的红线（终态不可逆、账期、preview 续跑、网关白名单）仍靠单测/e2e 与人工核对。

---

## 4. 回滚触发条件（任一命中即回滚）

1. 执行真相分裂：控制面 PENDING 而引擎无执行，或双写/投影结果不一致；
2. 终态被回写 / 投影漂移（不变量破线）；
3. 跨月账期劈月、额度超发或少算；
4. 租约竞争异常升高或出现永久僵死执行（接管超过 SLO）；
5. preview 被恢复扫描续跑、重复计费；
6. readiness 持续 503 且无法自愈；
7. 引擎/网关内部凭据校验异常。

---

## 5. 回滚步骤（按 digest）

```bash
# R1 需要时先回退配置开关（如果有对应开关，例如功能开关/限流/触发器开关）；
#    注意当前代码库没有 execution_outbox 切流开关，不要假设存在 OUTBOX_CUTOVER。
# R2 生成「回退到基线版本」的 override：把第 1 节记录的镜像（含 digest）写回各服务。
#    完整命令见 ops/rollback-runbook.md 第 3 节；下面是按服务替换的骨架：
#    export PREV_TAG=<基线 tag>; gh release download "$PREV_TAG" --pattern digests.txt --dir ./rollback
#    按 ops/rollback-runbook.md 生成 ops/rollback/prev-version.override.yml 后：
COMPOSE_ARGS=(--env-file ops/env/prod.env \
  -f ops/docker-compose.infra.yml -f ops/docker-compose.app.yml \
  -f ops/docker-compose.prod.yml -f ops/rollback/prev-version.override.yml)
docker compose "${COMPOSE_ARGS[@]}" up -d
# R3 验证：gateway /health 200、各容器 Health 为 healthy、引擎容器内 readiness 200
curl -fsS http://127.0.0.1:8080/health
for c in agentflow-gateway agentflow-frontend agentflow-workflow agentflow-connector agentflow-audit agentflow-engine; do
  printf '%-22s %s\n' "$c" "$(docker inspect --format '{{.State.Health.Status}}' "$c")"
done
docker compose "${COMPOSE_ARGS[@]}" exec -T engine-api \
  curl -fsS http://127.0.0.1:8000/internal/health/ready
# R4 下线新版本实例（若使用了额外 canary 容器），保留日志与报表归档：
#     docker rm -f agentflow-engine-canary
```

### 5.1 数据库迁移与切流后的回滚（谨慎）

- 迁移只向前：撤销结构要写新的补偿迁移，**不要修改已应用的 V*.sql**。历史迁移被改过
  导致 Flyway checksum 不一致时，按 `docs/03-operations/upgrade.md` 先备份、核对
  `flyway_schema_history` 与 schema 再决定 `flyway repair` 或恢复新库，禁止盲目删改历史表。
- 回滚前先按 `docs/03-operations/backup-restore.md` 备份 MySQL 与 PostgreSQL；任何
  「终态不可逆」「账期统一」相关数据修正，按变更审批执行，不写进自动回滚脚本。
- 推荐把「可回退的服务 digest 切换」和「不可逆的数据/结构变更」分批执行、各自独立回归窗口。

---

## 6. 机检产物（真跑时生成）

- Prometheus 快照（每级起止时间戳，来自 `http://127.0.0.1:9090`）；
- 跨进程 e2e 输出：`python scripts/drill_e2e_crossprocess.py --execute --definition-id <id> --version-id <id> --access-token <jwt> --internal-token <token> --allow-event-injection --restart-engine --report ...`；仅在可丢弃环境执行，注入只针对本次 drill execution，真实执行中任一阶段缺失或失败都会返回非零。
- 月度额度跨月压测报表：`python scripts/drill_loadtest_monthly_quota.py --execute --report ...`；
- 故障注入观测：`bash scripts/drill_fault_injection.sh <case> --apply --target ...`；
- 本 runbook 第 7 节填写的演练记录。

---

## 7. 演练记录模板（**本机未填写，未做演练**）

| 字段 | 值 |
| --- | --- |
| 演练日期 / 环境 | （未执行） |
| 当前 digest → 新 digest（六服务逐一列出） | （未执行） |
| 灰度方式（LB 权重 / 单机 compose 按服务替换） | （未执行） |
| 灰度级别 / 停留时长 | （未执行） |
| 每级 SLO 观测值 | （未执行） |
| 是否触发回滚 / 触发条件 | （未执行） |
| 回滚耗时 / 按 digest 验证结果 | （未执行） |
| 结论（成功 / 失败及原因） | （未执行） |
| 归档路径 | （未执行） |

> 真实演练需在具备 digest 制品与预发环境后补做；本机只交付可执行 runbook 与判据模板。
