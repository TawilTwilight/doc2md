package docx2md.docx

import docx2md.Docx2MdMessages
import docx2md.markdown.ProjectionBudgetExceeded
import docx2md.markdown.projectTable
import docx2md.markdown.utf8Bytes
import java.util.concurrent.CancellationException

/**
 * 从 DOCX 部件流式读取 OOXML，把段落、标题和表格逐块投影为 Markdown。
 * [convert] 将完整块写入接收器。[convertToString] 返回文本、图片引用和报告。
 *
 * 每次调用创建独立的投影会话，投影器实例可并发使用。标题推断（Beta）由 [Features.inferHeadings] 控制。
 */
class DocxProjector(private val pkg: DocxPackage) {

    /**
     * 便利入口：整串投影，返回 (markdown, images)。等价于 [convertToString] 的 projection。
     * 大文档请用 [convert] 流式接口，避免整串驻留内存。
     */
    @Throws(DocumentException::class)
    fun project(cancellation: CancellationCheck = CancellationCheck.None): DocxProjection =
        convertToString(ConvertOptions(cancellation = cancellation)).projection

    /** 整串投影：内容 + 报告。内存由调用方承担。 */
    @Throws(DocumentException::class)
    fun convertToString(options: ConvertOptions = ConvertOptions()): DocxConversion {
        val budget = options.budget ?: pkg.budget
        val builder = StringBuilder()
        val session = ProjectionSession(
            pkg = pkg,
            budget = budget,
            sink = MarkdownSink.appending(builder),
            options = options,
            collectRanges = true,
        )
        val report = execute(session, options)
        return DocxConversion(
            projection = DocxProjection(
                markdown = builder.toString(),
                images = session.images.values.toList(),
                imageSources = session.imageSources(),
                tableRanges = session.writer.tableRanges,
            ),
            report = report,
        )
    }

    /**
     * 流式投影：每个完整块调用一次 [sink.write]（段落 / 表格 / 章节标题）。
     *
     * 库不关闭、不 flush sink；失败时按 [ConvertOptions.partialOutput] 决定抛错或返回
     * `complete = false` 的报告。取消恒以 `CancellationException` 传播，两种模式一致。
     */
    @Throws(DocumentException::class)
    fun convert(sink: MarkdownSink, options: ConvertOptions = ConvertOptions()): ProjectionReport {
        val budget = options.budget ?: pkg.budget
        val session = ProjectionSession(
            pkg = pkg,
            budget = budget,
            sink = sink,
            options = options,
            collectRanges = false,
        )
        return execute(session, options)
    }

    private fun execute(session: ProjectionSession, options: ConvertOptions): ProjectionReport {
        try {
            options.cancellation.check()
            DocxPackageReader.openSession(pkg, session.budget).use { opened ->
                session.entrySession = opened
                session.run()
            }
            return session.report(complete = true, stopReason = null)
        } catch (error: ProjectionBudgetExceeded) {
            // BoundedMarkdown 内部异常未在解析层转换时的兜底
            return fail(
                session,
                DocumentException("document_too_complex", Docx2MdMessages.DOCX_OVER_DEVICE_LIMIT, cause = error),
                options,
            )
        } catch (error: SinkFailure) {
            return fail(
                session,
                DocumentException("document_io", Docx2MdMessages.DOCX_SINK_FAILED, cause = error.cause),
                options,
            )
        } catch (error: DocumentException) {
            return fail(session, error, options)
        } catch (error: java.io.IOException) {
            return fail(
                session,
                DocumentException("document_io", Docx2MdMessages.DOCX_IO_FAILED, cause = error),
                options,
            )
        }
    }

    private fun fail(
        session: ProjectionSession,
        error: DocumentException,
        options: ConvertOptions,
    ): ProjectionReport = when (options.partialOutput) {
        // 已写出内容视为无效，但副作用计数必须随异常交给调用方
        PartialOutput.Reject -> throw error.withPartial(session.partial())
        PartialOutput.Allow -> session.report(complete = false, stopReason = error.stopReason())
    }

    companion object {

        /** 返回指定内容 ID 的图片占位符。 */
        fun imagePlaceholder(id: String): String = "［图片：$id］"

        /**
         * 按 [imageSources] 中的内容 ID 读取图片。ID 由 `docimg_` 和 SHA-256 的前 32 个十六进制字符组成。
         * 同一内容 ID 对应多个部件时，读取投影中首次出现的部件。
         */
        @Throws(DocumentException::class)
        fun readImage(pkg: DocxPackage, id: String, imageSources: Map<String, DocxImageSource>): DocxImagePayload =
            DocxPackageReader.openSession(pkg).use { session -> readImage(pkg, session, id, imageSources) }

        /**
         * 按 [ids] 的顺序逐张交付已验证的媒体，整批读取共享一个包快照。回调异常原样传播。
         * 回调可立即处理图片，库无需同时保留所有媒体字节。
         */
        @Throws(DocumentException::class)
        fun readImages(
            pkg: DocxPackage,
            ids: Iterable<String>,
            imageSources: Map<String, DocxImageSource>,
            consume: (DocxImagePayload) -> Unit,
        ) {
            val iterator = ids.iterator()
            if (!iterator.hasNext()) return
            DocxPackageReader.openSession(pkg).use { session ->
                while (iterator.hasNext()) {
                    consume(readImage(pkg, session, iterator.next(), imageSources))
                }
            }
        }

        private fun readImage(
            pkg: DocxPackage,
            session: DocxPackageReader.EntrySession,
            id: String,
            imageSources: Map<String, DocxImageSource>,
        ): DocxImagePayload {
            val source = imageSources[id]
                ?: throw DocumentException("document_image_not_found", Docx2MdMessages.DOCX_IMAGE_NOT_FOUND)
            val bytes = try {
                session.entryBytes(source.target, pkg.budget.maxMediaBytes)
            } catch (error: DocumentException) {
                if (error.code != "document_invalid") throw error
                throw DocumentException("document_image_not_found", Docx2MdMessages.DOCX_IMAGE_NOT_FOUND, cause = error)
            } catch (error: java.io.IOException) {
                throw DocumentException("document_io", Docx2MdMessages.DOCX_IO_FAILED, cause = error, part = source.target)
            }
            if (id != "docimg_" + sha256Hex(bytes).take(32)) {
                throw DocumentException("document_image_not_found", Docx2MdMessages.DOCX_IMAGE_NOT_FOUND)
            }
            val sniff = ImageFormats.sniff(bytes)
            val reference = DocumentImageReference(
                id = id,
                order = 0,
                mimeType = sniff?.let { mimeOf(it.format) } ?: source.mimeType,
                size = bytes.size.toLong(),
                sourceName = source.target.substringAfterLast('/'),
            )
            return DocxImagePayload(reference, bytes)
        }
    }
}

/** sink 自身抛错：与文档错误区分，供上层归为 `IoFailure`。 */
internal class SinkFailure(cause: Throwable) : Exception(cause)

/** 错误码 → 停止原因。取消不在此列（它以 `CancellationException` 传播，不进入报告）。 */
private fun DocumentException.stopReason(): StopReason = when {
    code == "document_io" -> StopReason.IoFailure
    code.startsWith("document_too_") -> StopReason.BudgetExceeded
    code == "document_invalid" || code == "document_unsupported_dtd" ||
        code == "document_encrypted_or_unsupported" -> StopReason.InvalidXml
    else -> StopReason.UnsupportedFeature
}

/**
 * 按完整块写入 Markdown，统计输出字节并记录表格范围。
 * 块间空行附在后一块开头。写入失败时，已完成的输出以最后一个完整块结束。
 */
internal class ProjectionWriter(
    private val sink: MarkdownSink,
    private val budget: Budget,
    private val collectRanges: Boolean,
) {
    val tableRanges = mutableListOf<IntRange>()

    var blocksWritten = 0
        private set
    var bytesWritten = 0L
        private set
    val remainingBlockBytes: Long
        get() {
            val separator = if (started) 2L else 0L
            val section = pendingSection?.let { utf8Bytes(it) + 5L } ?: 0L
            return (budget.maxProjectionBytes - bytesWritten - separator - section).coerceAtLeast(0)
        }

    private var charsWritten = 0
    private var started = false
    private var previousQuote = false
    private var pendingSection: String? = null

    fun writeParagraph(value: String, quote: Boolean = false) {
        if (value.isBlank()) {
            breakQuote()
            return
        }
        writePendingSection()
        val block = if (quote) value.lineSequence().joinToString("\n") { if (it.isBlank()) ">" else "> $it" } else value
        val prefix = when {
            !started -> ""
            previousQuote && quote -> "\n>\n"
            else -> "\n\n"
        }
        emit(prefix + block)
        previousQuote = quote
    }

    fun writeSection(title: String) = writeParagraph("## $title")

    fun writeSectionWhenNonEmpty(title: String, project: () -> Unit) {
        pendingSection = title
        try {
            project()
        } finally {
            pendingSection = null
        }
    }

    fun breakQuote() {
        previousQuote = false
    }

    private fun writePendingSection() {
        val title = pendingSection ?: return
        pendingSection = null
        writeSection(title)
    }

    fun writeTable(table: TableBuilder) {
        if (table.rows.isEmpty()) return
        val rendered = projectTable(table.outputRows, table.width, budget.maxBytesPerTable, trailingNewline = false) { out, row, column ->
            row.getOrNull(column)?.let(out::append)
        }
        writeRenderedTable(rendered)
    }

    fun writeRenderedTable(rendered: String) {
        if (rendered.isBlank()) return
        writePendingSection()
        val start = charsWritten + if (started) 2 else 0
        writeParagraph(rendered)
        if (collectRanges) tableRanges += start until charsWritten
    }

    private fun emit(block: String) {
        val bytes = utf8Bytes(block)
        // 写前闸门：相对于 sink 是写前（相对 String 是分配后，由 L2 段落预算兜住峰值）
        if (bytesWritten + bytes > budget.maxProjectionBytes) {
            throw DocumentException("document_too_complex", Docx2MdMessages.DOCX_OVER_DEVICE_LIMIT)
        }
        try {
            sink.write(block)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            throw SinkFailure(error)
        }
        bytesWritten += bytes
        charsWritten += block.length
        blocksWritten++
        started = true
    }
}
