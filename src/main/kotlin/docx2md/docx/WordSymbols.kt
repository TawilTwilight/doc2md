package docx2md.docx

/** Wingdings: https://alanwood.net/demos/wingdings.html
 * Wingdings 2: https://www.alanwood.net/demos/wingdings-2.html
 * Symbol: https://www.unicode.org/Public/MAPPINGS/VENDORS/ADOBE/symbol.txt
 */
internal fun wordSymbol(font: String?, value: String?): String? {
    val code = value?.takeIf { it.length in 1..4 }?.toIntOrNull(16) ?: return null
    val slot = if (code in 0xf020..0xf0ff) code - 0xf000 else code
    return when {
        font.equals("Wingdings", true) -> wingdings[slot]
        font.equals("Wingdings 2", true) -> wingdings2[slot]
        font.equals("Wingdings 3", true) || font.equals("Webdings", true) -> null
        font.equals("Symbol", true) -> when (slot) {
            in 0x41..0x5a -> "ΑΒΧΔΕΦΓΗΙϑΚΛΜΝΟΠΘΡΣΤΥςΩΞΨΖ"[slot - 0x41].toString()
            in 0x61..0x7a -> "αβχδεφγηιϕκλμνοπθρστυϖωξψζ"[slot - 0x61].toString()
            else -> symbol[slot]
        }
        code in 0x20..0xfffd && code !in 0xd800..0xf8ff && !Character.isISOControl(code) -> code.toChar().toString()
        else -> null
    }
}

private val wingdings = mapOf(
    0x21 to "✏", 0x22 to "✂", 0x28 to "☎", 0x2a to "✉", 0x4a to "☺",
    0x6c to "●", 0x6e to "■", 0x6f to "□", 0xfc to "✔", 0xfd to "☒", 0xfe to "☑",
)
private val wingdings2 = mapOf(
    0x50 to "✓", 0x52 to "☑", 0x53 to "☒", 0x54 to "☒",
    0x9e to "⦿", 0xa0 to "■", 0xa3 to "⬜",
)
private val symbol = mapOf(
    0x22 to "∀", 0x24 to "∃", 0x27 to "∋", 0x2a to "∗", 0x2d to "−", 0x40 to "≅",
    0xa3 to "≤", 0xa5 to "∞", 0xb1 to "±", 0xb4 to "×", 0xb7 to "•", 0xb8 to "÷",
    0xb9 to "≠", 0xba to "≡", 0xb3 to "≥", 0xe5 to "∑", 0xf2 to "∫",
)
