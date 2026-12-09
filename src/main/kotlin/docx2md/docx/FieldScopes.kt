package docx2md.docx

/** 简单域由 XML 元素限定，复杂域由 begin/separate/end 限定。 */
internal class FieldScopes {
    private class Field(val simpleDepth: Int?, var inResult: Boolean)

    private val active = ArrayDeque<Field>()
    private var resultCount = 0
    val inResult: Boolean get() = resultCount > 0

    fun openSimple(depth: Int) {
        active.addLast(Field(depth, inResult = true))
        resultCount++
    }

    fun closeSimple(depth: Int) {
        val index = active.indexOfLast { it.simpleDepth == depth }
        if (index < 0) return
        while (active.size > index) pop()
    }

    fun marker(type: String?) {
        when (type) {
            "begin" -> active.addLast(Field(null, inResult = false))
            "separate" -> {
                val field = active.lastOrNull() ?: return
                if (field.simpleDepth == null && !field.inResult) {
                    field.inResult = true
                    resultCount++
                }
            }
            "end" -> if (active.lastOrNull()?.let { it.simpleDepth == null } == true) pop()
        }
    }

    private fun pop() {
        if (active.removeLast().inResult) resultCount--
    }
}
