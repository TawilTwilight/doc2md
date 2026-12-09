package docx2md.docx

import docx2md.Docx2MdMessages
import org.xmlpull.v1.XmlPullParser
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.io.IOException
import java.nio.file.Files
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.zip.ZipException
import java.util.zip.ZipFile

/**
 * 校验 DOCX 包并读取正文、样式、编号、媒体和各部件的关系。
 * ZIP 条目的声明大小和解压字节均受预算限制。XML 读取拒绝 DTD 和未解析的实体引用。
 */
object DocxPackageReader {
    const val MAX_SOURCE_BYTES = 20L * 1024L * 1024L
    const val MAX_ENTRY_COUNT = 2048
    const val MAX_TOTAL_UNCOMPRESSED_BYTES = 128L * 1024L * 1024L
    const val MAX_XML_BYTES = 16L * 1024L * 1024L
    const val MAX_MEDIA_BYTES = 20L * 1024L * 1024L
    const val MAX_RELATIONSHIPS = 10_000
    const val MAX_STYLES = 4096
    const val MAX_NUMBERING = 4096
    const val MAX_MEDIA = 512
    const val MAX_XML_DEPTH = 64

    private const val CONTENT_TYPES = "[Content_Types].xml"
    private const val ROOT_RELS = "_rels/.rels"
    private const val NUMBERING_PART = "word/numbering.xml"
    private const val STYLES_PART = "word/styles.xml"
    private const val CONTENT_TYPES_NS = "http://schemas.openxmlformats.org/package/2006/content-types"
    private const val PACKAGE_RELATIONSHIPS_NS = "http://schemas.openxmlformats.org/package/2006/relationships"
    private const val WML_TYPE = "application/vnd.openxmlformats-officedocument.wordprocessingml"
    private const val MAIN_CONTENT_TYPE = "$WML_TYPE.document.main+xml"
    private const val WORD_PREFIX = "word/"

    /** A relationship Target carrying a URI scheme is an external reference, never a package part. */
    private val RELATIONSHIP_SCHEME = Regex("^[A-Za-z][A-Za-z0-9+.-]*:")

    @Throws(DocumentException::class)
    fun open(file: File, budget: Budget = Budget.Default): DocxPackage {
        if (!file.isFile || file.length() > budget.maxSourceBytes) throw DocumentException(
            if (file.length() > budget.maxSourceBytes) "document_too_large" else "document_invalid",
            Docx2MdMessages.DOCX_UNREADABLE_FILE,
        )
        try {
            val snapshot = openSnapshot(file, budget.maxSourceBytes)
            snapshot.zip.use { zip ->
                preflight(zip, budget)
                val contentTypes = readContentTypes(zip, budget)
                val documentPart = findDocumentPart(zip, contentTypes, budget)
                val documentRels = readRelationships(zip, relationshipPart(documentPart), budget)
                val allParts = documentRels.values.mapNotNull { it.target }.filter { it.startsWith(WORD_PREFIX) }
                val footnotes = noteParts(documentRels.values, allParts, "footnotes")
                val endnotes = noteParts(documentRels.values, allParts, "endnotes")
                val headers = relatedParts(documentRels, "header")
                val footers = relatedParts(documentRels, "footer")
                val comments = relatedParts(documentRels, "comments").values.toList().ifEmpty {
                    listOf("word/comments.xml").filter { zip.getEntry(it) != null }
                }.filter { zip.getEntry(it) != null }
                val partsWithRelationships =
                    (listOf(documentPart) + allParts + footnotes + endnotes + headers.values + footers.values + comments).distinct()
                val partRelationships = partsWithRelationships.associateWith { part ->
                    readPartRelationships(zip, relationshipPart(part), budget, contentTypes)
                }
                val stylesPart = relatedXmlPart(zip, documentRels, contentTypes, "styles", STYLES_PART)
                val numberingPart = relatedXmlPart(zip, documentRels, contentTypes, "numbering", NUMBERING_PART)
                val stylesRead = readStyles(zip, stylesPart, budget)
                val numbering = readNumbering(zip, numberingPart, budget, stylesRead.styles)
                return DocxPackage(
                    file = file,
                    styles = stylesRead.styles,
                    numbering = numbering,
                    media = partRelationships[documentPart]?.media.orEmpty(),
                    documentPart = documentPart,
                    footnoteParts = footnotes,
                    partRelationships = partRelationships,
                    budget = budget,
                    endnoteParts = endnotes,
                    anchoredFootnoteParts = footnotes,
                    headerRelationships = headers,
                    footerRelationships = footers,
                    defaultFontHalfPoints = stylesRead.defaultFontHalfPoints,
                    defaultParagraphStyleId = stylesRead.defaultParagraphStyleId,
                    commentParts = comments,
                    defaultMonospaceFonts = stylesRead.defaultMonospaceFonts,
                    defaultRunStyle = stylesRead.defaultRunStyle,
                    sourceSha256 = snapshot.sha256,
                )
            }
        } catch (error: DocumentException) {
            throw error
        } catch (_: OutOfMemoryError) {
            throw DocumentException("document_too_complex", Docx2MdMessages.DOCX_OVER_DEVICE_LIMIT)
        } catch (error: ZipException) {
            val encrypted = error.message?.contains("encrypt", ignoreCase = true) == true
            throw DocumentException(
                if (encrypted) "document_encrypted_or_unsupported" else "document_invalid",
                if (encrypted) Docx2MdMessages.DOCX_ENCRYPTED_OR_UNSUPPORTED else Docx2MdMessages.DOCX_INVALID_STRUCTURE,
                cause = error,
            )
        } catch (error: Exception) {
            throw DocumentException("document_invalid", Docx2MdMessages.DOCX_INVALID_STRUCTURE, cause = error)
        }
    }

    @Throws(DocumentException::class, IOException::class)
    fun <T> withEntry(pkg: DocxPackage, path: String, block: (InputStream) -> T): T =
        openSession(pkg).use { it.withEntry(path, block) }

    private fun <T> withEntry(
        zip: ZipFile, path: String, maxBytes: Long, xml: Boolean = isXml(path), block: (InputStream) -> T,
    ): T {
        val normalized = normalizePart(path)
        val entry = zip.getEntry(normalized)
            ?: throw DocumentException("document_invalid", Docx2MdMessages.DOCX_PART_MISSING, part = normalized)
        return LimitedInputStream(zip.getInputStream(entry), maxBytes).use { input ->
            // XML 部件的解析异常统一在此包装：part 由读取路径确定，行列号来自 kxml2。
            // 媒体部件不走该分支（不存在 XML 异常）。
            if (xml) parseXmlPart(normalized) { block(input) } else block(input)
        }
    }

    @Throws(DocumentException::class, IOException::class)
    fun entryBytes(pkg: DocxPackage, path: String, maxBytes: Long): ByteArray = withEntry(pkg, path) { input ->
        readBoundedBytes(input, maxBytes)
    }

    private fun readBoundedBytes(input: InputStream, maxBytes: Long): ByteArray {
        val out = java.io.ByteArrayOutputStream(minOf(maxBytes, 64 * 1024).toInt())
        val buffer = ByteArray(32 * 1024)
        var total = 0L
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            total += count
            if (total > maxBytes) throw DocumentException("document_too_complex", Docx2MdMessages.DOCX_PART_TOO_LARGE)
            out.write(buffer, 0, count)
        }
        return out.toByteArray()
    }

    /**
     * 打开共享同一 ZIP 快照的条目读取会话。各部件按 XML 或媒体预算读取。
     * 调用方应串行读取条目，并在读取完毕后关闭会话。
     */
    @Throws(DocumentException::class)
    fun openSession(pkg: DocxPackage): EntrySession = openSession(pkg, pkg.budget)

    internal fun openSession(pkg: DocxPackage, budget: Budget): EntrySession = try {
        val entryBudget = pkg.budget.copy(
            maxXmlBytes = minOf(pkg.budget.maxXmlBytes, budget.maxXmlBytes),
            maxMediaBytes = minOf(pkg.budget.maxMediaBytes, budget.maxMediaBytes),
        )
        val snapshot = openSnapshot(pkg.file, pkg.budget.maxSourceBytes)
        try {
            val expected = pkg.sourceSha256
            if (expected == null) {
                preflight(snapshot.zip, pkg.budget)
            } else if (expected != snapshot.sha256) {
                throw DocumentException("document_invalid", Docx2MdMessages.DOCX_SOURCE_CHANGED)
            }
            EntrySession(snapshot.zip, entryBudget)
        } catch (error: Throwable) {
            closeAfterFailure(error) { snapshot.zip.close() }
            throw error
        }
    } catch (error: DocumentException) {
        throw error
    } catch (error: ZipException) {
        throw DocumentException("document_invalid", Docx2MdMessages.DOCX_INVALID_STRUCTURE, cause = error)
    } catch (error: IOException) {
        throw DocumentException("document_io", Docx2MdMessages.DOCX_IO_FAILED, cause = error)
    } catch (error: Exception) {
        throw DocumentException("document_invalid", Docx2MdMessages.DOCX_INVALID_STRUCTURE, cause = error)
    }

    private data class SourceSnapshot(val zip: ZipFile, val sha256: String)

    /** 校验与投影打开独立快照，文件描述符关闭时移除临时副本。 */
    private fun openSnapshot(file: File, limit: Long): SourceSnapshot {
        val temporary = Files.createTempFile("docx2md-", ".zip")
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            LimitedInputStream(Files.newInputStream(file.toPath()), limit).use { input ->
                DigestOutputStream(Files.newOutputStream(temporary), digest).use { output -> input.copyTo(output) }
            }
            val sha256 = digest.digest().joinToString("") { "%02x".format(it) }
            return SourceSnapshot(ZipFile(temporary.toFile(), ZipFile.OPEN_READ or ZipFile.OPEN_DELETE), sha256)
        } catch (error: Throwable) {
            closeAfterFailure(error) { Files.deleteIfExists(temporary) }
            throw error
        }
    }

    private inline fun closeAfterFailure(error: Throwable, close: () -> Unit) {
        try {
            close()
        } catch (cleanup: IOException) {
            error.addSuppressed(cleanup)
        }
    }

    /** [EntrySession] 的对象侧读入口：预算档位（XML vs 媒体）与会话外逐次打开同源。 */
    internal fun <T> withSessionEntry(zip: ZipFile, path: String, budget: Budget, block: (InputStream) -> T): T =
        withEntry(zip, path, if (isXml(path)) budget.maxXmlBytes else budget.maxMediaBytes, block = block)

    internal fun sessionEntryBytes(zip: ZipFile, path: String, maxBytes: Long, budget: Budget): ByteArray =
        withEntry(zip, path, if (isXml(path)) budget.maxXmlBytes else budget.maxMediaBytes) { input ->
            readBoundedBytes(input, maxBytes)
        }

    /** 见 [openSession]。 */
    class EntrySession internal constructor(
        private val zip: ZipFile,
        private val budget: Budget,
    ) : Closeable {
        @Throws(DocumentException::class, IOException::class)
        fun <T> withEntry(path: String, block: (InputStream) -> T): T =
            DocxPackageReader.withSessionEntry(zip, path, budget, block)

        internal fun <T> withXmlEntry(path: String, block: (InputStream) -> T): T =
            DocxPackageReader.withEntry(zip, path, budget.maxXmlBytes, xml = true, block = block)

        @Throws(DocumentException::class, IOException::class)
        fun entryBytes(path: String, maxBytes: Long): ByteArray =
            DocxPackageReader.sessionEntryBytes(zip, path, maxBytes, budget)

        override fun close() {
            zip.close()
        }
    }

    /** 检查 ZIP 路径、压缩方式、重复条目及声明和实际解压大小。 */
    private fun preflight(zip: ZipFile, budget: Budget) {
        var count = 0
        var declaredTotal = 0L
        var actualTotal = 0L
        val names = HashSet<String>()
        val entries = zip.entries()
        while (entries.hasMoreElements()) {
            val entry = entries.nextElement()
            count++
            if (count > budget.maxEntryCount) throw DocumentException("document_too_complex", Docx2MdMessages.DOCX_TOO_MANY_PARTS)
            // ZIP directory entries conventionally carry one trailing slash. It is not an
            // empty path segment for validation purposes, while interior/duplicate slashes
            // remain rejected by normalizeEntryName.
            val entryName = if (entry.isDirectory && entry.name.endsWith('/')) entry.name.dropLast(1) else entry.name
            val normalized = normalizeEntryName(entryName)
            if (!names.add(normalized)) throw DocumentException("document_invalid", Docx2MdMessages.DOCX_DUPLICATE_PART_PATH)
            if (entry.isDirectory) continue
            if (entry.method != java.util.zip.ZipEntry.STORED && entry.method != java.util.zip.ZipEntry.DEFLATED) {
                throw DocumentException("document_encrypted_or_unsupported", Docx2MdMessages.DOCX_COMPRESSION_UNSUPPORTED)
            }
            val declared = entry.size
            if (declared > 0) {
                declaredTotal += declared
                if (declaredTotal > budget.maxTotalUncompressedBytes) throw DocumentException("document_too_complex", Docx2MdMessages.DOCX_DECLARED_TOTAL_TOO_LARGE)
                if (isXml(normalized) && declared > budget.maxXmlBytes) throw DocumentException("document_too_complex", Docx2MdMessages.DOCX_XML_PART_TOO_LARGE)
                if (!isXml(normalized) && normalized.startsWith("word/media/") && declared > budget.maxMediaBytes) {
                    throw DocumentException("document_too_complex", Docx2MdMessages.DOCX_MEDIA_PART_TOO_LARGE)
                }
            }
            // Header sizes are advisory. Read each entry once with the same bounded stream
            // used by the parser so zip bombs and unknown-size entries are rejected early.
            zip.getInputStream(entry).use { input ->
                val limit = when {
                    isXml(normalized) -> budget.maxXmlBytes
                    normalized.startsWith("word/media/") -> budget.maxMediaBytes
                    else -> budget.maxTotalUncompressedBytes
                }
                val buffer = ByteArray(32 * 1024)
                var entryTotal = 0L
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    entryTotal += read
                    actualTotal += read
                    if (entryTotal > limit || actualTotal > budget.maxTotalUncompressedBytes) {
                        throw DocumentException("document_too_complex", Docx2MdMessages.DOCX_ACTUAL_TOTAL_TOO_LARGE)
                    }
                }
            }
        }
        if (zip.getEntry(CONTENT_TYPES) == null || zip.getEntry(ROOT_RELS) == null) {
            throw DocumentException("document_invalid", Docx2MdMessages.DOCX_OPC_PART_MISSING)
        }
    }

    private data class PackageContentTypes(val overrides: Map<String, String>, val defaults: Map<String, String>) {
        fun typeOf(part: String): String? = overrides[part] ?: defaults[part.substringAfterLast('.', "").lowercase()]
    }

    private fun readContentTypes(zip: ZipFile, budget: Budget): PackageContentTypes {
        val overrides = LinkedHashMap<String, String>()
        val defaults = HashMap<String, String>()
        withEntry(zip, CONTENT_TYPES, budget.maxXmlBytes) { input ->
            val parser = docxParser(input)
            var rootSeen = false
            while (true) {
                when (parser.nextDocxEvent(CONTENT_TYPES)) {
                    XmlPullParser.START_TAG -> {
                        ensureDepth(parser.depth, budget)
                        if (parser.depth == 1) {
                            if (rootSeen || parser.name != "Types" || parser.namespace != CONTENT_TYPES_NS) invalidPart(CONTENT_TYPES)
                            rootSeen = true
                        }
                        if (parser.depth != 2 || parser.namespace != CONTENT_TYPES_NS) continue
                        val type = parser.getAttributeValue("", "ContentType") ?: continue
                        when (parser.name) {
                            "Override" -> {
                                val name = parser.getAttributeValue("", "PartName") ?: continue
                                val part = resolveRelationship(ROOT_RELS, name, null) ?: continue
                                if (zip.getEntry(part) != null) overrides[part] = type
                            }
                            "Default" -> {
                                val extension = parser.getAttributeValue("", "Extension")?.lowercase() ?: continue
                                if (defaults.size >= budget.maxEntryCount && extension !in defaults) {
                                    throw DocumentException("document_too_complex", Docx2MdMessages.DOCX_TOO_MANY_PARTS, part = CONTENT_TYPES)
                                }
                                defaults[extension] = type
                            }
                        }
                    }
                    XmlPullParser.END_DOCUMENT -> {
                        if (!rootSeen) invalidPart(CONTENT_TYPES)
                        break
                    }
                }
            }
        }
        return PackageContentTypes(overrides, defaults)
    }

    private fun findDocumentPart(zip: ZipFile, contentTypes: PackageContentTypes, budget: Budget): String {
        val mainRelationships = readRelationships(zip, ROOT_RELS, budget).values.filter { it.hasType("officeDocument") }
        if (mainRelationships.isNotEmpty()) {
            val target = mainRelationships.singleOrNull()?.target
            if (target != null && zip.getEntry(target) != null && contentTypes.typeOf(target) == MAIN_CONTENT_TYPE) return target
            throw DocumentException("document_invalid", Docx2MdMessages.DOCX_MAIN_DOCUMENT_MISSING, part = ROOT_RELS)
        }
        val candidates = contentTypes.overrides.filterValues { it == MAIN_CONTENT_TYPE }.keys
        return candidates.singleOrNull() ?: "word/document.xml".takeIf {
            candidates.isEmpty() && zip.getEntry(it) != null && contentTypes.overrides[it] in setOf(null, MAIN_CONTENT_TYPE)
        } ?: throw DocumentException("document_invalid", Docx2MdMessages.DOCX_MAIN_DOCUMENT_MISSING, part = CONTENT_TYPES)
    }

    private fun invalidPart(path: String): Nothing =
        throw DocumentException("document_invalid", Docx2MdMessages.DOCX_INVALID_STRUCTURE, part = path)

    private fun XmlPullParser.validateWordRoot(path: String, expected: String) {
        if (depth == 1 && (name != expected || !namespace.isWordNamespace())) invalidPart(path)
    }

    private fun relatedXmlPart(
        zip: ZipFile,
        relationships: Map<String, Relationship>,
        contentTypes: PackageContentTypes,
        kind: String,
        fallback: String,
    ): String? {
        val typed = relationships.values.filter { it.hasType(kind) }
        val target = if (typed.isEmpty()) zip.getEntry(fallback)?.name else typed.singleOrNull()?.target
        if (target == null) {
            if (typed.isNotEmpty()) throw DocumentException("document_invalid", Docx2MdMessages.DOCX_INVALID_STRUCTURE)
            return null
        }
        val declared = contentTypes.overrides[target]
        if (declared != null && declared != "$WML_TYPE.$kind+xml") {
            throw DocumentException("document_invalid", Docx2MdMessages.DOCX_INVALID_STRUCTURE, part = target)
        }
        return target
    }

    /** 与 DocxProjector 的同名助手同语义：缺省取 [default]，"0"/"false"/"off" 为 false，其余为 true。 */
    private fun bool(value: String?, default: Boolean): Boolean = when (value?.lowercase()) {
        null -> default
        "0", "false", "off" -> false
        else -> true
    }

    private data class StylesRead(
        val styles: Map<String, DocxStyle>,
        val defaultFontHalfPoints: Int?,
        val defaultParagraphStyleId: String?,
        val defaultMonospaceFonts: Map<String, Boolean>,
        val defaultRunStyle: DocxStyle,
    )

    private fun readStyles(zip: ZipFile, path: String?, budget: Budget): StylesRead {
        val result = LinkedHashMap<String, DocxStyle>()
        var defaultFont: Int? = null
        var defaultParagraphStyle: String? = null
        var defaultMonospaceFonts = emptyMap<String, Boolean>()
        val defaultRunStyle = DocxStyleBuilder("")
        if (path != null) {
            withEntry(zip, path, budget.maxXmlBytes, xml = true) { input ->
                val parser = docxParser(input)
                val compatibility = MarkupCompatibility()
                var current: DocxStyleBuilder? = null
                var depth = 0
                var defaultDepth = -1
                var paragraphPropertiesDepth = -1
                var styleDepth = -1
                var numberingPropertiesDepth = -1
                var runPropertiesDepth = -1
                var defaultRunPropertiesDepth = -1
                var borderDepth = -1
                while (true) {
                    when (parser.nextDocxEvent(path)) {
                        XmlPullParser.START_TAG -> {
                            depth++
                            ensureDepth(depth, budget)
                            parser.validateWordRoot(path, "styles")
                            if (!compatibility.start(parser, depth) || !parser.namespace.isWordNamespace()) continue
                            when (parser.name) {
                                "style" -> {
                                    if (result.size >= budget.maxStyles) throw DocumentException("document_too_complex", Docx2MdMessages.DOCX_TOO_MANY_STYLES)
                                    current = DocxStyleBuilder(parser.getAttributeValue(null, "styleId"))
                                    styleDepth = depth
                                    if (parser.getAttributeValue(null, "type") == "paragraph" &&
                                        bool(parser.getAttributeValue(null, "default"), default = false)
                                    ) defaultParagraphStyle = current.id
                                }
                                "name" -> current?.name = parser.getAttributeValue(null, "val")
                                "basedOn" -> current?.basedOn = parser.getAttributeValue(null, "val")
                                "outlineLvl" -> current?.outlineLevel = parser.getAttributeValue(null, "val")?.toIntOrNull()
                                // 字符格式开关省略 w:val 时按启用处理。
                                "b", "i", "bCs", "iCs", "szCs", "cs", "rtl", "strike", "u", "vertAlign", "vanish", "webHidden" ->
                                    if (runPropertiesDepth == depth - 1 && parser.namespace.isWordNamespace()) {
                                        val style = if (defaultRunPropertiesDepth == depth - 2) defaultRunStyle else current
                                        style?.readRunProperty(parser.name, parser.getAttributeValue(parser.namespace, "val"))
                                    }
                                "docDefaults" -> defaultDepth = depth
                                "rPrDefault" -> if (defaultDepth == depth - 1) defaultRunPropertiesDepth = depth
                                "pPr" -> if (current != null) paragraphPropertiesDepth = depth
                                "numPr" -> if (paragraphPropertiesDepth == styleDepth + 1 && paragraphPropertiesDepth == depth - 1) {
                                    numberingPropertiesDepth = depth
                                }
                                "numId" -> if (numberingPropertiesDepth == depth - 1) {
                                    current?.numberingId = parser.getAttributeValue(parser.namespace, "val")
                                        ?: parser.getAttributeValue("", "val")
                                }
                                "rPr" -> if (paragraphPropertiesDepth < 0 && runPropertiesDepth < 0) runPropertiesDepth = depth
                                "pBdr" -> if (paragraphPropertiesDepth == depth - 1) borderDepth = depth
                                "sz" -> if (runPropertiesDepth == depth - 1) {
                                    val size = parser.getAttributeValue(null, "val").fontHalfPoints()
                                    if (defaultDepth >= 0) defaultFont = size else current?.fontHalfPoints = size
                                }
                                "rFonts" -> if (runPropertiesDepth == depth - 1 && parser.namespace.isWordNamespace()) {
                                    val fonts = MonospaceFonts.read(parser)
                                    if (defaultDepth >= 0) defaultMonospaceFonts = fonts else current?.monospaceFonts = fonts
                                }
                                in paragraphBorderEdges -> if (borderDepth == depth - 1 && parser.namespace.isWordNamespace()) {
                                    current?.paragraphBorders?.set(parser.name, parser.getAttributeValue(null, "val").isVisibleBorder())
                                }
                            }
                        }
                        XmlPullParser.END_TAG -> {
                            if (!compatibility.end(parser, depth) || !parser.namespace.isWordNamespace()) {
                                depth--
                                continue
                            }
                            if (depth == defaultDepth) defaultDepth = -1
                            if (depth == runPropertiesDepth) runPropertiesDepth = -1
                            if (depth == defaultRunPropertiesDepth) defaultRunPropertiesDepth = -1
                            if (depth == paragraphPropertiesDepth) paragraphPropertiesDepth = -1
                            if (depth == numberingPropertiesDepth) numberingPropertiesDepth = -1
                            if (depth == borderDepth) borderDepth = -1
                            depth--
                            // 样式元素闭合时登记其完整属性。
                            if (parser.name == "style") {
                                current?.let { builder -> builder.id?.let { result[it] = builder.build() } }
                                current = null
                                styleDepth = -1
                            }
                        }
                        XmlPullParser.END_DOCUMENT -> break
                    }
                }
            }
        }
        return StylesRead(result, defaultFont, defaultParagraphStyle, defaultMonospaceFonts, defaultRunStyle.build())
    }

    private fun readNumbering(
        zip: ZipFile, path: String?, budget: Budget, styles: Map<String, DocxStyle>,
    ): Map<Pair<String, Int>, DocxNumbering> {
        if (path == null) return emptyMap()
        val abstract = HashMap<String, AbstractNumbering>()
        val instances = HashMap<String, NumberingInstance>()
        var abstractLevelCount = 0
        var overrideCount = 0
        withEntry(zip, path, budget.maxXmlBytes, xml = true) { input ->
            val parser = docxParser(input)
            val compatibility = MarkupCompatibility()
            var definition: AbstractNumbering? = null
            var instance: NumberingInstance? = null
            var levelOverride: NumberingLevel? = null
            var level: NumberingLevel? = null
            var depth = 0
            while (true) {
                when (parser.nextDocxEvent(path)) {
                    XmlPullParser.START_TAG -> {
                        depth++
                        ensureDepth(depth, budget)
                        parser.validateWordRoot(path, "numbering")
                        if (!compatibility.start(parser, depth) || !parser.namespace.isWordNamespace()) continue
                        when (parser.name) {
                            "abstractNum" -> definition = parser.getAttributeValue(null, "abstractNumId")?.let { id ->
                                abstract.getOrPut(id) {
                                    ensureNumberingCapacity(abstract.size, budget, path)
                                    AbstractNumbering()
                                }
                            }
                            "numStyleLink" -> if (depth == 3) definition?.style = parser.getAttributeValue(null, "val")
                            "num" -> instance = parser.getAttributeValue(null, "numId")?.let { id ->
                                instances.getOrPut(id) {
                                    ensureNumberingCapacity(instances.size, budget, path)
                                    NumberingInstance()
                                }
                            }
                            "abstractNumId" -> instance?.abstractId = parser.getAttributeValue(null, "val")
                            "lvlOverride" -> {
                                val index = parser.getAttributeValue(null, "ilvl")?.toIntOrNull()
                                levelOverride = index?.let {
                                    instance?.overrides?.getOrPut(it) {
                                        ensureNumberingCapacity(overrideCount, budget, path)
                                        overrideCount++
                                        NumberingLevel()
                                    }
                                }
                            }
                            "lvl" -> {
                                val index = parser.getAttributeValue(null, "ilvl")?.toIntOrNull()
                                level = levelOverride ?: index?.let {
                                    definition?.levels?.getOrPut(it) {
                                        ensureNumberingCapacity(abstractLevelCount, budget, path)
                                        abstractLevelCount++
                                        NumberingLevel()
                                    }
                                }
                            }
                            "lvlText" -> level?.text = parser.getAttributeValue(null, "val")
                            "numFmt" -> level?.format = parser.getAttributeValue(null, "val")
                            "start" -> level?.start = parser.getAttributeValue(null, "val")?.toIntOrNull()
                            "lvlRestart" -> level?.restart = parser.getAttributeValue(null, "val")?.toIntOrNull()
                            "pStyle" -> level?.paragraphStyleId = parser.getAttributeValue(parser.namespace, "val")
                                ?: parser.getAttributeValue("", "val")
                            "startOverride" -> levelOverride?.startOverride = parser.getAttributeValue(null, "val")?.toIntOrNull()
                        }
                    }
                    XmlPullParser.END_TAG -> {
                        val active = compatibility.end(parser, depth)
                        depth--
                        if (!active || !parser.namespace.isWordNamespace()) continue
                        when (parser.name) {
                            "abstractNum" -> definition = null
                            "num" -> instance = null
                            "lvlOverride" -> levelOverride = null
                            "lvl" -> level = null
                        }
                    }
                    XmlPullParser.END_DOCUMENT -> break
                }
            }
        }
        val linkedInstances = abstract.values.mapNotNull { it.style }.distinct().associateWith { styleId ->
            var style = styles[styleId]
            val visited = HashSet<String>()
            while (style != null && style.numberingId == null && visited.add(style.id)) style = styles[style.basedOn]
            style?.numberingId
        }
        val resolved = HashMap<String, Map<Int, DocxNumbering>>()
        val result = LinkedHashMap<Pair<String, Int>, DocxNumbering>()
        for (id in instances.keys) {
            val chain = LinkedHashSet<String>()
            var current: String? = id
            while (current != null && current in instances && current !in resolved && chain.add(current)) {
                current = linkedInstances[abstract[instances[current]?.abstractId]?.style]
            }
            // Drop the links within a cycle. Direct definitions and overrides still apply.
            var inCycle = current in chain
            var inherited = resolved[current].orEmpty()
            for (numId in chain.reversed()) {
                val instance = instances.getValue(numId)
                val definition = abstract[instance.abstractId]?.levels.orEmpty()
                val levels = LinkedHashMap<Int, DocxNumbering>()
                for (index in (if (inCycle) emptySet() else inherited.keys) + definition.keys + instance.overrides.keys) {
                    val parent = if (inCycle) null else inherited[index]
                    val base = definition[index]?.resolve(parent) ?: parent
                    val level = checkNotNull(instance.overrides[index]?.resolve(base) ?: base)
                    ensureNumberingCapacity(result.size, budget, path)
                    levels[index] = level
                    result[numId to index] = level
                }
                resolved[numId] = levels
                inherited = levels
                if (numId == current) inCycle = false
            }
        }
        return result
    }

    private fun ensureNumberingCapacity(count: Int, budget: Budget, path: String) {
        if (count >= budget.maxNumbering) {
            throw DocumentException(
                "document_too_complex",
                Docx2MdMessages.DOCX_TOO_MANY_NUMBERING_DEFINITIONS,
                part = path,
            )
        }
    }

    private class NumberingInstance {
        var abstractId: String? = null
        val overrides = HashMap<Int, NumberingLevel>()
    }

    private class AbstractNumbering {
        var style: String? = null
        val levels = HashMap<Int, NumberingLevel>()
    }

    private class NumberingLevel {
        var format: String? = null
        var text: String? = null
        var start: Int? = null
        var startOverride: Int? = null
        var restart: Int? = null
        var paragraphStyleId: String? = null

        fun resolve(base: DocxNumbering?): DocxNumbering {
            val marker = format ?: base?.marker
            return DocxNumbering(
                marker != "bullet", marker, startOverride ?: start ?: base?.start ?: 1, restart ?: base?.restart,
                text ?: base?.levelText, paragraphStyleId ?: base?.paragraphStyleId,
            )
        }
    }

    private fun readRelationships(zip: ZipFile, path: String, budget: Budget): Map<String, Relationship> {
        val result = LinkedHashMap<String, Relationship>()
        if (zip.getEntry(normalizePart(path)) == null) return emptyMap()
        withEntry(zip, path, budget.maxXmlBytes) { input ->
            val parser = docxParser(input)
            var depth = 0
            while (true) {
                when (parser.nextDocxEvent(path)) {
                    XmlPullParser.START_TAG -> {
                        depth++; ensureDepth(depth, budget)
                        if (parser.name == "Relationship" && depth == 2 &&
                            (parser.namespace == PACKAGE_RELATIONSHIPS_NS || parser.namespace.isEmpty())
                        ) {
                            if (result.size >= budget.maxRelationships) throw DocumentException("document_too_complex", Docx2MdMessages.DOCX_TOO_MANY_RELATIONSHIPS)
                            val id = parser.getAttributeValue(null, "Id")
                            if (id != null) {
                                val target = parser.getAttributeValue(null, "Target")
                                val targetMode = parser.getAttributeValue(null, "TargetMode")
                                result[id] = Relationship(
                                    target = resolveRelationship(path, target, targetMode),
                                    external = externalHyperlink(target, targetMode),
                                    type = parser.getAttributeValue(null, "Type"),
                                )
                            }
                        }
                    }
                    XmlPullParser.END_TAG -> depth--
                    XmlPullParser.END_DOCUMENT -> break
                }
            }
        }
        return result
    }

    private fun noteParts(relationships: Collection<Relationship>, parts: List<String>, name: String): List<String> {
        val typed = relationships.mapNotNull { relationship ->
            relatedPart(relationship, name)
        }
        return typed.ifEmpty { parts.filter { it.substringAfterLast('/').startsWith(name) } }
    }

    private fun relatedParts(relationships: Map<String, Relationship>, name: String): Map<String, String> =
        relationships.mapNotNull { (id, relation) -> relatedPart(relation, name)?.let { id to it } }.toMap()

    private fun Relationship.hasType(name: String): Boolean =
        type == "http://schemas.openxmlformats.org/officeDocument/2006/relationships/$name" ||
            type == "http://purl.oclc.org/ooxml/officeDocument/relationships/$name"

    private fun relatedPart(relationship: Relationship, name: String): String? =
        relationship.target.takeIf { relationship.hasType(name) }

    private fun readPartRelationships(
        zip: ZipFile, relPart: String, budget: Budget, contentTypes: PackageContentTypes,
    ): DocxPartRelationships {
        val relationships = readRelationships(zip, relPart, budget)
        return DocxPartRelationships(
            media = readMedia(zip, relationships, budget, contentTypes),
            externalImages = relationships.mapNotNull { (id, rel) ->
                rel.external?.takeIf { rel.hasType("image") && validRemoteImage(it) }?.let { id to it }
            }.toMap(),
            hyperlinks = relationships.mapNotNull { (id, rel) ->
                rel.external?.takeIf { rel.hasType("hyperlink") || rel.type == null }?.let { id to it }
            }.toMap(),
        )
    }

    private fun readMedia(
        zip: ZipFile, relationships: Map<String, Relationship>, budget: Budget, contentTypes: PackageContentTypes,
    ): Map<String, DocxMedia> {
        val result = LinkedHashMap<String, DocxMedia>()
        relationships.forEach { (id, relation) ->
            val target = relation.target ?: return@forEach
            if (!relation.hasType("image") && !(relation.type == null && target.startsWith("word/media/"))) return@forEach
            val entry = zip.getEntry(target)?.takeUnless { it.isDirectory } ?: return@forEach
            if (entry.size > budget.maxMediaBytes) {
                throw DocumentException("document_too_complex", Docx2MdMessages.DOCX_MEDIA_PART_TOO_LARGE, part = target)
            }
            if (result.size >= budget.maxMedia) throw DocumentException("document_too_complex", Docx2MdMessages.DOCX_TOO_MANY_MEDIA)
            val mime = contentTypes.typeOf(target)?.takeIf { it.startsWith("image/") } ?: mimeFor(target)
            result[id] = DocxMedia(id, target, mime, entry.size.coerceAtLeast(0))
        }
        return result
    }

    private fun relationshipPart(path: String): String {
        val parent = path.substringBeforeLast('/', "")
        val name = path.substringAfterLast('/')
        return if (parent.isEmpty()) "_rels/$name.rels" else "$parent/_rels/$name.rels"
    }

    /**
     * Resolves an OPC relationship Target against the directory of the part that owns the
     * relationship part. Parent segments are legal, standard OOXML: a document relationship to
     * `../customXml/item1.xml` and a header relationship to `../media/image1.png` both stay inside
     * the package. Resolution therefore tracks a segment stack instead of concatenating text, and
     * reports a target as unusable only when it leaves the package root, carries a URI scheme, or
     * is otherwise malformed.
     *
     * Unusable targets are ignored per relationship rather than failing the document, because an
     * unrelated relationship must not hide otherwise readable content. This cannot widen file
     * access: ZIP entry names are still validated by [normalizeEntryName], and every part is read
     * through [withEntry], so a resolved name can only address an entry inside this package.
     *
     * Part names are URI paths, so non-ASCII and reserved characters arrive percent-encoded
     * (`%E5%9B%BE` is 图, `%25` is `%`) while the ZIP entry carries the decoded text. Each segment is
     * therefore decoded before it is matched against entry names; see [decodePartSegment].
     */
    private fun resolveRelationship(relPath: String, target: String?, targetMode: String?): String? {
        if (targetMode != null && !targetMode.equals("Internal", ignoreCase = true)) return null
        val reference = target?.substringBefore('#') ?: return null
        if (reference.isBlank() || RELATIONSHIP_SCHEME.containsMatchIn(reference)) return null
        if ('\\' in reference || '\u0000' in reference) return null
        val segments = ArrayList<String>()
        if (!reference.startsWith('/')) segments.addAll(relationshipBaseDir(relPath).split('/').filter { it.isNotEmpty() })
        for (segment in reference.removePrefix("/").split('/')) {
            when (segment) {
                // A single dot is a no-op reference segment; an empty segment is not a legal
                // package part name and an unmatched parent segment leaves the package root.
                "." -> Unit
                ".." -> if (segments.isEmpty()) return null else segments.removeAt(segments.lastIndex)
                "" -> return null
                else -> segments.add(decodePartSegment(segment) ?: return null)
            }
        }
        if (segments.isEmpty()) return null
        return segments.joinToString("/")
    }

    /** 外部超链接（w:hyperlink 投影用）：仅 TargetMode=External 且 http/https 保留，其余降级纯文本。 */
    private fun externalHyperlink(target: String?, targetMode: String?): String? {
        if (targetMode != null && !targetMode.equals("External", ignoreCase = true)) return null
        return target?.takeIf { it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true) }
    }

    private fun validRemoteImage(value: String): Boolean {
        val uri = runCatching { java.net.URI(value) }.getOrNull() ?: return false
        return uri.host != null && uri.userInfo == null && uri.scheme.lowercase() in setOf("http", "https")
    }

    /** Directory of the part owning [relPath]: `word` for `word/_rels/document.xml.rels`, `""` for `_rels/document.xml.rels`. */
    private fun relationshipBaseDir(relPath: String): String {
        val normalized = relPath.removePrefix("/")
        val index = normalized.lastIndexOf("/_rels/")
        return when {
            index >= 0 -> normalized.substring(0, index)
            normalized.startsWith("_rels/") -> ""
            else -> normalized.substringBeforeLast('/', "")
        }
    }

    /**
     * Decodes one OPC path segment to the text a ZIP entry is named with. Part names are URI
     * paths, so `%E5%9B%BE` means 图 and `%25` means `%`; escapes are decoded as UTF-8 bytes rather
     * than individual chars so multi-byte names survive. A malformed escape stays literal, matching
     * producers that never encoded `%`, while a segment that would decode into a separator, a
     * traversal marker or a control character is rejected instead of being resolved.
     */
    private fun decodePartSegment(segment: String): String? {
        if ('%' !in segment) return segment
        val bytes = java.io.ByteArrayOutputStream(segment.length)
        var index = 0
        while (index < segment.length) {
            if (segment[index] == '%') {
                val high = segment.getOrNull(index + 1)?.digitToIntOrNull(16)
                val low = segment.getOrNull(index + 2)?.digitToIntOrNull(16)
                if (high != null && low != null) {
                    bytes.write((high shl 4) or low)
                    index += 3
                    continue
                }
                bytes.write('%'.code)
                index++
                continue
            }
            val codePoint = segment.codePointAt(index)
            bytes.write(String(Character.toChars(codePoint)).toByteArray(Charsets.UTF_8))
            index += Character.charCount(codePoint)
        }
        val decoded = String(bytes.toByteArray(), Charsets.UTF_8)
        if (decoded.isEmpty() || decoded == "." || decoded == "..") return null
        if ('/' in decoded || '\\' in decoded || '\u0000' in decoded) return null
        return decoded
    }

    private fun normalizePart(path: String): String = normalizeEntryName(path).removePrefix("/")

    private fun normalizeEntryName(raw: String): String {
        if (raw.isBlank() || '\u0000' in raw || '\\' in raw || raw.startsWith('/') || raw.matches(Regex("^[A-Za-z]:.*"))) throw DocumentException("document_invalid", Docx2MdMessages.DOCX_INVALID_PART_PATH)
        val parts = raw.split('/')
        if (parts.any { it.isEmpty() || it == "." || it == ".." }) throw DocumentException("document_invalid", Docx2MdMessages.DOCX_PATH_ESCAPE)
        return parts.joinToString("/")
    }

    private fun isXml(path: String): Boolean = path.endsWith(".xml", true) || path.endsWith(".rels", true)
    private fun mimeFor(path: String): String = when (path.substringAfterLast('.', "").lowercase()) {
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "gif" -> "image/gif"
        "webp" -> "image/webp"
        else -> "application/octet-stream"
    }

    private fun ensureDepth(depth: Int, budget: Budget) {
        if (depth > budget.maxXmlDepth) throw DocumentException("document_too_complex", Docx2MdMessages.DOCX_XML_TOO_DEEP)
    }

    private data class Relationship(val target: String?, val external: String?, val type: String?)
    private class DocxStyleBuilder(val id: String?) {
        var name: String? = null; var basedOn: String? = null; var outlineLevel: Int? = null
        var bold: Boolean? = null; var italic: Boolean? = null; var strike: Boolean? = null
        var underline: Boolean? = null
        var verticalAlignment: VerticalAlignment? = null
        var fontHalfPoints: Int? = null
        var vanish: Boolean? = null
        var webHidden: Boolean? = null
        var numberingId: String? = null
        var complexBold: Boolean? = null
        var complexItalic: Boolean? = null
        var complexFontHalfPoints: Int? = null
        var complexScript: Boolean? = null
        val paragraphBorders = mutableMapOf<String, Boolean>()
        var monospaceFonts = emptyMap<String, Boolean>()
        fun readRunProperty(name: String, value: String?) {
            when (name) {
                "b" -> bold = bool(value, default = true)
                "i" -> italic = bool(value, default = true)
                "bCs" -> complexBold = bool(value, default = true)
                "iCs" -> complexItalic = bool(value, default = true)
                "szCs" -> complexFontHalfPoints = value.fontHalfPoints()
                "cs", "rtl" -> complexScript = complexScript.mergeScriptFlag(bool(value, default = true))
                "strike" -> strike = bool(value, default = true)
                "u" -> underline = value != "none"
                "vertAlign" -> verticalAlignment = value.verticalAlignment()
                "vanish" -> vanish = bool(value, default = true)
                "webHidden" -> webHidden = bool(value, default = true)
            }
        }

        fun build() = DocxStyle(
            id!!, name, basedOn, outlineLevel, bold, italic, strike, underline, verticalAlignment, fontHalfPoints,
            paragraphBorders.toMap(), monospaceFonts, vanish, webHidden, numberingId,
            complexBold, complexItalic, complexFontHalfPoints, complexScript,
        )
    }

    private class LimitedInputStream(private val delegate: InputStream, private val maxBytes: Long) : InputStream() {
        private var count = 0L
        override fun read(): Int {
            val value = delegate.read()
            if (value >= 0 && ++count > maxBytes) throw DocumentException("document_too_complex", Docx2MdMessages.DOCX_PART_TOO_LARGE)
            return value
        }
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            val value = delegate.read(buffer, offset, length)
            if (value > 0) {
                count += value
                if (count > maxBytes) throw DocumentException("document_too_complex", Docx2MdMessages.DOCX_PART_TOO_LARGE)
            }
            return value
        }
        override fun close() = delegate.close()
    }
}
