#!/usr/bin/env python3
"""计算并核对 Flyway 迁移文件 checksum（与 Flyway 10/11 CRC32 算法一致）。

算法来源：flyway-core `org.flywaydb.core.internal.resolver.ChecksumCalculator`
- 以 UTF-8 按行读取文件（BufferedReader.readLine 语义：去掉行尾 \\n / \\r\\n / \\r）；
- 首行若带 UTF-8 BOM 先剥离；
- 对每一行（不含换行符）的 UTF-8 字节更新 CRC32；
- 结果按 32 位有符号整数存入 flyway_schema_history.checksum。

用法：
  # 1) 打印仓库内全部迁移文件的计算 checksum
  python scripts/flyway_checksum.py

  # 2) 从库里导出 history 后比对（只比对 success=1 的行；口令用 MYSQL_PWD 注入）：
  #    read -r -s -p 'MySQL password: ' MYSQL_PWD; echo; export MYSQL_PWD
  #    mysql -N -B -h 127.0.0.1 -P 3307 -u root agentflow \\
  #      -e "SELECT version, script, checksum FROM flyway_schema_history WHERE success = 1 ORDER BY installed_rank" \\
  #      > /tmp/flyway_history.tsv
  python scripts/flyway_checksum.py --history /tmp/flyway_history.tsv

  # 3) 自定义迁移目录
  python scripts/flyway_checksum.py --dir db/mysql/migration

退出码：一致 0；存在 mismatch / 缺失 / 多余 1；参数或读取错误 2。
"""
from __future__ import annotations

import argparse
import re
import sys
import zlib
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
DEFAULT_DIR = ROOT / "db" / "mysql" / "migration"
FILENAME_RE = re.compile(r"^V(\d+(?:[._]\d+)*)__(.+)\.sql$")
LINE_SPLIT_RE = re.compile(r"\r\n|\r|\n")


def flyway_checksum(raw: bytes) -> int:
    """复刻 Flyway ChecksumCalculator：逐行 CRC32（不含行结束符，首行去 BOM）。"""
    text = raw.decode("utf-8")
    if text.startswith("\ufeff"):
        text = text[1:]
    lines = LINE_SPLIT_RE.split(text)
    if lines and lines[-1] == "" and (text.endswith("\n") or text.endswith("\r")):
        lines.pop()
    crc = 0
    for line in lines:
        crc = zlib.crc32(line.encode("utf-8"), crc)
    crc &= 0xFFFFFFFF
    return crc - 0x100000000 if crc >= 0x80000000 else crc


def normalized_version(version: str) -> tuple[int, ...]:
    """把 '001' / '1' / '1.2' 归一为整数元组，避免前导零差异影响比对。"""
    parts = re.split(r"[._]", version.strip())
    return tuple(int(p) for p in parts if p != "")


def scan_migrations(directory: Path) -> dict[tuple[int, ...], dict[str, object]]:
    result: dict[tuple[int, ...], dict[str, object]] = {}
    if not directory.is_dir():
        raise SystemExit(f"迁移目录不存在: {directory}")
    for path in sorted(directory.glob("*.sql")):
        m = FILENAME_RE.match(path.name)
        if not m:
            continue
        ver = normalized_version(m.group(1))
        result[ver] = {
            "version": m.group(1),
            "file": path,
            "checksum": flyway_checksum(path.read_bytes()),
        }
    return result


def parse_history(path: Path) -> dict[tuple[int, ...], dict[str, object]]:
    rows: dict[tuple[int, ...], dict[str, object]] = {}
    for lineno, raw_line in enumerate(path.read_text(encoding="utf-8").splitlines(), 1):
        line = raw_line.strip()
        if not line or line.startswith("#"):
            continue
        if line.lower().startswith("version\t") or line.lower().startswith("version "):
            continue
        parts = line.split("\t") if "\t" in line else line.split()
        if len(parts) < 2:
            print(f"忽略无法解析的第 {lineno} 行: {raw_line!r}", file=sys.stderr)
            continue
        version = parts[0].strip()
        try:
            checksum = int(parts[-1].strip())
        except ValueError:
            continue
        try:
            ver = normalized_version(version)
        except ValueError:
            continue
        rows[ver] = {"version": version, "checksum": checksum, "raw": raw_line}
    return rows


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="计算/核对 Flyway 迁移 checksum")
    parser.add_argument("--dir", default=str(DEFAULT_DIR), help="迁移目录（默认 db/mysql/migration）")
    parser.add_argument("--history", help="flyway_schema_history 导出文件（每行：version [script] checksum）")
    args = parser.parse_args(argv)

    migrations = scan_migrations(Path(args.dir))
    if not migrations:
        print(f"迁移目录中没有 V*.sql: {args.dir}", file=sys.stderr)
        return 2

    if not args.history:
        for ver in sorted(migrations):
            item = migrations[ver]
            print(f"{item['file'].name}\tversion={item['version']}\tchecksum={item['checksum']}")
        return 0

    history_path = Path(args.history)
    if not history_path.is_file():
        print(f"history 文件不存在: {history_path}", file=sys.stderr)
        return 2
    history = parse_history(history_path)

    mismatches: list[str] = []
    missing_in_db: list[str] = []
    missing_in_repo: list[str] = []

    for ver in sorted(migrations):
        item = migrations[ver]
        if ver not in history:
            missing_in_db.append(f"{item['file'].name}（version={item['version']}）")
            continue
        db_checksum = history[ver]["checksum"]
        if db_checksum != item["checksum"]:
            mismatches.append(
                f"{item['file'].name}: 仓库={item['checksum']} 库内={db_checksum}"
            )
    for ver in sorted(history):
        if ver not in migrations:
            missing_in_repo.append(f"version={history[ver]['version']}（库内存在、仓库缺失）")

    if mismatches:
        print("checksum 不一致（已应用的迁移文件与库内记录不同）:", file=sys.stderr)
        for item in mismatches:
            print(f" - {item}", file=sys.stderr)
    if missing_in_db:
        print("仓库存在但 flyway_schema_history 中无成功记录（未迁移/失败）:", file=sys.stderr)
        for item in missing_in_db:
            print(f" - {item}", file=sys.stderr)
    if missing_in_repo:
        print("库内存在但仓库缺失的版本（可能是更早/其他分支的迁移）:", file=sys.stderr)
        for item in missing_in_repo:
            print(f" - {item}", file=sys.stderr)

    if mismatches or missing_in_db or missing_in_repo:
        return 1
    print(f"checksum 全部一致：{len(migrations)} 个迁移文件与 flyway_schema_history 匹配。")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
