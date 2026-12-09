package docx2md.docx

/** Collects paragraph ordinals and outline evidence during the heading pre-scan. */
internal class NumberedHeadings {
    data class Number(
        val kind: String,
        val rank: Int,
        val ordinal: Int,
        val ancestors: List<Int> = emptyList(),
        val listId: String? = null,
        val needsLayout: Boolean = false,
    ) {
        fun canParent(child: Number): Boolean = rank < child.rank && listId == child.listId &&
            (kind != "decimal" || child.kind != "decimal" || ancestors + ordinal == child.ancestors)

        fun follows(other: Number): Boolean = kind == other.kind && rank == other.rank && listId == other.listId &&
            ancestors == other.ancestors && ordinal > other.ordinal
    }

    data class Layout(val style: String?, val font: Int?, val bold: Boolean, val centered: Boolean)

    private class Candidate(
        val paragraph: Int, val number: Number, val parent: Candidate?, val layout: Layout, val layoutCue: Boolean,
    ) {
        var hasContent = false
        var hasNumberedBody = false
        var hasTable = false
        var hasHeadingChild = false
        var isHeading = false
    }

    private data class SeriesKey(
        val kind: String, val rank: Int, val listId: String?, val ancestors: List<Int>,
        val parent: Int?,
    )

    private class Series(val baseLevel: Int, val sectionLabel: Int?) {
        val candidates = ArrayList<Candidate>()
    }

    private val automaticCounts = HashMap<Pair<String, Int>, Int>()
    private val ancestors = ArrayDeque<Candidate>()
    private val active = HashMap<SeriesKey, Series>()
    private val series = ArrayList<Series>()
    private var last: Candidate? = null
    private var baseLevel = 1
    private var explicitNumber: Number? = null
    private var explicitLevel = 1
    private var pendingSectionLabel: Int? = null

    fun automaticNumber(id: String, level: Int): Number {
        val key = id to level
        val ordinal = (automaticCounts[key] ?: 0) + 1
        automaticCounts[key] = ordinal
        return Number("automatic", level, ordinal, listId = id, needsLayout = true)
    }

    fun explicitHeading(level: Int, number: Number?) {
        baseLevel = (level + 1).coerceAtMost(6)
        explicitLevel = level
        explicitNumber = number
        ancestors.clear()
        active.clear()
        last = null
        pendingSectionLabel = null
    }

    fun numberedParagraph(number: Number?, prose: Boolean) {
        if (prose && number != null) {
            // A section can start with a numbered clause instead of an unnumbered paragraph.
            ancestors.lastOrNull { it.number.canParent(number) || it.number.kind == "条" && number.listId != null }?.let { parent ->
                parent.hasContent = true
                if (number.listId != null) parent.hasNumberedBody = true
            }
        }
        last = null
        pendingSectionLabel = null
    }

    fun unnumberedParagraph(prose: Boolean, sectionLabel: Int?) {
        if (prose) last?.hasContent = true
        pendingSectionLabel = sectionLabel
    }

    fun table() {
        last?.hasTable = true
        last?.hasContent = true
        pendingSectionLabel = null
    }

    fun candidate(paragraph: Int, number: Number, layout: Layout, layoutCue: Boolean) {
        while (ancestors.isNotEmpty() && !ancestors.last().number.canParent(number)) ancestors.removeLast()
        val parent = ancestors.lastOrNull()
        val sectionLabel = pendingSectionLabel
        pendingSectionLabel = null
        val key = SeriesKey(number.kind, number.rank, number.listId, number.ancestors, parent?.paragraph)
        val previous = active[key]
        val current = if (previous != null && previous.candidates.last().number.ordinal + 1 == number.ordinal) {
            previous
        } else {
            val anchor = explicitNumber
            val followsExplicitNumber = anchor != null && number.follows(anchor)
            val firstLevel = if (followsExplicitNumber) explicitLevel else baseLevel
            val possibleSectionLabel = sectionLabel.takeIf {
                !followsExplicitNumber && parent == null && baseLevel in 2..5 && number.listId != null &&
                    number.rank == 0 && layout.bold && layoutCue
            }
            Series(firstLevel, possibleSectionLabel).also {
                active[key] = it
                series.add(it)
            }
        }
        val candidate = Candidate(paragraph, number, parent, layout, layoutCue)
        current.candidates.add(candidate)
        ancestors.addLast(candidate)
        last = candidate
    }

    fun decisions(cancellation: CancellationCheck): Map<Int, HeadingInference.Decision> {
        // Child series are created after their parent series. A verified child can supply
        // the content evidence for a parent that opens directly with a subsection.
        for (siblings in series.asReversed()) {
            cancellation.check()
            val candidates = siblings.candidates
            if (candidates.size < 2) continue
            val supported = candidates.count { it.hasContent || it.hasHeadingChild }
            val layout = candidates.first().layout
            val consistent = supported == candidates.size && candidates.all {
                it.layout == layout && (!it.number.needsLayout || it.layoutCue || it.hasHeadingChild)
            }
            val boldManualSections = candidates.size >= 3 && supported * 3 >= candidates.size * 2 && candidates.all {
                it.number.listId == null && it.layout.bold && it.layout.style == layout.style && it.layout.centered == layout.centered
            }
            if (!consistent && !boldManualSections && !candidates.all { it.hasTable }) continue
            for (candidate in siblings.candidates) {
                candidate.isHeading = true
                candidate.parent?.hasHeadingChild = true
            }
        }
        val decisions = HashMap<Int, HeadingInference.Decision>()
        for (siblings in series) {
            cancellation.check()
            // A label such as “Agreed Terms:” introduces a group only when the list
            // below it contains independently verified sections with numbered prose.
            val sectionLabel = siblings.sectionLabel?.takeIf {
                siblings.candidates.count { it.isHeading && it.hasNumberedBody && it.layout.bold && it.layoutCue } >= 2
            }
            if (sectionLabel != null) decisions[sectionLabel] = HeadingInference.Decision(siblings.baseLevel, 0.80)
            for (candidate in siblings.candidates) {
                if (!candidate.isHeading) continue
                var parent = candidate.parent
                while (parent != null && !parent.isHeading) parent = parent.parent
                val parentLevel = parent?.let { decisions[it.paragraph]?.level }
                val level = parentLevel?.plus(1) ?: siblings.baseLevel + if (sectionLabel == null) 0 else 1
                decisions[candidate.paragraph] = HeadingInference.Decision(level.coerceAtMost(6), 0.80)
            }
        }
        return decisions
    }

    companion object {
        private const val CHINESE_NUMBER = "[零〇一二两兩三四五六七八九十百]{1,8}"
        private val chapter = Regex("^第($CHINESE_NUMBER|[0-9]{1,6})([篇部卷章节節条條])")
        private val chinese = Regex("^($CHINESE_NUMBER)、")
        private val chineseParen = Regex("^[（(]($CHINESE_NUMBER)[）)]")
        private val dotted = Regex("^([0-9]{1,6}(?:[.．][0-9]{1,6}){1,5})(?:[、.．]\\s*|\\s+|(?=\\p{IsHan}))")
        private val decimal = Regex("^([0-9]{1,6})[.．、)）]\\s*(?![0-9])")
        private val decimalParen = Regex("^[（(]([0-9]{1,6})[）)]")

        fun manualNumber(text: String): Number? {
            val normalized = if (text.any { it in '０'..'９' }) {
                buildString(text.length) {
                    for (ch in text) append(if (ch in '０'..'９') '0' + (ch - '０') else ch)
                }
            } else text
            chapter.find(normalized)?.let { match ->
                val unit = when (val value = match.groupValues[2]) {
                    "節" -> "节"
                    "條" -> "条"
                    else -> value
                }
                val rank = when (unit) {
                    "章" -> 1
                    "节" -> 2
                    "条" -> 3
                    else -> 0
                }
                return number(match, normalized, unit, rank)
            }
            chinese.find(normalized)?.let { return number(it, normalized, "chinese", 4) }
            chineseParen.find(normalized)?.let { return number(it, normalized, "chineseParen", 5) }
            dotted.find(normalized)?.let { match ->
                val path = match.groupValues[1].split('.', '．').map(String::toInt)
                if (!hasTitleText(normalized, match.range.last + 1)) return null
                return Number("decimal", path.size + 5, path.last(), path.dropLast(1))
            }
            decimal.find(normalized)?.let { return number(it, normalized, "decimal", 6, needsLayout = true) }
            decimalParen.find(normalized)?.let { return number(it, normalized, "decimalParen", 12, needsLayout = true) }
            return null
        }

        fun possibleTitle(text: String): Boolean = text.length in 1..120 && '\n' !in text &&
            text.last() !in "。！？.!?；;：:" && text.any(Char::isLetterOrDigit)

        private fun hasTitleText(text: String, from: Int): Boolean = text.substring(from).any(Char::isLetter)

        private fun number(match: MatchResult, text: String, kind: String, rank: Int, needsLayout: Boolean = false): Number? {
            if (!hasTitleText(text, match.range.last + 1)) return null
            val digits = match.groupValues[1]
            val ordinal = digits.toIntOrNull() ?: chineseOrdinal(digits)
            return ordinal.takeIf { it > 0 }?.let { Number(kind, rank, it, needsLayout = needsLayout) }
        }

        private fun chineseOrdinal(text: String): Int {
            var total = 0
            var digit = 0
            for (char in text) {
                when (char) {
                    '百', '十' -> {
                        total += digit.coerceAtLeast(1) * (if (char == '百') 100 else 10)
                        digit = 0
                    }
                    '〇' -> digit = 0
                    '两', '兩' -> digit = 2
                    else -> digit = "零一二三四五六七八九".indexOf(char)
                }
            }
            return total + digit
        }
    }
}
