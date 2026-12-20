# AgentFlow 发布回滚 Runbook（按镜像 digest）

适用范围：AgentFlow 版本回退 / 滚动发布失败处置。
核心原则：**应用可回退，数据结构不自动回退**；回退前先判断「新代码写过的列 / 行」旧代码是否读得懂。

本 runbook 依赖的事实（均已在仓库落地）：

1. `.github/workflows/release.yml` 的 `images` job 构建并推送六个镜像到
   `ghcr.io/bowen-stack/agentflow-<service>:<version>`（**全小写**；`version` 是不带 `v`
   的 `X.Y.Z`，例如 tag `v0.6.2` 对应镜像 tag `0.6.2`），并把每个镜像的
   `repo:tag@sha256:<digest>` 写入 `digests.txt`，作为 Release asset 与 workflow artifact
   `image-digests-<tag>` 归档。
   六个服务名固定为：`engine-api`、`workflow-service`、`connector-service`、
   `audit-service`、`agent-gateway`、`frontend`。
2. 每个镜像由根目录多阶段 `Dockerfile` 构建，运行阶段非 root；Java 公共层
   `HEALTHCHECK` 打 `/health`（workflow/connector/audit 在 `ops/docker-compose.app.yml`
   把探针端口覆盖为 8084/8085/8086），`engine-api` 探 `/internal/health/ready`，
   前端探 nginx `:8080/`。
3. 部署编排（`ops/`）：
   - `ops/docker-compose.infra.yml`（MySQL 3307→3306、PostgreSQL 5433→5432、Redis 6379、
     RocketMQ 9876/10911/10909，以及一次性 `flyway`、`grants`）
   - `ops/docker-compose.app.yml`（应用层：`engine-api`、`workflow-service`、
     `connector-service`、`audit-service`、`agent-gateway`、`frontend`、`mq-init`；
     镜像默认 `ghcr.io/bowen-stack/agentflow-<service>:${AF_IMAGE_TAG:-0.6.3}`；
     只有 `agent-gateway` 映射 `127.0.0.1:8080:8080`、`frontend` 映射
     `127.0.0.1:8081:8080` 到宿主机）
   - `ops/docker-compose.prod.yml`（生产覆盖：全部必填变量 `${VAR:?}`，必须显式传
     `AF_IMAGE_TAG`，模板见 `ops/env/prod.env.example`）
4. 容器名（`container_name`）：`agentflow-mysql`、`agentflow-postgres`、`agentflow-redis`、
   `agentflow-rmq-namesrv`、`agentflow-rmq-broker`、`agentflow-engine`、
   `agentflow-workflow`、`agentflow-connector`、`agentflow-audit`、`agentflow-gateway`、
   `agentflow-frontend`。
5. 内部服务端口（**容器模式不映射宿主机**）：gateway `8080`、frontend 容器内 `8080`
   （宿主机 `8081`）、workflow-service `8084`、connector-service `8085`、
   audit-service `8086`、engine-api `8000`。宿主机 dev 模式（`scripts/start-dev.sh`）
   才在 `127.0.0.1` 上直接监听 8080/8084/8085/8086/8000/5174。

**禁止使用 `latest` 或浮动 tag 回退**；只认 `digests.txt` 里记录过的 digest。

## 0. 回滚前 5 分钟检查

- 记录现场：当前生效的 tag 与各服务镜像 digest（容器模式可在宿主机执行：
  `docker inspect --format '{{.Config.Image}} {{.Image}}' agentflow-gateway agentflow-workflow agentflow-connector agentflow-audit agentflow-engine agentflow-frontend`）、
  Flyway `flyway_schema_history` 最大版本、PG `event_log` 最大 `seq`、Redis 租约 / 预算键、
  RocketMQ 消费位点。
- 先判断能否用开关止血，不要动版本：限流、熔断、关闭触发器、摘流量。
  能用开关恢复就不回退版本。
- 摘流量并停止接收新执行，等在途执行与在途 MQ 消息消费完（观察 DLQ 无新增）。
- 回退前按 [备份与恢复](../docs/03-operations/backup-restore.md) 做一次 MySQL 与 PostgreSQL
  逻辑备份（即使结构不回退，也留好现场）。

## 1. 取回「上一版本」的 digest 清单（可执行）

`PREV_TAG` 为要回退到的已发布 tag（必须已由 release workflow 发布过，其
`digests.txt` 已挂在 Release 上）。

```bash
export PREV_TAG=v0.6.2
export OWNER=Bowen-Stack
export REPO=AgentFlow

# 从该 Release 下载 digests.txt（也可在 Actions 的 image-digests-<tag> artifact 里取）
mkdir -p ./rollback
gh release download "$PREV_TAG" --repo "$OWNER/$REPO" --pattern 'digests.txt' --dir ./rollback
cat ./rollback/digests.txt
```

`digests.txt` 每行形如（注意镜像仓库路径为小写、tag 不带 `v`）：

```
ghcr.io/bowen-stack/agentflow-workflow-service:0.6.2@sha256:0123...
ghcr.io/bowen-stack/agentflow-engine-api:0.6.2@sha256:abcd...
...
```

把它解析成可复用的映射（不改写文件、不猜 digest）：

```bash
# 输出 service -> image@sha256:digest（原样来自 digests.txt）
awk -F'@' '{print $1"@"$2}' ./rollback/digests.txt
# 按服务取完整镜像串：image_for workflow-service
image_for() { grep -F -- "agentflow-$1:" ./rollback/digests.txt | head -1; }
```

检查清单包含全部六个服务（缺任何一个都不要继续）：

```bash
for svc in engine-api workflow-service connector-service audit-service agent-gateway frontend; do
  line="$(image_for "$svc")"
  [ -n "$line" ] || { echo "digests.txt 缺少服务 $svc"; exit 1; }
  printf '%-18s %s\n' "$svc" "$line"
done
```

## 2. 按 digest 拉取并校验（可执行）

```bash
for image in $(awk -F'@' '{print $1"@"$2}' ./rollback/digests.txt); do
  docker pull "$image"                     # digest 是内容寻址，不可被 tag 覆盖
done

# 逐个核对本地拿到的确实是 digests.txt 里的 digest。
# docker image inspect --format '{{index .RepoDigests 0}}' 返回 "repo@sha256:..."（不带 tag），
# 因此只比较 @ 之后的 digest 部分。
for image in $(awk -F'@' '{print $1"@"$2}' ./rollback/digests.txt); do
  want="${image##*@}"
  repo="${image%%@*}"
  got_raw="$(docker image inspect "$image" --format '{{index .RepoDigests 0}}')"
  got="${got_raw##*@}"
  if [ "$got" != "$want" ]; then
    echo "digest 不符: $image -> $got_raw" >&2
    exit 1
  fi
  printf 'ok %s@%s\n' "${repo%@*}" "$got"
done
```

> 说明：`docker image inspect --format '{{json .RepoDigests}}'` 是核对真实 digest 的权威命令；
> 与 `ops/docker-compose.infra.yml` 固定基础设施镜像用的是同一套口径。

## 3. 按 digest 部署上一版本（可执行）

在 `ops/docker-compose.infra.yml` + `ops/docker-compose.app.yml` +
`ops/docker-compose.prod.yml` 这套生产编排上，用一份 override 文件把六个服务的
`image` 固定为 `digests.txt` 中的 `repo:tag@sha256:...` 全串（**不要**去掉 `@sha256:`）。

```bash
mkdir -p ops/rollback
python - <<'PY' > ops/rollback/prev-version.override.yml
from pathlib import Path

lines = [l.strip() for l in Path('rollback/digests.txt').read_text(encoding='utf-8').splitlines()
         if '@sha256:' in l]
services = ['engine-api', 'workflow-service', 'connector-service', 'audit-service',
            'agent-gateway', 'frontend']
found = {}
for line in lines:
    name = line.split('/')[-1].split(':')[0].removeprefix('agentflow-')
    if name in services:
        found[name] = line
missing = [s for s in services if s not in found]
if missing:
    raise SystemExit(f'digests.txt 缺少服务: {missing}')
print('services:')
for name in services:
    print(f'  {name}:')
    print(f'    image: {found[name]}')
PY
cat ops/rollback/prev-version.override.yml
```

生成结果形如：

```yaml
services:
  engine-api:
    image: ghcr.io/bowen-stack/agentflow-engine-api:0.6.2@sha256:abcd...
  workflow-service:
    image: ghcr.io/bowen-stack/agentflow-workflow-service:0.6.2@sha256:0123...
  # connector-service / audit-service / agent-gateway / frontend 同理
```

准备生产环境变量文件（模板见 `ops/env/prod.env.example`，复制为 `ops/env/prod.env`，
`chmod 600`，**不入库**）。`AF_IMAGE_TAG` 仍必须设置（prod 编排对它有 `${AF_IMAGE_TAG:?}`
必填校验，compose 在合并前会对所有文件做变量插值；override 会按服务覆盖为 digest 全串）：

```bash
export AF_IMAGE_TAG=0.6.2   # 或写进 ops/env/prod.env 的 AF_IMAGE_TAG=
# ops/env/prod.env 还需要 AF_MYSQL_ROOT_PASSWORD / AF_MYSQL_USER / AF_MYSQL_PASSWORD /
# AF_AUDIT_MYSQL_USER / AF_AUDIT_MYSQL_PASSWORD / AF_JWT_SECRET / AF_INTERNAL_TOKEN /
# AF_ENGINE_INTERNAL_TOKEN / AF_CRED_MASTER_KEY / AF_PG_PASSWORD / AF_REDIS_URL /
# AF_CORS_ALLOWED_ORIGINS 等必填项，见 prod.env.example 与 prod 编排注释。

# 先让 compose 解析并检查必填变量与 override 是否生效（不启动容器）
docker compose --env-file ops/env/prod.env \
  -f ops/docker-compose.infra.yml \
  -f ops/docker-compose.app.yml \
  -f ops/docker-compose.prod.yml \
  -f ops/rollback/prev-version.override.yml config --quiet

# 应用回退版本（基础设施保持运行；一次性 flyway/grants/mq-init 若已成功退出不会重跑）
docker compose --env-file ops/env/prod.env \
  -f ops/docker-compose.infra.yml \
  -f ops/docker-compose.app.yml \
  -f ops/docker-compose.prod.yml \
  -f ops/rollback/prev-version.override.yml up -d
```

> 不要直接把一个 `AF_IMAGE_TAG=0.6.2@sha256:<digest>` 套给全部服务：六个服务的 digest
> 各不相同；`AF_IMAGE_TAG=0.6.2@sha256:...` 只对单服务有意义，多服务请用上面的 per-service
> override。开发编排（不带 prod.yml）也可叠加同一 override 做本机回退验证。

启动 / 停止顺序与 compose 的 `depends_on` 一致：

- **启动**：基础设施（`mysql` / `postgres` / `redis` / `rocketmq-namesrv` /
  `rocketmq-broker` + 一次性 `flyway` → `grants`、`mq-init`）→
  `engine-api` / `workflow-service` / `connector-service` / `audit-service` →
  `agent-gateway`（依赖四个服务 healthy）→ `frontend`（依赖 gateway healthy）。
- **停止**：反向（`frontend` → `agent-gateway` → 四个业务服务 → 中间件）。

切换期间 readiness 未通过不接流量。宿主机 dev 模式与全容器模式的探活方式不同：

```bash
# 宿主机 dev 模式（服务直接监听 127.0.0.1）：
curl -fsS http://127.0.0.1:8080/health                          # gateway（Java）
curl -fsS http://127.0.0.1:8084/health                          # workflow-service
curl -fsS http://127.0.0.1:8085/health                          # connector-service
curl -fsS http://127.0.0.1:8086/health                          # audit-service
curl -fsS http://127.0.0.1:8000/internal/health/ready           # engine-api（真探 PG + Redis）

# 全容器模式（只有 gateway 8080 与 frontend 8081 映射宿主机）：
curl -fsS http://127.0.0.1:8080/health
curl -fsS -o /dev/null -w '%{http_code}\n' http://127.0.0.1:8081/
for c in agentflow-gateway agentflow-frontend agentflow-workflow agentflow-connector agentflow-audit agentflow-engine; do
  printf '%-22s %s\n' "$c" "$(docker inspect --format '{{.State.Health.Status}}' "$c")"
done
# 需要看内部服务具体响应时在容器内探测（端口为 compose 服务端口）：
docker compose -f ops/docker-compose.infra.yml -f ops/docker-compose.app.yml \
  -f ops/docker-compose.prod.yml -f ops/rollback/prev-version.override.yml \
  exec -T engine-api curl -fsS http://127.0.0.1:8000/internal/health/ready
```

## 4. 数据库 / 迁移兼容

- 迁移只向前。需要撤销结构时写新的补偿迁移，不修改已应用的脚本。
- 历史版本间曾修改过已发布迁移，存量库升级/回退前必须核对 Flyway checksum 与
  `flyway_schema_history`，完整流程见
  [升级与迁移校验](../docs/03-operations/upgrade.md)。
  回退前用相同版本的 Flyway 跑 `validate`；若报「已应用但本地缺失的迁移」，
  说明库结构比目标版本新，逐项判断旧代码能否读新结构。
  **禁止 `flyway clean`、禁止手工删改 `flyway_schema_history` 行**（`flyway repair` 只在按
  upgrade.md 确认 schema 一致并做好备份后使用）。
- 新增 `NOT NULL` 且无默认值的列会让旧代码 INSERT 失败，此时必须补默认值或保留双写，
  不能只回退应用。
- 事件流 PG 是执行真相唯一权威：终态不可逆，回退应用不得重放历史事件改写终态。
- `db/mysql/migration` 的幂等重放由 `config-guard.yml` 的 `migration-guard`（空库 + 已迁移库
  重放、跨表一致性）覆盖，不在回退时手工改表。

## 5. 配置与密钥回退

- `AF_INTERNAL_TOKEN` / `AF_ENGINE_INTERNAL_TOKEN` 必须两端同时改且互不相同；
  只改一端会让引擎回调或网关代理全部 401。生产缺 token 会 fail-fast 拒绝启动。
- `AF_JWT_SECRET` 轮换 / 回退会让全部在途 access token 失效（上限 15 分钟），
  refresh 按家族吊销；操作前确认用户可接受一次全量重新登录。
- Redis 中的租约、预算账期、幂等键：清库会导致额度归零与执行被误判崩溃，
  仅在确认消费端幂等完好时允许，并记录清理时间点。
- 不要把配置带回 `dev-internal-token` 等不安全默认值；生产 `ProductionGuard` 会拒绝。

## 6. 回退后验证清单

- [ ] 每个服务容器使用的镜像 RepoDigest == `digests.txt` 记录值（容器模式：
      `docker inspect --format '{{.Config.Image}}' agentflow-gateway ...`）
- [ ] `/health`（四个 Java 服务；容器模式看容器 Health 状态 + 宿主机 8080）与
      `/internal/health/ready`（引擎，容器内/canary 直连 8000）均 200
- [ ] 前端 `http://127.0.0.1:8081/` 可访问（容器模式）或 `:5174`（dev 模式）
- [ ] 登录 / 触发一次执行 / 审批续跑 / SSE 事件流 / 跨租户 404
- [ ] `pytest -q e2e` 在回退版本上通过（见 `.github/workflows/e2e.yml`）
- [ ] `python scripts/dump-openapi-java.py --check` 无漂移
- [ ] Flyway `validate` 通过，无孤儿迁移；确认见 `docs/03-operations/upgrade.md`
- [ ] MQ 无堆积、DLQ 无新增，审计事件只追加
- [ ] 指标回到基线：HTTP 5xx/延迟、投影延迟、引擎失败率（规则见
      `ops/monitoring/prometheus/rules/agentflow.rules.yml`）

## 7. 复盘必填项

记录触发条件、实际止血手段、回退到的 tag 与 `digests.txt` 全文、数据是否发生不可逆变化、
补偿脚本编号，以及下一次发布必须满足的前向兼容约束。
