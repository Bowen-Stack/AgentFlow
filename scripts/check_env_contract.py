#!/usr/bin/env python3
"""配置对账：Java application*.yml 与 Python 运行时变量必须 ⊆ env.example。

只用标准库，任何 Python 3.11+ 都能直接运行（不需要 pyyaml/pydantic）。

用法：
    python scripts/check_env_contract.py
    python scripts/check_env_contract.py --root . --env ops/env/local.env.example

退出码：
    0 = 所有「项目环境变量」都被 env.example 覆盖；
    1 = 有变量缺失、出现未登记的非项目占位符、或输入文件缺失。

设计要点（避免用 `|| true` 之类把失败吞掉）：
    - 嵌套占位符 ${A:${B:...}} 会用「匹配每个 ${ 后的标识符」的方式同时提取 A、B；
    - 只有带 PROJECT_PREFIXES 前缀的 ${VAR} 才算「部署需注入的环境变量」，必须覆盖；
    - 其余 ${...}（如 Spring Boot 注入的 ${PID:- }）不是环境变量，放在
      FRAMEWORK_PLACEHOLDERS 显式允许清单中并打印出来；未登记的会直接报错，
      逼迫维护者判定它是框架占位符还是漏配的环境变量，而不是静默跳过。
"""

from __future__ import annotations

import argparse
import ast
import json
import re
import sys
from pathlib import Path

# 项目配置环境变量前缀：带这些前缀的 ${VAR} 必须由 env.example 覆盖。
PROJECT_PREFIXES = ("AF_", "DOCQA_")

# 非部署环境变量的占位符（Spring Boot / OS 注入），显式允许并打印。
FRAMEWORK_PLACEHOLDERS = frozenset(
    {
        "PID",  # Spring Boot 进程 ID，如 ${PID:- }
        "HOSTNAME",
        "HOME",
        "TMPDIR",
        "RANDOM",
    }
)

# 匹配每个 "${" 之后的标识符；嵌套默认值里的 ${B} 也会被单独捕获。
# 允许 '.' 以覆盖可能的 ${spring.xxx} 自引用（会被归为非项目占位符处理）。
PLACEHOLDER_RE = re.compile(r"\$\{([A-Za-z_][A-Za-z0-9_.]*)")

# env.example 的键：行首可有空白、可带 # 注释掉的示例键、可有 export 前缀。
# 只认全大写环境变量名，避免把注释里的普通单词误判为键。
ENV_KEY_RE = re.compile(r"^\s*(?:#\s*)?(?:export\s+)?([A-Z][A-Z0-9_]*)\s*=")

# rglob 时跳过的目录，避免扫到构建产物 / 依赖目录。
SKIP_PARTS = frozenset(
    {
        "target",
        "build",
        "node_modules",
        ".venv",
        ".git",
        ".idea",
        ".pytest_cache",
        ".ruff_cache",
    }
)


def parse_env_keys(path: Path) -> dict[str, int]:
    """返回 {键: 首次出现的行号}；被 # 注释掉的示例键也算「已在模板中登记」。"""
    keys: dict[str, int] = {}
    with path.open(encoding="utf-8", errors="replace") as fh:
        for lineno, line in enumerate(fh, 1):
            m = ENV_KEY_RE.match(line)
            if m:
                keys.setdefault(m.group(1), lineno)
    return keys


def find_yml_files(root: Path) -> list[Path]:
    return sorted(
        p for p in root.rglob("application*.yml") if not (set(p.parts) & SKIP_PARTS)
    )


def collect_placeholders(yml_files: list[Path]) -> dict[str, set[str]]:
    found: dict[str, set[str]] = {}
    for p in yml_files:
        text = p.read_text(encoding="utf-8", errors="replace")
        for name in PLACEHOLDER_RE.findall(text):
            found.setdefault(name, set()).add(str(p))
    return found


def _add(found: dict[str, set[str]], name: str, path: Path) -> None:
    if name.startswith(PROJECT_PREFIXES):
        found.setdefault(name, set()).add(str(path))


def collect_python_env(root: Path) -> dict[str, set[str]]:
    """Parse Settings fields/aliases and explicit os.getenv/os.environ reads with AST.

    This deliberately does not import application code, so the check is hermetic and also
    works before engine dependencies are installed. Test-only environment reads are outside
    engine-api/app and therefore are not promoted to deployment requirements.
    """
    found: dict[str, set[str]] = {}
    app_root = root / "engine-api" / "app"
    for path in sorted(app_root.rglob("*.py")):
        if set(path.parts) & SKIP_PARTS:
            continue
        tree = ast.parse(path.read_text(encoding="utf-8"), filename=str(path))
        for node in ast.walk(tree):
            if isinstance(node, ast.ClassDef) and node.name == "Settings":
                for stmt in node.body:
                    if not isinstance(stmt, ast.AnnAssign) or not isinstance(
                        stmt.target, ast.Name
                    ):
                        continue
                    aliases: list[str] = []
                    if isinstance(stmt.value, ast.Call):
                        for keyword in stmt.value.keywords:
                            if keyword.arg != "validation_alias" or not isinstance(
                                keyword.value, ast.Call
                            ):
                                continue
                            for arg in keyword.value.args:
                                if isinstance(arg, ast.Constant) and isinstance(
                                    arg.value, str
                                ):
                                    aliases.append(arg.value)
                    names = aliases or ["AF_" + stmt.target.id.upper()]
                    for name in names:
                        _add(found, name, path)
            if isinstance(node, ast.Call) and node.args:
                func = node.func
                is_getenv = isinstance(func, ast.Attribute) and func.attr == "getenv"
                is_environ_get = (
                    isinstance(func, ast.Attribute)
                    and func.attr == "get"
                    and isinstance(func.value, ast.Attribute)
                    and func.value.attr == "environ"
                )
                if (is_getenv or is_environ_get) and isinstance(
                    node.args[0], ast.Constant
                ):
                    value = node.args[0].value
                    if isinstance(value, str):
                        _add(found, value, path)
            if (
                isinstance(node, ast.Subscript)
                and isinstance(node.value, ast.Attribute)
                and node.value.attr == "environ"
                and isinstance(node.slice, ast.Constant)
            ):
                value = node.slice.value
                if isinstance(value, str):
                    _add(found, value, path)
    return found


def default_supported_node_types(root: Path) -> set[str]:
    """从 engine-api/app/config.py 的 Settings.supported_node_types 读取默认集合。"""
    config = root / "engine-api" / "app" / "config.py"
    if not config.is_file():
        return set()
    tree = ast.parse(config.read_text(encoding="utf-8"), filename=str(config))
    for node in ast.walk(tree):
        if not (isinstance(node, ast.ClassDef) and node.name == "Settings"):
            continue
        for stmt in node.body:
            if not (
                isinstance(stmt, ast.AnnAssign)
                and isinstance(stmt.target, ast.Name)
                and stmt.target.id == "supported_node_types"
            ):
                continue
            value = stmt.value
            if isinstance(value, ast.Call) and value.args:
                value = value.args[0]
            if isinstance(value, ast.Set):
                return {
                    elt.value
                    for elt in value.elts
                    if isinstance(elt, ast.Constant) and isinstance(elt.value, str)
                }
    return set()


def validate_supported_node_types(path: Path, root: Path) -> list[str]:
    """AF_SUPPORTED_NODE_TYPES 的示例值必须与 config.py 默认集合一致，防止照抄后被拒。"""
    default = default_supported_node_types(root)
    if not default:
        return []
    errors: list[str] = []
    for lineno, line in enumerate(
        path.read_text(encoding="utf-8", errors="replace").splitlines(), 1
    ):
        match = re.match(r"^\s*(?:export\s+)?AF_SUPPORTED_NODE_TYPES\s*=\s*(.*)$", line)
        if not match:
            continue
        raw = match.group(1).strip()
        try:
            parsed = json.loads(raw)
        except json.JSONDecodeError:
            errors.append(
                f"{path}:{lineno}: AF_SUPPORTED_NODE_TYPES 不是合法 JSON 数组: {raw}"
            )
            continue
        if not isinstance(parsed, list) or not all(
            isinstance(item, str) for item in parsed
        ):
            errors.append(
                f"{path}:{lineno}: AF_SUPPORTED_NODE_TYPES 必须是字符串数组: {raw}"
            )
            continue
        configured = set(parsed)
        missing = sorted(default - configured)
        extra = sorted(configured - default)
        if missing or extra:
            errors.append(
                f"{path}:{lineno}: AF_SUPPORTED_NODE_TYPES 与 engine-api/app/config.py "
                f"默认值不一致（缺少 {missing}，多出 {extra}）"
            )
    return errors


def validate_env_semantics(path: Path) -> list[str]:
    """Reject template values whose Spring semantics contradict the documentation."""
    errors: list[str] = []
    for lineno, line in enumerate(
        path.read_text(encoding="utf-8", errors="replace").splitlines(), 1
    ):
        match = re.match(r"^\s*(?:export\s+)?AF_MYSQL_USER\s*=\s*(.*)$", line)
        if match and not match.group(1).strip():
            errors.append(
                f"{path}:{lineno}: AF_MYSQL_USER 不得注入空值；"
                "Spring 的 ${{AF_MYSQL_USER:root}} 不会把已存在的空串回落为 root"
            )
    return errors


def main() -> int:
    parser = argparse.ArgumentParser(
        description="Java application.yml 与 Python Settings/getenv ⊆ env.example 键集合 对账"
    )
    parser.add_argument(
        "--root",
        default=str(Path(__file__).resolve().parent.parent),
        help="仓库根目录（默认：本脚本所在 scripts/ 的父目录）",
    )
    parser.add_argument(
        "--env",
        default="ops/env/local.env.example",
        help="env.example 相对 root 的路径",
    )
    args = parser.parse_args()

    root = Path(args.root).resolve()
    env_arg = Path(args.env)
    env_path = env_arg if env_arg.is_absolute() else (root / env_arg)

    print(f"[check_env_contract] root : {root}")
    print(f"[check_env_contract] env.example : {env_path}")

    if not env_path.is_file():
        print(f"::error:: env.example 不存在: {env_path}", file=sys.stderr)
        return 1
    yml_files = find_yml_files(root)
    if not yml_files:
        print(f"::error:: {root} 下未找到 application*.yml", file=sys.stderr)
        return 1
    print(f"[check_env_contract] yml files : {len(yml_files)}")

    env_keys = parse_env_keys(env_path)
    placeholders = collect_placeholders(yml_files)
    python_vars = collect_python_env(root)
    if not python_vars:
        print(
            f"::error:: {root}/engine-api/app 下未解析到 Python 项目环境变量",
            file=sys.stderr,
        )
        return 1
    print(f"[check_env_contract] Python runtime vars : {len(python_vars)}")

    project_vars = {
        n: set(f) for n, f in placeholders.items() if n.startswith(PROJECT_PREFIXES)
    }
    for name, files in python_vars.items():
        project_vars.setdefault(name, set()).update(files)
    framework = {
        n: f for n, f in placeholders.items() if not n.startswith(PROJECT_PREFIXES)
    }

    missing = sorted(n for n in project_vars if n not in env_keys)
    unknown_framework = sorted(set(framework) - FRAMEWORK_PLACEHOLDERS)
    extras = sorted(
        n for n in env_keys if n.startswith(PROJECT_PREFIXES) and n not in project_vars
    )

    # 逐项打印分类结果，便于人工复核「区分处理」是否成立
    print(f"[check_env_contract] 项目环境变量（必须被覆盖）: {len(project_vars)}")
    print(f"[check_env_contract] 框架/OS 占位符（显式排除）: {len(framework)}")
    for n in sorted(framework):
        status = "allowlisted" if n in FRAMEWORK_PLACEHOLDERS else "UNKNOWN"
        print(f" [{status}] {n}")
    print(
        f"[check_env_contract] env.example 中额外模板键（信息项，不判失败）: {len(extras)}"
    )

    semantic_errors = validate_env_semantics(env_path) + validate_supported_node_types(
        env_path, root
    )
    if semantic_errors:
        for error in semantic_errors:
            print(f"::error:: {error}", file=sys.stderr)
        return 1

    if unknown_framework:
        print(
            f"::error:: 出现未登记的「非项目占位符」{unknown_framework}；"
            f"请判定它属于框架占位符（加入 FRAMEWORK_PLACEHOLDERS）还是漏配的环境变量。",
            file=sys.stderr,
        )
        return 1

    if missing:
        print(
            f"::error:: {len(missing)} 个 Java/Python 运行时变量未出现在 env.example：",
            file=sys.stderr,
        )
        for n in missing:
            print(f" - {n} (来自 {sorted(project_vars[n])})", file=sys.stderr)
        return 1

    print(
        f"PASS: {len(project_vars)} 个 {PROJECT_PREFIXES} 变量全部被 env.example 覆盖；"
        f"{len(framework)} 个框架占位符已显式排除；{len(extras)} 个额外模板键。"
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
