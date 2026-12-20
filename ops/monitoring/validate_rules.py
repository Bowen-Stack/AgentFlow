#!/usr/bin/env python3
"""本地校验 AgentFlow 监控配置（不依赖 Prometheus / promtool）。

检查项：
1. ops/monitoring 下所有 *.yml 可被 PyYAML 解析；
2. Prometheus 规则文件必须是标准顶层 `groups:` 结构（不再有自定义顶层 slo:/prometheus:）；
3. 每条 rule 必须有非空 expr，alert 有 alert 名、record 有 record 名；
4. 表达式只引用代码里真实存在的指标（禁止旧样例里编造的 agentflow_* 指标名）；
5. prometheus.yml 类配置含 scrape_configs 与 rule_files；alertmanager.yml 含 receivers。

需要 PyYAML（ci: python -m pip install pyyaml）。没有 PyYAML 时以退出码 2 提示安装。
真实环境建议再跑一次 `promtool check rules ops/monitoring/prometheus/rules/agentflow.rules.yml`。
"""
from __future__ import annotations

import re
import sys
from pathlib import Path

try:
    import yaml
except ModuleNotFoundError:  # pragma: no cover - 环境缺依赖时给出明确提示
    print("需要 PyYAML：python -m pip install pyyaml", file=sys.stderr)
    raise SystemExit(2)

ROOT = Path(__file__).resolve().parents[2]
MONITORING = ROOT / "ops" / "monitoring"

# 代码中真实存在的指标（见 EventProjector / engine-api observability/metrics.py /
# Spring Boot Actuator / prometheus_client 默认收集器 / Prometheus 自身 up）。
KNOWN_METRICS = (
    "af_projector_projected_events_total",
    "af_projector_poll_errors_total",
    "af_projector_leader_skips_total",
    "af_projector_lag_seconds",
    "af_projector_backlog_suspected",
    "af_projector_last_success_timestamp_seconds",
    "af_projector_dead_lettered_events_total",
    "af_execution_total",
    "af_node_failed_total",
    "af_replay_total",
    "af_lease_contention_total",
    "af_budget_stop_total",
    "http_server_requests_seconds_count",
    "http_server_requests_seconds_bucket",
    "http_server_requests_seconds_sum",
    "jvm_memory_used_bytes",
    "jvm_memory_max_bytes",
    "process_start_time_seconds",
    "process_uptime_seconds",
    "up",
)
METRIC_RE = {name: re.compile(rf"(?<![A-Za-z0-9_]){re.escape(name)}(?![A-Za-z0-9_])") for name in KNOWN_METRICS}
FICTIONAL_AGENTFLOW_RE = re.compile(r"(?<![A-Za-z0-9_:])agentflow_[A-Za-z0-9_]+")


def check_rule_file(path: Path, recording_names: set[str] | None = None) -> list[str]:
    errors: list[str] = []
    recording_names = recording_names or set()
    try:
        doc = yaml.safe_load(path.read_text(encoding="utf-8"))
    except yaml.YAMLError as exc:
        return [f"{path}: YAML 解析失败: {exc}"]

    def rel() -> str:
        try:
            return path.relative_to(ROOT).as_posix()
        except ValueError:
            return str(path)

    if not isinstance(doc, dict):
        return [f"{rel()}: 顶层必须是 mapping"]
    extra_keys = set(doc) - {"groups"}
    if extra_keys:
        errors.append(f"{rel()}: 顶层出现非 Prometheus 规则键: {sorted(extra_keys)}（只允许 groups）")
    groups = doc.get("groups")
    if not isinstance(groups, list) or not groups:
        errors.append(f"{rel()}: 缺少非空 groups 列表")
        return errors

    for gi, group in enumerate(groups):
        if not isinstance(group, dict):
            errors.append(f"{rel()}: groups[{gi}] 不是 mapping")
            continue
        gname = group.get("name")
        rules = group.get("rules")
        if not gname:
            errors.append(f"{rel()}: groups[{gi}] 缺少 name")
        if not isinstance(rules, list) or not rules:
            errors.append(f"{rel()}: group {gname!r} 缺少非空 rules")
            continue
        for ri, rule in enumerate(rules):
            where = f"{rel()} group={gname!r} rules[{ri}]"
            if not isinstance(rule, dict):
                errors.append(f"{where}: 不是 mapping")
                continue
            if "alert" not in rule and "record" not in rule:
                errors.append(f"{where}: 必须包含 alert 或 record")
            expr = rule.get("expr")
            if not isinstance(expr, str) or not expr.strip():
                errors.append(f"{where}: 缺少非空 expr")
                continue
            uses_known_metric = any(rx.search(expr) for rx in METRIC_RE.values())
            uses_recording = any(
                re.search(rf"(?<![A-Za-z0-9_:]){re.escape(name)}(?![A-Za-z0-9_:])", expr)
                for name in recording_names
            )
            if not (uses_known_metric or uses_recording):
                errors.append(f"{where}: expr 未引用任何已知真实指标或本文件记录规则: {expr.strip()[:80]}")
            fictional = FICTIONAL_AGENTFLOW_RE.findall(expr)
            if fictional:
                errors.append(f"{where}: 引用了不存在的虚构指标 {sorted(set(fictional))}")
            if "alert" in rule and "annotations" in rule and not isinstance(rule["annotations"], dict):
                errors.append(f"{where}: annotations 必须是 mapping")
    return errors


def check_yaml(path: Path) -> list[str]:
    try:
        yaml.safe_load(path.read_text(encoding="utf-8"))
    except yaml.YAMLError as exc:
        return [f"{path.relative_to(ROOT).as_posix()}: YAML 解析失败: {exc}"]
    return []


def main() -> int:
    if not MONITORING.is_dir():
        print(f"找不到监控目录: {MONITORING}", file=sys.stderr)
        return 1
    errors: list[str] = []
    yaml_files = sorted(p for p in MONITORING.rglob("*.yml") if p.is_file())
    rule_files = sorted((MONITORING / "prometheus" / "rules").glob("*.yml"))
    if not rule_files:
        errors.append("ops/monitoring/prometheus/rules 下没有规则文件")

    for path in yaml_files:
        errors.extend(check_yaml(path))

    recording_names: set[str] = set()
    for path in rule_files:
        try:
            doc = yaml.safe_load(path.read_text(encoding="utf-8")) or {}
        except yaml.YAMLError:
            continue
        for group in (doc.get("groups") or []) if isinstance(doc, dict) else []:
            for rule in (group.get("rules") or []) if isinstance(group, dict) else []:
                if isinstance(rule, dict) and isinstance(rule.get("record"), str):
                    recording_names.add(rule["record"])
    for path in rule_files:
        errors.extend(check_rule_file(path, recording_names))

    for name in ("prometheus.yml", "prometheus.dev-host.yml"):
        cfg_path = MONITORING / "prometheus" / name
        if not cfg_path.is_file():
            errors.append(f"缺少 {cfg_path.relative_to(ROOT).as_posix()}")
            continue
        cfg = yaml.safe_load(cfg_path.read_text(encoding="utf-8")) or {}
        if not isinstance(cfg, dict) or not cfg.get("scrape_configs"):
            errors.append(f"{cfg_path.relative_to(ROOT).as_posix()}: 缺少 scrape_configs")
        if not cfg.get("rule_files"):
            errors.append(f"{cfg_path.relative_to(ROOT).as_posix()}: 缺少 rule_files")

    am_path = MONITORING / "alertmanager" / "alertmanager.yml"
    if not am_path.is_file():
        errors.append("缺少 ops/monitoring/alertmanager/alertmanager.yml")
    else:
        am = yaml.safe_load(am_path.read_text(encoding="utf-8")) or {}
        if not isinstance(am, dict) or not am.get("receivers"):
            errors.append("alertmanager.yml: 缺少 receivers")

    if errors:
        print("监控配置校验失败：", file=sys.stderr)
        for item in errors:
            print(f" - {item}", file=sys.stderr)
        return 1
    print(f"监控配置校验通过：{len(yaml_files)} 个 YAML 文件，{len(rule_files)} 个规则文件。")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
