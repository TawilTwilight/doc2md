package docx2md.docx

/** Setext 用于一、二级标题。其余级别使用 ATX。 */
enum class HeadingStyle { ATX, Setext }

enum class TableStyle { Auto, Gfm, Html }
enum class NumberingStyle { Preserve, Decimal }

/** 配置 Markdown 的列表、强调、标题、分隔线、表格和编号格式。 */
data class OutputStyle(
    /** 无序列表标记，仅 `-` / `*` / `+`。 */
    val bulletMarker: String = "-",

    /** 强调标记，仅 `*` / `_`（加粗为其重复两次）。 */
    val emphasisMarker: String = "*",

    /** 有序列表序号后缀，仅 `.` / `)`。 */
    val orderedMarker: String = ".",

    /** 每层列表缩进，1–8 个空格或制表符。 */
    val listIndent: String = "    ",

    /** Markdown 标题写法。 */
    val headingStyle: HeadingStyle = HeadingStyle.ATX,

    /** [Features.thematicBreaks] 开启时使用的 Markdown 分隔线。 */
    val thematicBreak: String = "---",
    val tableStyle: TableStyle = TableStyle.Auto,
    val numberingStyle: NumberingStyle = NumberingStyle.Preserve,
    /** 兼容格式将 GFM 首行作为表头，并省略表头单元格及链接文字中的强调标记。 */
    internal val legacyFormatting: Boolean = false,
) {
    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    constructor(
        bulletMarker: String = "-",
        emphasisMarker: String = "*",
        orderedMarker: String = ".",
        listIndent: String = "    ",
        headingStyle: HeadingStyle = HeadingStyle.ATX,
        thematicBreak: String = "---",
    ) : this(bulletMarker, emphasisMarker, orderedMarker, listIndent, headingStyle, thematicBreak, TableStyle.Auto, NumberingStyle.Preserve, false)

    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    fun copy(
        bulletMarker: String = this.bulletMarker,
        emphasisMarker: String = this.emphasisMarker,
        orderedMarker: String = this.orderedMarker,
        listIndent: String = this.listIndent,
        headingStyle: HeadingStyle = this.headingStyle,
        thematicBreak: String = this.thematicBreak,
    ): OutputStyle = copy(bulletMarker, emphasisMarker, orderedMarker, listIndent, headingStyle, thematicBreak, tableStyle = tableStyle, numberingStyle = numberingStyle, legacyFormatting = legacyFormatting)

    internal fun validate() {
        require(bulletMarker in BULLET_MARKERS) {
            "style.bulletMarker = \"$bulletMarker\" 不是合法 Markdown 列表标记；支持 $BULLET_MARKERS"
        }
        require(emphasisMarker in EMPHASIS_MARKERS) {
            "style.emphasisMarker = \"$emphasisMarker\" 不是合法强调标记；支持 $EMPHASIS_MARKERS"
        }
        require(orderedMarker in ORDERED_MARKERS) {
            "style.orderedMarker = \"$orderedMarker\" 不是合法序号后缀；支持 $ORDERED_MARKERS"
        }
        require(listIndent.length in 1..8 && listIndent.all { it == ' ' || it == '\t' }) {
            "style.listIndent 必须是 1–8 个空格或制表符，实际为 \"$listIndent\""
        }
        val indent = thematicBreak.takeWhile { it == ' ' || it == '\t' }
        val body = thematicBreak.drop(indent.length)
        val marker = body.firstOrNull()
        require(indent.length <= 3 && '\t' !in indent && marker in THEMATIC_MARKERS &&
            body.count { it == marker } >= 3 && body.all { it == marker || it == ' ' || it == '\t' }
        ) {
            "style.thematicBreak 需要至少三个相同的 Markdown 分隔符（-、* 或 _）"
        }
    }

    private companion object {
        val BULLET_MARKERS = setOf("-", "*", "+")
        val EMPHASIS_MARKERS = setOf("*", "_")
        val ORDERED_MARKERS = setOf(".", ")")
        val THEMATIC_MARKERS = setOf('-', '*', '_')
    }
}
