package docx2md.docx

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class DocxContentProjectionTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun footnoteAndEndnoteUseIndependentAnchors() {
        val body = paragraph(run("正文") + """<w:r><w:footnoteReference w:id="7"/><w:endnoteReference w:id="7"/></w:r>""")
        val pkg = document(
            body,
            parts = mapOf(
                "word/notes/f.xml" to notes("footnote", "脚注内容"),
                "word/notes/e.xml" to notes("endnote", "尾注内容"),
            ),
            relationships = listOf(
                relationship("f", "notes/f.xml", "footnotes"),
                relationship("e", "notes/e.xml", "endnotes"),
            ),
        )
        val projector = DocxProjector(pkg)
        val default = projector.convertToString(ConvertOptions.legacy())
        assertTrue(default.report.complete)
        assertTrue(default.projection.markdown.endsWith("脚注内容"))
        assertFalse(default.projection.markdown.contains("尾注内容"))
        val options = ConvertOptions(features = Features(footnoteAnchors = true, endnotes = true))
        assertEquals(
            "正文[7](#doc2md-footnote-7)[7](#doc2md-endnote-7)\n\n" +
                "## 脚注\n\n<a id=\"doc2md-footnote-7\"></a>[7]\n\n脚注内容\n\n" +
                "## 尾注\n\n<a id=\"doc2md-endnote-7\"></a>[7]\n\n尾注内容",
            projector.convertToString(options).projection.markdown,
        )
    }

    @Test
    fun separatorOnlyEndnotePartDoesNotProduceAnEmptySection() {
        val pkg = document(
            paragraph(run("正文")),
            parts = mapOf("word/endnotes.xml" to notes("endnote", null)),
            relationships = listOf(relationship("e", "endnotes.xml", "endnotes")),
        )
        val options = ConvertOptions(features = Features(endnotes = true))
        assertEquals("正文", DocxProjector(pkg).convertToString(options).projection.markdown)
    }

    @Test
    fun structureBudgetCoversBodyAndFootnotesTogether() {
        val pkg = document(
            paragraph(run("正文")),
            parts = mapOf("word/notes.xml" to """<w:footnotes xmlns:w="$WORD"><w:footnote w:id="7">${paragraph(run("脚注"))}</w:footnote></w:footnotes>"""),
            relationships = listOf(relationship("f", "notes.xml", "footnotes")),
        )
        val projector = DocxProjector(pkg)
        val options = ConvertOptions(
            budget = Budget(maxStructureNodes = 12),
            features = Features(inferHeadings = true, footnoteAnchors = false),
        )
        val complete = projector.convertToString(options)
        assertEquals("正文\n\n## 脚注\n\n脚注", complete.projection.markdown)
        assertEquals(12, complete.report.stats.structureNodes)

        val limit = options.copy(budget = Budget(maxStructureNodes = 11))
        val error = assertThrows(DocumentException::class.java) { projector.convertToString(limit) }
        assertEquals("document_too_complex", error.code)
        assertEquals("word/notes.xml", error.part)
        assertEquals(1, error.partial.blocksWritten)
    }

    @Test
    fun structureBudgetIncludesTheCommentPartWhenItIsRead() {
        val pkg = document(
            paragraph(run("正文")),
            parts = mapOf("word/comments.xml" to """<w:comments xmlns:w="$WORD"><w:comment w:id="1">${paragraph(run("批注"))}</w:comment></w:comments>"""),
            relationships = listOf(relationship("c", "comments.xml", "comments")),
        )
        val projector = DocxProjector(pkg)
        val options = ConvertOptions(
            budget = Budget(maxStructureNodes = 11),
            retention = Retention(comments = Keep.Keep),
            partialOutput = PartialOutput.Allow,
        )
        val result = projector.convertToString(options)
        assertFalse(result.report.complete)
        assertEquals(StopReason.BudgetExceeded, result.report.stopReason)
        assertEquals(11, result.report.stats.structureNodes)
        assertEquals("", result.projection.markdown)
    }

    @Test
    fun tableHeadersPreserveInheritedAndDirectCharacterProperties() {
        val styled = """<w:rStyle w:val="local"/>"""
        val cancelled = styled + """<w:u w:val="none"/><w:vertAlign w:val="baseline"/>"""
        val cell = paragraph(run("H") + run("2", styled) + run("O", cancelled))
        val body = "<w:tbl><w:tr><w:trPr><w:tblHeader/></w:trPr><w:tc>$cell</w:tc></w:tr></w:tbl>" +
            paragraph(run("x") + run("2&lt;3", """<w:vertAlign w:val="superscript"/>"""))
        val styles = """
            <w:styles xmlns:w="$WORD">
              <w:style w:styleId="base"><w:rPr><w:u w:val="single"/><w:vertAlign w:val="subscript"/></w:rPr></w:style>
              <w:style w:styleId="local"><w:basedOn w:val="base"/></w:style>
            </w:styles>
        """.trimIndent()
        val projector = DocxProjector(document(body, mapOf("word/styles.xml" to styles)))
        assertEquals("| H2O |\n| --- |\n\nx2&lt;3", projector.convertToString(ConvertOptions.legacy()).projection.markdown)
        val options = ConvertOptions(features = Features(subscriptSuperscript = true, underline = true))
        assertEquals("| H<u><sub>2</sub></u>O |\n| --- |\n\nx<sup>2&lt;3</sup>", projector.convertToString(options).projection.markdown)
    }

    @Test
    fun convertsInlineFractionAndDisplayRadical() {
        val fraction = "<m:f><m:num>${math("a")}</m:num><m:den>${math("b")}</m:den></m:f>"
        val scripted = "<m:sSubSup><m:e>${math("x")}</m:e><m:sub>${math("i")}</m:sub><m:sup>${math("2")}</m:sup></m:sSubSup>"
        val radical = "<m:rad><m:deg>${math("3")}</m:deg><m:e>$scripted</m:e></m:rad>"
        val body = paragraph(run("比例 ") + "<m:oMath>$fraction</m:oMath>" + run("。")) +
            paragraph("<m:oMathPara><m:oMath>$radical</m:oMath></m:oMathPara>")
        val projector = DocxProjector(document(body))
        val options = ConvertOptions(features = Features(mathAsLatex = true))
        val conversion = projector.convertToString(options)
        val dollar = '$'
        assertEquals(
            "比例 $dollar\\frac{a}{b}$dollar。\n\n" + "$dollar$dollar\\sqrt[{3}]{{x}_{i}^{2}}$dollar$dollar",
            conversion.projection.markdown,
        )
        assertTrue(conversion.report.warnings.isEmpty())
        assertEquals("比例 ［不支持对象］。\n\n［不支持对象］", projector.convertToString(ConvertOptions.legacy()).projection.markdown)
    }

    @Test
    fun convertsEquationArrayMatrixAndNaryOperator() {
        val nary = """
            <m:nary><m:naryPr><m:chr m:val="∑"/><m:limLoc m:val="undOvr"/></m:naryPr>
              <m:sub>${math("i=1")}</m:sub><m:sup>${math("n")}</m:sup><m:e>${math("i")}</m:e></m:nary>
        """.trimIndent()
        val matrix = "<m:m><m:mr><m:e>${math("a")}</m:e><m:e>${math("b")}</m:e></m:mr>" +
            "<m:mr><m:e>${math("c")}</m:e><m:e>${math("d")}</m:e></m:mr></m:m>"
        val equationArray = "<m:eqArr><m:e>$nary</m:e><m:e>$matrix</m:e></m:eqArr>"
        val projector = DocxProjector(document(paragraph("<m:oMath>$equationArray</m:oMath>")))
        assertEquals(
            "\$\\begin{gathered}\\sum\\limits_{i=1}^{n} i\\\\\\begin{matrix}a&b\\\\c&d\\end{matrix}\\end{gathered}\$",
            projector.convertToString(ConvertOptions(features = Features(mathAsLatex = true))).projection.markdown,
        )
    }

    @Test
    fun unsupportedFormulaUsesPlaceholderAndWarning() {
        val body = paragraph(run("前") + "<m:oMath><m:phant><m:e>${math("隐藏")}</m:e></m:phant></m:oMath>" + run("后"))
        val projector = DocxProjector(document(body))
        val options = ConvertOptions(features = Features(mathAsLatex = true))
        val conversion = projector.convertToString(options)
        assertEquals("前［不支持对象］后", conversion.projection.markdown)
        assertEquals(listOf(Warning(WarningCode.MathPlaceholder, 1)), conversion.report.warnings)
        assertEquals("前后", projector.convertToString(options.copy(retention = Retention(math = Keep.Drop))).projection.markdown)
    }

    @Test
    fun convertsNamedFunctionsAccentsBarsAndLimits() {
        val accent = "<m:acc><m:accPr><m:chr m:val=\"\u20d7\"/></m:accPr><m:e>${math("x")}</m:e></m:acc>"
        val bar = "<m:bar><m:barPr><m:pos m:val=\"bot\"/></m:barPr><m:e>${math("y")}</m:e></m:bar>"
        val function = "<m:func><m:fName>${math("sin")}</m:fName><m:e>$accent</m:e></m:func>"
        val limit = "<m:limLow><m:e>$function</m:e><m:lim>$bar</m:lim></m:limLow>"
        val projector = DocxProjector(document(paragraph("<m:oMath>$limit</m:oMath>")))
        val options = ConvertOptions(features = Features(mathAsLatex = true))
        assertEquals("\$\\underset{\\underline{y}}{\\operatorname{sin} \\vec{x}}\$",
            projector.convertToString(options).projection.markdown)
    }

    @Test
    fun resolvesIdenticalImagesOnceAndPreservesAltPerOccurrence() {
        val pkg = pictureDocument(
            paragraph(drawing("descr=\"主 [图]\" title=\"忽略\"")) +
                paragraph(drawing("title=\"标题\"")) + paragraph(drawing()),
        )
        val projector = DocxProjector(pkg)
        val files = ArrayList<String>()
        val destination = folder.root.resolve("resolved.png")
        val resolver = ImageResolver { payload ->
            assertArrayEquals(PNG, payload.bytes)
            assertEquals("主 [图]", payload.reference.alt)
            destination.writeBytes(payload.bytes)
            files.add(payload.reference.id)
            "images/图 (1).png"
        }
        val options = ConvertOptions(features = Features(imageAltText = true), imageResolver = resolver)
        val blocks = ArrayList<String>()
        val report = projector.convert({ block ->
            assertEquals(1, files.size)
            assertArrayEquals(PNG, destination.readBytes())
            blocks.add(block.toString())
        }, options)
        assertEquals(3, blocks.size)
        assertEquals(files, report.imagesMaterialized)
        assertEquals(
            mapOf(ImageAltSource.Description to 1, ImageAltSource.Title to 1, ImageAltSource.Filename to 1),
            report.imageAltSources,
        )
        assertEquals(
            "![主 \\[图\\]](images/图%20%281%29.png)\n\n![标题](images/图%20%281%29.png)\n\n" +
                "![test.png](images/图%20%281%29.png)",
            blocks.joinToString(""),
        )
        val placeholder = projector.convertToString(options.copy(imageResolver = null)).projection
        assertEquals("主 [图]", placeholder.images.single().alt)
        assertEquals(ImageAltSource.Description, placeholder.images.single().altSource)
        assertTrue(placeholder.markdown.contains(DocxProjector.imagePlaceholder(files.single())))
    }

    @Test
    fun projectionBudgetFailureReportsSavedImages() {
        val projector = DocxProjector(pictureDocument(paragraph(run("先写")) + paragraph(drawing())))
        val blocks = ArrayList<String>()
        val ids = ArrayList<String>()
        val report = projector.convert(
            { blocks.add(it.toString()) },
            ConvertOptions(
                budget = Budget.Default.copy(maxProjectionBytes = 35),
                partialOutput = PartialOutput.Allow,
                imageResolver = ImageResolver {
                    ids.add(it.reference.id)
                    "images/long-file-name.png"
                },
            ),
        )
        assertEquals(listOf("先写"), blocks)
        assertFalse(report.complete)
        assertEquals(StopReason.BudgetExceeded, report.stopReason)
        assertEquals(1, ids.size)
        assertEquals(ids, report.imagesMaterialized)
    }

    @Test
    fun mediaReadBudgetStopsConversionBeforeWritingTheImageBlock() {
        val projector = DocxProjector(pictureDocument(paragraph(run("先写")) + paragraph(drawing())))
        val options = ConvertOptions(budget = Budget(maxMediaBytes = PNG.size.toLong() - 1))
        val error = assertThrows(DocumentException::class.java) { projector.convertToString(options) }
        assertEquals("document_too_complex", error.code)
        assertEquals(1, error.partial.blocksWritten)

        val blocks = ArrayList<String>()
        val report = projector.convert(
            { blocks.add(it.toString()) },
            options.copy(partialOutput = PartialOutput.Allow),
        )
        assertFalse(report.complete)
        assertEquals(StopReason.BudgetExceeded, report.stopReason)
        assertEquals(listOf("先写"), blocks)
        assertTrue(report.warnings.isEmpty())
    }

    @Test
    fun resolverFailureStopsBeforeWritingTheImageBlock() {
        val projector = DocxProjector(pictureDocument(paragraph(run("先写")) + paragraph(drawing())))
        val failure = IOException("save failed")
        val blocks = ArrayList<String>()
        val error = assertThrows(DocumentException::class.java) {
            projector.convert(
                { blocks.add(it.toString()) },
                ConvertOptions(imageResolver = ImageResolver { throw failure }),
            )
        }
        assertEquals("document_io", error.code)
        assertEquals(listOf("先写"), blocks)
        assertEquals(1, error.partial.blocksWritten)
        assertTrue(error.partial.imagesMaterialized.isEmpty())
        assertSame(failure, error.cause)
    }

    private fun pictureDocument(body: String): DocxPackage = document(
        body,
        relationships = listOf(relationship("pic", "media/test.png", "image")),
        images = mapOf("word/media/test.png" to PNG),
    )

    private fun notes(kind: String, text: String?): String {
        val separator = paragraph(run("分隔符"))
        val normal = if (text != null) {
            val content = paragraph("<w:r><w:${kind}Ref/></w:r>" + run(text))
            """<w:$kind w:id="7">$content</w:$kind>"""
        } else ""
        return """
            <w:${kind}s xmlns:w="$WORD">
              <w:$kind w:type="separator" w:id="-1">$separator</w:$kind>
              $normal
            </w:${kind}s>
        """.trimIndent()
    }

    private fun drawing(attributes: String = ""): String =
        "<w:r><w:drawing><wp:inline><wp:docPr id=\"1\" name=\"picture\" $attributes/>" +
            """<a:graphic><a:blip r:embed="pic"/></a:graphic></wp:inline></w:drawing></w:r>"""

    private fun paragraph(content: String): String = "<w:p>$content</w:p>"

    private fun run(text: String, properties: String = ""): String =
        "<w:r><w:rPr>$properties</w:rPr><w:t xml:space=\"preserve\">$text</w:t></w:r>"

    private fun math(text: String): String = "<m:r><m:t>$text</m:t></m:r>"

    private fun relationship(id: String, target: String, type: String): String =
        """<Relationship Id="$id" Target="$target" Type="$RELATIONSHIP/$type"/>"""

    private fun document(
        body: String,
        parts: Map<String, String> = emptyMap(),
        relationships: List<String> = emptyList(),
        images: Map<String, ByteArray> = emptyMap(),
    ): DocxPackage {
        val file = folder.newFile("sample.docx")
        ZipOutputStream(file.outputStream()).use { zip ->
            zip.entry(
                "[Content_Types].xml",
                """
                <Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
                  <Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/>
                </Types>
                """.trimIndent(),
            )
            zip.entry("_rels/.rels", """<Relationships xmlns="$RELS"/>""")
            zip.entry(
                "word/document.xml",
                """<w:document xmlns:w="$WORD" xmlns:r="$RELATIONSHIP" xmlns:m="$MATH" xmlns:wp="$WP" xmlns:a="$DRAWING"><w:body>$body</w:body></w:document>""",
            )
            if (relationships.isNotEmpty()) {
                val content = relationships.joinToString("")
                zip.entry("word/_rels/document.xml.rels", """<Relationships xmlns="$RELS">$content</Relationships>""")
            }
            parts.forEach { (name, xml) -> zip.entry(name, xml) }
            images.forEach { (name, bytes) -> zip.entry(name, bytes) }
        }
        return DocxPackageReader.open(file)
    }

    private fun ZipOutputStream.entry(name: String, value: String) = entry(name, value.toByteArray(Charsets.UTF_8))

    private fun ZipOutputStream.entry(name: String, value: ByteArray) {
        putNextEntry(ZipEntry(name))
        write(value)
        closeEntry()
    }

    private companion object {
        const val WORD = "http://schemas.openxmlformats.org/wordprocessingml/2006/main"
        const val RELATIONSHIP = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
        const val RELS = "http://schemas.openxmlformats.org/package/2006/relationships"
        const val MATH = "http://schemas.openxmlformats.org/officeDocument/2006/math"
        const val WP = "http://schemas.openxmlformats.org/drawingml/2006/wordprocessingDrawing"
        const val DRAWING = "http://schemas.openxmlformats.org/drawingml/2006/main"
        val PNG: ByteArray = Base64.getDecoder().decode(
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+j4WQAAAAASUVORK5CYII=",
        )
    }
}
