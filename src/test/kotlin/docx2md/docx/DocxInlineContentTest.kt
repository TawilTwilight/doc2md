package docx2md.docx

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class DocxInlineContentTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun resolvesMonospaceFontInheritance() {
        val styles = """
            <w:styles xmlns:w="$WORD">
              <w:docDefaults><w:rPrDefault><w:rPr><w:rFonts w:ascii="Arial"/></w:rPr></w:rPrDefault></w:docDefaults>
              <w:style w:styleId="Base"><w:rPr><w:rFonts w:ascii="Courier New"/></w:rPr></w:style>
              <w:style w:styleId="Code"><w:basedOn w:val="Base"/></w:style>
            </w:styles>
        """.trimIndent()
        val code = """<w:rStyle w:val="Code"/>"""
        val overridden = code + """<w:rFonts w:ascii="Times New Roman"/>"""
        val theme = code + """<w:rFonts w:asciiTheme="minorHAnsi"/>"""
        val source = "x" + tick + "y"
        val body = paragraph(run("  $source ", code) + run("旁注")) +
            paragraph(run("普通字体 ", overridden) + run("theme", theme)) +
            paragraph(run(" a ", mono) + run("b", mono))
        val projector = document(body, mapOf("word/styles.xml" to styles))
        val enabled = ConvertOptions(features = Features(monospaceAsCode = true))
        val expected = "$tick$tick   $source  $tick${tick}旁注\n\n普通字体 theme\n\n$tick a b$tick"
        assertEquals(expected, projector.convertToString(enabled).projection.markdown)
        assertFalse(projector.project().markdown.startsWith("$tick$tick"))
    }

    @Test
    fun escapesInlineCodeInMarkdown() {
        val cell = paragraph(run("a|b", mono))
        val table = "<w:tbl><w:tr><w:tc>$cell</w:tc></w:tr></w:tbl>"
        val indent = """<w:ind w:left="420"/>"""
        val body = table + paragraph(run("1. literal", mono), indent)
        val options = ConvertOptions(features = Features(monospaceAsCode = true))
        val projector = document(body)
        assertEquals("|  |\n| --- |\n| ${tick}a\\|b$tick |\n\n${tick}1. literal$tick", projector.convertToString(options).projection.markdown)
    }

    @Test
    fun usesPlainTextForMixedScriptFonts() {
        val mixed = """<w:rFonts w:ascii="Consolas" w:eastAsia="宋体"/>"""
        val body = paragraph(run("中width", mixed)) + paragraph(run("width", mixed))
        val options = ConvertOptions(features = Features(monospaceAsCode = true))
        assertEquals("中width\n\n${tick}width$tick", document(body).convertToString(options).projection.markdown)
    }

    @Test
    fun inlinesCommentsAtTheirAnchors() {
        val body = paragraph("""<w:commentRangeStart w:id="8"/>""" + run("首段")) +
            paragraph(
                run("末段") + """<w:commentRangeEnd w:id="8"/>""" + reference(8) +
                    run(" 后文") + reference(9),
            )
        val part = """
            <w:comments xmlns:w="$WORD">
              <w:comment w:id="8" w:author="质检 &lt;甲&gt;">
                ${paragraph(run("[查阅]") + "<w:del>${run("删除文字")}</w:del>")}
                ${paragraph(run("第二行"))}
              </w:comment>
              <w:comment w:id="9">${paragraph(run("单点批注"))}</w:comment>
            </w:comments>
        """.trimIndent()
        val projector = document(
            body,
            parts = mapOf("word/review.xml" to part),
            relationships = """<Relationship Id="comments" Type="$REL/comments" Target="review.xml"/>""",
        )
        val default = projector.convertToString()
        assertEquals("首段\n\n末段 后文", default.projection.markdown)
        assertEquals(listOf(DroppedItem(DroppedKind.Comment, 2, 0)), default.report.dropped)
        val options = ConvertOptions(retention = Retention(comments = Keep.Keep))
        val enabled = projector.convertToString(options)
        assertEquals(
            "首段\n\n末段［批注（质检 &lt;甲&gt;）：\\[查阅\\] 第二行］ 后文［批注：单点批注］",
            enabled.projection.markdown,
        )
        assertTrue(enabled.report.dropped.none { it.kind == DroppedKind.Comment })
        val stream = StringBuilder()
        projector.convert(MarkdownSink.appending(stream), options)
        assertEquals(enabled.projection.markdown, stream.toString())
    }

    @Test
    fun resolvesCommentsInVisibleContent() {
        val body = paragraph(
            run("正文") + reference(7) +
                """<w:del><w:commentRangeStart w:id="8"/>${run("删除段")}<w:commentRangeEnd w:id="8"/></w:del>""" +
                reference(8),
        )
        val options = ConvertOptions(retention = Retention(comments = Keep.Keep))
        val conversion = document(
            body,
            relationships = """<Relationship Id="comments" Type="$REL/comments" Target="missing.xml"/>""",
        ).convertToString(options)
        assertEquals("正文［批注正文缺失：7］", conversion.projection.markdown)
        assertEquals(listOf(Warning(WarningCode.MissingComment, 1)), conversion.report.warnings)
    }

    @Test
    fun simpleFieldInstructionAndResultCanBeKeptIndependently() {
        val projector = document(paragraph(simple("PAGE", run("7"))))
        assertEquals("7", projector.project().markdown)
        assertEquals(listOf(DroppedItem(DroppedKind.FieldInstruction, 1, 0)), projector.convertToString().report.dropped)
        val instruction = ConvertOptions(retention = Retention(fieldInstructions = true))
        assertEquals("PAGE 7", projector.convertToString(instruction).projection.markdown)
        val instructionOnly = instruction.copy(retention = Retention(fieldInstructions = true, fieldResults = Keep.Drop))
        assertEquals("PAGE", projector.convertToString(instructionOnly).projection.markdown)
        val neither = ConvertOptions(retention = Retention(fieldResults = Keep.Drop))
        val omitted = projector.convertToString(neither)
        assertEquals("", omitted.projection.markdown)
        assertEquals(setOf(DroppedKind.FieldInstruction, DroppedKind.FieldResult), omitted.report.dropped.map { it.kind }.toSet())
    }

    @Test
    fun tracksNestedFieldScopes() {
        val insideInstruction = complex(" REF ", run("中间缓存"))
        val insideResult = simple(" PAGE ", run("子结果"))
        val body = paragraph(
            fieldMarker("begin") + instruction(" IF ") + insideInstruction +
                fieldMarker("separate") + run("外层结果") + insideResult +
                fieldMarker("end") + run(" 普通段尾"),
        )
        val options = ConvertOptions(retention = Retention(fieldInstructions = true, fieldResults = Keep.Drop))
        assertEquals("IF  REF  PAGE  普通段尾", document(body).convertToString(options).projection.markdown)
    }

    @Test
    fun appliesRevisionPolicyToFieldInstructions() {
        val body = paragraph(
            """<w:del><w:r><w:delInstrText xml:space="preserve">旧 PAGE </w:delInstrText></w:r></w:del>""" +
                simple("&lt;a&gt; *x*", run("结果")),
        )
        val options = ConvertOptions(retention = Retention(fieldInstructions = true))
        val projector = document(body)
        assertEquals("&lt;a&gt; \\*x\\* 结果", projector.convertToString(options).projection.markdown)
        assertEquals(
            "旧 PAGE &lt;a&gt; \\*x\\* 结果",
            projector.convertToString(options.copy(retention = Retention(deletions = Keep.Keep, fieldInstructions = true))).projection.markdown,
        )
    }

    @Test
    fun fieldResultPolicyAlsoControlsEmbeddedImages() {
        val imageRun = """<w:r><a:blip xmlns:a="http://schemas.openxmlformats.org/drawingml/2006/main" r:embed="pic"/></w:r>"""
        val projector = document(
            paragraph(simple("INCLUDEPICTURE", imageRun)),
            relationships = """<Relationship Id="pic" Type="$REL/image" Target="media/test.png"/>""",
            images = mapOf("word/media/test.png" to PNG),
        )
        assertEquals(1, projector.project().images.size)
        val options = ConvertOptions(
            retention = Retention(fieldInstructions = true, fieldResults = Keep.Drop),
            imageResolver = ImageResolver { error("A dropped field result reached the resolver") },
        )
        val conversion = projector.convertToString(options)
        assertEquals("INCLUDEPICTURE", conversion.projection.markdown)
        assertTrue(conversion.projection.images.isEmpty())
        assertEquals(listOf(DroppedItem(DroppedKind.FieldResult, 1, 0)), conversion.report.dropped)
    }

    private fun document(
        body: String,
        parts: Map<String, String> = emptyMap(),
        relationships: String = "",
        images: Map<String, ByteArray> = emptyMap(),
    ): DocxProjector {
        val file = folder.newFile()
        val mainParts = mapOf(
            "[Content_Types].xml" to """<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"/>""",
            "_rels/.rels" to """<Relationships xmlns="$PACKAGE_RELS"/>""",
            "word/document.xml" to """<w:document xmlns:w="$WORD" xmlns:r="$REL"><w:body>$body</w:body></w:document>""",
            "word/_rels/document.xml.rels" to """<Relationships xmlns="$PACKAGE_RELS">$relationships</Relationships>""",
        )
        ZipOutputStream(file.outputStream()).use { zip ->
            val contents = (mainParts + parts).mapValues { it.value.toByteArray(Charsets.UTF_8) } + images
            contents.forEach { (name, bytes) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return DocxProjector(DocxPackageReader.open(file))
    }

    private fun paragraph(content: String, properties: String = ""): String =
        "<w:p><w:pPr>$properties</w:pPr>$content</w:p>"

    private fun run(text: String, properties: String = ""): String =
        """<w:r><w:rPr>$properties</w:rPr><w:t xml:space="preserve">$text</w:t></w:r>"""

    private fun reference(id: Int): String = """<w:r><w:commentReference w:id="$id"/></w:r>"""

    private fun simple(code: String, content: String): String = """<w:fldSimple w:instr="$code">$content</w:fldSimple>"""

    private fun complex(code: String, content: String): String =
        fieldMarker("begin") + instruction(code) + fieldMarker("separate") + content + fieldMarker("end")

    private fun fieldMarker(type: String): String = """<w:r><w:fldChar w:fldCharType="$type"/></w:r>"""

    private fun instruction(text: String): String =
        """<w:r><w:instrText xml:space="preserve">$text</w:instrText></w:r>"""

    private companion object {
        const val WORD = "http://schemas.openxmlformats.org/wordprocessingml/2006/main"
        const val REL = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
        const val PACKAGE_RELS = "http://schemas.openxmlformats.org/package/2006/relationships"
        const val tick = '\u0060'
        const val mono = """<w:rFonts w:ascii="Consolas"/>"""
        val PNG: ByteArray = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+j4WQAAAAASUVORK5CYII=",
        )
    }
}
