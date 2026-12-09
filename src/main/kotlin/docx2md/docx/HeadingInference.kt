package docx2md.docx

import kotlin.math.abs

/** 使用字号分布和版式评分推断标题。字号统计按字符数加权。 */
internal class HeadingInference(private val defaultFontHalfPoints: Int?) {
    private val fontCounts = HashMap<Int, Long>()
    private var paragraphs = 0
    private var characters = 0L

    data class Typography(val characters: Int, val fontHalfPoints: Int?, val bold: Boolean)
    data class Decision(val level: Int, val confidence: Double)

    fun record(visibleCharacters: Int, fontHalfPoints: Int?) {
        if (visibleCharacters == 0) return
        paragraphs++
        characters += visibleCharacters
        if (fontHalfPoints != null) {
            fontCounts[fontHalfPoints] = (fontCounts[fontHalfPoints] ?: 0) + visibleCharacters
        }
    }

    fun bodyFontHalfPoints(): Int? {
        val measured = fontCounts.values.sum()
        if (measured == 0L || measured * 2 < characters) return null
        if (paragraphs >= 10 && characters >= 100) {
            // 相邻字号落在一个点内视为同一档正文，不串联跨度更大的字号。
            val size = fontCounts.keys.sorted().maxByOrNull { center -> clusterWeight(center) }
            val minimumWeight = if (paragraphs >= 20 && characters >= 500) measured * 35 else characters * 80
            if (size != null && clusterWeight(size) * 100 >= minimumWeight) {
                return fontCounts.entries.filter { abs(it.key - size) <= 1 }
                    .maxWithOrNull(compareBy({ it.value }, { -it.key }))?.key
            }
        }
        val default = defaultFontHalfPoints ?: return null
        if (paragraphs < 10 || characters < 250) return null
        val nearDefault = fontCounts.filterKeys { abs(it - default) <= 2 }.values.sum()
        return default.takeIf { nearDefault * 100 >= measured * 60 }
    }

    private fun clusterWeight(center: Int): Long =
        (fontCounts[center - 1] ?: 0) + (fontCounts[center] ?: 0) + (fontCounts[center + 1] ?: 0)

    companion object {
        fun infer(
            text: String,
            type: Typography,
            baseline: Int,
            keepNext: Boolean,
            spacingBefore: Int,
            centered: Boolean,
        ): Decision? {
            val length = text.codePointCount(0, text.length)
            if (length !in 1..120 || text.count { it == '\n' } > 2 ||
                text.codePoints().noneMatch(Character::isLetterOrDigit)
            ) return null
            val ratio = (type.fontHalfPoints ?: return null).toDouble() / baseline
            val sizeScore = when {
                ratio >= 1.40 -> 45
                ratio >= 1.25 -> 35
                ratio >= 1.12 -> 25
                else -> return null
            }
            var score = sizeScore
            if (type.bold) score += 15
            if (keepNext) score += 15
            if (spacingBefore >= 120) score += 10
            if (length <= 80) score += 10 else score -= 10
            if (centered) score += when {
                ratio >= 1.55 -> 15
                type.bold -> 10
                else -> 5
            }
            if (text.last() in "。！？.!?；;") score -= 20
            if (score < 70) return null
            val level = when {
                ratio >= 1.55 -> 1
                ratio >= 1.40 -> 2
                ratio >= 1.25 -> 3
                else -> 4
            }
            return Decision(level, (score / 100.0).coerceAtMost(1.0))
        }
    }
}
