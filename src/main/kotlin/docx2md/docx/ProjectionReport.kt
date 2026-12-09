package docx2md.docx

/**
 * 已产生的外部副作用（[docs/06](../docs/06-event-stream.md) §5.7 契约 4）。
 *
 * 失败时调用方据此清理：`imagesMaterialized` 是**唯一**能得知"哪些图片已经落盘"的信息来源——
 * 库不知道图片落在哪个目录，也不应与文件系统耦合。
 */
data class PartialOutputInfo(
    val blocksWritten: Int = 0,
    val bytesWritten: Long = 0,
    /** 已成功交给 ImageResolver 落盘的图片 ID。 */
    val imagesMaterialized: List<String> = emptyList(),
) {
    companion object {
        val Empty = PartialOutputInfo()
    }
}

/** 部分输出策略（§5.7 契约 5）。 */
enum class PartialOutput {
    /** 默认：抛 [DocumentException]，已写出内容视为无效。 */
    Reject,

    /**
     * 显式选择：不抛异常，返回 `complete = false` 的报告。
     *
     * 语义是"保留已完成部分并停止"，不是"跳过错误继续"——畸形 XML 之后没有可信的剩余内容。
     */
    Allow,
}

/** 停止原因（§5.7 契约 6）。取消不在其中：取消恒以 `CancellationException` 传播，不进入报告。 */
enum class StopReason {
    BudgetExceeded,
    InvalidXml,
    IoFailure,
    UnsupportedFeature,
}

/**
 * 被**静默丢弃**的内容类别（[docs/04](../docs/04-optimization.md) C1：丢弃必须可观测）。
 *
 * 只统计"输出里完全不留痕迹"的情况。以占位符出现的缺失内容归 [WarningCode]：它可见，
 * 不属于"调用方完全无法察觉"的损失。
 */
enum class DroppedKind {
    /** `w:del` / `w:moveFrom`（[Retention.deletions] = [Keep.Drop]）。 */
    DeletedRevision,

    /** `w:ins` / `w:moveTo`（[Retention.insertions] = [Keep.Drop]）。 */
    InsertedRevision,

    /** `w:vanish` / `w:webHidden`（[Retention.hiddenText] = [Keep.Drop]）。 */
    HiddenText,

    /** 简单域及复杂域的代码（[Retention.fieldInstructions] = false）。 */
    FieldInstruction,

    /** 域结果（[Retention.fieldResults] = [Keep.Drop]）。 */
    FieldResult,

    /** `m:oMath` / `m:oMathPara`（[Retention.math] = [Keep.Drop]）。 */
    Math,

    /** 文本框 / 图表 / OLE / altChunk（[Retention.unsupported] = [Keep.Drop]）。 */
    UnsupportedObject,

    /**
     * 批注（[Retention.comments] = [Keep.Drop]）。
     *
     * 注记引用本身不产生文本，但 `commentRangeStart` 覆盖的正文仍在——这里统计的是
     * **批注这一层信息**的丢失，不是被批注正文的丢失。
     */
    Comment,
    Bookmark,
    FootnoteLink,
    Endnote,
    HeaderFooter,
    Hyperlink,
    LinkFormatting,
    ImageAltText,
    Underline,
    VerticalAlignment,
}

/**
 * 一类静默丢弃的汇总。
 *
 * 不按"行号范围"上报：同一类别通常散落在全文，区间会退化成"第 1 行到第 900 行"这类
 * 无信息量的描述。[firstAtBlock] 给出**首次发生前已写出的块数**，配合流式调用方的
 * 块序号可定位到大致位置，且不依赖解析器的行号（kxml2 的行号以部件为单位、跨部件不可比）。
 */
data class DroppedItem(
    val kind: DroppedKind,
    val count: Int,
    val firstAtBlock: Int,
)

/** 缺失但**可见**的情况：输出里有占位符或降级标记，调用方可据此决定是否重试或提示。 */
enum class WarningCode {
    /** 文本框 / 图表 / OLE / altChunk 以 `［不支持对象］` 占位。 */
    UnsupportedObjectPlaceholder,

    /** 公式以 `［不支持对象］` 占位（未开启 LaTeX 转换）。 */
    MathPlaceholder,

    /** 图片字节无法识别格式，以 `［不支持图片格式］` 占位。 */
    UnsupportedImageFormat,
    /** 已识别的图片未通过校验。 */
    InvalidImage,
    /** 正文含有批注引用，批注正文缺失。 */
    MissingComment,
    /** 正文引用的脚注或尾注条目不存在。 */
    MissingNote,
    /** 嵌套表格已在外层单元格中用行列分隔符展平。 */
    FlattenedNestedTable,
    FlattenedTable,
    UnsupportedSymbol,
    MissingImage,
    ExternalImage,
    ExternalImageOmitted,
    MissingBookmark,
    DuplicateBookmark,
    UnsupportedHyperlink,
    NumberingSimplified,
    LayoutBreak,
    FlattenedTableList,
    HeaderFooterRelocated,
    MissingHeaderFooter,
}

data class Warning(
    val code: WarningCode,
    val count: Int,
)

/** 文档规模统计，供调用方判断解析成本与结果完整性。 */
data class Stats(
    val paragraphs: Int = 0,
    val tables: Int = 0,
    /** 投影出的**去重**图片数（内容寻址 id 数，同图多次引用计一次）。 */
    val images: Int = 0,
    /** 各投影部件累计处理的结构节点数，也是文档级结构节点预算的计数。 */
    val structureNodes: Int = 0,
)

enum class ImageAltSource { Description, Title, Filename }

/** 已写出的推断标题。block 是从 1 开始的输出块序号。 */
data class InferredHeading(val block: Int, val level: Int, val confidence: Double)

/**
 * 投影报告（§5.7 契约 6）。
 *
 * 完整性**靠 [complete]，不靠异常**：即使 `Reject` 模式，也存在"正文写完、脚注失败"的情形——
 * 此时异常会抛，但内容看起来完整，容易误判。
 */
data class ProjectionReport(
    val complete: Boolean,
    val stopReason: StopReason? = null,
    val blocksWritten: Int = 0,
    val bytesWritten: Long = 0L,
    val imagesMaterialized: List<String> = emptyList(),
    /** 被静默丢弃的内容，按类别汇总；仅涵盖转换器已识别的类别。 */
    val dropped: List<DroppedItem> = emptyList(),
    /** 以占位符或降级形态出现的内容。 */
    val warnings: List<Warning> = emptyList(),
    val stats: Stats = Stats(),
    /** 替代文本来源按图片出现次数计数，同一张图片的多处引用可能使用不同文本。 */
    val imageAltSources: Map<ImageAltSource, Int> = emptyMap(),
    val inferredHeadings: List<InferredHeading> = emptyList(),
)
