package docx2md.docx

/**
 * 能力开关（[docs/04](../docs/04-optimization.md) §2.2）。
 */
data class Features(
    /** `w:hyperlink` 转 `[text](url)`。关闭时链接文字保留、链接语法不输出。 */
    val hyperlinks: Boolean = true,

    /** 字面符号列表启发式（`• ` / `N. ` / `☑ ` 前缀 + `w:ind` 判定）。 */
    val literalListHeuristics: Boolean = true,

    /** 移除无显式缩进的段落在段首及软换行后的前导空白。 */
    val stripLeadingPrefix: Boolean = true,

    /** Beta 功能，默认关闭。预扫描正文，依据编号章节结构、正文基准字号与段落版式推断标题。 */
    val inferHeadings: Boolean = false,

    /** 读取文档各节引用的页眉、页脚。 */
    val headersFooters: Boolean = true,

    /** 将使用已知等宽字体的文本转为行内代码。 */
    val monospaceAsCode: Boolean = false,

    /** 只带左侧边框的表外段落转为引用块。 */
    val blockquoteBorders: Boolean = false,

    /** 正文的脚注引用链接到文末对应条目。 */
    val footnoteAnchors: Boolean = true,

    /** OMML 公式转 LaTeX，无法转换时沿用公式占位符。 */
    val mathAsLatex: Boolean = true,

    /** 读取绘图的替代文本，优先使用 description，其次使用 title。 */
    val imageAltText: Boolean = true,

    /** 在文末输出尾注，并在正文添加相应链接。 */
    val endnotes: Boolean = true,

    /** 将字符上下标保留为 Markdown 中的 HTML 标签。 */
    val subscriptSuperscript: Boolean = true,

    /** 将下划线保留为 Markdown 中的 HTML 标签。 */
    val underline: Boolean = true,

    /** 识别并导出 HEIC/HEIF，保留原始图片字节。 */
    val heifImages: Boolean = false,

    /** 校验内嵌图片，通过校验的 SVG 也可导出。 */
    val validateImages: Boolean = false,

    /** 将仅带直设底边框的空段落投影为分隔线。 */
    val thematicBreaks: Boolean = false,
    val externalImages: Boolean = true,
) {
    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    constructor(
        hyperlinks: Boolean = true,
        literalListHeuristics: Boolean = true,
        stripLeadingPrefix: Boolean = true,
        inferHeadings: Boolean = false,
        headersFooters: Boolean = false,
        monospaceAsCode: Boolean = false,
        blockquoteBorders: Boolean = false,
        footnoteAnchors: Boolean = false,
        mathAsLatex: Boolean = false,
        imageAltText: Boolean = false,
        endnotes: Boolean = false,
        subscriptSuperscript: Boolean = false,
        underline: Boolean = false,
        heifImages: Boolean = false,
        validateImages: Boolean = false,
        thematicBreaks: Boolean = false,
    ) : this(hyperlinks, literalListHeuristics, stripLeadingPrefix, inferHeadings, headersFooters, monospaceAsCode, blockquoteBorders, footnoteAnchors, mathAsLatex, imageAltText, endnotes, subscriptSuperscript, underline, heifImages, validateImages, thematicBreaks, true)

    @Deprecated("Binary compatibility", level = DeprecationLevel.HIDDEN)
    fun copy(
        hyperlinks: Boolean = this.hyperlinks,
        literalListHeuristics: Boolean = this.literalListHeuristics,
        stripLeadingPrefix: Boolean = this.stripLeadingPrefix,
        inferHeadings: Boolean = this.inferHeadings,
        headersFooters: Boolean = this.headersFooters,
        monospaceAsCode: Boolean = this.monospaceAsCode,
        blockquoteBorders: Boolean = this.blockquoteBorders,
        footnoteAnchors: Boolean = this.footnoteAnchors,
        mathAsLatex: Boolean = this.mathAsLatex,
        imageAltText: Boolean = this.imageAltText,
        endnotes: Boolean = this.endnotes,
        subscriptSuperscript: Boolean = this.subscriptSuperscript,
        underline: Boolean = this.underline,
        heifImages: Boolean = this.heifImages,
        validateImages: Boolean = this.validateImages,
        thematicBreaks: Boolean = this.thematicBreaks,
    ): Features = copy(hyperlinks, literalListHeuristics, stripLeadingPrefix, inferHeadings, headersFooters, monospaceAsCode, blockquoteBorders, footnoteAnchors, mathAsLatex, imageAltText, endnotes, subscriptSuperscript, underline, heifImages, validateImages, thematicBreaks, externalImages = externalImages)

}
