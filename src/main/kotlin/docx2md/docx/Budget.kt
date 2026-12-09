package docx2md.docx

import docx2md.Docx2MdLimits

/**
 * DOCX 读取与 Markdown 投影的资源预算。
 *
 * - 包级限制 ZIP 条目数量、解压大小和部件大小。
 * - 文档级限制累计结构节点、段落、表格和输出字节。
 * - 块级限制单段落和单表格的大小。
 * - 单元格级限制单元格的 UTF-8 输出字节。
 */
data class Budget(
    // ---- L0 包级 ----
    val maxSourceBytes: Long = DocxPackageReader.MAX_SOURCE_BYTES,
    val maxEntryCount: Int = DocxPackageReader.MAX_ENTRY_COUNT,
    val maxTotalUncompressedBytes: Long = DocxPackageReader.MAX_TOTAL_UNCOMPRESSED_BYTES,
    val maxXmlBytes: Long = DocxPackageReader.MAX_XML_BYTES,
    val maxMediaBytes: Long = DocxPackageReader.MAX_MEDIA_BYTES,
    val maxMedia: Int = DocxPackageReader.MAX_MEDIA,
    val maxRelationships: Int = DocxPackageReader.MAX_RELATIONSHIPS,
    val maxStyles: Int = DocxPackageReader.MAX_STYLES,
    /** 分别限制抽象编号、编号实例、各类级别定义及最终的编号映射条目数。 */
    val maxNumbering: Int = DocxPackageReader.MAX_NUMBERING,

    // ---- L1 文档级 ----
    val maxProjectionBytes: Long = Docx2MdLimits.MAX_OUTPUT_BYTES,
    val maxParagraphs: Int = 500_000,
    val maxSegments: Int = 2_000_000,
    val maxTables: Int = 50_000,
    val maxStructureNodes: Int = 100_000,
    val maxXmlDepth: Int = DocxPackageReader.MAX_XML_DEPTH,

    // ---- L2 块级 ----
    /** 单段落的 UTF-16 长度上限。[maxSegmentsPerParagraph] 独立限制文本片段数。 */
    val maxTextPerParagraph: Int = 100_000,
    val maxSegmentsPerParagraph: Int = 4_096,
    val maxRowsPerTable: Int = 2_000,
    val maxColumnsPerTable: Int = 128,
    val maxCellsPerTable: Int = 10_000,
    val maxBytesPerTable: Long = Docx2MdLimits.MAX_TABLE_BYTES,

    // ---- L3 单元格级 ----
    val maxBytesPerCell: Long = 256L * 1024,
    val imageBudget: ImageBudget = ImageBudget.Default,
) {
    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    constructor(
        maxSourceBytes: Long = DocxPackageReader.MAX_SOURCE_BYTES,
        maxEntryCount: Int = DocxPackageReader.MAX_ENTRY_COUNT,
        maxTotalUncompressedBytes: Long = DocxPackageReader.MAX_TOTAL_UNCOMPRESSED_BYTES,
        maxXmlBytes: Long = DocxPackageReader.MAX_XML_BYTES,
        maxMediaBytes: Long = DocxPackageReader.MAX_MEDIA_BYTES,
        maxMedia: Int = DocxPackageReader.MAX_MEDIA,
        maxRelationships: Int = DocxPackageReader.MAX_RELATIONSHIPS,
        maxStyles: Int = DocxPackageReader.MAX_STYLES,
        maxNumbering: Int = DocxPackageReader.MAX_NUMBERING,
        maxProjectionBytes: Long = Docx2MdLimits.MAX_OUTPUT_BYTES,
        maxParagraphs: Int = 500_000,
        maxSegments: Int = 2_000_000,
        maxTables: Int = 50_000,
        maxStructureNodes: Int = 100_000,
        maxXmlDepth: Int = DocxPackageReader.MAX_XML_DEPTH,
        maxTextPerParagraph: Int = 100_000,
        maxSegmentsPerParagraph: Int = 4_096,
        maxRowsPerTable: Int = 2_000,
        maxColumnsPerTable: Int = 128,
        maxCellsPerTable: Int = 10_000,
        maxBytesPerTable: Long = Docx2MdLimits.MAX_TABLE_BYTES,
        maxBytesPerCell: Long = 256L * 1024,
    ) : this(maxSourceBytes, maxEntryCount, maxTotalUncompressedBytes, maxXmlBytes, maxMediaBytes, maxMedia, maxRelationships, maxStyles, maxNumbering, maxProjectionBytes, maxParagraphs, maxSegments, maxTables, maxStructureNodes, maxXmlDepth, maxTextPerParagraph, maxSegmentsPerParagraph, maxRowsPerTable, maxColumnsPerTable, maxCellsPerTable, maxBytesPerTable, maxBytesPerCell, ImageBudget.Default)

    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    fun copy(
        maxSourceBytes: Long = this.maxSourceBytes,
        maxEntryCount: Int = this.maxEntryCount,
        maxTotalUncompressedBytes: Long = this.maxTotalUncompressedBytes,
        maxXmlBytes: Long = this.maxXmlBytes,
        maxMediaBytes: Long = this.maxMediaBytes,
        maxMedia: Int = this.maxMedia,
        maxRelationships: Int = this.maxRelationships,
        maxStyles: Int = this.maxStyles,
        maxNumbering: Int = this.maxNumbering,
        maxProjectionBytes: Long = this.maxProjectionBytes,
        maxParagraphs: Int = this.maxParagraphs,
        maxSegments: Int = this.maxSegments,
        maxTables: Int = this.maxTables,
        maxStructureNodes: Int = this.maxStructureNodes,
        maxXmlDepth: Int = this.maxXmlDepth,
        maxTextPerParagraph: Int = this.maxTextPerParagraph,
        maxSegmentsPerParagraph: Int = this.maxSegmentsPerParagraph,
        maxRowsPerTable: Int = this.maxRowsPerTable,
        maxColumnsPerTable: Int = this.maxColumnsPerTable,
        maxCellsPerTable: Int = this.maxCellsPerTable,
        maxBytesPerTable: Long = this.maxBytesPerTable,
        maxBytesPerCell: Long = this.maxBytesPerCell,
    ): Budget = copy(maxSourceBytes, maxEntryCount, maxTotalUncompressedBytes, maxXmlBytes, maxMediaBytes, maxMedia, maxRelationships, maxStyles, maxNumbering, maxProjectionBytes, maxParagraphs, maxSegments, maxTables, maxStructureNodes, maxXmlDepth, maxTextPerParagraph, maxSegmentsPerParagraph, maxRowsPerTable, maxColumnsPerTable, maxCellsPerTable, maxBytesPerTable, maxBytesPerCell, imageBudget = imageBudget)

    init {
        require(maxSourceBytes >= 0) { "maxSourceBytes must be nonnegative" }
        require(maxEntryCount >= 0) { "maxEntryCount must be nonnegative" }
        require(maxTotalUncompressedBytes >= 0) { "maxTotalUncompressedBytes must be nonnegative" }
        require(maxXmlBytes >= 0) { "maxXmlBytes must be nonnegative" }
        require(maxMediaBytes >= 0) { "maxMediaBytes must be nonnegative" }
        require(maxMedia >= 0) { "maxMedia must be nonnegative" }
        require(maxRelationships >= 0) { "maxRelationships must be nonnegative" }
        require(maxStyles >= 0) { "maxStyles must be nonnegative" }
        require(maxNumbering >= 0) { "maxNumbering must be nonnegative" }
        require(maxProjectionBytes >= 0) { "maxProjectionBytes must be nonnegative" }
        require(maxParagraphs >= 0) { "maxParagraphs must be nonnegative" }
        require(maxSegments >= 0) { "maxSegments must be nonnegative" }
        require(maxTables >= 0) { "maxTables must be nonnegative" }
        require(maxStructureNodes >= 0) { "maxStructureNodes must be nonnegative" }
        require(maxXmlDepth > 0) { "maxXmlDepth must be positive" }
        require(maxTextPerParagraph >= 0) { "maxTextPerParagraph must be nonnegative" }
        require(maxSegmentsPerParagraph >= 0) { "maxSegmentsPerParagraph must be nonnegative" }
        require(maxRowsPerTable >= 0) { "maxRowsPerTable must be nonnegative" }
        require(maxColumnsPerTable >= 0) { "maxColumnsPerTable must be nonnegative" }
        require(maxCellsPerTable >= 0) { "maxCellsPerTable must be nonnegative" }
        require(maxBytesPerTable >= 0) { "maxBytesPerTable must be nonnegative" }
        require(maxBytesPerCell >= 0) { "maxBytesPerCell must be nonnegative" }
    }

    companion object {
        val Default = Budget()
    }
}
