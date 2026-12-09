package docx2md.docx

internal val numberPlaceholder = Regex("%([1-9])")
internal val numberFormats = setOf(null, "decimal", "decimalZero", "upperRoman", "lowerRoman", "upperLetter", "lowerLetter", "none")

/** Null indicates a value the format cannot express within the label budget. */
internal fun listNumber(value: Long, format: String?, limit: Int): String? = when (format) {
    null, "decimal" -> value.toString()
    "decimalZero" -> value.toString().let { if (value in 1..9) "0$it" else it }
    "none" -> ""
    "upperRoman", "lowerRoman" -> roman(value)?.let { if (format == "lowerRoman") it.lowercase() else it }
    "upperLetter", "lowerLetter" -> {
        if (value < 1 || (value - 1) / 26 + 1 > limit) null
        else {
            val base = if (format == "lowerLetter") 'a' else 'A'
            (base + ((value - 1) % 26).toInt()).toString().repeat(((value - 1) / 26 + 1).toInt())
        }
    }
    else -> null
}

private fun roman(value: Long): String? {
    if (value !in 1..3999) return null
    var remainder = value.toInt()
    return buildString {
        for ((number, mark) in romanDigits) {
            while (remainder >= number) {
                append(mark)
                remainder -= number
            }
        }
    }
}

private val romanDigits = listOf(
    1000 to "M", 900 to "CM", 500 to "D", 400 to "CD", 100 to "C", 90 to "XC", 50 to "L",
    40 to "XL", 10 to "X", 9 to "IX", 5 to "V", 4 to "IV", 1 to "I",
)
