package docx2md.docx

import java.lang.Character.UnicodeScript
import org.xmlpull.v1.XmlPullParser

/** 只识别明确列出的等宽字体，按各字符类别查找直接属性和样式。 */
internal object MonospaceFonts {
    fun read(parser: XmlPullParser): Map<String, Boolean> = buildMap {
        for ((script, theme) in THEMES) {
            val family = parser.getAttributeValue(parser.namespace, script) ?: parser.getAttributeValue("", script)
            val themed = parser.getAttributeValue(parser.namespace, theme) ?: parser.getAttributeValue("", theme)
            if (themed != null) {
                put(script, false)
            } else if (family != null) {
                put(script, family.trim().lowercase() in FAMILIES)
            }
        }
    }

    fun matches(text: String, forceComplex: Boolean, vararg cascade: Map<String, Boolean>): Boolean {
        fun known(script: String): Boolean = cascade.firstNotNullOfOrNull { it[script] } == true
        var offset = 0
        var visible = false
        while (offset < text.length) {
            val point = text.codePointAt(offset)
            offset += Character.charCount(point)
            if (Character.isWhitespace(point)) continue
            visible = true
            if (!known(if (forceComplex) "cs" else scriptFor(point))) return false
        }
        return visible || known(if (forceComplex) "cs" else "ascii")
    }

    private fun scriptFor(point: Int): String {
        if (point < 0x80) return "ascii"
        if (point in 0xff01..0xffef || point in 0x3000..0x303f) return "eastAsia"
        return when (UnicodeScript.of(point)) {
            UnicodeScript.HAN, UnicodeScript.HIRAGANA, UnicodeScript.KATAKANA, UnicodeScript.HANGUL,
            UnicodeScript.BOPOMOFO, UnicodeScript.YI -> "eastAsia"
            UnicodeScript.ARABIC, UnicodeScript.HEBREW, UnicodeScript.SYRIAC, UnicodeScript.THAANA,
            UnicodeScript.DEVANAGARI, UnicodeScript.BENGALI, UnicodeScript.GURMUKHI, UnicodeScript.GUJARATI,
            UnicodeScript.ORIYA, UnicodeScript.TAMIL, UnicodeScript.TELUGU, UnicodeScript.KANNADA,
            UnicodeScript.MALAYALAM, UnicodeScript.THAI, UnicodeScript.LAO, UnicodeScript.KHMER,
            UnicodeScript.MYANMAR, UnicodeScript.TIBETAN -> "cs"
            else -> "hAnsi"
        }
    }

    private val THEMES = mapOf("ascii" to "asciiTheme", "hAnsi" to "hAnsiTheme", "eastAsia" to "eastAsiaTheme", "cs" to "cstheme")
    private val FAMILIES = setOf(
        "consolas", "courier", "courier new", "cascadia code", "cascadia mono", "lucida console",
        "menlo", "monaco", "sf mono", "andale mono", "dejavu sans mono", "liberation mono",
        "source code pro", "jetbrains mono", "fira code", "fira mono", "droid sans mono",
        "noto sans mono", "ibm plex mono", "ubuntu mono", "pt mono", "roboto mono", "inconsolata",
        "nsimsun", "新宋体",
        "sarasa mono sc", "sarasa mono tc", "更纱黑体 mono sc", "更紗黑體 mono tc",
    )
}
