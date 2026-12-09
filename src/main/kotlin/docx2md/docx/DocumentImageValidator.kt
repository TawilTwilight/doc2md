package docx2md.docx

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.zip.CRC32
import java.util.zip.Inflater
import kotlin.math.ceil
import org.xmlpull.v1.XmlPullParser

/** 通过库的容器、尺寸及相应格式的结构检查，保留原始字节供调用方解码。 */
data class ValidatedDocumentImage(
    val bytes: ByteArray,
    val mimeType: String,
    val width: Int,
    val height: Int,
    val svgFontFamilies: List<String> = emptyList(),
    val svgItalicSubstituted: Boolean = false,
)

object DocumentImageValidator {
    const val MAX_IMAGE_BYTES = 10 * 1024 * 1024
    const val MAX_TOTAL_IMAGE_BYTES = 40 * 1024 * 1024
    const val MAX_SVG_BYTES = 2 * 1024 * 1024
    const val MAX_TOTAL_SVG_BYTES = 8 * 1024 * 1024
    const val MAX_EDGE = 8192
    const val MAX_PIXELS = 40_000_000L

    /** 检查容器和尺寸，PNG 还检查解压后的行结构。此入口不解码 JPEG、GIF、WebP 或 HEIF 的像素。 */
    @Throws(DocumentException::class)
    fun validate(bytes: ByteArray): ValidatedDocumentImage = validate(bytes, ImageBudget.Default)

    @Throws(DocumentException::class)
    fun validate(bytes: ByteArray, budget: ImageBudget): ValidatedDocumentImage {
        if (bytes.size > budget.maxImageBytes) invalid("图片超过大小限制")
        return when {
            bytes.startsWith(PNG_SIGNATURE) -> png(bytes, budget)
            bytes.size >= 4 && u8(bytes, 0) == 0xff && u8(bytes, 1) == 0xd8 -> jpeg(bytes, budget)
            looksLikeSvg(bytes) -> svg(bytes, budget)
            else -> validateOtherRaster(bytes, budget)
        }
    }

    private fun validateOtherRaster(bytes: ByteArray, budget: ImageBudget): ValidatedDocumentImage {
        val basic = ImageFormats.sniff(bytes, allowHeif = false)
        val info = when (basic?.format) {
            ImageFormats.Format.GIF -> RasterContainers.gif(bytes)
            ImageFormats.Format.WEBP -> RasterContainers.webp(bytes)
            else -> HeifImage.inspect(bytes, validateData = true)?.takeIf { it.hasPrimaryImageData }?.info
        } ?: invalid("图片容器无效或格式不受支持")
        val width = info.width ?: invalid("图片缺少可验证的宽度")
        val height = info.height ?: invalid("图片缺少可验证的高度")
        dimensions(width, height, budget)
        return ValidatedDocumentImage(bytes, mimeOf(info.format), width, height)
    }

    private fun svg(bytes: ByteArray, budget: ImageBudget): ValidatedDocumentImage {
        if (bytes.size > budget.maxSvgBytes) invalid("SVG 超过大小限制")
        val text = try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: Exception) { invalid("SVG 必须是合法 UTF-8") }
        val lowered = text.lowercase()
        if ("<!doctype" in lowered || "<!entity" in lowered) invalid("SVG 禁止 DOCTYPE 和 ENTITY")
        if ("data:" in lowered || "@import" in lowered) invalid("SVG 禁止外部样式和 data 资源")
        val fontFamilies = linkedSetOf<String>()
        var italic = false
        var nodes = 0
        var pathBytes = 0L
        var width = 0
        var height = 0
        val forbiddenElements = setOf(
            "script", "style", "foreignobject", "a", "iframe", "audio", "video", "canvas",
            "animate", "animatemotion", "animatetransform", "set", "discard",
        )
        try {
            val parser = docxParser(ByteArrayInputStream(bytes))
            while (true) {
                when (parser.nextToken()) {
                    XmlPullParser.END_DOCUMENT -> break
                    XmlPullParser.DOCDECL -> invalid("SVG 禁止 DOCTYPE 和 ENTITY")
                    XmlPullParser.PROCESSING_INSTRUCTION -> invalid("SVG 禁止处理指令")
                    XmlPullParser.ENTITY_REF -> if (parser.text == null) invalid("SVG 包含未知实体")
                    XmlPullParser.TEXT, XmlPullParser.CDSECT ->
                        if (parser.depth == 0 && !parser.text.isNullOrBlank()) invalid("SVG 根元素外存在文本")
                    XmlPullParser.START_TAG -> {
                        val name = parser.name.lowercase()
                        if (parser.namespace != SVG_NS) invalid("SVG 包含其他命名空间的元素")
                        if (parser.depth == 1) {
                            if (nodes != 0 || name != "svg") invalid("SVG 根元素必须是单个 svg")
                            width = svgPixels(parser.getAttributeValue("", "width"), budget)
                            height = svgPixels(parser.getAttributeValue("", "height"), budget)
                            if (width > 0 && height > 0) dimensions(width, height, budget)
                        }
                        if (++nodes > budget.maxSvgNodes || parser.depth > budget.maxSvgDepth) invalid("SVG 结构超过复杂度限制")
                        if (name in forbiddenElements || name.startsWith("animate")) invalid("SVG 包含脚本、动画或交互元素")
                        for (index in 0 until parser.attributeCount) {
                            val attrName = parser.getAttributeName(index).lowercase()
                            val value = parser.getAttributeValue(index).trim()
                            val valueLower = value.lowercase()
                            if (attrName.startsWith("on") || attrName == "base") invalid("SVG 禁止事件属性和基础 URL")
                            if (attrName == "href" || attrName == "src") {
                                if (!FRAGMENT_ID.matches(value)) invalid("SVG href 只允许本文件 fragment")
                            }
                            checkSvgResource(value)
                            if (attrName == "d") {
                                pathBytes += value.toByteArray(Charsets.UTF_8).size
                                if (pathBytes > budget.maxSvgPathBytes) invalid("SVG path 数据超过限制")
                            }
                            if (attrName == "font-family") collectFontFamilies(value, fontFamilies)
                            if (attrName == "font-style" && valueLower in setOf("italic", "oblique")) italic = true
                            if (attrName == "style") {
                                checkInlineStyle(value)
                                STYLE_FONT.findAll(value).forEach { collectFontFamilies(it.groupValues[1], fontFamilies) }
                                if (STYLE_ITALIC.containsMatchIn(value)) italic = true
                            }
                        }
                    }
                }
            }
        } catch (error: DocumentException) { throw error }
        catch (_: Exception) { invalid("SVG XML 结构无效") }
        if (nodes == 0) invalid("SVG 为空")
        return ValidatedDocumentImage(bytes, "image/svg+xml", width, height, fontFamilies.toList().sorted(), italic)
    }

    private fun svgPixels(value: String?, budget: ImageBudget): Int {
        val match = value?.trim()?.let(SVG_LENGTH::matchEntire) ?: return 0
        val scale = when (match.groupValues[2].lowercase()) {
            "in" -> 96.0
            "cm" -> 96.0 / 2.54
            "mm" -> 96.0 / 25.4
            "pt" -> 96.0 / 72
            "pc" -> 16.0
            else -> 1.0
        }
        val pixels = ceil(match.groupValues[1].toDouble() * scale)
        if (!pixels.isFinite() || pixels !in 0.0..budget.maxEdge.toDouble()) invalid("SVG 像素尺寸超过限制")
        return pixels.toInt()
    }

    private fun checkSvgResource(value: String) {
        if (value.any { it == '\\' || it == '@' } || "/*" in value || CSS_EXTERNAL_FUNCTION.containsMatchIn(value)) {
            invalid("SVG 禁止外部资源")
        }
        for (url in CSS_URL.findAll(value)) {
            val reference = FRAGMENT_URL.find(value, url.range.first)
            if (reference?.range?.first != url.range.first) invalid("SVG 资源只允许本文件 fragment")
        }
    }

    private fun checkInlineStyle(value: String) {
        for (entry in value.split(';')) {
            if (entry.isBlank()) continue
            val property = entry.substringBefore(':', "").trim().lowercase()
            if (property !in SVG_STYLE_PROPERTIES) invalid("SVG 内联样式属性不受支持")
        }
    }

    private fun collectFontFamilies(value: String, output: MutableSet<String>) {
        value.split(',').map { it.trim().trim('\'', '"') }.filter(String::isNotEmpty).forEach(output::add)
    }

    private fun png(bytes: ByteArray, budget: ImageBudget): ValidatedDocumentImage {
        var offset = PNG_SIGNATURE.size
        var width = 0; var height = 0; var bitDepth = 0; var colorType = 0; var interlace = 0
        var seenHeader = false; var seenPalette = false; var seenData = false; var dataEnded = false; var seenEnd = false
        val compressed = ByteArrayOutputStream()
        while (offset < bytes.size) {
            if (offset + 12 > bytes.size) invalid("PNG chunk 被截断")
            val length = u32(bytes, offset)
            if (length > Int.MAX_VALUE || offset.toLong() + 12 + length > bytes.size) invalid("PNG chunk 长度无效")
            val size = length.toInt(); val type = String(bytes, offset + 4, 4, Charsets.US_ASCII)
            if (type.length != 4 || type.any { it !in 'A'..'Z' && it !in 'a'..'z' } || !type[2].isUpperCase()) invalid("PNG chunk 类型无效")
            val crc = CRC32().apply { update(bytes, offset + 4, size + 4) }.value
            if (crc != u32(bytes, offset + 8 + size)) invalid("PNG chunk CRC 无效")
            when (type) {
                "IHDR" -> {
                    if (seenHeader || offset != PNG_SIGNATURE.size || size != 13) invalid("PNG IHDR 无效")
                    width = u32(bytes, offset + 8).toInt(); height = u32(bytes, offset + 12).toInt()
                    bitDepth = u8(bytes, offset + 16); colorType = u8(bytes, offset + 17); interlace = u8(bytes, offset + 20)
                    if (u8(bytes, offset + 18) != 0 || u8(bytes, offset + 19) != 0 || interlace !in 0..1) invalid("PNG 编码参数不受支持")
                    seenHeader = true
                }
                "PLTE" -> {
                    if (!seenHeader || seenPalette || seenData || size !in 3..768 || size % 3 != 0 || colorType in setOf(0, 4)) invalid("PNG PLTE 无效")
                    seenPalette = true
                }
                "IDAT" -> {
                    if (!seenHeader || seenEnd || dataEnded || (colorType == 3 && !seenPalette)) invalid("PNG IDAT 顺序无效")
                    seenData = true; compressed.write(bytes, offset + 8, size)
                }
                "IEND" -> { if (!seenData || seenEnd || size != 0) invalid("PNG IEND 无效"); seenEnd = true; if (offset + 12 != bytes.size) invalid("PNG IEND 后存在尾随数据") }
                else -> {
                    if (!seenHeader || seenEnd || type.first().isUpperCase()) invalid("PNG chunk 顺序或未知关键类型无效")
                    if (seenData) dataEnded = true
                }
            }
            offset += 12 + size
        }
        if (!seenEnd) invalid("PNG 缺少 IEND")
        dimensions(width, height, budget)
        val channels = when (colorType) { 0 -> 1; 2 -> 3; 3 -> 1; 4 -> 2; 6 -> 4; else -> invalid("PNG 颜色类型无效") }
        val allowedDepth = when (colorType) { 0 -> setOf(1, 2, 4, 8, 16); 2, 4, 6 -> setOf(8, 16); 3 -> setOf(1, 2, 4, 8); else -> emptySet() }
        if (bitDepth !in allowedDepth) invalid("PNG 位深无效")
        val bitsPerPixel = channels * bitDepth
        val rowLengths = if (interlace == 0) {
            List(height) { ((width.toLong() * bitsPerPixel + 7) / 8 + 1).toInt() }
        } else {
            val xStart = intArrayOf(0, 4, 0, 2, 0, 1, 0); val yStart = intArrayOf(0, 0, 4, 0, 2, 0, 1)
            val xStep = intArrayOf(8, 8, 4, 4, 2, 2, 1); val yStep = intArrayOf(8, 8, 8, 4, 4, 2, 2)
            buildList {
                for (pass in 0..6) {
                    val passWidth = if (width <= xStart[pass]) 0 else (width - xStart[pass] + xStep[pass] - 1) / xStep[pass]
                    val passHeight = if (height <= yStart[pass]) 0 else (height - yStart[pass] + yStep[pass] - 1) / yStep[pass]
                    if (passWidth > 0) repeat(passHeight) { add(((passWidth.toLong() * bitsPerPixel + 7) / 8 + 1).toInt()) }
                }
            }
        }
        val expected = rowLengths.sumOf(Int::toLong)
        var inflated = 0L
        var rowIndex = 0
        var rowOffset = 0
        var compressedRemaining = 0
        val inflater = Inflater()
        try {
            inflater.setInput(compressed.toByteArray())
            val buffer = ByteArray(32 * 1024)
            while (!inflater.finished()) {
                val read = inflater.inflate(buffer)
                if (read == 0) {
                    if (inflater.finished()) break
                    if (inflater.needsDictionary() || inflater.needsInput()) invalid("PNG IDAT 被截断")
                    invalid("PNG IDAT 无法继续解压")
                }
                for (index in 0 until read) {
                    if (rowIndex >= rowLengths.size) invalid("PNG 解压数据超过像素边界")
                    if (rowOffset == 0 && (buffer[index].toInt() and 0xff) !in 0..4) invalid("PNG 行过滤器无效")
                    rowOffset++
                    if (rowOffset == rowLengths[rowIndex]) { rowIndex++; rowOffset = 0 }
                }
                inflated += read
                if (inflated > expected) invalid("PNG 解压数据超过像素边界")
            }
            compressedRemaining = inflater.remaining
        } catch (error: DocumentException) { throw error }
        catch (_: Exception) { invalid("PNG IDAT 无法解压") }
        finally { inflater.end() }
        if (inflated != expected || rowIndex != rowLengths.size || rowOffset != 0 || compressedRemaining != 0) invalid("PNG 解压数据与像素参数不匹配")
        return ValidatedDocumentImage(bytes, "image/png", width, height)
    }

    private fun jpeg(bytes: ByteArray, budget: ImageBudget): ValidatedDocumentImage {
        var offset = 2; var width = 0; var height = 0; var seenFrame = false; var seenScan = false; var seenEoi = false
        var components = emptySet<Int>()
        while (offset < bytes.size) {
            if (u8(bytes, offset) != 0xff) invalid("JPEG 段之间存在无效字节")
            while (offset < bytes.size && u8(bytes, offset) == 0xff) offset++
            if (offset >= bytes.size) break
            val marker = u8(bytes, offset++)
            if (marker == 0xd8) invalid("JPEG 内部出现重复 SOI")
            if (marker == 0xd9) { if (!seenScan) invalid("JPEG 缺少扫描数据"); seenEoi = true; if (offset != bytes.size) invalid("JPEG EOI 后存在尾随数据"); break }
            if (marker == 0x01) continue
            if (marker == 0x00 || marker in 0xd0..0xd7) invalid("JPEG 扫描外出现无效标记")
            if (offset + 2 > bytes.size) invalid("JPEG 段被截断")
            val length = u16(bytes, offset); if (length < 2 || offset + length > bytes.size) invalid("JPEG 段长度无效")
            if (marker in SOF_MARKERS) {
                if (seenFrame || length < 8) invalid("JPEG 尺寸段无效")
                val count = u8(bytes, offset + 7)
                if (count == 0 || length != 8 + 3 * count) invalid("JPEG 帧分量数无效")
                components = (0 until count).mapTo(HashSet()) { u8(bytes, offset + 8 + 3 * it) }
                if (components.size != count) invalid("JPEG 帧的分量标识重复")
                height = u16(bytes, offset + 3); width = u16(bytes, offset + 5); seenFrame = true
                dimensions(width, height, budget)
            }
            if (marker == 0xda) {
                if (!seenFrame) invalid("JPEG SOS 出现在尺寸段之前")
                if (length < 6) invalid("JPEG 扫描头无效")
                val count = u8(bytes, offset + 2)
                if (count == 0 || length != 6 + 2 * count) invalid("JPEG 扫描分量数无效")
                val scanComponents = (0 until count).mapTo(HashSet()) { u8(bytes, offset + 3 + 2 * it) }
                if (scanComponents.size != count || !components.containsAll(scanComponents)) invalid("JPEG 扫描分量无效")
                seenScan = true
                offset += length
                val scanStart = offset
                while (offset + 1 < bytes.size) {
                    if (u8(bytes, offset) == 0xff && u8(bytes, offset + 1) != 0x00 && u8(bytes, offset + 1) !in 0xd0..0xd7) break
                    offset++
                }
                if (offset == scanStart) invalid("JPEG 扫描缺少压缩数据")
            } else offset += length
        }
        if (!seenFrame || !seenScan || !seenEoi) invalid("JPEG 缺少有效尺寸、扫描数据或 EOI")
        dimensions(width, height, budget)
        return ValidatedDocumentImage(bytes, "image/jpeg", width, height)
    }

    private fun dimensions(width: Int, height: Int, budget: ImageBudget) {
        if (width !in 1..budget.maxEdge || height !in 1..budget.maxEdge || width.toLong() * height > budget.maxPixels) invalid("图片像素尺寸超过限制")
    }
    internal fun looksLikeSvg(bytes: ByteArray): Boolean {
        val prefix = bytes.take(256).toByteArray().toString(Charsets.UTF_8).trimStart('\uFEFF', ' ', '\t', '\r', '\n')
        return prefix.startsWith('<')
    }
    private fun ByteArray.startsWith(prefix: ByteArray) = size >= prefix.size && prefix.indices.all { this[it] == prefix[it] }
    private fun u8(bytes: ByteArray, offset: Int) = bytes[offset].toInt() and 0xff
    private fun u16(bytes: ByteArray, offset: Int) = (u8(bytes, offset) shl 8) or u8(bytes, offset + 1)
    private fun u32(bytes: ByteArray, offset: Int): Long = (u8(bytes, offset).toLong() shl 24) or (u8(bytes, offset + 1).toLong() shl 16) or (u8(bytes, offset + 2).toLong() shl 8) or u8(bytes, offset + 3).toLong()
    private fun invalid(message: String): Nothing = throw DocumentException("image_resource_invalid", message)

    private val PNG_SIGNATURE = byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)
    private val SOF_MARKERS = setOf(0xc0, 0xc1, 0xc2, 0xc3, 0xc5, 0xc6, 0xc7, 0xc9, 0xca, 0xcb, 0xcd, 0xce, 0xcf)
    private const val SVG_NS = "http://www.w3.org/2000/svg"
    private val SVG_LENGTH = Regex("(?i)([+-]?(?:\\d+(?:\\.\\d*)?|\\.\\d+)(?:e[+-]?\\d+)?)(px|in|cm|mm|pt|pc)?")
    private val FRAGMENT_ID = Regex("#[A-Za-z_][A-Za-z0-9_.:-]*")
    private val FRAGMENT_URL = Regex("(?i)url\\s*\\(\\s*(['\"]?)#[A-Za-z_][A-Za-z0-9_.:-]*\\1\\s*\\)")
    private val CSS_URL = Regex("(?i)url\\s*\\(")
    private val CSS_EXTERNAL_FUNCTION = Regex("(?i)(?:image(?:-set)?|cross-fade|src|var|attr)\\s*\\(")
    private val SVG_STYLE_PROPERTIES = setOf(
        "fill", "fill-opacity", "fill-rule", "stroke", "stroke-width", "stroke-opacity", "stroke-dasharray",
        "stroke-dashoffset", "stroke-linecap", "stroke-linejoin", "stroke-miterlimit", "opacity", "color",
        "font", "font-family", "font-size", "font-style", "font-weight", "font-variant", "text-anchor",
        "letter-spacing", "word-spacing", "white-space", "dominant-baseline", "alignment-baseline",
        "text-decoration", "stop-color", "stop-opacity", "clip-path", "clip-rule", "mask", "filter",
        "display", "visibility", "marker-start", "marker-mid", "marker-end", "vector-effect", "transform",
    )
    private val STYLE_FONT = Regex("(?i)font-family\\s*:\\s*([^;}]+)")
    private val STYLE_ITALIC = Regex("(?i)font-style\\s*:\\s*(italic|oblique)\\b")
}
