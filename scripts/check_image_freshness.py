#!/usr/bin/env python3
"""镜像-源码新鲜度预检：防止用过期本地镜像跑新源码导致迁移 checksum 冲突。

问题：两个服务把迁移文件内嵌进镜像——
  - workflow-service 的 jar 内嵌 db/mysql/migration（pom.xml resources），
    启动时内嵌 Flyway 与 infra flyway 容器校验和冲突、服务 exit 1。
  - engine-api 的镜像把 db/postgres/migration COPY 到 /db/postgres/migration，
    启动期 run_migrations 比对 schema_migrations 表与镜像内迁移文件的 sha256，
    不一致即拒绝启动（RuntimeError: ... was modified after being applied）。

若本地镜像构建在迁移文件改动之前，镜像内副本与源码/已应用记录不一致，服务启动即失败。
本脚本对比各镜像创建时间与对应迁移目录最新文件 mtime：
- 镜像比迁移文件旧 → 警告并建议 `docker compose build`（默认仅警告，不阻断）。
- 镜像不存在或 docker 不可用 → 跳过（compose 会按需构建）。

本地：python scripts/check_image_freshness.py
CI：不调用（CI 总是从源码构建）。
"""
from __future__ import annotations

import os
import subprocess
import sys
from datetime import datetime
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent

# 与 ops/docker-compose.app.yml 的 ${AF_IMAGE_TAG:-...} 保持一致，避免脚本与 compose
# 各自写死版本号导致漏检（历史教训：脚本曾写死 0.6.0，而 compose 已发到 0.6.2）。
IMAGE_TAG = os.environ.get("AF_IMAGE_TAG", "0.6.3")

# 每个检查目标：(镜像全名, 迁移目录, 展示名)。镜像名统一小写，与 compose 及
# GHCR 仓库名一致（GHCR 不接受大写 org，docker image inspect 大小写敏感）。
TARGETS: list[tuple[str, Path, str]] = [
    (
        os.environ.get(
            "AF_WORKFLOW_IMAGE",
            f"ghcr.io/bowen-stack/agentflow-workflow-service:{IMAGE_TAG}",
        ),
        ROOT / "db" / "mysql" / "migration",
        "workflow-service (MySQL/Flyway)",
    ),
    (
        os.environ.get(
            "AF_ENGINE_IMAGE",
            f"ghcr.io/bowen-stack/agentflow-engine-api:{IMAGE_TAG}",
        ),
        ROOT / "db" / "postgres" / "migration",
        "engine-api (PostgreSQL)",
    ),
]


def _run(argv: list[str]) -> str:
    return subprocess.run(argv, capture_output=True, text=True, check=False).stdout.strip()


def image_created_epoch(image: str) -> float | None:
    out = _run(["docker", "image", "inspect", image, "--format", "{{.Created}}"])
    if not out:
        return None
    # Created 形如 2026-11-24T13:33:25.891381632Z
    try:
        return datetime.fromisoformat(out.replace("Z", "+00:00")).timestamp()
    except ValueError:
        return None


def newest_migration_mtime(migration_dir: Path) -> float:
    if not migration_dir.is_dir():
        return 0.0
    return max((f.stat().st_mtime for f in migration_dir.glob("*.sql")), default=0.0)


def main() -> int:
    stale: list[str] = []
    for image, migration_dir, label in TARGETS:
        created = image_created_epoch(image)
        if created is None:
            print(
                f"check_image_freshness: 镜像 {image} 不存在或 docker 不可用，compose 将按需构建（跳过）"
            )
            continue
        newest = newest_migration_mtime(migration_dir)
        if newest > created:
            img_time = datetime.fromtimestamp(created).strftime("%Y-%m-%d %H:%M")
            rel_dir = migration_dir.relative_to(ROOT)
            stale.append(f"  - {label}：镜像构建于 {img_time}，但 {rel_dir} 有更新的迁移文件")
    if stale:
        print(
            "check_image_freshness: 警告 — 以下镜像早于最新迁移文件，用旧镜像跑新源码会触发迁移校验冲突：",
            file=sys.stderr,
        )
        print("\n".join(stale), file=sys.stderr)
        print(
            "  请先执行：docker compose -f ops/docker-compose.infra.yml -f ops/docker-compose.app.yml build\n"
            "  （或 AF_IMAGE_TAG 指向已与源码同步的发布 tag）",
            file=sys.stderr,
        )
        return 2  # 非零但仅作警告；start-dev 可据此提示
    print("check_image_freshness: 通过（所有镜像均不早于最新迁移文件）")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
