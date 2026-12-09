package docx2md.docx

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.imageio.ImageIO

class DocxDocumentFeaturesTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun groupsBlockquotesInDocumentBody() {
        val quoteStyle = """<w:pStyle w:val="Citation"/>"""
        val extraBorder = """<w:pBdr><w:right w:val="single"/></w:pBdr>"""
        val first = paragraph(run("第一行") + "<w:r><w:br/></w:r>" + run("软换行"), quoteStyle)
        val second = paragraph(run("第二段"), leftBorder)
        val boxed = paragraph(run("边框框线"), quoteStyle + extraBorder)
        val cell = "<w:tbl><w:tr><w:tc>${paragraph(run("表格"), leftBorder)}</w:tc></w:tr></w:tbl>"
        val third = paragraph(run("第三段"), leftBorder)
        val styles = """
            <w:styles xmlns:w="$WORD">
              <w:style w:styleId="Base"><w:pPr>$leftBorder</w:pPr></w:style>
              <w:style w:styleId="Citation"><w:basedOn w:val="Base"/></w:style>
            </w:styles>
        """.trimIndent()
        val projector = document(first + second + boxed + cell + third, mapOf("word/styles.xml" to styles))
        assertEquals("第一行\n软换行\n\n第二段\n\n边框框线\n\n|  |\n| --- |\n| 表格 |\n\n第三段", projector.project().markdown)
        val options = ConvertOptions(features = Features(blockquoteBorders = true))
        val expected = "> 第一行\n> 软换行\n>\n> 第二段\n\n边框框线\n\n|  |\n| --- |\n| 表格 |\n\n> 第三段"
        assertEquals(expected, projector.convertToString(options).projection.markdown)
        val output = StringBuilder()
        val report = projector.convert(MarkdownSink.appending(output), options)
        assertEquals(expected, output.toString())
        assertEquals(5, report.blocksWritten)
    }

    @Test
    fun usesEffectiveBordersForBlockquotes() {
        val withCancel = """<w:pStyle w:val="Citation"/><w:pBdr><w:left w:val="nil"/></w:pBdr>"""
        val old = "<w:pPrChange><w:pPr>$leftBorder</w:pPr></w:pPrChange>"
        val styles = """<w:styles xmlns:w="$WORD"><w:style w:styleId="Citation"><w:pPr>$leftBorder</w:pPr></w:style></w:styles>"""
        val options = ConvertOptions(features = Features(blockquoteBorders = true))
        val projector = document(
            paragraph(run("取消"), withCancel) + paragraph(run("修订前"), old),
            mapOf("word/styles.xml" to styles),
        )
        assertEquals("取消\n\n修订前", projector.convertToString(options).projection.markdown)
    }

    @Test
    fun projectsEachReferencedHeaderAndFooterUsingItsOwnRelationships() {
        val reference = """<w:headerReference w:type="default" r:id="header"/>"""
        val body = paragraph(run("正文"), "<w:sectPr>$reference</w:sectPr>") +
            """<w:sectPr>$reference<w:footerReference w:type="default" r:id="footer"/></w:sectPr>"""
        val header = """<w:hdr xmlns:w="$WORD" xmlns:r="$REL"><w:p><w:hyperlink r:id="link">${run("页眉链接")}</w:hyperlink></w:p></w:hdr>"""
        val footer = """<w:ftr xmlns:w="$WORD">${paragraph(run("页脚内容"))}</w:ftr>"""
        val projector = document(
            body,
            mapOf(
                "word/parts/h.xml" to header,
                "word/parts/f.xml" to footer,
                "word/parts/unused.xml" to "<unclosed",
                "word/parts/_rels/h.xml.rels" to rels(relationship("link", "https://example.test/header", "hyperlink", external = true)),
            ),
            listOf(
                relationship("header", "parts/h.xml", "header"),
                relationship("orphan", "parts/unused.xml", "header"),
                relationship("footer", "parts/f.xml", "footer"),
                relationship("link", "https://example.test/body", "hyperlink", external = true),
            ),
        )
        assertEquals("正文", projector.convertToString(ConvertOptions.legacy()).projection.markdown)
        val options = ConvertOptions(features = Features(headersFooters = true))
        assertEquals(
            "正文\n\n## 页眉\n\n[页眉链接](https://example.test/header)\n\n## 页脚\n\n页脚内容",
            projector.convertToString(options).projection.markdown,
        )
    }

    @Test
    fun blankHeadersDoNotProduceASection() {
        val projector = document(
            paragraph(run("正文")) + """<w:sectPr><w:headerReference r:id="header"/></w:sectPr>""",
            mapOf("word/header.xml" to """<w:hdr xmlns:w="$WORD"><w:p/></w:hdr>"""),
            listOf(relationship("header", "header.xml", "header")),
        )
        assertEquals("正文", projector.convertToString(ConvertOptions(features = Features(headersFooters = true))).projection.markdown)
    }

    @Test
    fun infersHeadingsFromBodyTypography() {
        val bodyOutline = """<w:outlineLvl w:val="9"/>"""
        val normal = paragraph(run("这里是用于估算正文字号的普通段落。此段落提供正文样本。"), bodyOutline).repeat(22)
        val emphasized = """<w:b/><w:sz w:val="36"/>"""
        val title = paragraph(run("推断标题", emphasized))
        val body = paragraph(run("显式正文", emphasized), """<w:pStyle w:val="CustomHeading"/>$bodyOutline""")
        val inherited = paragraph(run("样式正文", emphasized), """<w:pStyle w:val="DerivedBody"/>""")
        val sentence = paragraph(run("有句末标点的强调句子。", emphasized))
        val explicit = paragraph(run("显式标题", emphasized), """<w:pStyle w:val="Heading3"/>""")
        val styles = """
            <w:styles xmlns:w="$WORD">
              <w:style w:styleId="Normal" w:type="paragraph" w:default="1">
                <w:rPr><w:sz w:val="22"/></w:rPr>
              </w:style>
              <w:style w:styleId="CustomHeading" w:type="paragraph">
                <w:pPr><w:outlineLvl w:val="1"/></w:pPr>
              </w:style>
              <w:style w:styleId="CustomBody" w:type="paragraph">
                <w:pPr>$bodyOutline</w:pPr>
              </w:style>
              <w:style w:styleId="DerivedBody" w:type="paragraph"><w:basedOn w:val="CustomBody"/></w:style>
            </w:styles>
        """.trimIndent()
        val projector = document(title + normal + body + inherited + sentence + explicit, mapOf("word/styles.xml" to styles))
        assertTrue(projector.project().markdown.startsWith("**推断标题**"))
        val options = ConvertOptions(features = Features(inferHeadings = true))
        val result = projector.convertToString(options)
        assertTrue(result.projection.markdown.startsWith("# 推断标题\n\n"))
        assertTrue(result.projection.markdown.contains("\n\n**显式正文**\n\n**样式正文**\n\n"))
        assertTrue(result.projection.markdown.endsWith("**有句末标点的强调句子。**\n\n### 显式标题"))
        assertEquals(listOf(InferredHeading(1, 1, 0.70)), result.report.inferredHeadings)
        assertEquals(projector.convertToString().report.stats, result.report.stats)
    }

    @Test
    fun headingInferenceAbstainsOnShortDocuments() {
        val body = paragraph(run("孤立的大字号段落", """<w:b/><w:sz w:val="54"/>"""))
        val projector = document(body)
        val options = ConvertOptions(features = Features(inferHeadings = true))
        assertEquals(projector.project().markdown, projector.convertToString(options).projection.markdown)
    }

    @Test
    fun infersManualChapterHierarchy() {
        fun text(value: String) = paragraph(run(value))
        val sectionBody = text("这段正文说明当前章节的内容与范围，并为章节提供上下文。")
        val table = "<w:tbl><w:tr><w:tc>${text("预算表内容")}</w:tc></w:tr></w:tbl>"
        val projector = document(
            text("一、研究背景") + text("（一）研究现状") + sectionBody + text("（二）研究目标") + sectionBody +
                text("二、经费预算") + table + text("1. 准备材料") + text("2. 提交申请"),
        )

        val result = projector.convertToString(ConvertOptions(features = Features(inferHeadings = true)))
        assertEquals(
            listOf("# 一、研究背景", "## （一）研究现状", "## （二）研究目标", "# 二、经费预算"),
            result.projection.markdown.lines().filter { it.startsWith('#') },
        )
        assertEquals(listOf(1, 2, 2, 1), result.report.inferredHeadings.map { it.level })
        assertTrue(result.projection.markdown.contains("准备材料"))
        assertTrue(result.projection.markdown.contains("提交申请"))
        assertTrue(projector.convertToString().report.inferredHeadings.isEmpty())

        val list = document(text("一、准备材料") + text("二、填写表格") + text("三、提交申请") + sectionBody)
        assertEquals(list.project().markdown, list.convertToString(ConvertOptions(features = Features(inferHeadings = true))).projection.markdown)
    }

    @Test
    fun distinguishesNumberedSectionsFromLists() {
        val numbering = """<w:numbering xmlns:w="$WORD"><w:abstractNum w:abstractNumId="1">
            <w:lvl w:ilvl="0"><w:start w:val="3"/><w:numFmt w:val="decimal"/><w:lvlText w:val="%1."/></w:lvl>
            </w:abstractNum><w:num w:numId="1"><w:abstractNumId w:val="1"/></w:num>
            <w:num w:numId="2"><w:abstractNumId w:val="1"/></w:num></w:numbering>"""
        fun item(id: Int, label: String, outline: String = "") = paragraph(
            run(label), """$outline<w:keepNext/><w:numPr><w:ilvl w:val="0"/><w:numId w:val="$id"/></w:numPr>""",
        )
        val body = paragraph(run("这是一段较长的说明，用于验证编号后面的段落属于这一节。"))
        val projector = document(
            item(1, "起始阶段", """<w:outlineLvl w:val="1"/>""") + body +
                item(1, "准备阶段") + body + item(1, "执行阶段") + body + item(2, "先打开文件") + item(2, "再保存文件"),
            mapOf("word/numbering.xml" to numbering),
        )

        val result = projector.convertToString(ConvertOptions(features = Features(inferHeadings = true)))
        assertEquals(listOf("## 3. 起始阶段", "## 4. 准备阶段", "## 5. 执行阶段"), result.projection.markdown.lines().filter { it.startsWith('#') })
        assertTrue(result.projection.markdown.endsWith("3. 先打开文件\n\n4. 再保存文件"))
        assertEquals(listOf(2, 2), result.report.inferredHeadings.map { it.level })
        val setext = projector.convertToString(ConvertOptions(features = Features(inferHeadings = true), style = OutputStyle(headingStyle = HeadingStyle.Setext)))
        assertTrue(setext.projection.markdown.startsWith("3\\. 起始阶段\n---"))
    }

    @Test
    fun alignsTableSectionHeadingLevels() {
        val table = "<w:tbl><w:tr><w:tc>${paragraph(run("内容"))}</w:tc></w:tr></w:tbl>"
        val first = paragraph(run("1. 第一节"), """<w:outlineLvl w:val="1"/>""")
        val second = paragraph("""<w:r><w:br w:type="page"/></w:r>""" + run("2. 第二节"))
        val third = paragraph(run("3. 第三节", """<w:b/><w:sz w:val="28"/>"""))
        val result = document(first + table + second + table + third + table)
            .convertToString(ConvertOptions(features = Features(inferHeadings = true)))

        assertTrue(result.projection.markdown.lines().any { it == "## 2\\. 第二节" })
        assertTrue(result.projection.markdown.lines().any { it == "## 3\\. 第三节" })
        assertEquals(listOf(2, 2), result.report.inferredHeadings.map { it.level })
    }

    @Test
    fun infersCenteredTitleWithConcentratedFontSamples() {
        fun title(value: String) = paragraph(run(value, """<w:sz w:val="44"/>"""), """<w:jc w:val="center"/>""")
        val body = paragraph(run("这是一段用于估算正文字号的普通段落。", """<w:sz w:val="24"/>""")).repeat(10)
        val pageBreak = paragraph("", """<w:pageBreakBefore/>""")
        val result = document(title("单位名称") + title("封面副题") + pageBreak + title("文档标题") + body)
            .convertToString(ConvertOptions(features = Features(inferHeadings = true)))

        assertEquals(listOf("# 文档标题"), result.projection.markdown.lines().filter { it.startsWith('#') })
        assertEquals(listOf(InferredHeading(3, 1, 0.70)), result.report.inferredHeadings)
    }

    @Test
    fun infersSectionsFromFullWidthNumbers() {
        val body = paragraph(run("これは節の内容と対象範囲について説明するための本文です。"))
        fun heading(label: String) = paragraph(run(label), """<w:keepNext/>""")
        val options = ConvertOptions(features = Features(inferHeadings = true))
        val outline = document(heading("１．研究の目的") + body + heading("（１）調査の範囲") + body +
            heading("（２）調査の方法") + body + heading("２．調査結果") + body)
            .convertToString(options)
        assertEquals(listOf("# １．研究の目的", "## （１）調査の範囲", "## （２）調査の方法", "# ２．調査結果"),
            outline.projection.markdown.lines().filter { it.startsWith('#') })
        val steps = document(heading("１．資料を確認") + heading("２．書類を提出"))
        assertEquals(steps.project().markdown, steps.convertToString(options).projection.markdown)
    }

    @Test
    fun infersTraditionalArticleHeadingsWithNumberedBodyClauses() {
        fun text(value: String) = paragraph(run(value))
        val numbering = """<w:numbering xmlns:w="$WORD"><w:abstractNum w:abstractNumId="1">
            <w:lvl w:ilvl="0"><w:numFmt w:val="decimal"/><w:lvlText w:val="%1."/></w:lvl>
            </w:abstractNum><w:num w:numId="1"><w:abstractNumId w:val="1"/></w:num></w:numbering>"""
        val automatedClause = paragraph(run("承辦機關應核對附件，並將案件審查結果通知申請人。"),
            """<w:numPr><w:ilvl w:val="0"/><w:numId w:val="1"/></w:numPr>""")
        val result = document(
            text("第一條：申請程序") + text("一、申請人應依規定備齊附件，並於期限內送交承辦機關審核。") +
                text("第二條：審查程序") + automatedClause,
            mapOf("word/numbering.xml" to numbering),
        ).convertToString(ConvertOptions(features = Features(inferHeadings = true)))
        assertEquals(listOf("# 第一條：申請程序", "# 第二條：審查程序"), result.projection.markdown.lines().filter { it.startsWith('#') })
    }

    @Test
    fun distinguishesIndentedClausesFromNestedLists() {
        val numbering = """<w:numbering xmlns:w="$WORD"><w:abstractNum w:abstractNumId="1">
            <w:lvl w:ilvl="0"><w:numFmt w:val="decimal"/><w:lvlText w:val="%1."/></w:lvl>
            <w:lvl w:ilvl="1"><w:numFmt w:val="decimal"/><w:lvlText w:val="%2."/></w:lvl>
            </w:abstractNum><w:num w:numId="1"><w:abstractNumId w:val="1"/></w:num></w:numbering>"""
        fun item(level: Int, text: String, section: Boolean = false) = paragraph(
            run(text, if (section) "<w:b/>" else ""),
            (if (section) "<w:keepNext/>" else "") + """<w:numPr><w:ilvl w:val="$level"/><w:numId w:val="1"/></w:numPr>""",
        )
        fun contents(sections: Boolean) = item(0, "Definitions", sections) +
            item(1, "Read the definitions before you use this agreement.") + item(0, "Obligations", sections) +
            item(1, "Supply all the supporting documents before the closing date.")
        val introduction = paragraph(run("Contract"), """<w:outlineLvl w:val="0"/>""") +
            paragraph(run("Agreed terms:", "<w:b/>"), "<w:keepNext/>")
        val parts = mapOf("word/numbering.xml" to numbering)
        val options = ConvertOptions(features = Features(inferHeadings = true))
        val sections = document(introduction + contents(true), parts).convertToString(options)
        assertEquals(listOf("# Contract", "## Agreed terms:", "### 1. Definitions", "### 2. Obligations"),
            sections.projection.markdown.lines().filter { it.startsWith('#') })
        assertTrue(sections.projection.markdown.lines().any { it.startsWith("1. Read the definitions") })
        val steps = document(introduction + contents(false), parts)
        assertEquals(steps.project().markdown, steps.convertToString(options).projection.markdown)
    }

    @Test
    fun startsHeadingInferenceAfterFormCover() {
        val size = """<w:b/><w:sz w:val="40"/>"""
        val center = """<w:jc w:val="center"/>"""
        val form = paragraph(run("申請編號：")) + paragraph(run("補助計畫", size), center) +
            paragraph(run("□ 個人申請")) + paragraph(run("公司名稱：")) +
            paragraph(run("中 華 民 國 年 月", size), center)
        val heading = paragraph(run("填寫說明", size), """<w:pageBreakBefore/>""")
        val body = paragraph(run("這是一段用於估算正文字號的普通段落。", """<w:sz w:val="24"/>""")).repeat(10)
        val result = document(form + heading + body).convertToString(ConvertOptions(features = Features(inferHeadings = true)))
        assertEquals(listOf("# 填寫說明"), result.projection.markdown.lines().filter { it.startsWith('#') })
    }

    @Test
    fun recognizesAuthoredTitlesInTemplates() {
        val emphasis = """<w:b/><w:sz w:val="44"/>"""
        fun styled(text: String, id: String) = paragraph(run(text, emphasis), """<w:pStyle w:val="$id"/>""")
        val body = paragraph(run("This body paragraph supplies ordinary text for the font baseline.", """<w:sz w:val="24"/>""")).repeat(10)
        val styles = """<w:styles xmlns:w="$WORD">
            <w:style w:type="paragraph" w:styleId="Title"><w:name w:val="Document title"/></w:style>
            <w:style w:type="paragraph" w:styleId="Subtitle"><w:name w:val="Document subtitle"/></w:style>
            </w:styles>"""
        val parts = mapOf("word/styles.xml" to styles)
        val options = ConvertOptions(features = Features(inferHeadings = true))
        val template = document(styled("[Publication title]", "Title") + styled("Authors: [Names]", "Subtitle") + body, parts)
        assertTrue(template.convertToString(options).report.inferredHeadings.isEmpty())
        val authored = document(styled("Research methods", "Title") + body, parts).convertToString(options)
        assertTrue(authored.projection.markdown.startsWith("# Research methods\n\n"))
    }

    @Test
    fun usesRotatedPrimaryHeifDimensions() {
        val bytes = heif()
        assertEquals(ImageFormats.Info(ImageFormats.Format.HEIC, 480, 640), ImageFormats.sniff(bytes))
        assertEquals(ImageFormats.Format.HEIF, ImageFormats.sniff(heif(brand = "mif1"))?.format)
        assertNull(ImageFormats.sniff(heif(brand = "avif")))
        assertNull(ImageFormats.sniff(bytes.copyOf(bytes.size - 1)))
        assertEquals(480, DocumentImageValidator.validate(bytes).width)
        assertThrows(DocumentException::class.java) { DocumentImageValidator.validate(heif(width = 50_000)) }
        val thumbnailOnly = heif(locationItem = 1)
        assertEquals(480, ImageFormats.sniff(thumbnailOnly)?.width)
        assertThrows(DocumentException::class.java) { DocumentImageValidator.validate(thumbnailOnly) }
        val projector = imageDocument("item.heic", bytes)
        assertEquals("［不支持图片格式］", projector.project().markdown)
        val options = ConvertOptions(
            features = Features(heifImages = true, validateImages = true),
            imageResolver = ImageResolver { image ->
                assertArrayEquals(bytes, image.bytes)
                assertEquals("image/heic", image.reference.mimeType)
                "media/item.heic"
            },
        )
        val result = projector.convertToString(options)
        assertEquals("![item.heic](media/item.heic)", result.projection.markdown)
        assertEquals(listOf(result.projection.images.single().id), result.report.imagesMaterialized)
    }

    @Test
    fun validatesGifWebpAndSvg() {
        val gif = Base64.getDecoder().decode("R0lGODlhAQABAIAAAAAAAP///yH5BAEAAAAALAAAAAABAAEAAAIBRAA7")
        val webp = Base64.getDecoder().decode("UklGRh4AAABXRUJQVlA4TBEAAAAvAYAAAAfQ//73v/+BiOh/AAA=")
        assertEquals(1, DocumentImageValidator.validate(gif).width)
        assertEquals(3, DocumentImageValidator.validate(webp).height)
        assertThrows(DocumentException::class.java) { DocumentImageValidator.validate(gif.copyOf(gif.size - 1)) }
        assertThrows(DocumentException::class.java) { DocumentImageValidator.validate(webp.copyOf(webp.size - 1)) }
        val svg = """<svg xmlns="$SVG"><text id="label" style="font-family: Arial">值</text><use href="#label"/></svg>"""
        val resource = DocumentImageValidator.validate(svg.toByteArray())
        assertEquals("image/svg+xml", resource.mimeType)
        assertEquals(listOf("Arial"), resource.svgFontFamilies)
        val projector = imageDocument("item.svg", svg.toByteArray())
        val options = ConvertOptions(features = Features(validateImages = true))
        assertEquals("image/svg+xml", projector.convertToString(options).projection.images.single().mimeType)
    }

    @Test
    fun pngAndJpegValidationRejectsTrailingData() {
        for (type in listOf("png", "jpeg")) {
            val bytes = ByteArrayOutputStream()
            assertTrue(ImageIO.write(BufferedImage(2, 3, BufferedImage.TYPE_INT_RGB), type, bytes))
            val image = bytes.toByteArray()
            val validated = DocumentImageValidator.validate(image)
            assertEquals("image/$type", validated.mimeType)
            assertEquals(2, validated.width)
            assertEquals(3, validated.height)
            assertThrows(DocumentException::class.java) { DocumentImageValidator.validate(image + 1.toByte()) }
        }
    }

    @Test
    fun reportsInvalidImagesBeforeResolution() {
        val svg = """<svg xmlns="$SVG"><image href="https://example.test/external.png"/></svg>""".toByteArray()
        assertThrows(DocumentException::class.java) { DocumentImageValidator.validate(svg) }
        val withStylesheet = """<?xml-stylesheet href="https://example.test/style.css"?><svg xmlns="$SVG"/>"""
        assertThrows(DocumentException::class.java) { DocumentImageValidator.validate(withStylesheet.toByteArray()) }
        val largeSvg = """<svg xmlns="$SVG" width="1e5px" height="10"/>"""
        assertThrows(DocumentException::class.java) { DocumentImageValidator.validate(largeSvg.toByteArray()) }
        var saved = false
        val options = ConvertOptions(
            features = Features(validateImages = true),
            imageResolver = ImageResolver { saved = true; "unused" },
        )
        val result = imageDocument("item.svg", svg).convertToString(options)
        assertFalse(saved)
        assertEquals("［图片校验失败］", result.projection.markdown)
        assertEquals(listOf(Warning(WarningCode.InvalidImage, 1)), result.report.warnings)
    }

    private val leftBorder = """<w:pBdr><w:left w:val="single"/></w:pBdr>"""

    private fun imageDocument(name: String, data: ByteArray): DocxProjector = document(
        paragraph("""<w:r><a:blip r:embed="pic"/></w:r>"""),
        relationships = listOf(relationship("pic", "media/$name", "image")),
        binary = mapOf("word/media/$name" to data),
    )

    private fun heif(brand: String = "heic", width: Int = 640, locationItem: Int = 2): ByteArray {
        val fileType = box("ftyp", data { writeBytes(brand); writeInt(0); writeBytes("mif1") })
        val primary = box("pitm", data { writeInt(0); writeShort(2) })
        val cover = box("ispe", data { writeInt(0); writeInt(width); writeInt(480) })
        val thumbnail = box("ispe", data { writeInt(0); writeInt(16); writeInt(16) })
        val rotation = box("irot", byteArrayOf(1))
        val properties = box("ipco", thumbnail + cover + rotation)
        val association = box("ipma", data {
            writeInt(0)
            writeInt(2)
            writeShort(1)
            writeByte(1)
            writeByte(1)
            writeShort(2)
            writeByte(2)
            writeByte(0x82)
            writeByte(3)
        })
        val location = box("iloc", data {
            writeInt(1 shl 24)
            writeShort(0x4400)
            writeShort(1)
            writeShort(locationItem)
            writeShort(1)
            writeShort(0)
            writeShort(1)
            writeInt(0)
            writeInt(1)
        })
        val metadata = box("meta", ByteArray(4) + primary + box("iprp", properties + association) + location + box("idat", byteArrayOf(1)))
        return fileType + metadata
    }

    private fun box(type: String, payload: ByteArray): ByteArray = data {
        writeInt(payload.size + 8)
        writeBytes(type)
        write(payload)
    }

    private fun data(write: DataOutputStream.() -> Unit): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use(write)
        return bytes.toByteArray()
    }

    private fun run(text: String, properties: String = ""): String =
        "<w:r><w:rPr>$properties</w:rPr><w:t>$text</w:t></w:r>"

    private fun paragraph(content: String, properties: String = ""): String =
        "<w:p><w:pPr>$properties</w:pPr>$content</w:p>"

    private fun relationship(id: String, target: String, type: String, external: Boolean = false): String {
        val mode = if (external) """ TargetMode="External"""" else ""
        return """<Relationship Id="$id" Target="$target" Type="$REL/$type"$mode/>"""
    }

    private fun rels(vararg items: String): String =
        """<Relationships xmlns="$PACKAGE_RELS">${items.joinToString("")}</Relationships>"""

    private fun document(
        body: String,
        parts: Map<String, String> = emptyMap(),
        relationships: List<String> = emptyList(),
        binary: Map<String, ByteArray> = emptyMap(),
    ): DocxProjector {
        val file = folder.newFile()
        ZipOutputStream(file.outputStream()).use { zip ->
            val core = mapOf(
                "[Content_Types].xml" to """<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"/>""",
                "_rels/.rels" to rels(),
                "word/document.xml" to """<w:document xmlns:w="$WORD" xmlns:r="$REL" xmlns:a="$DRAWING"><w:body>$body</w:body></w:document>""",
                "word/_rels/document.xml.rels" to rels(*relationships.toTypedArray()),
            )
            (core + parts).forEach { (name, value) -> zip.entry(name, value.toByteArray()) }
            binary.forEach { (name, bytes) -> zip.entry(name, bytes) }
        }
        return DocxProjector(DocxPackageReader.open(file))
    }

    private fun ZipOutputStream.entry(name: String, bytes: ByteArray) {
        putNextEntry(ZipEntry(name))
        write(bytes)
        closeEntry()
    }

    private companion object {
        const val WORD = "http://schemas.openxmlformats.org/wordprocessingml/2006/main"
        const val REL = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
        const val PACKAGE_RELS = "http://schemas.openxmlformats.org/package/2006/relationships"
        const val DRAWING = "http://schemas.openxmlformats.org/drawingml/2006/main"
        const val SVG = "http://www.w3.org/2000/svg"
    }
}
