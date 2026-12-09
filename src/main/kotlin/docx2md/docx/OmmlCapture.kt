package docx2md.docx

import docx2md.Docx2MdMessages
import docx2md.markdown.BoundedMarkdown
import org.xmlpull.v1.XmlPullParser

/** 只缓存当前公式。外层仍用同一 XML 事件流检查结构、深度和取消。 */
internal class OmmlCapture(
    rootName: String,
    private val budget: Budget,
    val visible: Boolean,
    private val runVisible: (RunProperties?) -> Boolean,
) {
    class RunProperties {
        var styleId: String? = null
        var vanish: Boolean? = null
        var webHidden: Boolean? = null
    }

    val display = rootName == "oMathPara"
    private val root = Element(rootName)
    private val stack = ArrayDeque<Element?>().apply { addLast(root) }
    private var size = 1
    private var chars = 0
    private var unsupported = false
    private var runPropertiesDepth = -1
    private var runProperties: RunProperties? = null

    fun start(parser: XmlPullParser) {
        if (runPropertiesDepth >= 0) {
            if (runPropertiesDepth == stack.size && parser.namespace.isWordNamespace()) {
                val value = parser.getAttributeValue(parser.namespace, "val") ?: parser.getAttributeValue("", "val")
                val hidden = value?.lowercase() !in setOf("0", "off", "false")
                when (parser.name) {
                    "rStyle" -> runProperties?.styleId = value
                    "vanish" -> runProperties?.vanish = hidden
                    "webHidden" -> runProperties?.webHidden = hidden
                }
            }
            stack.addLast(null)
            return
        }
        val parent = stack.last()
        if (!visible || parent == null || unsupported) {
            stack.addLast(null)
            return
        }
        val name = parser.name
        val word = parser.namespace.isWordNamespace()
        if (word && name in IGNORED_WORD_ELEMENTS) {
            if (name == "rPr" && parent.name == "r") {
                runPropertiesDepth = stack.size + 1
                runProperties = RunProperties().also { parent.runProperties = it }
            }
            stack.addLast(null)
            return
        }
        if (!parser.namespace.isMathNamespace() && !(word && name in WORD_TEXT_ELEMENTS)) {
            unsupported = true
            stack.addLast(null)
            return
        }
        if (++size > budget.maxSegmentsPerParagraph) overLimit()
        val value = parser.getAttributeValue(parser.namespace, "val") ?: parser.getAttributeValue("", "val")
        val element = Element(name, value)
        parent.children.add(element)
        stack.addLast(element)
    }

    fun text(value: String) {
        val node = stack.last()
        if (!visible || unsupported || node?.name != "t") return
        if (value.length > budget.maxTextPerParagraph - chars) overLimit()
        chars += value.length
        val text = node.text ?: StringBuilder().also { node.text = it }
        text.append(value)
    }

    /** 返回 true 表示已经读完最外层公式。 */
    fun end(): Boolean {
        if (stack.size == runPropertiesDepth) {
            runPropertiesDepth = -1
            runProperties = null
        }
        stack.removeLast()
        return stack.isEmpty()
    }

    fun toLatex(): String? {
        if (unsupported) return null
        val out = BoundedMarkdown(budget.maxProjectionBytes)
        return try {
            Latex(out, runVisible).write(root)
            out.toString().takeUnless { it.isBlank() }
        } catch (_: UnsupportedFormula) {
            null
        }
    }

    private fun overLimit(): Nothing =
        throw DocumentException("document_too_complex", Docx2MdMessages.DOCX_PARAGRAPH_OVER_LIMIT)

    private class Element(val name: String, val value: String? = null) {
        val children = ArrayList<Element>()
        var text: StringBuilder? = null
        var runProperties: RunProperties? = null

        fun children(name: String): List<Element> = children.filter { it.name == name }
        fun child(name: String): Element? = children.firstOrNull { it.name == name }
        fun required(name: String): Element = child(name) ?: throw UnsupportedFormula()
        fun value(name: String): String? = child(name)?.value

        fun flag(name: String): Boolean {
            val property = child(name) ?: return false
            return property.value !in setOf("0", "off", "false")
        }
    }

    private class UnsupportedFormula : Exception(null, null, false, false)

    private class Latex(private val out: BoundedMarkdown, private val runVisible: (RunProperties?) -> Boolean) {
        fun write(node: Element) {
            when (node.name) {
                "oMathPara" -> writeSeparated(node.children("oMath"), "\\quad ")
                "oMath", "num", "den", "e", "deg", "sub", "sup", "fName", "lim" -> node.children.forEach(::write)
                "r" -> if (runVisible(node.runProperties)) node.children.forEach(::write)
                "t" -> node.text?.forEach(::writeText)
                "rPr", "argPr", "ctrlPr" -> Unit
                "f" -> writeFraction(node)
                "rad" -> writeRadical(node)
                "sSub", "sSup", "sSubSup" -> writeScript(node)
                "d" -> writeDelimiters(node)
                "nary" -> writeNary(node)
                "func" -> writeFunction(node)
                "acc" -> writeAccent(node)
                "bar" -> writeBar(node)
                "limLow" -> writeLimit(node, "\\underset")
                "limUpp" -> writeLimit(node, "\\overset")
                "eqArr" -> writeEnvironment("gathered") { writeSeparated(node.children("e"), "\\\\") }
                "m" -> writeEnvironment("matrix") { writeSeparated(node.children("mr"), "\\\\") }
                "mr" -> writeSeparated(node.children("e"), "&")
                else -> throw UnsupportedFormula()
            }
        }

        private fun writeFraction(node: Element) {
            val type = node.child("fPr")?.value("type")
            when (type) {
                null, "bar" -> out.append("\\frac")
                "noBar" -> out.append("\\genfrac{}{}{0pt}{}")
                else -> throw UnsupportedFormula()
            }
            group(node.required("num"))
            group(node.required("den"))
        }

        private fun writeRadical(node: Element) {
            val degree = node.child("deg")
            out.append("\\sqrt")
            if (node.child("radPr")?.flag("degHide") != true && degree != null && degree.children.isNotEmpty()) {
                out.append("[{")
                write(degree)
                out.append("}]")
            }
            group(node.required("e"))
        }

        private fun writeScript(node: Element) {
            group(node.required("e"))
            if (node.name != "sSup") subscript(node.required("sub"))
            if (node.name != "sSub") superscript(node.required("sup"))
        }

        private fun writeDelimiters(node: Element) {
            val properties = node.child("dPr")
            val left = delimiter(properties?.value("begChr") ?: "(")
            val right = delimiter(properties?.value("endChr") ?: ")")
            val separator = delimiter(properties?.value("sepChr") ?: "|")
            out.append("\\left").append(left).append(' ')
            writeSeparated(node.children("e"), "\\middle" + separator + " ")
            out.append("\\right").append(right).append(' ')
        }

        private fun writeNary(node: Element) {
            val properties = node.child("naryPr")
            val symbol = properties?.value("chr") ?: "∫"
            out.append(NARY[symbol] ?: throw UnsupportedFormula())
            when (properties?.value("limLoc")) {
                "undOvr" -> out.append("\\limits")
                "subSup" -> out.append("\\nolimits")
            }
            if (properties?.flag("subHide") != true) node.child("sub")?.let(::subscript)
            if (properties?.flag("supHide") != true) node.child("sup")?.let(::superscript)
            out.append(' ')
            write(node.required("e"))
        }

        private fun writeFunction(node: Element) {
            out.append("\\operatorname")
            group(node.required("fName"))
            out.append(' ')
            write(node.required("e"))
        }

        private fun writeAccent(node: Element) {
            val char = node.child("accPr")?.value("chr") ?: "\u0302"
            out.append(ACCENTS[char] ?: throw UnsupportedFormula())
            group(node.required("e"))
        }

        private fun writeBar(node: Element) {
            out.append(when (node.child("barPr")?.value("pos")) {
                "bot" -> "\\underline"
                "top", null -> "\\overline"
                else -> throw UnsupportedFormula()
            })
            group(node.required("e"))
        }

        private fun writeLimit(node: Element, macro: String) {
            out.append(macro)
            group(node.required("lim"))
            group(node.required("e"))
        }

        private fun writeSeparated(elements: List<Element>, separator: String) {
            if (elements.isEmpty()) throw UnsupportedFormula()
            elements.forEachIndexed { index, element ->
                if (index > 0) out.append(separator)
                write(element)
            }
        }

        private fun writeEnvironment(name: String, content: () -> Unit) {
            out.append("\\begin{").append(name).append('}')
            content()
            out.append("\\end{").append(name).append('}')
        }

        private fun subscript(node: Element) {
            out.append('_')
            group(node)
        }

        private fun superscript(node: Element) {
            out.append('^')
            group(node)
        }

        private fun group(node: Element) {
            out.append('{')
            write(node)
            out.append('}')
        }

        private fun delimiter(value: String): String = when (value) {
            "" -> "."
            "(", ")", "[", "]", "/" -> value
            "{" -> "\\{"
            "}" -> "\\}"
            "⟨", "〈", "<" -> "\\langle"
            "⟩", "〉", ">" -> "\\rangle"
            "|" -> "\\vert"
            "‖", "∥" -> "\\Vert"
            else -> throw UnsupportedFormula()
        }

        private fun writeText(char: Char) {
            when (char) {
                '\\' -> out.append("\\backslash{}")
                '<' -> out.append("\\lt{}")
                '>' -> out.append("\\gt{}")
                '|' -> out.append("\\vert{}")
                '$' -> out.append("\\text{\\textdollar}")
                '^' -> out.append("\\textasciicircum{}")
                '~' -> out.append("\\sim{}")
                '\u0060' -> out.append("\\text{\\textasciigrave}")
                '{', '}', '_', '&', '%', '#' -> out.append('\\').append(char)
                '\t', '\r', '\n' -> out.append(' ')
                else -> out.append(char)
            }
        }
    }

    private companion object {
        val WORD_TEXT_ELEMENTS = setOf("r", "t")
        val IGNORED_WORD_ELEMENTS = setOf("rPr", "proofErr", "bookmarkStart", "bookmarkEnd")
        val ACCENTS = mapOf(
            "\u0302" to "\\hat", "\u0303" to "\\tilde", "\u0304" to "\\bar",
            "\u0307" to "\\dot", "\u0308" to "\\ddot", "\u20d7" to "\\vec",
            "\u0300" to "\\grave", "\u0301" to "\\acute", "\u0306" to "\\breve",
            "\u030c" to "\\check",
        )
        val NARY = mapOf(
            "∑" to "\\sum", "∏" to "\\prod", "∐" to "\\coprod",
            "∫" to "\\int", "∬" to "\\iint", "∭" to "\\iiint", "∮" to "\\oint",
            "⋃" to "\\bigcup", "⋂" to "\\bigcap", "⋁" to "\\bigvee", "⋀" to "\\bigwedge",
            "⨁" to "\\bigoplus", "⨂" to "\\bigotimes", "⨀" to "\\bigodot",
        )
    }
}
