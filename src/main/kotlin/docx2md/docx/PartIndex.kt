package docx2md.docx

/** Metadata for decisions that require looking ahead without buffering the converted part. */
internal class PartIndex {
    val bookmarks = HashSet<String>()
    val tables = ArrayList<TableShape>()
    private val active = ArrayDeque<TableShape>()

    fun start(name: String, depth: Int, value: String?, opaque: Boolean) {
        val table = active.lastOrNull()
        if (opaque && name != "tbl") return
        when (name) {
            "tbl" -> {
                if (table != null && !opaque) table.complex = true
                val shape = TableShape(depth)
                active.addLast(shape)
                tables.add(shape)
            }
            "tr" -> if (table != null) {
                table.rowDepth = depth
                table.rows++
            }
            "tblHeader" -> if (table != null && depth == table.rowDepth + 2 && value !in disabled) {
                if (table.rows == 1) table.firstHeader = true else table.complex = true
            }
            "tc" -> if (table != null) {
                table.cellDepth = depth
                table.paragraphs = 0
            }
            "p" -> if (table != null && table.cellDepth >= 0 && ++table.paragraphs > 1) table.complex = true
            "gridSpan" -> if (table != null && depth == table.cellDepth + 2 && (value?.toIntOrNull() ?: 1) > 1) {
                table.complex = true
            }
            "hMerge", "vMerge" -> if (table != null && depth == table.cellDepth + 2) table.complex = true
        }
    }

    fun end(depth: Int) {
        val table = active.lastOrNull() ?: return
        when (depth) {
            table.depth -> active.removeLast()
            table.rowDepth -> table.rowDepth = -1
            table.cellDepth -> table.cellDepth = -1
        }
    }

    fun markCellList() {
        active.lastOrNull()?.takeIf { it.cellDepth >= 0 }?.complex = true
    }

    class TableShape(val depth: Int) {
        var rowDepth = -1
        var cellDepth = -1
        var rows = 0
        var paragraphs = 0
        var firstHeader = false
        var complex = false
    }

    private companion object {
        val disabled = setOf("0", "false", "off")
    }
}
