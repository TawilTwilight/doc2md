package docx2md.markdown

internal class ProjectionBudgetExceeded : Exception()

/** UTF-8 计费后才写入，避免先构造超预算的投影或编码副本。 */
internal class BoundedMarkdown(private val limit: Long) : Appendable {
    private val text = StringBuilder()
    private var bytes = 0L
    val remainingBytes: Long get() = limit - bytes

    fun requireSpace(additional: Long) {
        if (additional > remainingBytes) throw ProjectionBudgetExceeded()
    }

    override fun append(value: CharSequence?): BoundedMarkdown {
        val content = value ?: "null"
        return append(content, 0, content.length)
    }

    override fun append(value: CharSequence?, start: Int, end: Int): BoundedMarkdown {
        val content = value ?: "null"
        val count = utf8Bytes(content, start, end, text.lastOrNull()?.isHighSurrogate() == true)
        requireSpace(count)
        text.append(content, start, end)
        bytes += count
        return this
    }

    override fun append(value: Char): BoundedMarkdown {
        val count = utf8Cost(value, text.lastOrNull()?.isHighSurrogate() == true)
        requireSpace(count)
        text.append(value)
        bytes += count
        return this
    }

    fun escapeTrailingBang() {
        if (text.lastOrNull() != '!') return
        var before = text.lastIndex - 1
        while (before >= 0 && text[before] == '\\') before--
        if ((text.lastIndex - 1 - before) % 2 != 0) return
        requireSpace(1)
        text.insert(text.lastIndex, '\\')
        bytes++
    }

    fun isNotEmpty(): Boolean = text.isNotEmpty()
    val length: Int get() = text.length
    override fun toString(): String = text.toString()

}

internal fun utf8Bytes(value: CharSequence, start: Int = 0, end: Int = value.length, afterHigh: Boolean = false): Long {
    var previousHigh = afterHigh
    var count = 0L
    for (index in start until end) {
        val char = value[index]
        count += utf8Cost(char, previousHigh)
        previousHigh = char.isHighSurrogate()
    }
    return count
}

private fun utf8Cost(char: Char, previousHigh: Boolean): Long = when {
    char.code < 0x80 -> 1
    char.code < 0x800 -> 2
    char.isLowSurrogate() && previousHigh -> 3 // 前一个高代理项已计 1，合起来为 4
    char.isSurrogate() -> 1 // UTF-8 编码器对未配对代理项使用单字节替换
    else -> 3
}

/** 先核对补齐后各行的最低字节数，单元格随后逐个写入。 */
internal fun minimumTableBytes(rowCount: Int, width: Int, trailingNewline: Boolean): Long =
    (if (width == 0) 4L else 1L + 3L * width) * rowCount +
        (if (width == 0) 4L else 1L + 6L * width) + rowCount + if (trailingNewline) 1 else 0

internal fun BoundedMarkdown.writeTableRow(width: Int, writeCell: (Int) -> Unit) {
    if (width == 0) {
        append("|  |")
        return
    }
    append('|')
    repeat(width) { column ->
        append(' ')
        writeCell(column)
        append(" |")
    }
}

internal fun BoundedMarkdown.writeTableDivider(width: Int) =
    writeTableRow(width) { append("---") }

internal fun <Row> projectTable(
    rows: List<Row>,
    width: Int,
    limit: Long,
    trailingNewline: Boolean,
    writeCell: (BoundedMarkdown, Row, Int) -> Unit,
): String {
    val out = BoundedMarkdown(limit)
    out.requireSpace(minimumTableBytes(rows.size, width, trailingNewline))
    rows.forEachIndexed { index, row ->
        if (index > 0) out.append('\n')
        out.writeTableRow(width) { column -> writeCell(out, row, column) }
        if (index == 0) {
            out.append('\n')
            out.writeTableDivider(width)
        }
    }
    if (trailingNewline) out.append('\n')
    return out.toString()
}
