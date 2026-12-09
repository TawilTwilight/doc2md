package docx2md.docx

/**
 * 单次转换的选项。
 *
 * [budget] 为 null 时使用 [DocxPackage.budget]（即打开包时使用的那份），避免"打开用 A、
 * 投影用 B"的阈值错配。显式传入预算可调整投影上限，并可进一步收紧
 * [Budget.maxXmlBytes] 和 [Budget.maxMediaBytes]。包级预检在打开包时完成。
 *
 * 默认情况下使用 [Retention]、[Features] 和 [OutputStyle] 声明的策略。
 * 构造时即校验，越界取值抛 `IllegalArgumentException`（编程错误，不是文档错误）。
 */
data class ConvertOptions(
    val budget: Budget? = null,
    val retention: Retention = Retention(),
    val features: Features = Features(),
    val style: OutputStyle = OutputStyle(),
    val partialOutput: PartialOutput = PartialOutput.Reject,
    val cancellation: CancellationCheck = CancellationCheck.None,
    val imageResolver: ImageResolver? = null,
) {
    companion object {
        @JvmStatic
        fun legacy(): ConvertOptions = ConvertOptions(
            features = Features(
                headersFooters = false, footnoteAnchors = false, endnotes = false,
                mathAsLatex = false, imageAltText = false, subscriptSuperscript = false,
                underline = false, externalImages = false,
            ),
            style = OutputStyle(tableStyle = TableStyle.Gfm, numberingStyle = NumberingStyle.Decimal, legacyFormatting = true),
        )
    }

    init {
        retention.validate()
        style.validate()
    }
}

/** 整串投影的结果：内容 + 报告。 */
data class DocxConversion(
    val projection: DocxProjection,
    val report: ProjectionReport,
)
