#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""收集真实 .docx 样本清单（只读，不复制、不改名、不移动任何文件）。

输出 TSV：绝对路径、字节数、sha256。同一内容只登记首次出现的路径。

用法：
    python tools/snapshot/collect_samples.py --out baseline/sources.tsv <根目录> [...]
"""
import argparse
import hashlib
import pathlib
import sys

# 搜索 DOCX 时跳过版本控制与依赖目录，清单记录每份样本的 SHA-256。
SKIP_PARTS = {".git", ".gradle", "node_modules", ".idea", "__pycache__"}


def iter_docx(root: pathlib.Path):
    for path in root.rglob("*.docx"):
        if any(part in SKIP_PARTS for part in path.parts):
            continue
        if path.name.startswith("~$"):  # Word 锁文件
            continue
        if path.is_file():
            yield path


def sha256(path: pathlib.Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for chunk in iter(lambda: handle.read(1 << 20), b""):
            digest.update(chunk)
    return digest.hexdigest()


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--out", required=True)
    parser.add_argument("roots", nargs="+")
    args = parser.parse_args()

    out = pathlib.Path(args.out)
    out.parent.mkdir(parents=True, exist_ok=True)

    seen = {}
    rows = []
    for raw in args.roots:
        root = pathlib.Path(raw)
        if not root.exists():
            print(f"[skip] 不存在：{root}", file=sys.stderr)
            continue
        for path in sorted(iter_docx(root)):
            try:
                digest = sha256(path)
            except OSError as error:
                print(f"[warn] 读取失败 {path}: {error}", file=sys.stderr)
                continue
            if digest in seen:
                continue
            seen[digest] = path
            rows.append((str(path.resolve()), path.stat().st_size, digest))

    with out.open("w", encoding="utf-8", newline="\n") as handle:
        handle.write("path\tsize\tsha256\n")
        for row in rows:
            handle.write("\t".join(str(value) for value in row) + "\n")
    print(f"登记 {len(rows)} 个去重样本 → {out}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
