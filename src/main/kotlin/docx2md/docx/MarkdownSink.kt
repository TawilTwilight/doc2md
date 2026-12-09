package docx2md.docx

/**
 * 流式输出端点（[docs/06](../docs/06-event-stream.md) §5.7 契约 1）。
 *
 * 库保证**每次 [write] 对应一个完整结构块**（段落 / 表格 / 章节标题），绝不在一段或一张表
 * 中途写出。失败时调用方收到的内容总是"若干完整块"，截断点必然落在块边界。
 *
 * 边界说明：库保证的是一次 `write` 调用，不是字节级原子。基于 `OutputStream` 的实现若需
 * 更强的保证，由实现自身负责。
 *
 * 库**不关闭、不 flush** 调用方提供的 sink——flush 失败会与文档错误混淆，调用方无从判断
 * 该重试文档还是重试 IO。
 */
fun interface MarkdownSink {
    fun write(text: CharSequence)

    companion object {
        /** 追加到 [StringBuilder] 的便利实现；不做 flush/close。 */
        fun appending(target: StringBuilder): MarkdownSink = MarkdownSink { target.append(it) }
    }
}
