package docx2md

/** Markdown 投影默认字节上限，可通过 [docx2md.docx.Budget] 配置。 */
object Docx2MdLimits {
    /** 整篇 Markdown 投影上限（UTF-8 计费）。 */
    const val MAX_OUTPUT_BYTES: Long = 20L * 1024 * 1024

    /** 单张表格投影上限，同时约束 `bindImages` 期间的替换结果。 */
    const val MAX_TABLE_BYTES: Long = 1024L * 1024
}
