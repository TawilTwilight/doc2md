#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""量化文本框（w:txbxContent）内的段落数量。

用途：估算「unsupportedDepth 内段落被 flush」造成的计数偏差幅度——
每个文本框内 w:p 在缺 unsupported 标记的实现上会多计 1 个段落、1 行输出。
"""
import sys
import re
import zipfile
import pathlib

TAG_OPEN = re.compile(rb"<w:txbxContent(?:\s[^>]*)?>")
TAG_CLOSE = re.compile(rb"</w:txbxContent>")
P_OPEN = re.compile(rb"<w:p(?:\s[^>]*)?>")


def blocks_with_span(data: bytes):
    """返回每个 txbxContent 的 (start, end) 内容区间，支持嵌套配对。"""
    spans = []
    stack = []
    pos = 0
    events = []

    for m in TAG_OPEN.finditer(data):
        events.append((m.start(), m.end(), True))
    for m in TAG_CLOSE.finditer(data):
        events.append((m.start(), m.end(), False))
    events.sort()

    for start, end, is_open in events:
        if is_open:
            stack.append(end)
        else:
            if stack:
                s = stack.pop()
                spans.append((s, start))
    return spans


def main() -> None:
    total_boxes = 0
    total_paras = 0
    detail = []

    for arg in sys.argv[1:]:
        for f in sorted(pathlib.Path(arg).rglob("*.docx")) if pathlib.Path(arg).is_dir() else [pathlib.Path(arg)]:
            try:
                with zipfile.ZipFile(f) as z:
                    if "word/document.xml" not in z.namelist():
                        continue
                    data = z.read("word/document.xml")
            except Exception:
                continue

            spans = blocks_with_span(data)
            if not spans:
                continue

            paras = sum(len(P_OPEN.findall(data[s:e])) for s, e in spans)
            total_boxes += len(spans)
            total_paras += paras
            detail.append((f.name, len(spans), paras))

    print("=== 含文本框的样本 ===")
    for name, boxes, paras in detail:
        print(f"  {name[:56]:<56} 文本框={boxes:>3}  其中段落={paras:>4}")
    print()
    print(f"文本框总数 = {total_boxes}")
    print(f"文本框内段落总数 = {total_paras}")
    print(f"→ 缺 unsupported 标记的实现，每个段落多计 1 段 / 1 行，累计偏差 = {total_paras}")


if __name__ == "__main__":
    main()
