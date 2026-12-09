"""测量真实 docx 样本的块级预算极值，用于校准 L2/L3 默认值。

统计（每个文档）：
- 单段落最大 UTF-16 字符数、UTF-8 字节数、最大 run 数
- 单表格最大行数、最大列数、最大单元格数
- 单单元格最大 UTF-8 字节数

用 expat 流式解析，不建树，避免大文档内存问题。
"""
import sys
import zipfile
import xml.parsers.expat
from pathlib import Path


class DocStats:
    def __init__(self):
        self.p_stack = []          # [chars, runs, utf8_bytes]
        self.max_p_chars = 0
        self.max_p_bytes = 0
        self.max_p_runs = 0
        self.tbl_stack = []        # [rows, cur_row_cells, max_cols, cells]
        self.max_rows = 0
        self.max_cols = 0
        self.max_cells = 0
        self.tc_stack = []         # [chars, utf8_bytes]
        self.max_tc_bytes = 0
        self.in_t = 0
        self.t_buf = []


def scan(path: Path) -> DocStats | None:
    st = DocStats()
    try:
        with zipfile.ZipFile(path) as z:
            target = None
            for n in z.namelist():
                if n == "word/document.xml":
                    target = n
                    break
            if target is None:
                for n in z.namelist():
                    if n.startswith("word/document") and n.endswith(".xml"):
                        target = n
                        break
            if target is None:
                return None
            data = z.read(target)
    except Exception:
        return None

    p = xml.parsers.expat.ParserCreate()

    def local(name):
        return name.rsplit(":", 1)[-1]

    def start(name, attrs):
        ln = local(name)
        if ln == "p":
            st.p_stack.append([0, 0, 0])
        elif ln == "r":
            if st.p_stack:
                st.p_stack[-1][1] += 1
        elif ln == "t":
            st.in_t += 1
            st.t_buf = []
        elif ln == "tbl":
            st.tbl_stack.append([0, 0, 0, 0])
        elif ln == "tr":
            if st.tbl_stack:
                f = st.tbl_stack[-1]
                f[1] = 0
                f[0] += 1
        elif ln == "tc":
            if st.tbl_stack:
                f = st.tbl_stack[-1]
                f[1] += 1
                f[3] += 1
                f[2] = max(f[2], f[1])
            st.tc_stack.append([0, 0])

    def end(name):
        ln = local(name)
        if ln == "t":
            st.in_t = max(0, st.in_t - 1)
            text = "".join(st.t_buf)
            nchars = len(text.encode("utf-16-le")) // 2
            nbytes = len(text.encode("utf-8", errors="replace"))
            if st.p_stack:
                st.p_stack[-1][0] += nchars
                st.p_stack[-1][2] += nbytes
            if st.tc_stack:
                st.tc_stack[-1][0] += nchars
                st.tc_stack[-1][1] += nbytes
        elif ln == "p":
            if st.p_stack:
                chars, runs, nbytes = st.p_stack.pop()
                st.max_p_chars = max(st.max_p_chars, chars)
                st.max_p_bytes = max(st.max_p_bytes, nbytes)
                st.max_p_runs = max(st.max_p_runs, runs)
        elif ln == "tc":
            if st.tc_stack:
                _, nbytes = st.tc_stack.pop()
                st.max_tc_bytes = max(st.max_tc_bytes, nbytes)
        elif ln == "tbl":
            if st.tbl_stack:
                rows, _, cols, cells = st.tbl_stack.pop()
                st.max_rows = max(st.max_rows, rows)
                st.max_cols = max(st.max_cols, cols)
                st.max_cells = max(st.max_cells, cells)

    p.StartElementHandler = start
    p.EndElementHandler = end
    p.CharacterDataHandler = lambda d: st.t_buf.append(d) if st.in_t else None
    try:
        p.Parse(data, True)
    except Exception:
        return None
    return st


def main(roots):
    files = []
    for r in roots:
        files.extend(Path(r).rglob("*.docx"))
    files = [f for f in files if not f.name.startswith("~$")]
    print(f"扫描 {len(files)} 个 docx\n")

    rows = []
    for f in files:
        st = scan(f)
        if st is not None:
            rows.append((f.name, st))
    print(f"成功解析 {len(rows)} 个\n")

    if not rows:
        return

    def top(key, n=5):
        return sorted(rows, key=key, reverse=True)[:n]

    print("=== 单段落 UTF-16 字符数 Top5 ===")
    for name, st in top(lambda r: r[1].max_p_chars):
        print(f"  {st.max_p_chars:>8}  {name}")

    print("\n=== 单段落 UTF-8 字节数 Top5 ===")
    for name, st in top(lambda r: r[1].max_p_bytes):
        print(f"  {st.max_p_bytes:>8}  {name}")

    print("\n=== 单段落 run 数 Top5 ===")
    for name, st in top(lambda r: r[1].max_p_runs):
        print(f"  {st.max_p_runs:>8}  {name}")

    print("\n=== 单表格行数 Top5 ===")
    for name, st in top(lambda r: r[1].max_rows):
        print(f"  {st.max_rows:>8}  {name}")

    print("\n=== 单表列数 Top5 ===")
    for name, st in top(lambda r: r[1].max_cols):
        print(f"  {st.max_cols:>8}  {name}")

    print("\n=== 单表单元格数 Top5 ===")
    for name, st in top(lambda r: r[1].max_cells):
        print(f"  {st.max_cells:>8}  {name}")

    print("\n=== 单单元格 UTF-8 字节数 Top5 ===")
    for name, st in top(lambda r: r[1].max_tc_bytes):
        print(f"  {st.max_tc_bytes:>8}  {name}")

    P_CHARS, P_RUNS = 100_000, 4_096
    T_ROWS, T_COLS, T_CELLS = 2_000, 128, 10_000
    C_BYTES = 256 * 1024
    hits = {
        f"段落字符 > {P_CHARS}": [n for n, s in rows if s.max_p_chars > P_CHARS],
        f"段落 run > {P_RUNS}": [n for n, s in rows if s.max_p_runs > P_RUNS],
        f"表格行 > {T_ROWS}": [n for n, s in rows if s.max_rows > T_ROWS],
        f"表格列 > {T_COLS}": [n for n, s in rows if s.max_cols > T_COLS],
        f"表格单元格 > {T_CELLS}": [n for n, s in rows if s.max_cells > T_CELLS],
        f"单元格字节 > {C_BYTES}": [n for n, s in rows if s.max_tc_bytes > C_BYTES],
    }
    print("\n=== 拟设默认值的误伤统计 ===")
    for k, v in hits.items():
        print(f"  {k:<28} {'OK' if not v else f'命中 {len(v)} 个'}")
        for n in v[:5]:
            print(f"      - {n}")


if __name__ == "__main__":
    main(sys.argv[1:])
