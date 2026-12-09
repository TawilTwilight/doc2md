package docx2md.docx

import docx2md.Docx2MdMessages
import docx2md.markdown.BoundedMarkdown
import docx2md.markdown.utf8Bytes

/** 批注正文预读为有界纯文本，供正文流式投影按 ID 查找。 */
internal class InlineComments(private val budget: Budget) {
    data class Comment(val author: String?, val text: String)

    private class Entry(val id: Int, val author: String?, val text: BoundedMarkdown) {
        var pendingSpace = false
    }

    private val byId = HashMap<Int, Comment>()
    private var current: Entry? = null
    private var storedBytes = 0L

    operator fun get(id: Int): Comment? = byId[id]

    fun start(id: Int?, author: String?) {
        if (id == null || id in byId) return
        if (author != null && author.length > budget.maxTextPerParagraph) overLimit()
        current = Entry(id, author?.trim()?.takeIf { it.isNotEmpty() }, BoundedMarkdown(budget.maxProjectionBytes))
    }

    fun appendParagraph(pieces: Sequence<String>) {
        val entry = current ?: return
        entry.pendingSpace = entry.text.isNotEmpty()
        for (piece in pieces) {
            for (char in piece) {
                if (char.isWhitespace()) {
                    entry.pendingSpace = entry.text.isNotEmpty()
                    continue
                }
                val length = if (entry.pendingSpace) 2 else 1
                if (length > budget.maxTextPerParagraph - entry.text.length) overLimit()
                if (entry.pendingSpace) entry.text.append(' ')
                entry.text.append(char)
                entry.pendingSpace = false
            }
        }
    }

    fun finish() {
        val entry = current ?: return
        current = null
        val text = entry.text.toString()
        storedBytes += utf8Bytes(entry.author.orEmpty()) + utf8Bytes(text)
        if (storedBytes > budget.maxProjectionBytes) overLimit()
        byId[entry.id] = Comment(entry.author, text)
    }

    private fun overLimit(): Nothing =
        throw DocumentException("document_too_complex", Docx2MdMessages.DOCX_PARAGRAPH_OVER_LIMIT)
}
