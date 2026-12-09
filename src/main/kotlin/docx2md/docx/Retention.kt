package docx2md.docx

/** 内容保留方式。各选项的适用值见 [Retention]，[ConvertOptions] 在构造时校验。 */
enum class Keep {
    /** 原样保留内容。 */
    Keep,

    /** 丢弃内容，不留痕迹。 */
    Drop,

    /** 丢弃内容，插入稳定占位符（`［不支持对象］`）。 */
    Placeholder,

    /** 保留插入或删除，并添加 CriticMarkup 标记。 */
    Mark,
}

/** 为修订、隐藏文字、批注、域、公式及不支持的对象配置各自的保留策略。 */
data class Retention(
    /** `w:ins` / `w:moveTo` 内的内容。支持 [Keep.Keep]、[Keep.Drop] 和 [Keep.Mark]。 */
    val insertions: Keep = Keep.Keep,

    /** `w:del` / `w:moveFrom` 内的内容。支持 [Keep.Drop]、[Keep.Keep] 和 [Keep.Mark]。 */
    val deletions: Keep = Keep.Drop,

    /** `w:vanish` / `w:webHidden` 标记的隐藏文字。支持 [Keep.Drop] 和 [Keep.Keep]。 */
    val hiddenText: Keep = Keep.Drop,

    /** 批注正文。可用 [Keep.Drop] 或 [Keep.Keep]，保留时在范围末端或单点引用处内联。 */
    val comments: Keep = Keep.Drop,

    /**
     * 简单域的内容或复杂域分隔符后的结果。可用 [Keep.Keep] 或 [Keep.Drop]。
     *
     * 与 [fieldInstructions] 正交：前者管"域算出什么"，后者管"域代码本身"。
     */
    val fieldResults: Keep = Keep.Keep,

    /**
     * 是否将简单域或复杂域的指令保留为文本，例如 `PAGE`。
     *
     * 设为 `true` 时将指令作为普通文本输出。域结果由 [fieldResults] 控制。
     */
    val fieldInstructions: Boolean = false,

    /** `m:oMath` / `m:oMathPara` 公式的保留策略。使用 [Keep.Placeholder] 时，[Features.mathAsLatex] 控制 LaTeX 输出。其余公式使用占位符。 */
    val math: Keep = Keep.Placeholder,

    /**
     * 文本框、图表、OLE 对象及 `w:altChunk` 的输出策略。
     * 支持 [Keep.Placeholder] 和 [Keep.Drop]。
     */
    val unsupported: Keep = Keep.Placeholder,
) {
    internal fun validate() {
        requireOneOf("retention.insertions", insertions, Keep.Keep, Keep.Drop, Keep.Mark)
        requireOneOf("retention.deletions", deletions, Keep.Drop, Keep.Keep, Keep.Mark)
        requireOneOf("retention.hiddenText", hiddenText, Keep.Drop, Keep.Keep)
        requireOneOf("retention.comments", comments, Keep.Drop, Keep.Keep)
        requireOneOf("retention.fieldResults", fieldResults, Keep.Keep, Keep.Drop)
        requireOneOf("retention.math", math, Keep.Placeholder, Keep.Drop)
        requireOneOf("retention.unsupported", unsupported, Keep.Placeholder, Keep.Drop)
    }
}

/**
 * 校验取值在支持集合内。消息里同时给出"实际值"与"支持值"，避免调用方只看到
 * "参数非法"而不知道改哪个方向。
 */
internal fun requireOneOf(name: String, actual: Keep, vararg supported: Keep) {
    require(actual in supported) {
        "$name = $actual 尚未接线；当前支持 ${supported.joinToString(" / ")}"
    }
}
