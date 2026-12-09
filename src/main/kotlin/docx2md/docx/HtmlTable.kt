package docx2md.docx

import docx2md.Docx2MdMessages
import docx2md.markdown.BoundedMarkdown
import docx2md.markdown.utf8Bytes

internal enum class CellMerge { None, Start, Continue }

internal class HtmlTable(private val budget: Budget, outputLimit: Long) {
    private val limit = minOf(budget.maxBytesPerTable, outputLimit)
    private val rows = ArrayList<Row>()
    private var row: Row? = null
    private var gridWidth = 0
    private var logicalCells = 0
    private var committedBytes = utf8Bytes("<table></table>")
    private var rowBytes = 0L

    private class Row {
        val cells = ArrayList<Cell>()
        var width = 0
        var header = false
    }

    private class Cell(
        val text: String,
        val column: Int,
        var width: Int,
        val horizontal: CellMerge,
        val vertical: CellMerge,
    ) {
        var height = 1
        var covered = false
    }

    fun addGridColumn() {
        if (gridWidth >= budget.maxColumnsPerTable) overLimit()
        gridWidth++
    }

    fun startRow() {
        if (rows.size >= budget.maxRowsPerTable) overLimit()
        row = Row()
        rowBytes = utf8Bytes("<tr></tr>")
    }

    fun markHeader() {
        row?.header = true
    }

    fun cellBuffer(span: Int, mayBeCovered: Boolean): BoundedMarkdown {
        checkSpan(span)
        val tagBytes = if (mayBeCovered) 0 else CELL_TAG_BYTES
        val available = limit - committedBytes - rowBytes - tagBytes
        if (available < 0) overLimit()
        return BoundedMarkdown(minOf(budget.maxBytesPerCell, available))
    }

    fun addCell(text: String, span: Int, horizontal: CellMerge, vertical: CellMerge) {
        val current = row ?: return
        checkSpan(span)
        val mayBeCovered = horizontal == CellMerge.Continue || vertical == CellMerge.Continue
        if (!mayBeCovered || text.isNotEmpty()) rowBytes += CELL_TAG_BYTES + utf8Bytes(text)
        if (rowBytes > limit - committedBytes) overLimit()
        current.cells.add(Cell(text, current.width, span, horizontal, vertical))
        current.width += span
    }

    fun addEmptyCells(count: Int) {
        if (count > 0) addCell("", count, CellMerge.None, CellMerge.None)
    }

    fun finishRow() {
        val current = row ?: return
        if (rowBytes > limit - committedBytes) overLimit()
        committedBytes += rowBytes
        logicalCells += current.width
        rows.add(current)
        discardRow()
    }

    fun discardRow() {
        row = null
        rowBytes = 0L
    }

    fun render(reportMergeLoss: () -> Unit): String {
        if (rows.isEmpty()) return ""
        val out = BoundedMarkdown(limit).append("<table>")
        val active = HashMap<Pair<Int, Int>, Cell>()
        for (row in rows) {
            var horizontal: Cell? = null
            for (cell in row.cells) {
                when (cell.horizontal) {
                    CellMerge.Start -> horizontal = cell
                    CellMerge.None -> horizontal = null
                    CellMerge.Continue -> {
                        if (horizontal != null && cell.text.isEmpty()) {
                            horizontal.width += cell.width
                            cell.covered = true
                        } else {
                            reportMergeLoss()
                            horizontal = null
                        }
                    }
                }
            }
            val next = HashMap<Pair<Int, Int>, Cell>()
            for (cell in row.cells) {
                if (cell.covered) continue
                val key = cell.column to cell.width
                when (cell.vertical) {
                    CellMerge.Start -> next[key] = cell
                    CellMerge.Continue -> {
                        val above = active[key]
                        if (above != null && cell.text.isEmpty()) {
                            above.height++
                            cell.covered = true
                            next[key] = above
                        } else reportMergeLoss()
                    }
                    CellMerge.None -> Unit
                }
            }
            active.clear()
            active.putAll(next)
        }
        for (row in rows) {
            out.append("<tr>")
            val tag = if (row.header) "th" else "td"
            for (cell in row.cells) {
                if (cell.covered) continue
                out.append('<').append(tag)
                if (cell.width > 1) out.append(" colspan=\"").append(cell.width.toString()).append('"')
                if (cell.height > 1) out.append(" rowspan=\"").append(cell.height.toString()).append('"')
                out.append('>').append(cell.text).append("</").append(tag).append('>')
            }
            out.append("</tr>")
        }
        return out.append("</table>").toString()
    }

    private fun checkSpan(span: Int) {
        val width = row?.width ?: 0
        if (span > budget.maxColumnsPerTable - width || span > budget.maxCellsPerTable - logicalCells - width) {
            overLimit()
        }
    }

    private fun overLimit(): Nothing =
        throw DocumentException("document_too_complex", Docx2MdMessages.DOCX_TABLE_OVER_LIMIT)

    private companion object {
        const val CELL_TAG_BYTES = 9L
    }
}

/** Writes consecutive numbered paragraphs in a cell as a single HTML list. */
internal class HtmlCellList(private val out: BoundedMarkdown) {
    private class ListLevel(val id: String?, val level: Int, val tag: String, var nextNumber: Long?)

    private val levels = ArrayDeque<ListLevel>()
    val closingBytes: Long get() = levels.size * 10L // </li></ol> or </li></ul>

    fun startItem(id: String?, level: Int, number: Long?, literal: Boolean) {
        val tag = if (number == null) "ul" else "ol"
        while (levels.lastOrNull()?.let { it.level > level } == true) closeLevel()
        val previous = levels.lastOrNull()?.takeIf { it.level == level }
        if (previous != null && (previous.id != id || previous.tag != tag)) closeLevel()

        val current = levels.lastOrNull()?.takeIf { it.level == level }
        val list = if (current != null) {
            out.append("</li>")
            current
        } else {
            out.append('<').append(tag)
            if (number != null && number != 1L && !literal) {
                out.append(" start=\"").append(number.toString()).append('"')
            }
            out.append('>')
            ListLevel(id, level, tag, number).also(levels::addLast)
        }
        out.append("<li")
        if (literal) {
            out.append(" style=\"list-style-type: none\"")
        } else if (number != null && number != list.nextNumber) {
            out.append(" value=\"").append(number.toString()).append('"')
        }
        out.append('>')
        list.nextNumber = if (literal) null else number?.plus(1)
    }

    fun close() {
        while (levels.isNotEmpty()) closeLevel()
    }

    private fun closeLevel() {
        val list = levels.removeLast()
        out.append("</li></").append(list.tag).append('>')
    }
}

/** Escapes source text and attribute values for library-generated HTML. */
internal fun appendHtml(out: BoundedMarkdown, text: String, breaks: Boolean = false) {
    for (char in text) {
        when (char) {
            '&' -> out.append("&amp;")
            '<' -> out.append("&lt;")
            '>' -> out.append("&gt;")
            '"' -> out.append("&quot;")
            '\n', '\r' -> if (breaks) out.append("<br>") else out.append(' ')
            else -> out.append(char)
        }
    }
}
