package docx2md.docx

import docx2md.Docx2MdLimits
import docx2md.markdown.BoundedMarkdown
import java.io.File

/** 从样式部件读取的标题、编号和字符格式属性。`basedOn` 指向继承的样式。 */
data class DocxStyle(
    val id: String,
    val name: String? = null,
    val basedOn: String? = null,
    val outlineLevel: Int? = null,
    val bold: Boolean? = null,
    val italic: Boolean? = null,
    val strike: Boolean? = null,
    val underline: Boolean? = null,
    val verticalAlignment: VerticalAlignment? = null,
    val fontHalfPoints: Int? = null,
    internal val paragraphBorders: Map<String, Boolean> = emptyMap(),
    internal val monospaceFonts: Map<String, Boolean> = emptyMap(),
    internal val vanish: Boolean? = null,
    internal val webHidden: Boolean? = null,
    internal val numberingId: String? = null,
    internal val complexBold: Boolean? = null,
    internal val complexItalic: Boolean? = null,
    internal val complexFontHalfPoints: Int? = null,
    internal val complexScript: Boolean? = null,
) {
    /** JVM 兼容构造函数，省略复杂文字属性。 */
    constructor(
        id: String,
        name: String? = null,
        basedOn: String? = null,
        outlineLevel: Int? = null,
        bold: Boolean? = null,
        italic: Boolean? = null,
        strike: Boolean? = null,
        underline: Boolean? = null,
        verticalAlignment: VerticalAlignment? = null,
        fontHalfPoints: Int? = null,
        paragraphBorders: Map<String, Boolean> = emptyMap(),
        monospaceFonts: Map<String, Boolean> = emptyMap(),
        vanish: Boolean? = null,
        webHidden: Boolean? = null,
        numberingId: String? = null,
    ) : this(
        id, name, basedOn, outlineLevel, bold, italic, strike, underline, verticalAlignment, fontHalfPoints,
        paragraphBorders, monospaceFonts, vanish, webHidden, numberingId, complexScript = null,
    )

    fun copy(
        id: String = this.id,
        name: String? = this.name,
        basedOn: String? = this.basedOn,
        outlineLevel: Int? = this.outlineLevel,
        bold: Boolean? = this.bold,
        italic: Boolean? = this.italic,
        strike: Boolean? = this.strike,
        underline: Boolean? = this.underline,
        verticalAlignment: VerticalAlignment? = this.verticalAlignment,
        fontHalfPoints: Int? = this.fontHalfPoints,
        paragraphBorders: Map<String, Boolean> = this.paragraphBorders,
        monospaceFonts: Map<String, Boolean> = this.monospaceFonts,
        vanish: Boolean? = this.vanish,
        webHidden: Boolean? = this.webHidden,
        numberingId: String? = this.numberingId,
    ): DocxStyle = copy(
        id, name, basedOn, outlineLevel, bold, italic, strike, underline, verticalAlignment, fontHalfPoints,
        paragraphBorders, monospaceFonts, vanish, webHidden, numberingId, complexScript = complexScript,
    )

    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    constructor(
        id: String,
        name: String? = null,
        basedOn: String? = null,
        outlineLevel: Int? = null,
        bold: Boolean? = null,
        italic: Boolean? = null,
        strike: Boolean? = null,
        underline: Boolean? = null,
        verticalAlignment: VerticalAlignment? = null,
        fontHalfPoints: Int? = null,
        paragraphBorders: Map<String, Boolean> = emptyMap(),
        monospaceFonts: Map<String, Boolean> = emptyMap(),
        vanish: Boolean? = null,
        webHidden: Boolean? = null,
    ) : this(
        id, name, basedOn, outlineLevel, bold, italic, strike, underline, verticalAlignment, fontHalfPoints,
        paragraphBorders, monospaceFonts, vanish, webHidden, numberingId = null,
    )

    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    fun copy(
        id: String = this.id,
        name: String? = this.name,
        basedOn: String? = this.basedOn,
        outlineLevel: Int? = this.outlineLevel,
        bold: Boolean? = this.bold,
        italic: Boolean? = this.italic,
        strike: Boolean? = this.strike,
        underline: Boolean? = this.underline,
        verticalAlignment: VerticalAlignment? = this.verticalAlignment,
        fontHalfPoints: Int? = this.fontHalfPoints,
        paragraphBorders: Map<String, Boolean> = this.paragraphBorders,
        monospaceFonts: Map<String, Boolean> = this.monospaceFonts,
        vanish: Boolean? = this.vanish,
        webHidden: Boolean? = this.webHidden,
    ): DocxStyle = copy(
        id, name, basedOn, outlineLevel, bold, italic, strike, underline, verticalAlignment, fontHalfPoints,
        paragraphBorders, monospaceFonts, vanish, webHidden, numberingId = numberingId,
    )

    /** 保留既有 JVM 构造与复制签名。 */
    constructor(
        id: String,
        name: String? = null,
        basedOn: String? = null,
        outlineLevel: Int? = null,
        bold: Boolean? = null,
        italic: Boolean? = null,
        strike: Boolean? = null,
        underline: Boolean? = null,
        verticalAlignment: VerticalAlignment? = null,
        fontHalfPoints: Int? = null,
        paragraphBorders: Map<String, Boolean> = emptyMap(),
        monospaceFonts: Map<String, Boolean> = emptyMap(),
    ) : this(
        id, name, basedOn, outlineLevel, bold, italic, strike, underline, verticalAlignment, fontHalfPoints,
        paragraphBorders, monospaceFonts,
        vanish = null, webHidden = null,
    )

    fun copy(
        id: String = this.id,
        name: String? = this.name,
        basedOn: String? = this.basedOn,
        outlineLevel: Int? = this.outlineLevel,
        bold: Boolean? = this.bold,
        italic: Boolean? = this.italic,
        strike: Boolean? = this.strike,
        underline: Boolean? = this.underline,
        verticalAlignment: VerticalAlignment? = this.verticalAlignment,
        fontHalfPoints: Int? = this.fontHalfPoints,
        paragraphBorders: Map<String, Boolean> = this.paragraphBorders,
        monospaceFonts: Map<String, Boolean> = this.monospaceFonts,
    ): DocxStyle = copy(
        id, name, basedOn, outlineLevel, bold, italic, strike, underline, verticalAlignment, fontHalfPoints,
        paragraphBorders, monospaceFonts,
        vanish = vanish, webHidden = webHidden, numberingId = numberingId,
    )
}

enum class VerticalAlignment { Baseline, Subscript, Superscript }

data class DocxNumbering(
    val ordered: Boolean,
    val marker: String?,
    val start: Int,
    val restart: Int?,
    val levelText: String?,
    internal val paragraphStyleId: String?,
) {
    constructor(ordered: Boolean, marker: String?, start: Int, restart: Int?, levelText: String?) :
        this(ordered, marker, start, restart, levelText, null)

    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    fun copy(
        ordered: Boolean = this.ordered,
        marker: String? = this.marker,
        start: Int = this.start,
        restart: Int? = this.restart,
        levelText: String? = this.levelText,
    ): DocxNumbering = copy(ordered, marker, start, restart, levelText, paragraphStyleId)

    constructor(ordered: Boolean, marker: String?, start: Int, restart: Int?) :
        this(ordered, marker, start, restart, null)

    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    fun copy(ordered: Boolean = this.ordered, marker: String? = this.marker, start: Int = this.start, restart: Int? = this.restart): DocxNumbering =
        copy(ordered, marker, start, restart, levelText, paragraphStyleId)

    constructor(ordered: Boolean, marker: String? = null) : this(ordered, marker, 1, null)
    constructor(ordered: Boolean, marker: String?, start: Int) : this(ordered, marker, start, null)

    /** JVM 兼容复制方法，省略起始值时沿用当前值。 */
    fun copy(ordered: Boolean = this.ordered, marker: String? = this.marker): DocxNumbering =
        copy(ordered, marker, start, restart, levelText, paragraphStyleId)

    fun copy(ordered: Boolean = this.ordered, marker: String? = this.marker, start: Int = this.start): DocxNumbering =
        copy(ordered, marker, start, restart, levelText, paragraphStyleId)
}

data class DocxMedia(
    val relationshipId: String,
    val target: String,
    val mimeType: String,
    val size: Long,
)

/** Relationships are scoped to their owning part; rId values are not package-global. */
data class DocxPartRelationships(
    val media: Map<String, DocxMedia> = emptyMap(),
    /** 外部超链接（TargetMode=External 且 http/https；r:id → URL），w:hyperlink 投影用。 */
    val hyperlinks: Map<String, String> = emptyMap(),
    internal val externalImages: Map<String, String> = emptyMap(),
) {
    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    constructor(media: Map<String, DocxMedia> = emptyMap(), hyperlinks: Map<String, String> = emptyMap()) :
        this(media, hyperlinks, emptyMap())

    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    fun copy(media: Map<String, DocxMedia> = this.media, hyperlinks: Map<String, String> = this.hyperlinks): DocxPartRelationships =
        copy(media, hyperlinks, externalImages)
}

data class DocxPackage(
    val file: File,
    val styles: Map<String, DocxStyle>,
    val numbering: Map<Pair<String, Int>, DocxNumbering>,
    val media: Map<String, DocxMedia>,
    val documentPart: String,
    val footnoteParts: List<String>,
    val partRelationships: Map<String, DocxPartRelationships> = emptyMap(),
    /** 打开时使用的预算；后续部件读取与会话复用同一份，避免两处阈值不一致。 */
    val budget: Budget = Budget.Default,
    val endnoteParts: List<String> = emptyList(),
    internal val anchoredFootnoteParts: List<String> = footnoteParts,
    val headerRelationships: Map<String, String> = emptyMap(),
    val footerRelationships: Map<String, String> = emptyMap(),
    val defaultFontHalfPoints: Int? = null,
    val defaultParagraphStyleId: String? = null,
    val commentParts: List<String> = emptyList(),
    internal val defaultMonospaceFonts: Map<String, Boolean> = emptyMap(),
    internal val defaultRunStyle: DocxStyle? = null,
    internal val sourceSha256: String? = null,
) {
    /** 保留既有 JVM 构造与复制签名。 */
    constructor(
        file: File,
        styles: Map<String, DocxStyle>,
        numbering: Map<Pair<String, Int>, DocxNumbering>,
        media: Map<String, DocxMedia>,
        documentPart: String,
        footnoteParts: List<String>,
        partRelationships: Map<String, DocxPartRelationships> = emptyMap(),
        budget: Budget = Budget.Default,
        endnoteParts: List<String> = emptyList(),
        anchoredFootnoteParts: List<String> = footnoteParts,
        headerRelationships: Map<String, String> = emptyMap(),
        footerRelationships: Map<String, String> = emptyMap(),
        defaultFontHalfPoints: Int? = null,
        defaultParagraphStyleId: String? = null,
        commentParts: List<String> = emptyList(),
        defaultMonospaceFonts: Map<String, Boolean> = emptyMap(),
    ) : this(
        file, styles, numbering, media, documentPart, footnoteParts, partRelationships, budget, endnoteParts,
        anchoredFootnoteParts, headerRelationships, footerRelationships, defaultFontHalfPoints,
        defaultParagraphStyleId, commentParts, defaultMonospaceFonts,
        defaultRunStyle = null, sourceSha256 = null,
    )

    fun copy(
        file: File = this.file,
        styles: Map<String, DocxStyle> = this.styles,
        numbering: Map<Pair<String, Int>, DocxNumbering> = this.numbering,
        media: Map<String, DocxMedia> = this.media,
        documentPart: String = this.documentPart,
        footnoteParts: List<String> = this.footnoteParts,
        partRelationships: Map<String, DocxPartRelationships> = this.partRelationships,
        budget: Budget = this.budget,
        endnoteParts: List<String> = this.endnoteParts,
        anchoredFootnoteParts: List<String> = this.anchoredFootnoteParts,
        headerRelationships: Map<String, String> = this.headerRelationships,
        footerRelationships: Map<String, String> = this.footerRelationships,
        defaultFontHalfPoints: Int? = this.defaultFontHalfPoints,
        defaultParagraphStyleId: String? = this.defaultParagraphStyleId,
        commentParts: List<String> = this.commentParts,
        defaultMonospaceFonts: Map<String, Boolean> = this.defaultMonospaceFonts,
    ): DocxPackage = copy(
        file, styles, numbering, media, documentPart, footnoteParts, partRelationships, budget, endnoteParts,
        anchoredFootnoteParts, headerRelationships, footerRelationships, defaultFontHalfPoints,
        defaultParagraphStyleId, commentParts, defaultMonospaceFonts,
        defaultRunStyle = defaultRunStyle, sourceSha256 = sourceSha256,
    )
}

/** 投影产出的内嵌图片引用：内容寻址 id（sha256 前 32 hex），mimeType 已过白名单。 */
data class DocumentImageReference(
    val id: String,
    val order: Int,
    val mimeType: String,
    val size: Long,
    /** OPC 媒体部件基名（word/media/image1.png → image1.png），附件 displayName 用。 */
    val sourceName: String,
    /** 作者提供的替代文本（开启 imageAltText 时读取）。 */
    val alt: String? = null,
    val altSource: ImageAltSource? = null,
)

data class DocxProjection(
    val markdown: String,
    val images: List<DocumentImageReference>,
    /** 按内容 ID 索引的媒体来源。读取图片时可用此映射定位包部件。 */
    val imageSources: Map<String, DocxImageSource> = emptyMap(),
    internal val tableRanges: List<IntRange> = emptyList(),
) {
    /** 图片落盘后的真实目的地和替代文字也计入表格及整篇预算。 */
    internal fun bindImages(replacements: Map<String, String>): String {
        if (replacements.isEmpty()) return markdown
        val out = BoundedMarkdown(Docx2MdLimits.MAX_OUTPUT_BYTES)
        val tokens = imageToken.findAll(markdown).iterator()
        var token = if (tokens.hasNext()) tokens.next() else null

        fun appendRange(target: BoundedMarkdown, start: Int, end: Int) {
            var cursor = start
            while (true) {
                val match = token ?: break
                if (match.range.last >= end) break
                target.append(markdown, cursor, match.range.first)
                target.append(replacements[match.groupValues[1]] ?: match.value)
                cursor = match.range.last + 1
                token = if (tokens.hasNext()) tokens.next() else null
            }
            target.append(markdown, cursor, end)
        }

        var cursor = 0
        for (range in tableRanges) {
            appendRange(out, cursor, range.first)
            val table = BoundedMarkdown(Docx2MdLimits.MAX_TABLE_BYTES)
            appendRange(table, range.first, range.last + 1)
            out.append(table.toString())
            cursor = range.last + 1
        }
        appendRange(out, cursor, markdown.length)
        return out.toString()
    }

    private companion object {
        val imageToken = Regex("［图片：(docimg_[0-9a-f]{32})］")
    }
}

/** 投影期确定的一张图片来源：包内 target 与兜底 mime（嗅探失败时用）。 */
data class DocxImageSource(val target: String, val mimeType: String)

data class DocxImagePayload(
    val reference: DocumentImageReference,
    val bytes: ByteArray,
)

class DocumentException(
    val code: String,
    message: String,
    cause: Throwable? = null,
    /** 出错部件（如 `word/document.xml`）；预检阶段失败时为 null。 */
    val part: String? = null,
    /** XML 错误定位。kxml2 在畸形输入上提供行列号，其他错误为 null。 */
    val line: Int? = null,
    val column: Int? = null,
    /** 已产生的外部副作用；`Reject` 模式抛错前填入，供调用方清理。 */
    val partial: PartialOutputInfo = PartialOutputInfo.Empty,
) : Exception(message, cause) {

    /** 补齐已产生的副作用（异常本身不可变，返回副本）。 */
    fun withPartial(info: PartialOutputInfo): DocumentException =
        DocumentException(code, message.orEmpty(), cause, part, line, column, info)
}
