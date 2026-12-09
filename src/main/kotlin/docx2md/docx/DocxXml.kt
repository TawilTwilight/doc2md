package docx2md.docx

import docx2md.Docx2MdMessages
import docx2md.xml.InvalidXmlEncoding
import docx2md.xml.strictXmlReader
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserException
import org.xmlpull.v1.XmlPullParserFactory
import java.io.InputStream
import java.nio.charset.CharacterCodingException

internal fun String?.isWordNamespace(): Boolean =
    this == "http://schemas.openxmlformats.org/wordprocessingml/2006/main" ||
        this == "http://purl.oclc.org/ooxml/wordprocessingml/main"

internal fun String?.isDrawingPropertiesNamespace(): Boolean =
    this == "http://schemas.openxmlformats.org/drawingml/2006/wordprocessingDrawing" ||
        this == "http://purl.oclc.org/ooxml/drawingml/wordprocessingDrawing"

internal fun String?.isDrawingNamespace(): Boolean =
    this == "http://schemas.openxmlformats.org/drawingml/2006/main" ||
        this == "http://purl.oclc.org/ooxml/drawingml/main"

internal fun String?.isMathNamespace(): Boolean =
    this == "http://schemas.openxmlformats.org/officeDocument/2006/math" ||
        this == "http://purl.oclc.org/ooxml/officeDocument/math"

/** 在流式读取中选定单个兼容分支。调用方仍为跳过的节点计入结构预算。 */
internal class MarkupCompatibility {
    private class Alternate(val depth: Int, var selected: Boolean = false)

    private val alternatives = ArrayDeque<Alternate>()
    private var skippedDepth: Int? = null
    val isSkipping: Boolean get() = skippedDepth != null

    fun start(parser: XmlPullParser, depth: Int): Boolean {
        if (isSkipping) return false
        if (parser.namespace != NS) return true
        when (parser.name) {
            "AlternateContent" -> alternatives.addLast(Alternate(depth))
            "Choice", "Fallback" -> {
                val alternate = alternatives.lastOrNull()?.takeIf { it.depth == depth - 1 }
                val supported = parser.name == "Fallback" || supportsChoice(parser)
                if (alternate != null && !alternate.selected && supported) {
                    alternate.selected = true
                } else {
                    skippedDepth = depth
                }
            }
        }
        return false
    }

    fun end(parser: XmlPullParser, depth: Int): Boolean {
        if (isSkipping) {
            if (skippedDepth == depth) skippedDepth = null
            return false
        }
        if (parser.namespace != NS) return true
        if (parser.name == "AlternateContent" && alternatives.lastOrNull()?.depth == depth) alternatives.removeLast()
        return false
    }

    private fun supportsChoice(parser: XmlPullParser): Boolean {
        val prefixes = parser.getAttributeValue("", "Requires")?.trim()?.takeIf(String::isNotEmpty) ?: return false
        return prefixes.split(Regex("\\s+")).all { prefix ->
            val namespace = parser.getNamespace(prefix)
            namespace.isWordNamespace() || namespace.isMathNamespace() ||
                namespace.isDrawingNamespace() || namespace.isDrawingPropertiesNamespace()
        }
    }

    private companion object {
        const val NS = "http://schemas.openxmlformats.org/markup-compatibility/2006"
    }
}

internal fun String?.verticalAlignment(): VerticalAlignment? = when (this) {
    "baseline" -> VerticalAlignment.Baseline
    "subscript" -> VerticalAlignment.Subscript
    "superscript" -> VerticalAlignment.Superscript
    else -> null
}

internal val paragraphBorderEdges = setOf("left", "right", "top", "bottom", "between", "bar", "start", "end")

internal fun String?.isVisibleBorder(): Boolean = this != null && this != "none" && this != "nil"

internal fun String?.fontHalfPoints(): Int? = this?.toIntOrNull()?.takeIf { it in 2..3276 }

internal fun Boolean?.mergeScriptFlag(value: Boolean): Boolean = this == true || value

/** 命名空间感知的 XML 输入，编码由 [strictXmlReader] 校验。 */
internal fun docxParser(input: InputStream): XmlPullParser = XmlPullParserFactory.newInstance().apply {
    isNamespaceAware = true
}.newPullParser().also {
    if (it.getFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL)) it.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
    it.setInput(strictXmlReader(input))
}

/** 序言按 token 读取以检查 DTD，根元素后的正文采用合并文本事件。 */
internal fun XmlPullParser.nextDocxEvent(part: String? = null): Int {
    val prolog = eventType == XmlPullParser.START_DOCUMENT
    while (true) {
        val event = try {
            if (prolog) nextToken() else next()
        } catch (error: XmlPullParserException) {
            throw xmlFailure(part, error)
        }
        when (event) {
            XmlPullParser.DOCDECL, XmlPullParser.ENTITY_REF -> throw DocumentException(
                "document_unsupported_dtd", Docx2MdMessages.DOCX_XML_DOCDECL_FORBIDDEN,
                part = part, line = lineNumber.takeIf { it > 0 }, column = columnNumber.takeIf { it > 0 },
            )
            XmlPullParser.COMMENT, XmlPullParser.PROCESSING_INSTRUCTION, XmlPullParser.IGNORABLE_WHITESPACE ->
                if (!prolog) return event
            else -> return event
        }
    }
}

/**
 * 在部件解析边界包装 XML 异常（[docs/06](06-event-stream.md) §5.3）。
 *
 * XML 结构和编码错误附带部件名。其他读取错误交由调用方处理。
 */
internal fun <T> parseXmlPart(part: String, block: () -> T): T = try {
    block()
} catch (error: XmlPullParserException) {
    throw xmlFailure(part, error)
} catch (error: InvalidXmlEncoding) {
    throw encodingFailure(part, error)
} catch (error: CharacterCodingException) {
    throw encodingFailure(part, error)
}

private fun encodingFailure(part: String, cause: Exception): DocumentException =
    DocumentException("document_invalid", Docx2MdMessages.DOCX_XML_INVALID_ENCODING, cause, part)

/**
 * 把 kxml2 的异常翻译为库错误码。
 *
 * `unresolved: &x;` 表示文档使用了未定义的 DTD 实体——XML 本身合法，是解析器不支持，
 * 归到 `document_invalid` 会误导调用方去检查文件是否损坏，因此单列错误码。
 */
private fun xmlFailure(part: String?, error: XmlPullParserException): DocumentException {
    val unresolvedEntity = error.message?.contains("unresolved", ignoreCase = true) == true
    return DocumentException(
        code = if (unresolvedEntity) "document_unsupported_dtd" else "document_invalid",
        message = if (unresolvedEntity) Docx2MdMessages.DOCX_XML_UNSUPPORTED_DTD else Docx2MdMessages.DOCX_XML_MALFORMED,
        cause = error,
        part = part,
        line = error.lineNumber.takeIf { it > 0 },
        column = error.columnNumber.takeIf { it > 0 },
    )
}
