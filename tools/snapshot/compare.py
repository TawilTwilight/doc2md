#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""核对 Markdown 文件、图片引用和状态，可同时核对报告及输入文件。"""

import argparse
import hashlib
from pathlib import Path
import sys


REPORT_FIELDS = ("dropped", "warnings", "stats", "inferred_headings")
REQUIRED_FIELDS = {
    "seq", "status", "markdown_bytes", "markdown_sha256", "images",
    "error_code", "source_bytes", "source_sha256", "path",
}


def fingerprint(file: Path):
    digest = hashlib.sha256()
    size = 0
    with file.open("rb") as stream:
        for block in iter(lambda: stream.read(64 * 1024), b""):
            size += len(block)
            digest.update(block)
    return str(size), digest.hexdigest()


def load(directory: Path, verify_sources: bool = False):
    manifest = directory / "manifest.tsv"
    with manifest.open(encoding="utf-8") as stream:
        columns = stream.readline().rstrip("\r\n").split("\t")
        missing = REQUIRED_FIELDS.difference(columns)
        if missing:
            raise ValueError(f"{manifest} 缺少列 {', '.join(sorted(missing))}")
        rows = {}
        markdown_files = {}
        for file in directory.iterdir():
            if not file.is_file() or not file.name.lower().endswith(".docx.md"):
                continue
            sequence = file.name.split("_", 1)[0]
            if sequence in markdown_files:
                raise ValueError(f"{directory} 的 Markdown 序号重复 {sequence}")
            markdown_files[sequence] = file
        seen = set()
        for line in stream:
            if not line.strip():
                continue
            values = line.rstrip("\r\n").split("\t")
            if len(values) != len(columns):
                raise ValueError(f"{manifest} 的列数与清单头不一致")
            row = dict(zip(columns, values))
            source = row["path"]
            seq = row["seq"]
            if source in rows or seq in seen:
                raise ValueError(f"{manifest} 的样本路径或序号重复 {seq}")
            seen.add(seq)
            rows[source] = row
            if row["status"] not in ("ok", "error"):
                raise ValueError(f"{manifest} 的样本状态无效 {seq}")
            if row["status"] == "ok":
                file = markdown_files.pop(seq, None)
                if file is None or fingerprint(file) != (row["markdown_bytes"], row["markdown_sha256"]):
                    raise ValueError(f"{directory} 的 Markdown 文件缺失或与清单哈希不符 {seq}")
            if verify_sources and fingerprint(Path(source)) != (row["source_bytes"], row["source_sha256"]):
                raise ValueError(f"{manifest} 的 DOCX 输入与清单哈希不符 {seq}")
        if not rows:
            raise ValueError(f"{manifest} 没有样本")
        if markdown_files:
            raise ValueError(f"{directory} 含有未登记的 Markdown 文件")
    return rows


def compare(old, new, reports: bool):
    shared = old.keys() & new.keys()
    checks = {
        "新增样本": new.keys() - old.keys(),
        "缺失样本": old.keys() - new.keys(),
    }
    fields = {
        "输入指纹变化": ("source_bytes", "source_sha256"),
        "Markdown 变化": ("markdown_bytes", "markdown_sha256"),
        "图片引用变化": ("images",),
        "转换状态变化": ("status", "error_code"),
    }
    if reports:
        fields["报告变化"] = REPORT_FIELDS
    for label, compare_fields in fields.items():
        checks[label] = {
            key for key in shared
            if any(old[key].get(field, "-") != new[key].get(field, "-") for field in compare_fields)
        }
    return checks


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("baseline", type=Path)
    parser.add_argument("current", type=Path)
    parser.add_argument("--reports", action="store_true", help="同时比较报告列")
    parser.add_argument("--verify-sources", action="store_true", help="读取原始 DOCX 验证输入哈希")
    args = parser.parse_args()
    try:
        old = load(args.baseline, args.verify_sources)
        new = load(args.current, args.verify_sources)
    except (OSError, ValueError) as error:
        print(f"快照无效：{error}", file=sys.stderr)
        return 2

    changes = compare(old, new, args.reports)
    print(f"基线 {len(old)} 份，当前 {len(new)} 份")
    for title, paths in changes.items():
        print(f"{title} {len(paths)}")
        for path in sorted(paths)[:20]:
            print(f"  {Path(path).name}")
        if len(paths) > 20:
            print(f"  …另有 {len(paths) - 20} 项")
    return 1 if any(changes.values()) else 0


if __name__ == "__main__":
    raise SystemExit(main())
