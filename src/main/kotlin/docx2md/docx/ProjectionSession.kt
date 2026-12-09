package docx2md.docx

import docx2md.Docx2MdMessages
import docx2md.markdown.BoundedMarkdown
import docx2md.markdown.ProjectionBudgetExceeded
import docx2md.markdown.minimumTableBytes
import docx2md.markdown.utf8Bytes
import org.xmlpull.v1.XmlPullParser
import java.security.MessageDigest
import java.util.concurrent.CancellationException

/**
 * 单次投影的全部可变状态（[docs/06](../docs/06-event-stream.md) §5.5）。
 *
 * 每次 [DocxProjector.convert] / [DocxProjector.convertToString] 新建一个实例，因此
 * 取消信号、图片表、编号计数器天然按调用隔离，实例可安全地并发/嵌套使用。
 */
internal class ProjectionSession(
    val pkg: DocxPackage,
    val budget: Budget,
    sink: MarkdownSink,
    private val options: ConvertOptions,
    collectRanges: Boolean,
) {

    private val retention: Retention = options.retention
    private val features: Features = options.features
    private val outputStyle: OutputStyle = options.style
    private val cancellation: CancellationCheck = options.cancellation
    private val markRevisions = retention.insertions == Keep.Mark || retention.deletions == Keep.Mark
    private val footnoteParts = if (features.footnoteAnchors) pkg.anchoredFootnoteParts else pkg.footnoteParts
    private val noteReferences = HashMap<NoteKind, LinkedHashSet<Int>>()
    private val headers = LinkedHashSet<String>()
    private val footers = LinkedHashSet<String>()
    private val resolvedStyles = HashMap<String, DocxStyle>()
    private val styleListLevels by lazy {
        val levels = HashMap<String, MutableMap<String, Int>>()
        for ((key, definition) in pkg.numbering) {
            val styleId = definition.paragraphStyleId ?: continue
            val (numId, level) = key
            if (level in 0..MAX_LIST_LEVEL) {
                levels.getOrPut(numId, ::HashMap).merge(styleId, level, ::minOf)
            }
        }
        levels
    }
    private var bodyFontHalfPoints: Int? = null
    private var numberedHeadings: Map<Int, HeadingInference.Decision> = emptyMap()
    private var inferredListSection: ListSection? = null
    private var adjacentCenteredParagraphs: Set<Int> = emptySet()
    private var formCoverEnd = 0
    private var firstFormBodyParagraph: Int? = null
    private var inlineComments: InlineComments? = null
    private val inferredHeadings = ArrayList<InferredHeading>()

    lateinit var entrySession: DocxPackageReader.EntrySession

    val images = LinkedHashMap<String, DocumentImageReference>()
    private val mediaMeta = LinkedHashMap<String, MediaMeta>()
    private val imagePaths = LinkedHashMap<String, String>()
    private val imageAltSources = LinkedHashMap<ImageAltSource, Int>()
    private var validatedImageBytes = 0L
    private var validatedSvgBytes = 0L
    private val orderedCounters = HashMap<Pair<String, Int>, Long>()

    /** 同一 Markdown 列表内只有首项的序号会被渲染器使用。 */
    private val visibleListLevels = HashMap<Int, NumberedItem>()
    private val listChildIndents = HashMap<Int, String>()

    private var totalSegments = 0
    private var paragraphCount = 0
    private var tableCount = 0
    private var totalStructureNodes = 0

    // 报告：静默丢弃与可见缺失。LinkedHashMap 保证同类只出现一次且顺序稳定（便于快照比对）。
    private val dropCounts = LinkedHashMap<DroppedKind, Int>()
    private val dropFirstBlock = HashMap<DroppedKind, Int>()
    private val warningCounts = LinkedHashMap<WarningCode, Int>()

    val writer = ProjectionWriter(sink, budget, collectRanges)
    private val needsPartIndex = features.hyperlinks || outputStyle.tableStyle != TableStyle.Html

    fun run() {
        var bodyIndex: PartIndex? = null
        if (features.inferHeadings) {
            val headings = HeadingScan(pkg.defaultFontHalfPoints)
            if (needsPartIndex) bodyIndex = PartIndex()
            if (tryMetadataScan { newScan().parsePart(pkg.documentPart, headingScan = headings, inspecting = bodyIndex) }) {
                bodyFontHalfPoints = headings.typography.bodyFontHalfPoints()
                numberedHeadings = headings.numbering.decisions(cancellation)
                adjacentCenteredParagraphs = headings.adjacentCentered
                formCoverEnd = headings.formCoverEnd
                firstFormBodyParagraph = headings.firstFormBodyParagraph
            }
        }
        if (retention.comments == Keep.Keep && pkg.commentParts.isNotEmpty()) {
            val comments = InlineComments(budget)
            val scan = newScan()
            try {
                pkg.commentParts.distinct().forEach { part -> scan.parsePart(part, collectComments = comments) }
            } finally {
                // 批注是独立部件，其节点计入正文投影使用的文档级预算。
                totalStructureNodes = scan.totalStructureNodes
            }
            inlineComments = comments
        }
        parsePart(pkg.documentPart, precomputedIndex = bodyIndex)
        if (headers.isNotEmpty() || footers.isNotEmpty()) {
            if (features.headersFooters) recordWarning(WarningCode.HeaderFooterRelocated)
            else repeat(headers.size + footers.size) { recordDrop(DroppedKind.HeaderFooter) }
        }
        if (features.headersFooters && headers.isNotEmpty()) writer.writeSectionWhenNonEmpty("页眉") { headers.forEach { parsePart(it) } }
        if (features.headersFooters && footers.isNotEmpty()) writer.writeSectionWhenNonEmpty("页脚") { footers.forEach { parsePart(it) } }
        writeNotes(NoteKind.Footnote, footnoteParts, features.footnoteAnchors)
        if (!features.endnotes && pkg.endnoteParts.isNotEmpty() && NoteKind.Endnote !in noteReferences) {
            recordDrop(DroppedKind.Endnote)
        }
        if (features.endnotes) writeNotes(NoteKind.Endnote, pkg.endnoteParts, anchors = true)
    }

    private fun newScan(): ProjectionSession =
        ProjectionSession(pkg, budget, MarkdownSink { error("Metadata scan produced output") }, options, false).also {
            it.entrySession = entrySession
        }

    // The projection pass owns the failure report and can still emit complete blocks before the failure.
    private inline fun tryMetadataScan(scan: () -> Unit): Boolean = try {
        scan()
        true
    } catch (_: DocumentException) {
        false
    } catch (_: java.io.IOException) {
        false
    } catch (_: ProjectionBudgetExceeded) {
        false
    }

    private fun breakList() {
        visibleListLevels.clear()
        listChildIndents.clear()
    }

    private fun writeNotes(kind: NoteKind, parts: List<String>, anchors: Boolean) {
        val references = noteReferences[kind].orEmpty()
        if (parts.isEmpty() && (!anchors || references.isEmpty())) return
        val section = NoteSection(kind, anchors)
        writer.writeSectionWhenNonEmpty(kind.heading) {
            parts.distinct().forEach { parsePart(it, section) }
            if (anchors) for (id in references) {
                if (section.writeMissingEntry(writer, id)) recordWarning(WarningCode.MissingNote)
            }
        }
    }

    fun report(complete: Boolean, stopReason: StopReason?): ProjectionReport = ProjectionReport(
        complete = complete,
        stopReason = stopReason,
        blocksWritten = writer.blocksWritten,
        bytesWritten = writer.bytesWritten,
        imagesMaterialized = imagePaths.keys.toList(),
        dropped = dropCounts.map { (kind, count) ->
            DroppedItem(kind, count, dropFirstBlock[kind] ?: 0)
        },
        warnings = warningCounts.map { (code, count) -> Warning(code, count) },
        stats = Stats(
            paragraphs = paragraphCount,
            tables = tableCount,
            images = images.size,
            structureNodes = totalStructureNodes,
        ),
        imageAltSources = imageAltSources.toMap(),
        inferredHeadings = inferredHeadings.toList(),
    )

    /**
     * 记录一次静默丢弃。`firstAtBlock` 取**首次**发生时的块序号：丢弃通常成簇出现，
     * 首处位置足以让流式调用方定位，比逐条记录更省内存。
     */
    private fun recordDrop(kind: DroppedKind) {
        dropCounts[kind] = (dropCounts[kind] ?: 0) + 1
        dropFirstBlock.putIfAbsent(kind, writer.blocksWritten)
    }

    private fun recordWarning(code: WarningCode) {
        warningCounts[code] = (warningCounts[code] ?: 0) + 1
    }

    fun partial(): PartialOutputInfo = PartialOutputInfo(
        blocksWritten = writer.blocksWritten,
        bytesWritten = writer.bytesWritten,
        imagesMaterialized = imagePaths.keys.toList(),
    )

    /** 内容寻址 id → 来源媒体（投影期一次算好，免导入侧逐引用重读重哈希）。 */
    fun imageSources(): Map<String, DocxImageSource> {
        val sources = LinkedHashMap<String, DocxImageSource>()
        mediaMeta.forEach { (target, meta) -> sources.putIfAbsent(meta.id, DocxImageSource(target, meta.mimeType)) }
        return sources
    }

    // ---- 解析主循环 ----

    private fun parsePart(
        partPath: String,
        notes: NoteSection? = null,
        headingScan: HeadingScan? = null,
        collectComments: InlineComments? = null,
        inspecting: PartIndex? = null,
        root: String? = null,
        precomputedIndex: PartIndex? = null,
    ) {
        val expectedRoot = root ?: when {
            notes != null -> notes.kind.element + "s"
            collectComments != null -> "comments"
            partPath == pkg.documentPart -> "document"
            partPath in headers -> "hdr"
            else -> "ftr"
        }
        val projecting = headingScan == null && collectComments == null && inspecting == null
        val index = precomputedIndex ?: if (projecting && needsPartIndex) {
            PartIndex().also { result ->
                tryMetadataScan {
                    newScan().parsePart(partPath, inspecting = result, root = expectedRoot)
                }
            }
        } else null
        // 部件间计数器隔离：正文编号不泄漏进脚注（Word 各脚注独立编号语境，部件隔离是保守近似）
        orderedCounters.clear()
        inferredListSection = null
        breakList()
        writer.breakQuote()
        entrySession.withXmlEntry(partPath) { input ->
            val parser = docxParser(input)
            val compatibility = MarkupCompatibility()
            var validRoot = false
            var sawBody = false
            var inBody = false
            var depth = 0
            var tableDepth = 0
            var currentTable: TableBuilder? = null
            var currentCell: BoundedMarkdown? = null
            var cellList: HtmlCellList? = null
            var cellDepth = -1
            var gridDepth = -1
            var cellPropertiesDepth = -1
            var cellSpan = 1
            var cellHorizontal = CellMerge.None
            var cellVertical = CellMerge.None
            var tableOrdinal = 0
            var paragraphOrdinal = 0
            val htmlTables = ArrayDeque<HtmlTable>()
            val htmlParents = ArrayDeque<HtmlParent>()

            fun merge(value: String?): CellMerge = when (value) {
                "restart" -> CellMerge.Start
                null, "continue" -> CellMerge.Continue
                else -> CellMerge.None
            }
            val rows = ArrayDeque<RowScope>()
            val nestedTables = HashMap<Int, NestedTable>()
            var ignoredRowDepth: Int? = null
            // 遇到文本框等嵌套内容时，栈保存外层段落和正文片段。
            val paragraphStack = ArrayDeque<ParagraphBuilder>()
            var paragraph: ParagraphBuilder? = null
            // A removed paragraph mark may join this paragraph to the next sibling.
            var pendingParagraph: ParagraphBuilder? = null
            val runStack = ArrayDeque<RunState>()
            var run: RunState? = null
            var deletedDepth = 0
            var insertedDepth = 0
            // opaque = 内容不可投影的容器（公式 + 不支持对象）。共享计数用于"只在最外层插一次
            // 占位符"：拆成两个独立计数时，公式嵌在文本框里会插入两次占位符，输出就变了。
            var opaqueDepth = 0
            var mathDepth = 0
            var unsupportedDepth = 0
            // 属性作用域栈：true = 该层位于 pPrChange / rPrChange 内，即"修订前属性"。
            // 不能用单个 depth 变量：pPrChange 内嵌套的 w:pPr 会把 depth 抬深、END 后置 -1，
            // 于是后面的有效属性全部失效（编号丢失、标题降级），而修订前属性反而生效。
            val pPrScopes = ArrayDeque<Boolean>()
            val rPrScopes = ArrayDeque<Boolean>()
            var pPrChangeDepth = 0
            var rPrChangeDepth = 0
            var borderDepth = -1
            var sectionDepth = -1
            var textDepth = -1
            var fieldInstructionDepth = 0
            val fields = FieldScopes()
            val openCommentRanges = HashMap<Int, Boolean>()
            val completedComments = HashSet<Int>()
            val hyperlinkStack = ArrayDeque<LinkReference?>()
            val emittedBookmarks = HashSet<String>()
            var eventCount = 0
            var ignoredNoteDepth: Int? = null
            val drawings = ArrayDeque<Drawing>()
            var mathCapture: OmmlCapture? = null
            val collectSectionReferences = projecting && partPath == pkg.documentPart

            /** 是否位于任意一层 `w:pPr` 内（含 `pPrChange` 里的那层）。 */
            fun insidePPr(): Boolean = pPrScopes.isNotEmpty()

            /** 最内层 `w:pPr` 位于 `w:pPrChange` 外部时，其属性参与当前段落的投影。 */
            fun pPrActive(): Boolean = pPrScopes.lastOrNull() == false

            /**
             * 字符属性是否**生效**：不在 `w:pPr` 内（排除段落标记自身的 `w:pPr/w:rPr`），
             * 且最内层 `w:rPr` 不在 `rPrChange` 内。
             */
            fun rPrActive(): Boolean = !insidePPr() && rPrScopes.lastOrNull() == false

            fun runHidden(): Boolean {
                val current = run ?: return false
                return isHidden(paragraph?.styleId, current.styleId, current.vanish, current.webHidden)
            }

            /**
             * 返回适用的内容丢弃类别。删除修订中的隐藏文字归入删除修订。
             * 返回 `null` 时内容参与投影。
             */
            fun suppressionReason(fieldInstruction: Boolean = fieldInstructionDepth > 0): DroppedKind? {
                if (retention.deletions == Keep.Drop && deletedDepth > 0) return DroppedKind.DeletedRevision
                if (retention.insertions == Keep.Drop && insertedDepth > 0) return DroppedKind.InsertedRevision
                if (runHidden()) return DroppedKind.HiddenText
                if (retention.math != Keep.Keep && mathDepth > 0) return DroppedKind.Math
                if (retention.unsupported != Keep.Keep && unsupportedDepth > 0) return DroppedKind.UnsupportedObject
                if (fieldInstruction) {
                    if (!retention.fieldInstructions) return DroppedKind.FieldInstruction
                } else if (retention.fieldResults == Keep.Drop && fields.inResult) {
                    return DroppedKind.FieldResult
                }
                return null
            }

            fun textVisible(): Boolean = suppressionReason() == null

            fun revisionMark(): RevisionMark? = when {
                deletedDepth > 0 && retention.deletions == Keep.Mark -> RevisionMark.Deletion
                rows.any { it.revision == RevisionMark.Deletion } -> RevisionMark.Deletion
                insertedDepth > 0 && retention.insertions == Keep.Mark -> RevisionMark.Insertion
                rows.any { it.revision == RevisionMark.Insertion } -> RevisionMark.Insertion
                else -> null
            }

            fun writeFieldInstruction(value: String) {
                val current = paragraph ?: return
                if (collectComments != null || htmlTables.isNotEmpty()) {
                    appendTextTo(current, value, null, null)
                } else {
                    appendTextTo(current, escapeInlineLiteral(value, current.inTable), null, null, markdown = true, revision = revisionMark())
                }
            }

            fun emitComment(id: Int) {
                val current = paragraph ?: pendingParagraph ?: return
                if (!completedComments.add(id)) return
                val comment = inlineComments?.get(id)
                val text = if (comment == null) {
                    recordWarning(WarningCode.MissingComment)
                    "［批注正文缺失：$id］"
                } else {
                    val author = comment.author?.let { "（$it）" }.orEmpty()
                    val body = comment.text.takeIf { it.isNotEmpty() }?.let { "：$it" }.orEmpty()
                    "［批注$author$body］"
                }
                if (htmlTables.isEmpty()) {
                    appendTextTo(current, escapeInlineLiteral(text, current.inTable), null, null, markdown = true)
                } else appendTextTo(current, text, null, null)
            }

            fun commentMarker(name: String, id: Int) {
                val visible = textVisible()
                if (retention.comments == Keep.Drop) {
                    if (visible && name != "commentRangeEnd" && completedComments.add(id)) recordDrop(DroppedKind.Comment)
                    return
                }
                when (name) {
                    "commentRangeStart" -> openCommentRanges[id] = visible
                    "commentRangeEnd" -> when (openCommentRanges.remove(id)) {
                        true -> if (visible) emitComment(id)
                        false -> completedComments.add(id)
                        null -> Unit
                    }
                    "commentReference" -> if (visible && openCommentRanges[id] != false) emitComment(id)
                }
            }

            /**
             * 该类别是否属于**静默**丢弃（输出里完全不留痕迹）。
             *
             * 公式与不支持对象在 [Keep.Placeholder] 下同样抑制内部文本，但占位符已向
             * 调用方表达了"这里有内容没转出来"——它归 [ProjectionReport.warnings]，
             * 若再计一次 dropped 会让同一处缺失被报告两次，且语义上自相矛盾
             * （"静默丢弃"却有可见占位符）。
             */
            fun isSilentDrop(kind: DroppedKind): Boolean = when (kind) {
                DroppedKind.Math, DroppedKind.UnsupportedObject -> false
                else -> true
            }

            fun writeOpaquePlaceholder(policy: Keep, warning: WarningCode, kind: DroppedKind) {
                if (opaqueDepth > 0) return
                val reason = suppressionReason()
                if (reason != null) {
                    if (projecting && isSilentDrop(reason)) recordDrop(reason)
                    return
                }
                if (policy == Keep.Drop) {
                    if (projecting) recordDrop(kind)
                    return
                }
                val value = "［不支持对象］"
                val cell = currentCell
                when {
                    paragraph != null -> appendTextTo(paragraph, value, null, null, revision = revisionMark())
                    cell != null -> {
                        if (cell.isNotEmpty()) cell.append(' ')
                        cell.append(revisionMark()?.wrap(value) ?: value)
                    }
                    projecting -> {
                        cancellation.check()
                        writer.writeParagraph(revisionMark()?.wrap(value) ?: value)
                    }
                }
                if (projecting) recordWarning(warning)
            }

            fun finishParagraph(value: ParagraphBuilder) {
                if (collectComments == null) resolveParagraphNumbering(value)
                if (value.inTable && value.hasNumbering) inspecting?.markCellList()
                if (collectComments != null) {
                    collectComments.appendParagraph(value.segments.asSequence().filterNot { it.markdown }.map { it.text })
                } else if (headingScan != null) {
                    if (!value.inTable) {
                        recordBodyTypography(value, headingScan.typography)
                        headingScan.recordParagraph(value, ++paragraphOrdinal)
                        recordHeadingStructure(value, paragraphOrdinal, headingScan.numbering)
                    }
                } else if (value.inTable) {
                    // 兼容格式省略 GFM 首行单元格中的强调标记。
                    val isHeaderRow = outputStyle.legacyFormatting && currentTable?.rows?.isEmpty() == true
                    val html = htmlTables.isNotEmpty()
                    // GFM 单元格用空格连接非空段落。
                    val cell = currentCell
                    if (cell != null) {
                        val numbered = value.hasNumbering
                        val marker = if (numbered) {
                            listMarker(value.numberingId, value.level, inCell = true, html = html, limit = cell.remainingBytes)
                        } else null
                        if (html && marker != null) {
                            val list = cellList ?: HtmlCellList(cell).also { cellList = it }
                            list.startItem(value.numberingId, value.level, marker.number, marker.literal)
                            if (marker.literal) cell.append(marker.text)
                            cell.requireSpace(list.closingBytes)
                            cell.append(renderTableCell(
                                value, partPath, isHeaderRow, cell.remainingBytes - list.closingBytes, html = true,
                            ))
                        } else {
                            cellList?.close()
                            cellList = null
                            val separatorBytes = when {
                                html -> 7L
                                cell.isNotEmpty() && (marker != null || value.segments.isNotEmpty()) -> 1L
                                else -> 0L
                            }
                            val prefix = marker?.text.orEmpty()
                            val rendered = renderTableCell(
                                value, partPath, isHeaderRow,
                                (cell.remainingBytes - separatorBytes - utf8Bytes(prefix)).coerceAtLeast(0), html,
                            )
                            if (html) {
                                if (rendered.isNotEmpty()) cell.append("<p>").append(rendered).append("</p>")
                            } else if (prefix.isNotEmpty() || rendered.isNotEmpty()) {
                                if (cell.isNotEmpty()) cell.append(' ')
                                cell.append(prefix).append(rendered)
                            }
                            if (numbered) recordWarning(WarningCode.FlattenedTableList)
                        }
                    }
                } else if (projecting) {
                    cancellation.check()
                    projectParagraph(value, partPath, ++paragraphOrdinal)
                }
            }

            fun flushPendingParagraph() {
                val pending = pendingParagraph ?: return
                pendingParagraph = null
                finishParagraph(pending)
            }

            fun invalidPart(): Nothing = throw DocumentException(
                "document_invalid", Docx2MdMessages.DOCX_INVALID_STRUCTURE, part = partPath,
                line = parser.lineNumber.takeIf { it > 0 }, column = parser.columnNumber.takeIf { it > 0 },
            )

            while (true) {
                ++eventCount
                if ((eventCount and 255) == 0) cancellation.check()
                when (parser.nextDocxEvent(partPath)) {
                    XmlPullParser.START_TAG -> {
                        if (totalStructureNodes >= budget.maxStructureNodes) {
                            throw DocumentException(
                                "document_too_complex",
                                Docx2MdMessages.DOCX_STRUCTURE_NODES_TOO_MANY,
                                part = partPath,
                            )
                        }
                        totalStructureNodes++
                        depth++
                        if (depth > budget.maxXmlDepth) throw DocumentException("document_too_complex", Docx2MdMessages.DOCX_XML_TOO_DEEP)
                        if (ignoredNoteDepth != null || ignoredRowDepth != null) continue
                        if (depth == 1) {
                            if (validRoot || parser.name != expectedRoot || !parser.namespace.isWordNamespace()) invalidPart()
                            validRoot = true
                        }
                        if (expectedRoot == "document" && depth == 2 && parser.namespace.isWordNamespace() && parser.name == "body") {
                            if (sawBody) invalidPart()
                            sawBody = true
                            inBody = true
                        }
                        if (expectedRoot == "document" && !inBody) continue
                        if (!compatibility.start(parser, depth)) continue
                        pendingParagraph?.let { pending ->
                            val sameLevel = depth == pending.elementDepth && parser.namespace.isWordNamespace()
                            val continues = sameLevel && (parser.name == "p" || parser.name in PARAGRAPH_RANGE_MARKERS)
                            if (depth <= pending.elementDepth && !continues) {
                                flushPendingParagraph()
                            }
                        }
                        if (depth == cellDepth + 1 && htmlTables.isNotEmpty() && parser.name != "tcPr" && currentCell?.isNotEmpty() == false) {
                            val mayBeCovered = cellHorizontal == CellMerge.Continue || cellVertical == CellMerge.Continue
                            currentCell = htmlTables.last().cellBuffer(cellSpan, mayBeCovered)
                        }
                        val capture = mathCapture
                        if (capture != null) {
                            capture.start(parser)
                            continue
                        }
                        if (features.mathAsLatex && retention.math == Keep.Placeholder &&
                            parser.namespace.isMathNamespace() && parser.name in MATH_ROOTS && opaqueDepth == 0
                        ) {
                            val reason = suppressionReason()
                            if (projecting && reason != null && isSilentDrop(reason)) recordDrop(reason)
                            mathCapture = OmmlCapture(parser.name, budget, visible = reason == null) { properties ->
                                val hidden = isHidden(paragraph?.styleId, properties?.styleId, properties?.vanish, properties?.webHidden)
                                if (projecting && hidden) recordDrop(DroppedKind.HiddenText)
                                !hidden
                            }
                            continue
                        }
                        if (expectedRoot in setOf("footnotes", "endnotes") && depth == 2 &&
                            parser.name == expectedRoot.dropLast(1) && parser.namespace.isWordNamespace()
                        ) {
                            val id = attr(parser, "id", parser.namespace)?.toIntOrNull()
                            val type = attr(parser, "type", parser.namespace)
                            if (type != null && type != "normal") {
                                ignoredNoteDepth = depth
                                continue
                            }
                            cancellation.check()
                            if (projecting) notes?.writeEntry(writer, id)
                        }
                        if (inspecting != null && parser.namespace.isWordNamespace()) {
                            inspecting.start(parser.name, depth, attr(parser, "val"), opaqueDepth > 0)
                        }
                        when (projectedElement(parser)) {
                            "tbl" -> {
                                tableDepth++
                                val shape = index?.tables?.getOrNull(tableOrdinal++)
                                if (++tableCount > budget.maxTables) {
                                    throw DocumentException("document_too_complex", Docx2MdMessages.DOCX_TOO_MANY_TABLES)
                                }
                                if (projecting && opaqueDepth == 0) {
                                    val useHtml = if (tableDepth > 1) htmlTables.isNotEmpty() && currentCell != null
                                    else outputStyle.tableStyle == TableStyle.Html ||
                                        (outputStyle.tableStyle == TableStyle.Auto && shape?.complex == true)
                                    if (useHtml) {
                                        cellList?.close()
                                        cellList = null
                                        htmlParents.addLast(HtmlParent(currentCell, cellDepth, cellPropertiesDepth, cellSpan, cellHorizontal, cellVertical, gridDepth))
                                        htmlTables.addLast(HtmlTable(budget, currentCell?.remainingBytes ?: writer.remainingBlockBytes))
                                        currentCell = null
                                        cellDepth = -1
                                        cellPropertiesDepth = -1
                                        gridDepth = -1
                                    } else if (tableDepth == 1) {
                                        currentTable = TableBuilder(budget, firstRowAsHeader = outputStyle.legacyFormatting, firstHeader = shape?.firstHeader == true)
                                        if (shape?.complex == true) recordWarning(WarningCode.FlattenedTable)
                                    } else if (currentCell != null) {
                                        val cell = checkNotNull(currentCell)
                                        if (cell.isNotEmpty()) cell.append(' ')
                                        cell.append("［嵌套表格：")
                                        nestedTables[tableDepth] = NestedTable()
                                        recordWarning(WarningCode.FlattenedNestedTable)
                                    }
                                }
                            }
                            "tblGrid" -> if (opaqueDepth == 0 && (tableDepth == 1 || htmlTables.isNotEmpty())) gridDepth = depth
                            "gridCol" -> if (depth == gridDepth + 1 && gridDepth >= 0) {
                                val html = htmlTables.lastOrNull()
                                if (html != null) html.addGridColumn() else currentTable?.addGridColumn()
                            }
                            "tr" -> {
                                rows.addLast(RowScope(depth))
                                if (opaqueDepth == 0) {
                                    val html = htmlTables.lastOrNull()
                                    if (html != null) html.startRow() else if (tableDepth == 1) currentTable?.startRow()
                                    nestedTables[tableDepth]?.startRow()
                                }
                            }
                            "trPr" -> rows.lastOrNull()?.takeIf { it.depth == depth - 1 }?.propertiesDepth = depth
                            "tblHeader" -> if (opaqueDepth == 0 && rows.lastOrNull()?.propertiesDepth == depth - 1 &&
                                bool(attr(parser, "val"), true)
                            ) {
                                if (htmlTables.isNotEmpty()) htmlTables.last().markHeader()
                                else if (tableDepth == 1) currentTable?.markHeader()
                            }
                            "gridBefore", "gridAfter" -> if (opaqueDepth == 0 && rows.lastOrNull()?.propertiesDepth == depth - 1) {
                                val columns = attr(parser, "val")?.toIntOrNull()?.coerceAtLeast(0) ?: 0
                                if (parser.name == "gridAfter") rows.last().gridAfter = columns
                                else if (htmlTables.isNotEmpty()) htmlTables.last().addEmptyCells(columns)
                                else if (tableDepth == 1) currentTable?.addEmptyCells(columns)
                            }
                            "tc" -> if (projecting && opaqueDepth == 0) {
                                val html = htmlTables.lastOrNull()
                                if (html != null || tableDepth == 1) {
                                    currentCell = html?.cellBuffer(1, mayBeCovered = true)
                                        ?: BoundedMarkdown(currentTable?.cellBudget(writer.remainingBlockBytes) ?: budget.maxBytesPerCell)
                                    cellDepth = depth
                                    cellSpan = 1
                                    cellHorizontal = CellMerge.None
                                    cellVertical = CellMerge.None
                                } else {
                                    val nested = nestedTables[tableDepth]
                                    if (nested != null) currentCell?.append(nested.nextCellSeparator())
                                }
                            }
                            "tcPr" -> if (opaqueDepth == 0 && depth == cellDepth + 1) cellPropertiesDepth = depth
                            "gridSpan" -> if (cellPropertiesDepth >= 0 && depth == cellPropertiesDepth + 1 && opaqueDepth == 0) {
                                cellSpan = attr(parser, "val")?.toIntOrNull()?.coerceAtLeast(1) ?: 1
                                val html = htmlTables.lastOrNull()
                                val table = currentTable
                                if (html != null) currentCell = html.cellBuffer(cellSpan, mayBeCovered = true)
                                else if (table != null) currentCell = BoundedMarkdown(table.cellBudget(writer.remainingBlockBytes, cellSpan))
                            }
                            "hMerge", "vMerge" -> if (cellPropertiesDepth >= 0 && depth == cellPropertiesDepth + 1 && opaqueDepth == 0) {
                                val state = merge(attr(parser, "val"))
                                if (parser.name == "hMerge") cellHorizontal = state else cellVertical = state
                            }
                            "p" -> {
                                if (++paragraphCount > budget.maxParagraphs) {
                                    throw DocumentException("document_too_complex", Docx2MdMessages.DOCX_TOO_MANY_PARAGRAPHS)
                                }
                                paragraph?.let(paragraphStack::addLast)
                                paragraph = ParagraphBuilder(tableDepth > 0, opaqueDepth > 0, depth)
                            }
                            "pPrChange" -> pPrChangeDepth++
                            "rPrChange" -> rPrChangeDepth++
                            "pPr" -> pPrScopes.addLast(pPrChangeDepth > 0)
                            "rPr" -> rPrScopes.addLast(rPrChangeDepth > 0)
                            "pBdr" -> if ((features.blockquoteBorders || features.inferHeadings || features.thematicBreaks) &&
                                pPrActive() && parser.namespace.isWordNamespace()
                            ) {
                                borderDepth = depth
                            }
                            in paragraphBorderEdges -> if (borderDepth == depth - 1 && parser.namespace.isWordNamespace()) {
                                paragraph?.borderEdges?.set(parser.name, attr(parser, "val", parser.namespace).isVisibleBorder())
                            }
                            "sectPr" -> if (collectSectionReferences && sectionDepth < 0 && parser.namespace.isWordNamespace()) {
                                sectionDepth = depth
                            }
                            "headerReference", "footerReference" -> if (sectionDepth == depth - 1 && parser.namespace.isWordNamespace()) {
                                val id = attr(parser, "id", R_NS)
                                val target = if (parser.name == "headerReference") {
                                    pkg.headerRelationships[id]?.also(headers::add)
                                } else {
                                    pkg.footerRelationships[id]?.also(footers::add)
                                }
                                if (target == null) recordWarning(WarningCode.MissingHeaderFooter)
                            }
                            "r" -> {
                                run?.let(runStack::addLast)
                                run = RunState()
                            }
                            "ins", "del" -> {
                                val deletion = parser.name == "del"
                                val row = rows.lastOrNull()
                                val value = paragraph
                                if (value != null && depth == value.elementDepth + 3 && pPrActive() &&
                                    rPrScopes.lastOrNull() == false && parser.namespace.isWordNamespace()
                                ) {
                                    value.paragraphMark = if (deletion) RevisionMark.Deletion else RevisionMark.Insertion
                                }
                                if (parser.namespace.isWordNamespace() && row?.propertiesDepth == depth - 1) {
                                    when (if (deletion) retention.deletions else retention.insertions) {
                                        Keep.Drop -> {
                                            ignoredRowDepth = row.depth
                                            if (projecting) {
                                                recordDrop(if (deletion) DroppedKind.DeletedRevision else DroppedKind.InsertedRevision)
                                            }
                                        }
                                        Keep.Mark -> {
                                            if (deletion || row.revision == null) {
                                                row.revision = if (deletion) RevisionMark.Deletion else RevisionMark.Insertion
                                            }
                                        }
                                        else -> Unit
                                    }
                                } else if (deletion) {
                                    deletedDepth++
                                } else {
                                    insertedDepth++
                                }
                            }
                            "moveTo" -> insertedDepth++
                            "moveFrom" -> deletedDepth++
                            "vanish", "webHidden" -> if (rPrActive() && parser.namespace.isWordNamespace()) {
                                val hidden = bool(attr(parser, "val", parser.namespace), true)
                                if (parser.name == "vanish") run?.vanish = hidden else run?.webHidden = hidden
                            }
                            "oMath", "oMathPara" -> {
                                writeOpaquePlaceholder(retention.math, WarningCode.MathPlaceholder, DroppedKind.Math)
                                mathDepth++
                                opaqueDepth++
                            }
                            "oleObject", "object", "altChunk", "txbxContent", "chart" -> {
                                writeOpaquePlaceholder(retention.unsupported, WarningCode.UnsupportedObjectPlaceholder, DroppedKind.UnsupportedObject)
                                unsupportedDepth++
                                opaqueDepth++
                            }
                            "t" -> if (parser.namespace.isWordNamespace() || parser.namespace.isMathNamespace() ||
                                parser.namespace.isDrawingNamespace()
                            ) {
                                textDepth = depth
                            }
                            "delText" -> if (parser.namespace.isWordNamespace()) textDepth = depth
                            "instrText", "delInstrText" -> if (parser.namespace.isWordNamespace()) fieldInstructionDepth++
                            "fldChar" -> if (parser.namespace.isWordNamespace()) fields.marker(attr(parser, "fldCharType"))
                            "fldSimple" -> if (parser.namespace.isWordNamespace()) {
                                val instruction = attr(parser, "instr", parser.namespace)
                                if (!instruction.isNullOrBlank()) {
                                    val reason = suppressionReason(fieldInstruction = true)
                                    if (reason == null) {
                                        val separator = if (retention.fieldResults == Keep.Keep && !instruction.last().isWhitespace()) " " else ""
                                        writeFieldInstruction(instruction + separator)
                                    } else if (isSilentDrop(reason)) {
                                        recordDrop(reason)
                                    }
                                }
                                fields.openSimple(depth)
                            }
                            "comment" -> if (collectComments != null && depth == 2 && parser.namespace.isWordNamespace()) {
                                val id = attr(parser, "id", parser.namespace)?.toIntOrNull()
                                collectComments.start(id, attr(parser, "author", parser.namespace))
                            }
                            "commentRangeStart", "commentRangeEnd", "commentReference" -> if (projecting && parser.namespace.isWordNamespace()) {
                                attr(parser, "id", parser.namespace)?.toIntOrNull()?.let { commentMarker(parser.name, it) }
                            }
                            "bookmarkStart" -> if (textVisible()) {
                                val name = attr(parser, "name")?.takeIf { it.isNotBlank() }
                                if (name != null) {
                                    if (features.hyperlinks) inspecting?.bookmarks?.add(name)
                                    if (projecting && !features.hyperlinks) recordDrop(DroppedKind.Bookmark)
                                    if (projecting && features.hyperlinks) {
                                        if (emittedBookmarks.add(name)) {
                                            val anchor = bookmarkId(partPath, name)
                                            val tag = "<a id=\"$anchor\"></a>"
                                            val target = paragraph ?: pendingParagraph
                                            when {
                                                target != null -> appendTextTo(target, tag, null, null, markdown = true)
                                                currentCell != null -> currentCell.append(tag)
                                                tableDepth == 0 -> writer.writeParagraph(tag)
                                            }
                                        } else recordWarning(WarningCode.DuplicateBookmark)
                                    }
                                }
                            }
                            "hyperlink" -> {
                                val rel = attr(parser, "id", R_NS)
                                val anchor = attr(parser, "anchor")?.takeIf { it.isNotBlank() }
                                val link = when {
                                    rel != null -> LinkReference(
                                        pkg.partRelationships[partPath]?.hyperlinks?.get(rel), WarningCode.UnsupportedHyperlink,
                                    )
                                    anchor != null -> {
                                        val dest = if (index?.bookmarks?.contains(anchor) == true) "#" + bookmarkId(partPath, anchor) else null
                                        LinkReference(dest, WarningCode.MissingBookmark)
                                    }
                                    else -> null
                                }
                                hyperlinkStack.addLast(link)
                            }
                            "pStyle" -> if (pPrActive()) paragraph?.styleId = attr(parser, "val")
                            "outlineLvl" -> if (pPrActive()) paragraph?.explicitOutline = attr(parser, "val")?.toIntOrNull()
                            "numPr" -> if (pPrActive()) paragraph?.hasNumbering = true
                            // ilvl 钳制（与字面列表 0..9 同口径）：恶意 docx 声明 w:ilvl val=2.7 亿时
                            // "    ".repeat 会打爆内存（OOXML 合法范围本就 0..8）
                            "ilvl" -> if (pPrActive()) {
                                paragraph?.directLevel = attr(parser, "val")?.toIntOrNull()?.coerceIn(0, MAX_LIST_LEVEL)
                            }
                            "numId" -> if (pPrActive()) {
                                val id = attr(parser, "val")
                                paragraph?.numberingId = id
                                // OOXML：numId="0" = 关闭从样式继承的编号（模板列表样式的局部取消
                                // 很常见）。历史上仍当有编号 → numbering 查无映射回落 "- "，
                                // 普通段落被错误加项目符号
                                paragraph?.hasNumbering = id != "0"
                            }
                            "ind" -> if (pPrActive()) {
                                paragraph?.hasIndent = true
                                paragraph?.indentLeft = attr(parser, "left")?.toIntOrNull() ?: 0
                            }
                            "rStyle" -> if (rPrActive()) run?.styleId = attr(parser, "val")
                            "rFonts" -> if (features.monospaceAsCode && rPrActive() && parser.namespace.isWordNamespace()) {
                                run?.monospaceFonts = MonospaceFonts.read(parser)
                            }
                            "cs", "rtl" -> if (rPrActive() && parser.namespace.isWordNamespace()) {
                                run?.let { state ->
                                    state.forceComplexFont = state.forceComplexFont.mergeScriptFlag(bool(attr(parser, "val"), true))
                                }
                            }
                            "b" -> if (rPrActive()) run?.bold = bool(attr(parser, "val"), true)
                            "bCs" -> if (rPrActive()) run?.complexBold = bool(attr(parser, "val"), true)
                            "iCs" -> if (rPrActive()) run?.complexItalic = bool(attr(parser, "val"), true)
                            "szCs" -> if (features.inferHeadings && rPrActive()) {
                                run?.complexFontHalfPoints = attr(parser, "val").fontHalfPoints()
                            }
                            "sz" -> if (features.inferHeadings && rPrActive() && parser.namespace.isWordNamespace()) {
                                run?.fontHalfPoints = attr(parser, "val", parser.namespace).fontHalfPoints()
                            }
                            "keepNext" -> if (features.inferHeadings && pPrActive()) {
                                paragraph?.keepNext = bool(attr(parser, "val"), true)
                            }
                            "pageBreakBefore" -> if (headingScan != null && pPrActive()) {
                                paragraph?.startsNewPage = bool(attr(parser, "val"), true)
                            }
                            "spacing" -> if (features.inferHeadings && pPrActive()) {
                                paragraph?.spacingBefore = attr(parser, "before")?.toIntOrNull() ?: 0
                            }
                            "jc" -> if (features.inferHeadings && pPrActive()) {
                                paragraph?.centered = attr(parser, "val") == "center"
                            }
                            "i" -> if (rPrActive()) run?.italic = bool(attr(parser, "val"), true)
                            "strike" -> if (rPrActive()) run?.strike = bool(attr(parser, "val"), true)
                            "u" -> if (rPrActive() && parser.namespace.isWordNamespace()) {
                                run?.underline = attr(parser, "val", parser.namespace) != "none"
                            }
                            "vertAlign" -> if (rPrActive() && parser.namespace.isWordNamespace()) {
                                run?.verticalAlignment = attr(parser, "val", parser.namespace).verticalAlignment()
                            }
                            "footnoteReference", "endnoteReference" -> if (parser.namespace.isWordNamespace() && textVisible()) {
                                val kind = if (parser.name == "footnoteReference") NoteKind.Footnote else NoteKind.Endnote
                                val enabled = when (kind) {
                                    NoteKind.Footnote -> features.footnoteAnchors
                                    NoteKind.Endnote -> features.endnotes
                                }
                                val id = attr(parser, "id", parser.namespace)?.toIntOrNull()
                                if (projecting && !enabled && id != null && paragraph != null) {
                                    val first = noteReferences.getOrPut(kind, ::LinkedHashSet).add(id)
                                    if (kind == NoteKind.Footnote || first) {
                                        recordDrop(if (kind == NoteKind.Footnote) DroppedKind.FootnoteLink else DroppedKind.Endnote)
                                    }
                                }
                                if (projecting && enabled && id != null && paragraph != null) {
                                    noteReferences.getOrPut(kind, ::LinkedHashSet).add(id)
                                    val dest = "#" + kind.anchor(id)
                                    val label = if (htmlTables.isEmpty()) "[$id]($dest)" else "<a href=\"$dest\">[$id]</a>"
                                    appendTextTo(paragraph, label, null, null, markdown = true, revision = revisionMark())
                                }
                            }
                            "noBreakHyphen", "softHyphen", "sym" -> {
                                val reason = suppressionReason()
                                if (reason == null && paragraph != null) {
                                    val font = attr(parser, "font")
                                    val code = attr(parser, "char")
                                    val value = when (parser.name) {
                                        "noBreakHyphen" -> "\u2011"
                                        "softHyphen" -> "\u00ad"
                                        else -> wordSymbol(font, code) ?: run {
                                            if (projecting) recordWarning(WarningCode.UnsupportedSymbol)
                                            val label = (font.orEmpty().take(120) + ":" + code.orEmpty().take(40))
                                                .map { if (it.isISOControl()) ' ' else it }.joinToString("")
                                            "［符号：$label］"
                                        }
                                    }
                                    appendTextTo(paragraph, value, run, hyperlinkStack.lastOrNull(), revision = revisionMark())
                                } else if (projecting && reason != null && isSilentDrop(reason)) recordDrop(reason)
                            }
                            "tab" -> if (!insidePPr() && textVisible()) {
                                // 正文中的 w:tab 写入文本。段落属性中的 w:tab 定义制表位。
                                appendTextTo(paragraph, "\t", run, hyperlinkStack.lastOrNull(), revision = revisionMark())
                            }
                            "br", "cr" -> if (textVisible()) {
                                val breakType = attr(parser, "type")
                                if (projecting && breakType in setOf("page", "column")) recordWarning(WarningCode.LayoutBreak)
                                if (headingScan != null && breakType == "page" && paragraph?.chars == 0) paragraph.startsNewPage = true
                                appendTextTo(paragraph, "\n", run, hyperlinkStack.lastOrNull(), revision = revisionMark())
                            }
                            "inline", "anchor" -> if (parser.namespace.isDrawingPropertiesNamespace()) {
                                drawings.addLast(Drawing())
                            }
                            "docPr" -> if (parser.namespace.isDrawingPropertiesNamespace()) {
                                drawings.lastOrNull()?.readAlt(parser)
                            }
                            "blip", "imagedata" -> {
                                val vml = parser.name == "imagedata"
                                val embedded = attr(parser, if (vml) "id" else "embed", R_NS)
                                val linked = if (vml) null else attr(parser, "link", R_NS)
                                if (projecting && opaqueDepth == 0) {
                                    val reason = suppressionReason()
                                    if (reason == null) {
                                        val drawing = if (vml) Drawing().apply {
                                            readVmlTitle(parser)
                                        } else drawings.lastOrNull()
                                        if (paragraph != null) appendImage(
                                            paragraph, ImageOccurrence(embedded, linked, drawing), revisionMark(), hyperlinkStack.lastOrNull(),
                                        )
                                    } else if (isSilentDrop(reason)) {
                                        recordDrop(reason)
                                    }
                                }
                            }
                        }
                    }
                    XmlPullParser.TEXT, XmlPullParser.CDSECT -> {
                        if (ignoredNoteDepth != null || ignoredRowDepth != null || compatibility.isSkipping ||
                            expectedRoot == "document" && !inBody
                        ) continue
                        val text = parser.text ?: ""
                        val capture = mathCapture
                        if (capture != null) {
                            capture.text(text)
                            continue
                        }
                        if (run != null && text.isNotEmpty() && (depth == textDepth || fieldInstructionDepth > 0)) {
                            val reason = suppressionReason()
                            if (reason != null) {
                                if (isSilentDrop(reason)) recordDrop(reason)
                            } else if (paragraph != null) {
                                if (fieldInstructionDepth > 0) writeFieldInstruction(text)
                                else appendTextTo(paragraph, text, run, hyperlinkStack.lastOrNull(), revision = revisionMark())
                            }
                        }
                    }
                    XmlPullParser.END_TAG -> {
                        if (ignoredNoteDepth != null) {
                            if (ignoredNoteDepth == depth) ignoredNoteDepth = null
                            depth--
                            continue
                        }
                        if (ignoredRowDepth != null) {
                            if (ignoredRowDepth == depth) {
                                ignoredRowDepth = null
                                rows.removeLast()
                                if (htmlTables.isNotEmpty()) htmlTables.last().discardRow()
                                else if (tableDepth == 1) currentTable?.discardRow()
                            }
                            depth--
                            continue
                        }
                        if (!compatibility.end(parser, depth) || expectedRoot == "document" && !inBody) {
                            depth--
                            continue
                        }
                        if (pendingParagraph?.let { depth < it.elementDepth } == true) flushPendingParagraph()
                        if (depth == 2 && expectedRoot == "document" && parser.name == "body" && parser.namespace.isWordNamespace()) {
                            inBody = false
                        }
                        val capture = mathCapture
                        if (capture != null) {
                            if (capture.end()) {
                                mathCapture = null
                                if (capture.visible && projecting) {
                                    emitFormula(capture, paragraph, tableDepth > 0, revisionMark(), htmlTables.isNotEmpty())
                                }
                            }
                            depth--
                            continue
                        }
                        if (inspecting != null && parser.namespace.isWordNamespace()) inspecting.end(depth)
                        if (depth == borderDepth) borderDepth = -1
                        if (depth == sectionDepth) sectionDepth = -1
                        if (depth == textDepth) textDepth = -1
                        if (depth == cellPropertiesDepth) cellPropertiesDepth = -1
                        if (depth == gridDepth) gridDepth = -1
                        val rowProperties = rows.lastOrNull()
                        val inRowProperties = rowProperties?.propertiesDepth == depth - 1
                        if (rowProperties?.propertiesDepth == depth) rowProperties.propertiesDepth = -1
                        when (projectedElement(parser)) {
                            "inline", "anchor" -> if (parser.namespace.isDrawingPropertiesNamespace()) {
                                drawings.removeLastOrNull()
                            }
                            "pPr" -> pPrScopes.removeLastOrNull()
                            "rPr" -> rPrScopes.removeLastOrNull()
                            "pPrChange" -> pPrChangeDepth = (pPrChangeDepth - 1).coerceAtLeast(0)
                            "rPrChange" -> rPrChangeDepth = (rPrChangeDepth - 1).coerceAtLeast(0)
                            "r" -> run = runStack.removeLastOrNull()
                            "ins", "moveTo" -> if (!inRowProperties) insertedDepth = (insertedDepth - 1).coerceAtLeast(0)
                            "del", "moveFrom" -> if (!inRowProperties) deletedDepth = (deletedDepth - 1).coerceAtLeast(0)
                            "oMath", "oMathPara" -> {
                                mathDepth = (mathDepth - 1).coerceAtLeast(0)
                                opaqueDepth = (opaqueDepth - 1).coerceAtLeast(0)
                            }
                            "oleObject", "object", "altChunk", "txbxContent", "chart" -> {
                                unsupportedDepth = (unsupportedDepth - 1).coerceAtLeast(0)
                                opaqueDepth = (opaqueDepth - 1).coerceAtLeast(0)
                            }
                            "instrText", "delInstrText" -> if (parser.namespace.isWordNamespace()) {
                                fieldInstructionDepth = (fieldInstructionDepth - 1).coerceAtLeast(0)
                            }
                            "fldSimple" -> if (parser.namespace.isWordNamespace()) fields.closeSimple(depth)
                            "comment" -> if (depth == 2 && parser.namespace.isWordNamespace()) collectComments?.finish()
                            "hyperlink" -> hyperlinkStack.removeLastOrNull()
                            "p" -> {
                                val value = paragraph
                                paragraph = paragraphStack.removeLastOrNull()
                                // 不支持对象内的段落只作状态容器：文本已被 unsupportedDepth 丢弃，
                                // flush 只剩副作用（listMarker 消耗计数器、空表格噪声），一律抑制
                                if (value != null && !value.unsupported) {
                                    pendingParagraph?.let { previous ->
                                        if (previous.elementDepth == value.elementDepth) {
                                            value.prepend(previous, budget)
                                            pendingParagraph = null
                                        } else {
                                            flushPendingParagraph()
                                        }
                                    }
                                    val mark = value.paragraphMark
                                    val policy = when (mark) {
                                        RevisionMark.Deletion -> retention.deletions
                                        RevisionMark.Insertion -> retention.insertions
                                        null -> Keep.Keep
                                    }
                                    when (policy) {
                                        Keep.Drop -> {
                                            pendingParagraph = value
                                            if (projecting) recordDrop(
                                                if (mark == RevisionMark.Deletion) DroppedKind.DeletedRevision else DroppedKind.InsertedRevision,
                                            )
                                        }
                                        Keep.Mark -> {
                                            if (mark != null) appendTextTo(value, "¶", null, null, revision = mark)
                                            finishParagraph(value)
                                        }
                                        else -> finishParagraph(value)
                                    }
                                }
                            }
                            "tc" -> if (depth == cellDepth && opaqueDepth == 0) {
                                cellList?.close()
                                cellList = null
                                val text = currentCell?.toString()?.trimEnd().orEmpty()
                                if (htmlTables.isNotEmpty()) htmlTables.last().addCell(text, cellSpan, cellHorizontal, cellVertical)
                                else currentTable?.addCell(text, cellSpan)
                                currentCell = null
                                cellDepth = -1
                            }
                            "tr" -> {
                                val row = rows.removeLastOrNull()
                                if (opaqueDepth == 0) {
                                    val html = htmlTables.lastOrNull()
                                    if (html != null) {
                                        html.addEmptyCells(row?.gridAfter ?: 0)
                                        html.finishRow()
                                    } else if (tableDepth == 1) {
                                        currentTable?.addEmptyCells(row?.gridAfter ?: 0)
                                        currentTable?.finishRow()
                                    }
                                }
                            }
                            "tbl" -> {
                                if (opaqueDepth == 0) {
                                    if (tableDepth == 1) headingScan?.recordTable()
                                    if (nestedTables.remove(tableDepth) != null) currentCell?.append('］')
                                    val before = writer.blocksWritten
                                    if (htmlTables.isNotEmpty()) {
                                        cancellation.check()
                                        val html = htmlTables.removeLast().render { recordWarning(WarningCode.FlattenedTable) }
                                        val parent = htmlParents.removeLast()
                                        currentCell = parent.buffer
                                        cellDepth = parent.cellDepth
                                        cellPropertiesDepth = parent.propertiesDepth
                                        cellSpan = parent.span
                                        cellHorizontal = parent.horizontal
                                        cellVertical = parent.vertical
                                        gridDepth = parent.gridDepth
                                        if (currentCell != null) currentCell.append(html)
                                        else writer.writeRenderedTable(html)
                                    } else if (tableDepth == 1) {
                                        cancellation.check()
                                        currentTable?.let(writer::writeTable)
                                        currentTable = null
                                    }
                                    if (writer.blocksWritten > before) breakList()
                                }
                                tableDepth = (tableDepth - 1).coerceAtLeast(0)
                            }
                        }
                        depth--
                    }
                    XmlPullParser.END_DOCUMENT -> {
                        if (!validRoot || expectedRoot == "document" && !sawBody) invalidPart()
                        break
                    }
                }
            }
        }
    }

    /**
     * 收下一段文本：所有预算检查在 `segments +=` 之前（写前闸门，不是写后审计）。
     *
     * 单段落两条正交预算（文本长度 / 片段数）与文档级总量同时判定；任一超限即抛错、不截断。
     */
    private fun appendTextTo(
        paragraph: ParagraphBuilder?, value: String, run: RunState?, linkReference: LinkReference?, markdown: Boolean = false,
        revision: RevisionMark? = null,
    ) {
        if (paragraph == null || value.isEmpty()) return
        val normalized = value.replace("\r\n", "\n").replace('\r', '\n')
        if (normalized.length > budget.maxTextPerParagraph - paragraph.chars) {
            throw DocumentException("document_too_complex", Docx2MdMessages.DOCX_PARAGRAPH_OVER_LIMIT)
        }
        countSegment(paragraph)
        paragraph.appendText(normalized, run, linkReference, markdown, revision)
    }

    private fun appendImage(paragraph: ParagraphBuilder, image: ImageOccurrence, revision: RevisionMark?, link: LinkReference?) {
        countSegment(paragraph)
        paragraph.segments.add(Segment(text = "", image = image, revision = revision, linkReference = link))
    }

    private fun countSegment(paragraph: ParagraphBuilder) {
        if (paragraph.segments.size >= budget.maxSegmentsPerParagraph) {
            throw DocumentException("document_too_complex", Docx2MdMessages.DOCX_PARAGRAPH_OVER_LIMIT)
        }
        if (totalSegments >= budget.maxSegments) {
            throw DocumentException("document_too_complex", Docx2MdMessages.DOCX_OVER_DEVICE_LIMIT)
        }
        totalSegments++
    }

    private fun escapeInlineLiteral(value: String, inCell: Boolean): String {
        val out = BoundedMarkdown(budget.maxProjectionBytes)
        for (char in value) {
            when (char) {
                '\r', '\n', '\t' -> out.append(' ')
                '\\', '[', ']', '*', '_', '~', '#', '+', '-', '=', '.', ')', '\u0060' -> out.append('\\').append(char)
                '|' -> if (inCell) out.append("\\|") else out.append(char)
                '<' -> out.append("&lt;")
                '>' -> out.append("&gt;")
                '&' -> out.append("&amp;")
                else -> out.append(char)
            }
        }
        return out.toString()
    }

    // ---- 段落投影 ----

    private fun resolveParagraphNumbering(value: ParagraphBuilder) {
        val styleId = value.styleId ?: pkg.defaultParagraphStyleId
        val numId = value.numberingId ?: resolveStyle(styleId).numberingId
        value.numberingId = numId
        value.hasNumbering = numId != "0" && (numId != null || value.hasNumbering)
        value.level = value.directLevel ?: if (numId != null && value.hasNumbering) styleListLevel(numId, styleId) else 0
    }

    /** A paragraph style's level comes from w:lvl/w:pStyle in numbering.xml. */
    private fun styleListLevel(numId: String, styleId: String?): Int {
        val levels = styleListLevels[numId] ?: return 0
        val visited = HashSet<String>()
        var current = styleId
        while (current != null && visited.add(current)) {
            levels[current]?.let { return it }
            current = pkg.styles[current]?.basedOn
        }
        return 0
    }

    private fun emitFormula(
        capture: OmmlCapture, paragraph: ParagraphBuilder?, inCell: Boolean, revision: RevisionMark?, html: Boolean,
    ) {
        val latex = capture.toLatex()
        val marker = if (capture.display && !inCell) "$".repeat(2) else "$"
        val text = if (latex == null) "［不支持对象］" else marker + latex + marker
        if (latex == null) recordWarning(WarningCode.MathPlaceholder)
        if (paragraph != null) {
            appendTextTo(paragraph, text, null, null, markdown = latex != null && !html, revision = revision)
        } else if (!inCell) {
            cancellation.check()
            writer.writeParagraph(revision?.wrap(text) ?: text)
        }
    }

    private fun projectParagraph(value: ParagraphBuilder, partPath: String, ordinal: Int) {
        val style = resolveStyle(value.styleId ?: pkg.defaultParagraphStyleId)
        val outline = explicitOutline(value, style)
        val explicit = outline?.takeUnless { it == BODY_OUTLINE_LEVEL }
        val hasQuoteBorder = paragraphHasQuoteBorder(value)
        val quote = features.blockquoteBorders && hasQuoteBorder
        if (features.thematicBreaks && explicit == null && !value.hasNumbering &&
            value.segments.all { it.image == null && it.text.isBlank() } && value.borderEdges["bottom"] == true &&
            value.borderEdges.none { (edge, visible) -> edge != "bottom" && visible }
        ) {
            writer.writeParagraph(outputStyle.thematicBreak)
            breakList()
            return
        }
        val styled = monospaceSegments(value)
        val startsWithCode = styled.firstOrNull { it.text.isNotBlank() }?.code == true
        val literal = if (features.literalListHeuristics && explicit == null && !value.hasNumbering && value.hasIndent && !startsWithCode) {
            detectLiteralList(value)
        } else {
            null
        }
        val baseline = bodyFontHalfPoints
        val inferred = if (outline == null && partPath == pkg.documentPart && !hasQuoteBorder && !startsWithCode) {
            numberedHeadings[ordinal] ?: if (baseline != null && !value.hasNumbering && literal == null &&
                ordinal > formCoverEnd && ordinal !in adjacentCenteredParagraphs
            ) {
                val decision = inferHeading(value, style, baseline)
                if (ordinal == firstFormBodyParagraph) decision?.copy(level = 1) else decision
            } else null
        } else null
        val level = explicit?.coerceIn(0, 5)?.plus(1) ?: inferred?.level
        val setext = outputStyle.headingStyle == HeadingStyle.Setext && (level == 1 || level == 2)
        val listSection = inferredListSection?.takeIf { value.numberingId == it.id && value.level > it.level }
        // 显式缩进的段落保留前导空白。
        val segments = if (value.hasIndent || !features.stripLeadingPrefix) styled else stripLeadingWhitespace(styled)
        var body = segments
        var listBoundary: String? = null
        var continuationIndent: String? = null
        val prefix = when {
            level != null -> {
                val marker = if (hasOrderedNumbering(value)) {
                    listMarker(value.numberingId, value.level)
                } else null
                if (setext) {
                    if (marker == null || marker.literal) marker?.text.orEmpty() else escapeInlineLiteral(marker.text, false)
                } else {
                    "${"#".repeat(level)} " + marker?.text.orEmpty()
                }
            }
            value.hasNumbering -> {
                // The inferred heading consumes its Word list item but is no longer a Markdown list parent.
                val indentLevel = listSection?.let { value.level - it.level - 1 } ?: value.level
                val indent = listChildIndents[indentLevel - 1] ?: outputStyle.listIndent.repeat(indentLevel)
                val marker = listMarker(value.numberingId, value.level)
                listChildIndents.keys.removeAll { it >= indentLevel }
                if (marker.newList) listBoundary = indent
                if (marker.literal) {
                    " ".repeat(outputStyle.listIndent.length * indentLevel) + marker.text
                } else {
                    val configuredChildIndent = indent + outputStyle.listIndent
                    val additional = (indent.columns() + marker.text.length - configuredChildIndent.columns()).coerceAtLeast(0)
                    listChildIndents[indentLevel] = configuredChildIndent + " ".repeat(additional)
                    continuationIndent = indent + " ".repeat(marker.text.length)
                    indent + marker.text
                }
            }
            literal != null -> {
                body = removeMarkerPrefix(body, literal.consumeLength)
                val indent = outputStyle.listIndent.repeat(literal.level)
                if ('、' !in literal.marker) {
                    val markerWidth = literal.marker.indexOfFirst(Char::isWhitespace)
                    continuationIndent = indent + " ".repeat(markerWidth + 1)
                }
                indent + literal.marker
            }
            else -> ""
        }
        val remaining = (writer.remainingBlockBytes - utf8Bytes(prefix)).coerceAtLeast(0)
        val inline = renderInline(
            trimBoundaryWhitespace(body, leading = setext || features.inferHeadings && level != null), partPath, inCell = false,
            suppressMarkers = level != null, paragraphStyle = style, limit = remaining,
        )
        val content = (prefix + inline).trimEnd()
        val output = when {
            level != null && (setext || '\n' in content || '\r' in content) -> {
                val heading = content.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.joinToString(" ")
                if (setext && heading.isNotEmpty()) "$heading\n" + if (level == 1) "===" else "---" else heading
            }
            continuationIndent != null && '\n' in content -> {
                val out = BoundedMarkdown(writer.remainingBlockBytes)
                content.splitToSequence('\n').forEachIndexed { index, line ->
                    if (index > 0) {
                        out.append('\n')
                        if (line.isNotBlank()) out.append(continuationIndent)
                    }
                    out.append(line)
                }
                out.toString()
            }
            else -> content
        }
        val before = writer.blocksWritten
        val boundary = listBoundary
        writer.writeParagraph(if (boundary == null) output else boundary + "<!-- -->\n\n" + output, quote)
        if (writer.blocksWritten > before) {
            if (level != null || !value.hasNumbering) breakList()
            if (level != null) {
                inferredListSection = value.numberingId?.takeIf { inferred != null && hasOrderedNumbering(value) }
                    ?.let { ListSection(it, value.level) }
            } else if (value.hasNumbering && listSection == null) {
                inferredListSection = null
            }
            if (inferred != null) {
                inferredHeadings.add(InferredHeading(writer.blocksWritten, inferred.level, inferred.confidence))
            }
        }
    }

    private fun String.columns(): Int = fold(0) { column, char ->
        if (char == '\t') column + 4 - column % 4 else column + 1
    }

    private fun explicitOutline(value: ParagraphBuilder, style: DocxStyle): Int? =
        value.explicitOutline ?: style.outlineLevel ?: HEADING_STYLE.matchEntire(style.name ?: value.styleId.orEmpty())
            ?.groupValues?.getOrNull(1)?.toIntOrNull()?.minus(1)

    private fun DocxStyle.hasName(name: String): Boolean = id.equals(name, true) || this.name.equals(name, true)

    private fun recordBodyTypography(value: ParagraphBuilder, headings: HeadingInference) {
        val style = resolveStyle(value.styleId)
        val outline = explicitOutline(value, style)
        if ((outline != null && outline != BODY_OUTLINE_LEVEL) || value.hasNumbering || paragraphHasQuoteBorder(value)) return
        if (features.literalListHeuristics && value.hasIndent && detectLiteralList(value) != null) return
        val type = paragraphTypography(value)
        headings.record(type.characters, type.fontHalfPoints)
    }

    private fun recordHeadingStructure(value: ParagraphBuilder, ordinal: Int, headings: NumberedHeadings) {
        val style = resolveStyle(value.styleId ?: pkg.defaultParagraphStyleId)
        val outline = explicitOutline(value, style)
        val automatic = value.numberingId?.takeIf { hasOrderedNumbering(value) }?.let { headings.automaticNumber(it, value.level) }
        val text = plainHeadingText(value, limit = 120)
        val number = if (value.hasNumbering) automatic else NumberedHeadings.manualNumber(text)
        val prose = value.chars >= 20 && value.segments.any { !it.markdown && it.text.any(Char::isLetterOrDigit) }
        if (outline != null && outline != BODY_OUTLINE_LEVEL) {
            headings.explicitHeading(outline.coerceIn(0, 5) + 1, number)
            return
        }
        if (number != null || value.hasNumbering) {
            if (number == null || outline != null || value.chars > 120 || paragraphHasQuoteBorder(value) ||
                !NumberedHeadings.possibleTitle(text) || monospaceSegments(value).firstOrNull { it.text.isNotBlank() }?.code == true
            ) {
                headings.numberedParagraph(number, prose)
                return
            }
            val type = paragraphTypography(value)
            val layout = NumberedHeadings.Layout(style.id, type.fontHalfPoints, type.bold, value.centered)
            headings.candidate(ordinal, number, layout, value.keepNext || value.spacingBefore >= 120)
        } else if (text.isNotEmpty() || value.segments.any { it.image != null }) {
            val sectionLabel = ordinal.takeIf {
                outline == null && value.keepNext && text.length in 2..80 && text.last() in ":：" &&
                    !style.hasName("Title") && !style.hasName("Subtitle") && !paragraphHasQuoteBorder(value) &&
                    paragraphTypography(value).bold
            }
            val bodyProse = prose && (!features.literalListHeuristics || !value.hasIndent || detectLiteralList(value) == null)
            headings.unnumberedParagraph(bodyProse, sectionLabel)
        }
    }

    private fun hasOrderedNumbering(value: ParagraphBuilder): Boolean {
        val id = value.numberingId ?: return false
        if (!value.hasNumbering) return false
        val numbering = pkg.numbering[id to value.level] ?: return false
        return numbering.ordered && numbering.marker != "none"
    }

    private fun paragraphHasQuoteBorder(value: ParagraphBuilder): Boolean =
        (features.blockquoteBorders || features.inferHeadings) &&
            value.hasLeftBorderOnly(resolveStyle(value.styleId ?: pkg.defaultParagraphStyleId))

    private fun inferHeading(value: ParagraphBuilder, style: DocxStyle, baseline: Int): HeadingInference.Decision? {
        if (style.hasName("Subtitle")) return null
        val text = plainHeadingText(value)
        if (text.isEmpty() || text.length > 240) return null
        if (style.hasName("Title") && ((text.first() == '[' && text.last() == ']') ||
                (text.first() == '<' && text.last() == '>') || (text.first() == '＜' && text.last() == '＞'))
        ) return null
        val type = paragraphTypography(value)
        return HeadingInference.infer(text, type, baseline, value.keepNext, value.spacingBefore, value.centered)
    }

    private fun plainHeadingText(value: ParagraphBuilder): String =
        value.segments.asSequence().filterNot { it.markdown }.joinToString("") { it.text }.trim()

    private fun plainHeadingText(value: ParagraphBuilder, limit: Int): String = buildString {
        for (segment in value.segments) {
            if (segment.markdown) continue
            append(segment.text, 0, minOf(segment.text.length, limit - length))
            if (length == limit) break
        }
    }.trim()

    private class HeadingScan(defaultFontHalfPoints: Int?) {
        val typography = HeadingInference(defaultFontHalfPoints)
        val numbering = NumberedHeadings()
        val adjacentCentered = HashSet<Int>()
        private var previousCentered: Int? = null
        private var firstPageEnded = false
        private var coverFieldCount = 0
        private var coverHasChoices = false
        private var coverHasProse = false
        var formCoverEnd = 0
            private set
        var firstFormBodyParagraph: Int? = null
            private set

        fun recordParagraph(value: ParagraphBuilder, ordinal: Int) {
            if (value.startsNewPage) {
                previousCentered = null
                if (ordinal > 1 && !firstPageEnded) {
                    firstPageEnded = true
                    if (coverFieldCount >= 2 && coverHasChoices && !coverHasProse) formCoverEnd = ordinal - 1
                }
            }
            if (value.segments.none { !it.markdown && (it.image != null || it.text.isNotBlank()) }) return
            if (formCoverEnd > 0 && firstFormBodyParagraph == null) firstFormBodyParagraph = ordinal
            if (!firstPageEnded) {
                // Multiple form fields and choices on the opening page distinguish a cover from prose.
                val text = value.segments.asSequence().filterNot { it.markdown }.joinToString("") { it.text }.trim()
                if (text.length in 2..80 && (text.last() in ":：" || text.first() == '＜' && text.last() == '＞' ||
                        text.first() == '<' && text.last() == '>')) coverFieldCount++
                if (text.any { it in "□☐☑☒" }) coverHasChoices = true
                if (!value.hasNumbering && text.length >= 80 && text.last() in ".。!?！？") coverHasProse = true
            }
            if (value.centered) {
                previousCentered?.let {
                    adjacentCentered.add(it)
                    adjacentCentered.add(ordinal)
                }
            }
            previousCentered = ordinal.takeIf { value.centered }
        }

        fun recordTable() {
            previousCentered = null
            numbering.table()
        }
    }

    private fun paragraphTypography(value: ParagraphBuilder): HeadingInference.Typography {
        val style = resolveStyle(value.styleId ?: pkg.defaultParagraphStyleId)
        val defaultFont = style.fontHalfPoints ?: pkg.defaultFontHalfPoints
        val fontCounts = HashMap<Int, Int>()
        var visible = 0
        var bold = 0
        for (segment in value.segments) {
            if (segment.markdown) continue
            val count = segment.text.count { !it.isWhitespace() && !it.isLowSurrogate() }
            if (count == 0) continue
            val characterStyle = segment.styleId?.let(::resolveStyle)
            val complex = segment.usesComplexScript(style, characterStyle)
            val size = if (complex) {
                segment.complexFontHalfPoints ?: characterStyle?.complexFontHalfPoints ?: style.complexFontHalfPoints ?:
                    pkg.defaultRunStyle?.complexFontHalfPoints
            } else segment.fontHalfPoints ?: characterStyle?.fontHalfPoints ?: defaultFont
            if (size != null) fontCounts[size] = (fontCounts[size] ?: 0) + count
            if (effectiveBold(segment, style, characterStyle, complex)) bold += count
            visible += count
        }
        val dominantFont = fontCounts.entries.maxWithOrNull(compareBy({ it.value }, { -it.key }))?.key
        return HeadingInference.Typography(visible, dominantFont, bold > visible / 2)
    }

    private fun renderTableCell(value: ParagraphBuilder, partPath: String, isHeaderRow: Boolean, limit: Long, html: Boolean): String {
        val styled = monospaceSegments(value)
        val segments = if (value.hasIndent || !features.stripLeadingPrefix) styled else stripLeadingWhitespace(styled)
        val inline = renderInline(
            trimBoundaryWhitespace(segments, leading = true), partPath, inCell = true, suppressMarkers = isHeaderRow,
            paragraphStyle = resolveStyle(value.styleId ?: pkg.defaultParagraphStyleId), limit = limit, html = html,
        )
        return inline.trim()
    }

    private fun trimBoundaryWhitespace(segments: List<Segment>, leading: Boolean): List<Segment> {
        fun Segment.isVerbatim(): Boolean = code || markdown || image != null
        val last = segments.indexOfLast { it.isVerbatim() || it.text.isNotBlank() }
        if (last < 0) return emptyList()
        val first = if (leading) segments.indexOfFirst { it.isVerbatim() || it.text.isNotBlank() } else 0
        val trimFirst = leading && !segments[first].isVerbatim() && segments[first].text.first().isWhitespace()
        val trimLast = !segments[last].isVerbatim() && segments[last].text.last().isWhitespace()
        if (!trimFirst && !trimLast) return segments.subList(first, last + 1)
        val result = segments.subList(first, last + 1).toMutableList()
        if (trimFirst) result[0] = result.first().let { it.copy(text = it.text.trimStart()) }
        if (trimLast) result[result.lastIndex] = result.last().let { it.copy(text = it.text.trimEnd()) }
        return result
    }

    private fun monospaceSegments(value: ParagraphBuilder): List<Segment> {
        if (!features.monospaceAsCode) return value.segments
        val paragraphStyle = resolveStyle(value.styleId ?: pkg.defaultParagraphStyleId)
        return value.segments.map { segment ->
            val characterStyle = segment.styleId?.let(::resolveStyle)
            val code = !segment.markdown && segment.image == null && MonospaceFonts.matches(
                segment.text, segment.usesComplexScript(paragraphStyle, characterStyle), segment.monospaceFonts,
                characterStyle?.monospaceFonts.orEmpty(), paragraphStyle.monospaceFonts, pkg.defaultMonospaceFonts,
            )
            if (code) segment.copy(code = true) else segment
        }
    }

    /** 字面符号列表命中结果：[consumeLength] 为需从段流前端移除的**源**字符数（含前导空白与源标记）。 */
    private data class LiteralList(val level: Int, val marker: String, val consumeLength: Int)

    /**
     * 根据段首的字面符号和左缩进识别列表层级。每层缩进为 420 twip。
     * 无序标记使用 [OutputStyle.bulletMarker]。有序标记采用源文本。
     */
    private fun detectLiteralList(value: ParagraphBuilder): LiteralList? {
        if (value.indentLeft < LIST_INDENT) return null
        var consumed = 0
        for (seg in value.segments) {
            if (seg.image != null || seg.markdown) return null
            val lead = seg.text.indexOfFirst { !it.isWhitespace() }
            if (lead < 0) {
                consumed += seg.text.length
                continue
            }
            val text = seg.text.substring(lead)
            val bullet = "${outputStyle.bulletMarker} "
            // consumeLength 按源标记长度计（"☑ " 2 字符），与输出标记（"- [x] "）长度无关
            val marker: String
            val sourceLen: Int
            when {
                text.startsWith("• ") -> { marker = bullet; sourceLen = 2 }
                text.startsWith("☑ ") -> { marker = "${bullet}[x] "; sourceLen = 2 }
                text.startsWith("☐ ") -> { marker = "${bullet}[ ] "; sourceLen = 2 }
                else -> {
                    val matched = ORDERED_LITERAL.find(text)?.value ?: return null
                    marker = matched
                    sourceLen = matched.length
                }
            }
            val level = ((value.indentLeft / LIST_INDENT) - 1).coerceIn(0, MAX_LIST_LEVEL)
            return LiteralList(level, marker, consumed + lead + sourceLen)
        }
        return null
    }

    private fun removeMarkerPrefix(segments: List<Segment>, count: Int): List<Segment> {
        val out = ArrayList<Segment>(segments.size)
        var remaining = count
        for (seg in segments) {
            if (remaining <= 0) {
                out += seg
                continue
            }
            if (seg.text.length <= remaining) {
                remaining -= seg.text.length
                continue
            }
            out += seg.copy(text = seg.text.substring(remaining))
            remaining = 0
        }
        return out
    }

    private data class NumberedItem(val id: String?, val number: Long)
    private data class ListSection(val id: String, val level: Int)
    private data class ListMarker(
        val text: String,
        val newList: Boolean = false,
        val literal: Boolean = false,
        val number: Long? = null,
    )

    private fun listMarker(
        id: String?, level: Int, inCell: Boolean = false, html: Boolean = false, limit: Long = writer.remainingBlockBytes,
    ): ListMarker {
        val numId = id.orEmpty()
        for (deeper in level + 1..MAX_LIST_LEVEL) {
            val key = numId to deeper
            val restart = pkg.numbering[key]?.restart
            // lvlRestart 从 1 起算。缺省或超出上级范围时，直接父级触发重置。
            val trigger = when (restart) {
                0 -> null
                in 1..deeper -> restart
                else -> deeper
            }
            if (trigger == level + 1) orderedCounters.remove(key)
        }

        visibleListLevels.keys.removeAll { it > level }
        val key = numId to level
        val numbering = pkg.numbering[key]
        if (numbering == null || !numbering.ordered) {
            visibleListLevels.remove(level)
            return ListMarker("${outputStyle.bulletMarker} ")
        }

        val next = orderedCounters[key]?.plus(1) ?: numbering.start.toLong()
        orderedCounters[key] = next
        val defaultTemplate = "%" + (level + 1) + "."
        val format = numbering.marker
        val template = numbering.levelText ?: if (format == "none") "" else defaultTemplate
        val special = format !in setOf(null, "decimal") || template != defaultTemplate || next !in 0L..999_999_999
        if (special && outputStyle.numberingStyle == NumberingStyle.Preserve && format in numberFormats) {
            val out = BoundedMarkdown(limit)
            fun appendLiteral(text: String) {
                if (html) appendHtml(out, text.replace('\t', ' ')) else out.append(escapeInlineLiteral(text, inCell))
            }
            var cursor = 0
            var simplified = false
            for (match in numberPlaceholder.findAll(template)) {
                appendLiteral(template.substring(cursor, match.range.first))
                val referencedLevel = match.groupValues[1].toInt() - 1
                if (referencedLevel <= level) {
                    val refKey = numId to referencedLevel
                    val definition = pkg.numbering[refKey]
                    val number = orderedCounters[refKey] ?: definition?.start?.toLong() ?: 1L
                    val display = listNumber(number, definition?.marker, minOf(budget.maxTextPerParagraph.toLong(), out.remainingBytes).toInt())
                    if (display == null) simplified = true
                    out.append(display ?: number.toString())
                }
                cursor = match.range.last + 1
            }
            appendLiteral(template.substring(cursor))
            if (simplified) recordWarning(WarningCode.NumberingSimplified)
            visibleListLevels.remove(level)
            return ListMarker(out.toString().let { if (it.isBlank()) "" else "$it " }, literal = true, number = next)
        }
        if (special) recordWarning(WarningCode.NumberingSimplified)
        if (next !in 0L..999_999_999) {
            visibleListLevels.remove(level)
            val label = next.toString() + outputStyle.orderedMarker
            return ListMarker(if (html) "$label " else escapeInlineLiteral(label, inCell) + " ", literal = true, number = next)
        }
        val previous = visibleListLevels[level]
        val newList = previous != null && (previous.id != id || previous.number + 1 != next)
        visibleListLevels[level] = NumberedItem(id, next)
        return ListMarker("$next${outputStyle.orderedMarker} ", newList, number = next)
    }

    /** 移除段首及软换行后的前导空白。 */
    private fun stripLeadingWhitespace(segments: List<Segment>): List<Segment> {
        val out = ArrayList<Segment>(segments.size)
        var atLineStart = true
        for (seg in segments) {
            if (seg.image != null) {
                out.add(seg)
                atLineStart = false
                continue
            }
            if (seg.code) {
                out.add(seg)
                atLineStart = seg.text.substringAfterLast('\n').isBlank() &&
                    (atLineStart || '\n' in seg.text)
                continue
            }
            val parts = seg.text.split('\n')
            val stripped = parts.mapIndexed { index, part ->
                if (index > 0 || atLineStart) part.trimStart() else part
            }
            // 段尾停在行首（末段为空或纯空白）→ 下一 segment 同样按行首剥
            atLineStart = parts.last().isBlank() && (atLineStart || parts.size > 1)
            val joined = stripped.joinToString("\n")
            if (joined.isNotEmpty()) out += seg.copy(text = joined)
        }
        return out
    }

    // ---- 行内投影 ----

    private class LinkReference(val destination: String?, val missing: WarningCode) {
        var reported = false
        var styleReported = false
    }

    private fun bookmarkId(part: String, name: String): String =
        "doc2md-bookmark-" + sha256Hex(("$part" + '\u0000' + name).toByteArray(Charsets.UTF_8)).take(32)

    private fun renderInline(
        segments: List<Segment>, partPath: String, inCell: Boolean, suppressMarkers: Boolean, paragraphStyle: DocxStyle,
        limit: Long = budget.maxProjectionBytes, html: Boolean = false,
    ): String {
        val lineState = LineState()
        if (!markRevisions) return renderInlineRange(segments, partPath, inCell, suppressMarkers, lineState, paragraphStyle, limit, html)
        val out = BoundedMarkdown(limit)
        var start = 0
        while (start < segments.size) {
            val revision = segments[start].revision
            var end = start + 1
            while (end < segments.size && segments[end].revision == revision) end++
            val content = renderInlineRange(
                segments.subList(start, end), partPath, inCell, suppressMarkers, lineState, paragraphStyle, out.remainingBytes, html,
            )
            if (html && revision != null && content.isNotBlank()) {
                val tag = if (revision == RevisionMark.Deletion) "del" else "ins"
                out.append("<$tag>").append(content).append("</$tag>")
            } else out.append(revision?.wrap(content) ?: content)
            start = end
        }
        return out.toString()
    }

    private fun renderInlineRange(
        segments: List<Segment>, partPath: String, inCell: Boolean, suppressMarkers: Boolean, lineState: LineState,
        paragraphStyle: DocxStyle, limit: Long, html: Boolean, renderLinks: Boolean = true,
    ): String {
        val out = BoundedMarkdown(limit)
        var i = 0
        var previousWasImage = false
        while (i < segments.size) {
            val seg = segments[i]
            val image = seg.image
            val link = seg.linkReference.takeIf { renderLinks && !seg.markdown }
            if (image != null && link == null) {
                if (writeImage(out, image, partPath, inCell, spaceBefore = previousWasImage, html = html)) {
                    previousWasImage = true
                    lineState.atLineStart = false
                }
                i++
                continue
            }
            previousWasImage = false
            if (seg.markdown) {
                out.append(seg.text)
                lineState.atLineStart = false
                i++
            } else if (link != null) {
                var j = i + 1
                while (j < segments.size && segments[j].linkReference === link && !segments[j].markdown) j++
                val validUrl = link.destination?.takeIf { destination ->
                    features.hyperlinks && destination.none { it.code < 0x20 || it.code == 0x7f }
                }
                if (!link.reported) {
                    if (!features.hyperlinks) recordDrop(DroppedKind.Hyperlink)
                    else if (validUrl == null) recordWarning(link.missing)
                    link.reported = true
                }
                val label = segments.subList(i, j)
                if (validUrl != null && outputStyle.legacyFormatting && !link.styleReported &&
                    label.any { it.image == null && inlineFormat(it, false, paragraphStyle).let { style -> style.bold || style.italic || style.strike } }
                ) {
                    recordDrop(DroppedKind.LinkFormatting)
                    link.styleReported = true
                }
                var suffix = ""
                if (validUrl != null && html) {
                    out.append("<a href=\"")
                    appendHtml(out, validUrl)
                    out.append("\">")
                    suffix = "</a>"
                } else if (validUrl != null) {
                    val destination = BoundedMarkdown(out.remainingBytes).append("](")
                    for (char in validUrl) {
                        when (char) {
                            ' ' -> destination.append("%20")
                            '|' -> destination.append("%7C")
                            '<' -> destination.append("%3C")
                            '>' -> destination.append("%3E")
                            '\\', '(', ')', '&' -> destination.append('\\').append(char)
                            else -> destination.append(char)
                        }
                    }
                    suffix = destination.append(')').toString()
                    out.escapeTrailingBang()
                    out.append('[')
                }
                val suffixBytes = utf8Bytes(suffix)
                out.requireSpace(suffixBytes)
                out.append(renderInlineRange(
                    label, partPath, inCell,
                    suppressMarkers = outputStyle.legacyFormatting && (suppressMarkers || validUrl != null),
                    lineState, paragraphStyle, out.remainingBytes - suffixBytes, html, renderLinks = false,
                )).append(suffix)
                i = j
            } else {
                var j = i + 1
                while (j < segments.size && segments[j].image == null && !segments[j].markdown &&
                    (!renderLinks || segments[j].linkReference == null)
                ) j++
                out.append(renderText(segments.subList(i, j), inCell, lineState, suppressMarkers, paragraphStyle, out.remainingBytes, html))
                i = j
            }
        }
        return out.toString()
    }

    private fun renderText(
        segments: List<Segment>,
        inCell: Boolean,
        lineState: LineState,
        suppressMarkers: Boolean,
        paragraphStyle: DocxStyle,
        limit: Long, html: Boolean,
    ): String {
        val out = BoundedMarkdown(limit)
        var start = 0
        while (start < segments.size) {
            val format = inlineFormat(segments[start], suppressMarkers, paragraphStyle)
            var end = start + 1
            while (end < segments.size && inlineFormat(segments[end], suppressMarkers, paragraphStyle) == format) end++
            val raw = segments.subList(start, end).joinToString("") { it.text }
            if (!features.underline || !features.subscriptSuperscript) for (segment in segments.subList(start, end)) {
                val style = segment.styleId?.let(::resolveStyle)
                val defaults = pkg.defaultRunStyle
                if (!features.underline &&
                    (segment.underline ?: style?.underline ?: paragraphStyle.underline ?: defaults?.underline) == true
                ) recordDrop(DroppedKind.Underline)
                if (!features.subscriptSuperscript) {
                    val axis = segment.verticalAlignment ?: style?.verticalAlignment ?: paragraphStyle.verticalAlignment ?: defaults?.verticalAlignment
                    if (axis != null && axis != VerticalAlignment.Baseline) recordDrop(DroppedKind.VerticalAlignment)
                }
            }
            if (html) writeHtmlRun(out, raw, format)
            else {
                var marker = outputStyle.emphasisMarker
                if (marker == "_" && (format.bold || format.italic)) {
                    val previous = segments.getOrNull(start - 1)?.text?.lastOrNull()
                    val next = segments.getOrNull(end)?.text?.firstOrNull()
                    val intraword = previous?.isLetterOrDigit() == true && raw.firstOrNull()?.isLetterOrDigit() == true ||
                        next?.isLetterOrDigit() == true && raw.lastOrNull()?.isLetterOrDigit() == true
                    if (intraword) marker = "*"
                }
                out.append(renderGroup(raw, format, inCell, lineState, out.remainingBytes, marker))
            }
            start = end
        }
        return out.toString()
    }

    private data class InlineFormat(
        val bold: Boolean,
        val italic: Boolean,
        val strike: Boolean,
        val underline: Boolean,
        val verticalTag: String?,
        val code: Boolean = false,
    ) {
        val hasHtml: Boolean get() = underline || verticalTag != null
    }

    private fun inlineFormat(segment: Segment, suppressMarkers: Boolean, paragraphStyle: DocxStyle): InlineFormat {
        if (segment.code) return CODE_FORMAT
        val needsStyle = !suppressMarkers || features.underline || features.subscriptSuperscript
        val style = if (needsStyle && segment.styleId != null) resolveStyle(segment.styleId) else null
        val defaults = pkg.defaultRunStyle
        val complex = segment.usesComplexScript(paragraphStyle, style)
        val vertical = if (features.subscriptSuperscript) {
            segment.verticalAlignment ?: style?.verticalAlignment ?: paragraphStyle.verticalAlignment ?: defaults?.verticalAlignment
        } else {
            null
        }
        return InlineFormat(
            bold = !suppressMarkers && effectiveBold(segment, paragraphStyle, style, complex),
            italic = !suppressMarkers && if (complex) {
                effectiveToggle(segment.complexItalic, defaults?.complexItalic, paragraphStyle.complexItalic, style?.complexItalic)
            } else effectiveToggle(segment.italic, defaults?.italic, paragraphStyle.italic, style?.italic),
            strike = !suppressMarkers && effectiveToggle(segment.strike, defaults?.strike, paragraphStyle.strike, style?.strike),
            underline = features.underline &&
                (segment.underline ?: style?.underline ?: paragraphStyle.underline ?: defaults?.underline) == true,
            verticalTag = when (vertical) {
                VerticalAlignment.Subscript -> "sub"
                VerticalAlignment.Superscript -> "sup"
                else -> null
            },
        )
    }

    private fun Segment.usesComplexScript(paragraph: DocxStyle, character: DocxStyle?): Boolean =
        (forceComplexFont ?: character?.complexScript ?: paragraph.complexScript ?: pkg.defaultRunStyle?.complexScript) == true

    private fun effectiveBold(segment: Segment, paragraph: DocxStyle, character: DocxStyle?, complex: Boolean): Boolean =
        if (complex) effectiveToggle(segment.complexBold, pkg.defaultRunStyle?.complexBold, paragraph.complexBold, character?.complexBold)
        else effectiveToggle(segment.bold, pkg.defaultRunStyle?.bold, paragraph.bold, character?.bold)

    private fun writeHtmlRun(out: BoundedMarkdown, text: String, format: InlineFormat) {
        val tags = if (format.code) listOf("code") else buildList {
            if (format.bold) add("strong")
            if (format.italic) add("em")
            if (format.strike) add("del")
            if (format.underline) add("u")
            format.verticalTag?.let(::add)
        }
        for (tag in tags) out.append("<$tag>")
        appendHtml(out, text, breaks = true)
        for (tag in tags.asReversed()) out.append("</$tag>")
    }

    private fun renderGroup(raw: String, format: InlineFormat, inCell: Boolean, lineState: LineState, limit: Long, marker: String): String {
        if (format.code && raw.isNotBlank()) {
            lineState.atLineStart = false
            return renderCodeSpan(raw, inCell)
        }
        val (bold, italic, strike, underline, verticalTag) = format
        val literalMath = italic && !bold && !strike && MATH_LITERAL.matches(raw.trim())
        val escaped = escapeMarkdown(raw, inCell, lineState, limit, literalMath)
        if (!bold && !italic && !strike && !format.hasHtml) return escaped
        // 仅含公式字面量的斜体片段直接输出公式定界符。
        val emphasize = italic && !literalMath
        // 组首尾空白移出标记外（防 CommonMark flanking 失效：`** 加粗 **` 不解析为强调）
        var start = 0
        var end = escaped.length
        while (start < end && escaped[start].isWhitespace()) start++
        while (end > start && escaped[end - 1].isWhitespace()) end--
        if (start == end) return escaped
        val lead = escaped.substring(0, start)
        val trail = escaped.substring(end)
        val open = buildString {
            if (bold) append(marker.repeat(2))
            if (emphasize) append(marker)
            if (strike) append("~~")
            if (underline) append("<u>")
            if (verticalTag != null) append("<$verticalTag>")
        }
        val close = buildString {
            if (verticalTag != null) append("</$verticalTag>")
            if (underline) append("</u>")
            if (strike) append("~~")
            if (emphasize) append(marker)
            if (bold) append(marker.repeat(2))
        }
        return lead + open + escaped.substring(start, end) + close + trail
    }

    private fun renderCodeSpan(raw: String, inCell: Boolean): String {
        var text = raw.replace("\r\n", " ").replace('\n', ' ').replace('\r', ' ')
        if (inCell) text = text.replace("|", "\\|")
        var current = 0
        var longest = 0
        for (char in text) {
            current = if (char == '\u0060') current + 1 else 0
            longest = maxOf(longest, current)
        }
        val ticks = "\u0060".repeat(longest + 1)
        val pad = if (text.startsWith('\u0060') || text.endsWith('\u0060') ||
            text.startsWith(' ') && text.endsWith(' ')
        ) " " else ""
        return ticks + pad + text + pad + ticks
    }

    private class LineState {
        var atLineStart: Boolean = true
    }

    /**
     * 单遍转义 + 行首结构防护。[inCell] 模式：`\|`、换行→空格（防断表），不做行首判定。
     * 行首（段首/软换行后）`#{1,6}␣`/`>`/`-␣`/`+␣`/`*␣`/`---`/`===`/`数字.)␣` 触发字符加反斜杠；
     * 基底 `\ `` `[` `]` 全程转义（反引号被转义顺带杜绝 ``` 围栏注入）。
     */
    private fun escapeMarkdown(
        text: String, inCell: Boolean, state: LineState, limit: Long, literalMath: Boolean,
    ): String {
        val out = BoundedMarkdown(limit)
        var atLineStart = state.atLineStart
        var i = 0
        val n = text.length
        while (i < n) {
            val c = text[i]
            if (c == '\r' || c == '\n') {
                if (c == '\r' && text.getOrNull(i + 1) == '\n') i++
                out.append(if (inCell) ' ' else '\n')
                atLineStart = !inCell
                i++
                continue
            }
            if (atLineStart && !inCell) {
                val consumed = escapeLineStart(text, i, out)
                if (consumed > 0) {
                    i += consumed
                    atLineStart = false
                    continue
                }
            }
            when (c) {
                '\\' -> out.append("\\\\")
                '`' -> out.append("\\`")
                '[' -> out.append("\\[")
                ']' -> out.append("\\]")
                '*', '_', '~' -> if (literalMath) out.append(c) else out.append('\\').append(c)
                '|' -> if (inCell) out.append("\\|") else out.append(c)
                '<' -> out.append("&lt;")
                '>' -> out.append("&gt;")
                '&' -> if (literalMath) out.append(c) else out.append("&amp;")
                else -> out.append(c)
            }
            if (c != ' ' && c != '\t') atLineStart = false
            i++
        }
        state.atLineStart = atLineStart
        return out.toString()
    }

    /** 行首结构转义：命中返回消耗的源字符数（已写入 out），未命中返回 0。 */
    private fun escapeLineStart(text: String, i: Int, out: Appendable): Int {
        val n = text.length
        val next = text.getOrNull(i + 1)
        // CommonMark 将空格和制表符视作标记后的空白。
        val nextIsBlankOrEnd = next == null || next in " \t\r\n"
        when (val c = text[i]) {
            '#' -> {
                var j = i
                while (j < n && text[j] == '#') j++
                if (j - i in 1..6 && (j == n || text[j] == ' ' || text[j] == '\t')) {
                    out.append("\\#")
                    return 1
                }
            }
            '>' -> {
                out.append("\\>")
                return 1
            }
            '-', '+' -> if (nextIsBlankOrEnd || (c == '-' && next == '-')) {
                out.append('\\').append(c)
                return 1
            }
            '*', '_' -> if (c == '*' && nextIsBlankOrEnd || next == c) {
                out.append('\\').append(c)
                return 1
            }
            '=' -> if (nextIsBlankOrEnd || next == '=') {
                out.append("\\=")
                return 1
            }
            in '0'..'9' -> {
                var j = i
                while (j < n && text[j] in '0'..'9') j++
                if (j - i <= 9 && j < n && (text[j] == '.' || text[j] == ')') &&
                    (j + 1 == n || text[j + 1] == ' ' || text[j + 1] == '\t')
                ) {
                    out.append(text, i, j).append('\\').append(text[j])
                    return j - i + 1
                }
            }
        }
        return 0
    }

    // ---- 样式与媒体 ----

    private fun resolveStyle(id: String?): DocxStyle {
        if (id == null) return DocxStyle("")
        val style = pkg.styles[id] ?: return DocxStyle(id)
        return resolvedStyles.getOrPut(id) { resolveStyleChain(style) }
    }

    private fun resolveStyleChain(style: DocxStyle): DocxStyle {
        val visited = HashSet<String>()
        var current = style
        var name = current.name
        var bold = current.bold
        var italic = current.italic
        var strike = current.strike
        var underline = current.underline
        var verticalAlignment = current.verticalAlignment
        var fontHalfPoints = current.fontHalfPoints
        val paragraphBorders = current.paragraphBorders.toMutableMap()
        val monospaceFonts = current.monospaceFonts.toMutableMap()
        var outline = current.outlineLevel
        var vanish = current.vanish
        var webHidden = current.webHidden
        var numberingId = current.numberingId
        var complexBold = current.complexBold
        var complexItalic = current.complexItalic
        var complexFontHalfPoints = current.complexFontHalfPoints
        var complexScript = current.complexScript
        visited.add(current.id)
        while (current.basedOn != null) {
            val parent = pkg.styles[current.basedOn] ?: break
            if (!visited.add(parent.id)) break
            current = parent
            name = name ?: current.name
            bold = combineStyleToggle(bold, current.bold)
            italic = combineStyleToggle(italic, current.italic)
            strike = combineStyleToggle(strike, current.strike)
            vanish = combineStyleToggle(vanish, current.vanish)
            webHidden = combineStyleToggle(webHidden, current.webHidden)
            underline = underline ?: current.underline
            verticalAlignment = verticalAlignment ?: current.verticalAlignment
            fontHalfPoints = fontHalfPoints ?: current.fontHalfPoints
            current.paragraphBorders.forEach { (side, visible) -> paragraphBorders.putIfAbsent(side, visible) }
            current.monospaceFonts.forEach { (script, mono) -> monospaceFonts.putIfAbsent(script, mono) }
            outline = outline ?: current.outlineLevel
            numberingId = numberingId ?: current.numberingId
            complexBold = combineStyleToggle(complexBold, current.complexBold)
            complexItalic = combineStyleToggle(complexItalic, current.complexItalic)
            complexFontHalfPoints = complexFontHalfPoints ?: current.complexFontHalfPoints
            complexScript = complexScript ?: current.complexScript
        }
        return style.copy(
            name = name,
            basedOn = current.basedOn,
            outlineLevel = outline,
            bold = bold,
            italic = italic,
            strike = strike,
            underline = underline,
            verticalAlignment = verticalAlignment,
            fontHalfPoints = fontHalfPoints,
            paragraphBorders = paragraphBorders,
            monospaceFonts = monospaceFonts,
            vanish = vanish,
            webHidden = webHidden,
            numberingId = numberingId,
            complexBold = complexBold,
            complexItalic = complexItalic,
            complexFontHalfPoints = complexFontHalfPoints,
            complexScript = complexScript,
        )
    }

    private fun isHidden(paragraphStyleId: String?, runStyleId: String?, vanish: Boolean?, webHidden: Boolean?): Boolean {
        if (retention.hiddenText != Keep.Drop) return false
        val paragraph = resolveStyle(paragraphStyleId ?: pkg.defaultParagraphStyleId)
        val character = runStyleId?.let(::resolveStyle)
        val defaults = pkg.defaultRunStyle
        return effectiveToggle(vanish, defaults?.vanish, paragraph.vanish, character?.vanish) ||
            effectiveToggle(webHidden, defaults?.webHidden, paragraph.webHidden, character?.webHidden)
    }

    private fun combineStyleToggle(first: Boolean?, second: Boolean?): Boolean =
        (first == true) xor (second == true)

    private fun effectiveToggle(direct: Boolean?, default: Boolean?, paragraph: Boolean?, character: Boolean?): Boolean =
        direct ?: (combineStyleToggle(default, paragraph) xor (character == true))

    private fun writeImage(
        out: BoundedMarkdown, occurrence: ImageOccurrence, partPath: String, inCell: Boolean, spaceBefore: Boolean,
        html: Boolean,
    ): Boolean {
        val sourceAlt = occurrence.drawing?.alt
        if (!features.imageAltText && sourceAlt != null) recordDrop(DroppedKind.ImageAltText)
        val alt = sourceAlt.takeIf { features.imageAltText }
        val media = occurrence.embedded?.let { mediaFor(partPath, it) }
        if (media == null) {
            if (spaceBefore) out.append(' ')
            val remoteId = occurrence.linked ?: occurrence.embedded
            val url = pkg.partRelationships[partPath]?.externalImages?.get(remoteId)
            when {
                url != null && features.externalImages -> {
                    recordWarning(WarningCode.ExternalImage)
                    writeImageLink(out, alt?.text ?: "外链图片", url, inCell, html)
                }
                url != null -> {
                    recordWarning(WarningCode.ExternalImageOmitted)
                    out.append("［外链图片未保留］")
                }
                else -> {
                    recordWarning(WarningCode.MissingImage)
                    out.append("［图片缺失］")
                }
            }
            return true
        }
        var bytes: ByteArray? = null
        val meta = mediaMeta.getOrPut(media.target) {
            val loaded = entrySession.entryBytes(media.target, budget.maxMediaBytes)
            bytes = loaded
            mediaMetaOf(media, loaded)
        }
        if (spaceBefore) out.append(' ')
        if (meta.warning != null) {
            recordWarning(meta.warning)
            val text = if (meta.warning == WarningCode.InvalidImage) "［图片校验失败］" else "［不支持图片格式］"
            out.append(text)
            return true
        }
        if (features.validateImages && meta.id !in images) countValidatedImage(meta)
        val resolver = options.imageResolver
        val altSource = if (features.imageAltText || resolver != null) alt?.source ?: ImageAltSource.Filename else null
        val reference = DocumentImageReference(
            id = meta.id,
            order = images[meta.id]?.order ?: (images.size + 1),
            mimeType = meta.mimeType,
            size = meta.size,
            sourceName = media.target.substringAfterLast('/'),
            alt = alt?.text,
            altSource = altSource,
        )
        images.putIfAbsent(meta.id, reference)
        if (altSource != null) imageAltSources[altSource] = (imageAltSources[altSource] ?: 0) + 1
        if (resolver == null) {
            out.append(DocxProjector.imagePlaceholder(meta.id))
        } else {
            val imageAlt = alt?.text ?: reference.sourceName
            out.requireSpace(utf8Bytes(imageAlt) + if (html) 20 else 5)
            val path = imagePaths.getOrPut(meta.id) {
                cancellation.check()
                val payload = DocxImagePayload(reference, bytes ?: entrySession.entryBytes(media.target, budget.maxMediaBytes))
                resolveImage(resolver, payload, partPath)
            }
            if (path.isBlank()) throw DocumentException("document_io", "ImageResolver 返回了空地址", part = partPath)
            writeImageLink(out, alt?.text ?: reference.sourceName, path, inCell, html)
        }
        return true
    }

    private fun countValidatedImage(meta: MediaMeta) {
        validatedImageBytes += meta.size
        if (meta.mimeType == "image/svg+xml") validatedSvgBytes += meta.size
        if (validatedImageBytes > budget.imageBudget.maxTotalImageBytes ||
            validatedSvgBytes > budget.imageBudget.maxTotalSvgBytes
        ) throw DocumentException("document_too_complex", Docx2MdMessages.DOCX_OVER_DEVICE_LIMIT)
    }

    private fun resolveImage(resolver: ImageResolver, payload: DocxImagePayload, partPath: String): String = try {
        resolver.resolve(payload)
    } catch (error: CancellationException) {
        throw error
    } catch (error: Exception) {
        throw DocumentException("document_io", "ImageResolver 保存图片失败", cause = error, part = partPath)
    }

    private fun writeImageLink(out: BoundedMarkdown, alt: String, path: String, inCell: Boolean, html: Boolean) {
        if (html) {
            val scheme = path.takeWhile { it !in ":/?#" }.takeIf { it.length < path.length && path[it.length] == ':' }
            if (scheme != null && scheme.lowercase() !in setOf("http", "https") || path.any { it.isISOControl() }) {
                recordWarning(WarningCode.MissingImage)
                out.append("［图片地址无效］")
                return
            }
            out.append("<img src=\"")
            appendHtml(out, path)
            out.append("\" alt=\"")
            appendHtml(out, alt)
            out.append("\">")
            return
        }
        out.append("![")
        alt.forEach { char ->
            when (char) {
                '\r', '\n', '\t' -> out.append(' ')
                '\\', '[', ']', '*', '_', '~', '\u0060' -> out.append('\\').append(char)
                '|' -> if (inCell) out.append("\\|") else out.append(char)
                '&' -> out.append("&amp;")
                '<' -> out.append("&lt;")
                '>' -> out.append("&gt;")
                else -> out.append(char)
            }
        }
        out.append("](")
        path.forEach { char ->
            when {
                char == '&' -> out.append("&amp;")
                char.code <= 0x20 || char in "()<>\\|" || char == '\u007f' ->
                    out.append('%').append(char.code.toString(16).uppercase().padStart(2, '0'))
                else -> out.append(char)
            }
        }
        out.append(')')
    }

    private fun mediaFor(partPath: String, relId: String): DocxMedia? =
        pkg.partRelationships[partPath]?.media?.get(relId) ?: pkg.media[relId].takeIf { partPath == pkg.documentPart }

    private data class HtmlParent(
        val buffer: BoundedMarkdown?,
        val cellDepth: Int,
        val propertiesDepth: Int,
        val span: Int,
        val horizontal: CellMerge,
        val vertical: CellMerge,
        val gridDepth: Int,
    )

    private class NestedTable {
        private var hasRows = false
        private var hasCells = false

        fun startRow() {
            hasCells = false
        }

        fun nextCellSeparator(): String {
            val separator = when {
                hasCells -> " ｜"
                hasRows -> "；"
                else -> ""
            }
            hasRows = true
            hasCells = true
            return separator
        }
    }

    private class RowScope(val depth: Int) {
        var propertiesDepth = -1
        var gridAfter = 0
        var revision: RevisionMark? = null
    }

    private enum class NoteKind(val element: String, val heading: String) {
        Footnote("footnote", "脚注"),
        Endnote("endnote", "尾注"),
        ;

        fun anchor(id: Int): String = "doc2md-$element-$id"
    }

    private class NoteSection(val kind: NoteKind, private val anchors: Boolean) {
        private val presentIds = HashSet<Int>()

        fun writeEntry(writer: ProjectionWriter, id: Int?) {
            if (id != null && presentIds.add(id) && anchors) writer.writeParagraph(anchor(id))
        }

        fun writeMissingEntry(writer: ProjectionWriter, id: Int): Boolean {
            if (id in presentIds) return false
            writer.writeParagraph(anchor(id) + " ［${kind.heading}正文缺失］")
            return true
        }

        private fun anchor(id: Int): String = "<a id=\"${kind.anchor(id)}\"></a>[$id]"
    }

    private enum class RevisionMark(private val open: String, private val close: String, private val tag: String) {
        Insertion("{++", "++}", "ins"),
        Deletion("{--", "--}", "del"),
        ;

        fun wrap(content: String): String = when {
            content.isBlank() -> content
            open in content || close in content -> "<$tag>$content</$tag>"
            else -> open + content + close
        }
    }

    private data class ImageOccurrence(val embedded: String?, val linked: String?, val drawing: Drawing?)

    private data class ImageAlt(val text: String, val source: ImageAltSource)

    private class Drawing {
        var alt: ImageAlt? = null
            private set

        fun readVmlTitle(parser: XmlPullParser) {
            val title = parser.getAttributeValue("urn:schemas-microsoft-com:office:office", "title")
                ?: parser.getAttributeValue("", "title")
            title?.trim()?.takeIf { it.isNotEmpty() }?.let { alt = ImageAlt(it, ImageAltSource.Title) }
        }

        fun readAlt(parser: XmlPullParser) {
            val description = parser.getAttributeValue("", "descr")?.trim().orEmpty()
            val title = parser.getAttributeValue("", "title")?.trim().orEmpty()
            alt = when {
                description.isNotEmpty() -> ImageAlt(description, ImageAltSource.Description)
                title.isNotEmpty() -> ImageAlt(title, ImageAltSource.Title)
                else -> null
            }
        }
    }

    private data class MediaMeta(val id: String, val mimeType: String, val size: Long, val warning: WarningCode?)

    /** 从媒体字节计算内容 ID，并识别格式和校验结果。 */
    private fun mediaMetaOf(media: DocxMedia, bytes: ByteArray): MediaMeta {
        val sniff = ImageFormats.sniff(bytes, allowHeif = features.heifImages)
        val shouldValidate = features.validateImages &&
            (sniff != null || DocumentImageValidator.looksLikeSvg(bytes))
        val resource = if (shouldValidate) {
            cancellation.check()
            val result = try {
                DocumentImageValidator.validate(bytes, budget.imageBudget)
            } catch (_: DocumentException) {
                null
            }
            cancellation.check()
            result
        } else {
            null
        }
        val warning = when {
            shouldValidate && resource == null -> WarningCode.InvalidImage
            sniff == null && resource == null -> WarningCode.UnsupportedImageFormat
            else -> null
        }
        return MediaMeta(
            id = "docimg_" + sha256Hex(bytes).take(32),
            mimeType = resource?.mimeType ?: sniff?.let { mimeOf(it.format) } ?: media.mimeType,
            size = bytes.size.toLong(),
            warning = warning,
        )
    }

    private fun projectedElement(parser: XmlPullParser): String? {
        val namespace = parser.namespace
        val name = parser.name
        return when {
            namespace.isWordNamespace() -> name
            namespace == "urn:schemas-microsoft-com:vml" && name == "imagedata" -> name
            namespace.isMathNamespace() && (name in MATH_ROOTS || name == "r" || name == "t") -> name
            namespace.isDrawingPropertiesNamespace() && name in DRAWING_PROPERTIES -> name
            namespace.isDrawingNamespace() && (name == "blip" || name == "t") -> name
            name == "chart" && namespace in CHART_NAMESPACES -> name
            name == "OLEObject" && namespace == "urn:schemas-microsoft-com:office:office" -> "oleObject"
            else -> null
        }
    }

    private fun attr(parser: XmlPullParser, name: String, namespace: String? = null): String? =
        if (namespace == R_NS) {
            parser.getAttributeValue(R_NS, name) ?: parser.getAttributeValue(STRICT_R_NS, name)
        } else {
            parser.getAttributeValue(namespace ?: parser.namespace, name) ?: parser.getAttributeValue("", name)
        }

    private fun bool(value: String?, default: Boolean): Boolean = when (value?.lowercase()) {
        null -> default
        "0", "false", "off" -> false
        else -> true
    }

    /** [unsupported] = 创建时处于不支持对象（文本框等）内部：其 flush 被抑制（文本已丢弃，只剩副作用）。 */
    private class ParagraphBuilder(val inTable: Boolean, val unsupported: Boolean, val elementDepth: Int) {
        var styleId: String? = null
        var explicitOutline: Int? = null
        var numberingId: String? = null
        var directLevel: Int? = null
        var level: Int = 0
        var hasNumbering: Boolean = false
        var hasIndent: Boolean = false
        var indentLeft: Int = 0
        var keepNext: Boolean = false
        var spacingBefore: Int = 0
        var centered: Boolean = false
        var startsNewPage: Boolean = false
        var paragraphMark: RevisionMark? = null
        val borderEdges = HashMap<String, Boolean>()
        var chars: Int = 0
            private set
        var segments = ArrayList<Segment>()
            private set

        fun prepend(previous: ParagraphBuilder, budget: Budget) {
            if (previous.chars > budget.maxTextPerParagraph - chars ||
                previous.segments.size > budget.maxSegmentsPerParagraph - segments.size
            ) throw DocumentException("document_too_complex", Docx2MdMessages.DOCX_PARAGRAPH_OVER_LIMIT)
            chars += previous.chars
            previous.segments.addAll(segments)
            segments = previous.segments
        }

        fun hasLeftBorderOnly(style: DocxStyle): Boolean {
            fun visible(side: String): Boolean = (borderEdges[side] ?: style.paragraphBorders[side]) == true
            return visible("left") && paragraphBorderEdges.none { it != "left" && visible(it) }
        }

        fun appendText(value: String, state: RunState?, linkReference: LinkReference?, markdown: Boolean, revision: RevisionMark?) {
            if (value.isEmpty()) return
            chars += value.length
            segments += Segment(
                value,
                state?.bold,
                state?.italic,
                state?.strike,
                state?.styleId,
                linkReference,
                state?.underline,
                state?.verticalAlignment,
                markdown,
                state?.fontHalfPoints,
                state?.monospaceFonts.orEmpty(),
                state?.forceComplexFont,
                revision,
                complexBold = state?.complexBold,
                complexItalic = state?.complexItalic,
                complexFontHalfPoints = state?.complexFontHalfPoints,
            )
        }
    }

    private data class Segment(
        val text: String,
        val bold: Boolean? = null,
        val italic: Boolean? = null,
        val strike: Boolean? = null,
        val styleId: String? = null,
        val linkReference: LinkReference? = null,
        val underline: Boolean? = null,
        val verticalAlignment: VerticalAlignment? = null,
        val markdown: Boolean = false,
        val fontHalfPoints: Int? = null,
        val monospaceFonts: Map<String, Boolean> = emptyMap(),
        val forceComplexFont: Boolean? = null,
        val revision: RevisionMark? = null,
        val code: Boolean = false,
        val image: ImageOccurrence? = null,
        val complexBold: Boolean? = null,
        val complexItalic: Boolean? = null,
        val complexFontHalfPoints: Int? = null,
    )

    private class RunState {
        var styleId: String? = null
        var bold: Boolean? = null
        var complexBold: Boolean? = null
        var complexItalic: Boolean? = null
        var complexFontHalfPoints: Int? = null
        var fontHalfPoints: Int? = null
        var monospaceFonts: Map<String, Boolean> = emptyMap()
        var forceComplexFont: Boolean? = null
        var italic: Boolean? = null
        var strike: Boolean? = null
        var underline: Boolean? = null
        var verticalAlignment: VerticalAlignment? = null
        var vanish: Boolean? = null
        var webHidden: Boolean? = null
    }

    companion object {
        /** 与 DocxWriter 写侧 LIST_INDENT 对偶：w:ind left = 420×(md 层+1)。 */
        private const val LIST_INDENT = 420
        private const val MAX_LIST_LEVEL = 9
        private const val BODY_OUTLINE_LEVEL = 9
        private val PARAGRAPH_RANGE_MARKERS = setOf(
            "bookmarkStart", "bookmarkEnd", "commentRangeStart", "commentRangeEnd", "permStart", "permEnd", "proofErr",
            "moveFromRangeStart", "moveFromRangeEnd", "moveToRangeStart", "moveToRangeEnd",
        )
        private const val R_NS = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
        private const val STRICT_R_NS = "http://purl.oclc.org/ooxml/officeDocument/relationships"
        private val DRAWING_PROPERTIES = setOf("inline", "anchor", "docPr")
        private val CHART_NAMESPACES = setOf(
            "http://schemas.openxmlformats.org/drawingml/2006/chart", "http://purl.oclc.org/ooxml/drawingml/chart",
        )
        private val MATH_ROOTS = setOf("oMath", "oMathPara")
        private val CODE_FORMAT = InlineFormat(false, false, false, false, null, code = true)
        private val HEADING_STYLE = Regex("(?i)^(?:heading|标题)[ -]?(\\d+)$")
        private val ORDERED_LITERAL = Regex("^(\\d{1,9})[.、)]\\s+")
        private val MATH_LITERAL = Regex("(\\$\\$|\\$)[^$]+(\\$\\$|\\$)")
    }
}

/** 内容寻址摘要（sha256 前 32 hex 由调用方截取）。 */
internal fun sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

internal fun mimeOf(format: ImageFormats.Format): String = when (format) {
    ImageFormats.Format.PNG -> "image/png"
    ImageFormats.Format.JPEG -> "image/jpeg"
    ImageFormats.Format.GIF -> "image/gif"
    ImageFormats.Format.WEBP -> "image/webp"
    ImageFormats.Format.HEIC -> "image/heic"
    ImageFormats.Format.HEIF -> "image/heif"
    ImageFormats.Format.HEIC_SEQUENCE -> "image/heic-sequence"
    ImageFormats.Format.HEIF_SEQUENCE -> "image/heif-sequence"
}

/** 在接收单元格时计入逻辑列、行和 UTF-8 字节，整表通过预算后才交给 sink。 */
internal class TableBuilder(private val budget: Budget, private val firstRowAsHeader: Boolean, firstHeader: Boolean) {
    private var syntheticHeader = !firstRowAsHeader && !firstHeader
    private var rowHeader = false
    val rows = ArrayList<List<String>>()
    val outputRows: List<List<String>> get() = if (syntheticHeader) listOf(emptyList<String>()) + rows else rows
    private val outputRowCount: Int get() = rows.size + if (syntheticHeader) 1 else 0
    private var row: MutableList<String>? = null
    private var cellCount = 0
    private var textBytes = 0L
    private var rowBytes = 0L
    private var rowGridWidth = 0
    private var declaredWidth = 0
    val width: Int get() = maxOf(rowGridWidth, declaredWidth)

    fun addGridColumn() {
        if (declaredWidth >= budget.maxColumnsPerTable) overLimit()
        declaredWidth++
    }

    fun startRow() {
        row = ArrayList()
        rowHeader = false
        rowBytes = 0L
    }

    fun discardRow() {
        row = null
        rowBytes = 0L
    }

    fun markHeader() {
        rowHeader = true
    }

    fun cellBudget(projectionRemaining: Long, span: Int = 1): Long {
        val cells = row ?: return minOf(budget.maxBytesPerCell, projectionRemaining)
        if (rows.isEmpty()) syntheticHeader = !firstRowAsHeader && !rowHeader
        checkCellSpan(span)
        val overhead = minimumTableBytes(outputRowCount + 1, maxOf(width, cells.size + span), trailingNewline = false)
        return minOf(budget.maxBytesPerCell, minOf(budget.maxBytesPerTable, projectionRemaining) - overhead - textBytes - rowBytes)
            .coerceAtLeast(0)
    }

    private fun checkCellSpan(span: Int) {
        val cells = row ?: return
        if (rows.size >= budget.maxRowsPerTable || span > budget.maxColumnsPerTable - cells.size ||
            span > budget.maxCellsPerTable - cellCount - cells.size
        ) overLimit()
        checkBytes(maxOf(width, cells.size + span), rowBytes)
    }

    fun addCell(text: String, span: Int) {
        val cells = row ?: return
        checkCellSpan(span)
        val bytes = rowBytes + utf8Bytes(text)
        checkBytes(maxOf(width, cells.size + span), bytes)
        cells.add(text)
        repeat(span - 1) { cells.add("") }
        rowBytes = bytes
    }

    fun addEmptyCells(count: Int) {
        if (count > 0) addCell("", count)
    }

    fun finishRow() {
        val cells = row ?: return
        if (rows.isEmpty()) syntheticHeader = !firstRowAsHeader && !rowHeader
        if (rows.size >= budget.maxRowsPerTable) overLimit()
        val nextWidth = maxOf(width, cells.size)
        checkBytes(nextWidth, rowBytes)
        rowGridWidth = maxOf(rowGridWidth, cells.size)
        cellCount += cells.size
        textBytes += rowBytes
        rows.add(cells)
        discardRow()
    }

    private fun checkBytes(prospectiveWidth: Int, prospectiveRowBytes: Long) {
        val overhead = minimumTableBytes(outputRowCount + 1, prospectiveWidth, trailingNewline = false)
        if (textBytes + prospectiveRowBytes + overhead > budget.maxBytesPerTable) overLimit()
    }

    private fun overLimit(): Nothing =
        throw DocumentException("document_too_complex", Docx2MdMessages.DOCX_TABLE_OVER_LIMIT)
}
