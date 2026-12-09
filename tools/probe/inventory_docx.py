#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""对一批 .docx 做结构特性清点，为抽取决策提供实测依据。

统计项：
  - document.xml 的大小与编码（BOM / XML 声明）
  - pPrChange / rPrChange（修订格式历史）出现次数
  - CDATA 段出现次数
  - txbxContent（文本框）、表格、图片
  - ins / del（修订）
  - footnoteReference / endnotes 部件
  - oMath（公式）
  - w:tab（制表位定义 vs 内容制表符）

只读，不修改任何输入文件。
"""
import sys
import re
import zipfile
import pathlib


KEYS = [
    ("pPrChange", rb"<w:pPrChange"),
    ("rPrChange", rb"<w:rPrChange"),
    ("tblPrChange", rb"<w:tblPrChange"),
    ("trPrChange", rb"<w:trPrChange"),
    ("tcPrChange", rb"<w:tcPrChange"),
    ("CDATA", rb"<!\[CDATA\["),
    ("txbxContent", rb"<w:txbxContent"),
    ("tbl", rb"<w:tbl>"),
    ("drawing", rb"<w:drawing"),
    ("ins", rb"<w:ins "),
    ("del", rb"<w:del "),
    ("vanish", rb"<w:vanish"),
    ("footnoteRef", rb"<w:footnoteReference"),
    ("endnoteRef", rb"<w:endnoteReference"),
    ("commentRef", rb"<w:commentReference"),
    ("oMath", rb"<m:oMath"),
    ("pBdr", rb"<w:pBdr"),
    ("hyperlink", rb"<w:hyperlink"),
    ("sectPr", rb"<w:sectPr"),
    ("fldSimple", rb"<w:fldSimple"),
    ("instrText", rb"<w:instrText"),
]


def xml_encoding(head: bytes) -> str:
    if head.startswith(b"\xef\xbb\xbf"):
        return "UTF-8-BOM"
    if head.startswith(b"\xff\xfe"):
        return "UTF-16LE-BOM"
    if head.startswith(b"\xfe\xff"):
        return "UTF-16BE-BOM"
    m = re.match(rb'\s*<\?xml[^>]*encoding="([^"]+)"', head)
    if m:
        return m.group(1).decode("ascii", "replace")
    return "(none)"


def scan(path: pathlib.Path) -> dict:
    row = {"file": path.name, "ok": False}
    try:
        with zipfile.ZipFile(path) as z:
            names = z.namelist()
            row["parts"] = len(names)
            row["endnotes"] = any(n.endswith("endnotes.xml") for n in names)
            row["footnotes"] = any(n.endswith("footnotes.xml") for n in names)
            row["has_numbering"] = any(n.endswith("numbering.xml") for n in names)

            main = None
            for n in names:
                if n == "word/document.xml":
                    main = n
                    break
            if main is None:
                row["error"] = "no document.xml"
                return row

            data = z.read(main)
            row["size_kb"] = round(len(data) / 1024, 1)
            row["enc"] = xml_encoding(data[:200])
            for name, pat in KEYS:
                row[name] = len(re.findall(pat, data))
            row["ok"] = True
    except Exception as e:  # 损坏的样本也要计入，不中断整批
        row["error"] = f"{type(e).__name__}: {e}"
    return row


def main() -> None:
    roots = [pathlib.Path(p) for p in sys.argv[1:]]
    files = []
    for r in roots:
        if r.is_file():
            files.append(r)
        else:
            files.extend(sorted(r.rglob("*.docx")))

    # 去重（同一文件可能被多个根命中）
    seen, uniq = set(), []
    for f in files:
        k = str(f.resolve()).lower()
        if k not in seen:
            seen.add(k)
            uniq.append(f)

    print(f"样本数 = {len(uniq)}\n")
    rows = [scan(f) for f in uniq]
    ok = [r for r in rows if r["ok"]]
    bad = [r for r in rows if not r["ok"]]

    # --- 非零命中明细 ---
    print("=== 有 pPrChange / rPrChange 的样本 ===")
    hits = [r for r in ok if r["pPrChange"] or r["rPrChange"]]
    for r in hits:
        print(f"  {r['file'][:52]:<52} pPrChange={r['pPrChange']:>3} rPrChange={r['rPrChange']:>3} "
              f"size={r['size_kb']}KB")
    print(f"  合计 {len(hits)}/{len(ok)} 个样本含有格式修订\n")

    print("=== 有 CDATA 的样本 ===")
    cd = [r for r in ok if r["CDATA"]]
    for r in cd:
        print(f"  {r['file'][:52]:<52} CDATA={r['CDATA']}")
    print(f"  合计 {len(cd)}/{len(ok)}\n")

    print("=== 编码分布 ===")
    enc = {}
    for r in ok:
        enc[r["enc"]] = enc.get(r["enc"], 0) + 1
    for k, v in sorted(enc.items(), key=lambda kv: -kv[1]):
        print(f"  {k:<14} {v}")
    print()

    print("=== 各特性命中样本数（非零即计）===")
    for name, _ in KEYS:
        n = sum(1 for r in ok if r.get(name, 0) > 0)
        total = sum(r.get(name, 0) for r in ok)
        print(f"  {name:<14} 样本 {n:>3} 个   总出现 {total:>6} 次")
    print(f"  endnotes 部件  {sum(1 for r in ok if r['endnotes'])} 个")
    print(f"  footnotes 部件 {sum(1 for r in ok if r['footnotes'])} 个")
    print(f"  numbering 部件 {sum(1 for r in ok if r['has_numbering'])} 个")
    print()

    if bad:
        print("=== 无法读取的样本 ===")
        for r in bad:
            print(f"  {r['file'][:52]:<52} {r.get('error')}")


if __name__ == "__main__":
    main()
