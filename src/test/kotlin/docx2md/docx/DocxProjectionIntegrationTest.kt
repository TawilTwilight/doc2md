package docx2md.docx

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.Base64
import java.util.concurrent.CancellationException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class DocxProjectionIntegrationTest {
    @get:Rule
    val scratch = TemporaryFolder()

    @Test
    fun resolvesVisibilityFromStyleAndDirectFormatting() {
        val styles = """<w:styles xmlns:w="$WORD">
            <w:docDefaults><w:rPrDefault><w:rPr><w:webHidden/></w:rPr></w:rPrDefault></w:docDefaults>
            <w:style w:type="character" w:styleId="Hidden"><w:rPr><w:vanish/></w:rPr></w:style>
            <w:style w:type="character" w:styleId="Child"><w:basedOn w:val="Hidden"/></w:style>
            </w:styles>"""
        val inherited = """<w:rStyle w:val="Child"/><w:webHidden w:val="0"/>"""
        val body = paragraph(run("default hidden")) + paragraph(run("style hidden", inherited)) +
            paragraph(run("visible", inherited + """<w:vanish w:val="0"/>""")) +
            paragraph("<w:r><w:rPr>$inherited</w:rPr><a:blip r:embed=\"pic\"/></w:r>")
        val projector = DocxProjector(pkg(body, parts = mapOf("word/styles.xml" to styles), image = true))
        val result = projector.convertToString(ConvertOptions(imageResolver = ImageResolver { error("Hidden image resolved") }))
        assertEquals("visible", result.projection.markdown)
        assertEquals(3, result.report.dropped.single { it.kind == DroppedKind.HiddenText }.count)
        val kept = projector.convertToString(ConvertOptions(retention = Retention(hiddenText = Keep.Keep)))
        assertTrue(kept.projection.markdown.contains("style hidden"))
        assertEquals(1, kept.projection.images.size)
    }

    @Test
    fun appliesRowRevisionsToCellContent() {
        val body = table(
            row(cell(paragraph(run("head")))),
            row(cell(paragraph(run("deleted") + picture)), """<w:del w:id="1" w:author="Editor"/>"""),
            row(cell(paragraph(run("inserted"))), """<w:ins w:id="2" w:author="Editor"/>"""),
            row(cell(paragraph(run("next")))),
        )
        val projector = DocxProjector(pkg(body, image = true))
        val dropped = projector.convertToString(ConvertOptions(
            retention = Retention(insertions = Keep.Drop),
            imageResolver = ImageResolver { error("Deleted picture resolved") },
        ))
        assertEquals("|  |\n| --- |\n| head |\n| next |", dropped.projection.markdown)
        assertEquals(setOf(DroppedKind.DeletedRevision, DroppedKind.InsertedRevision), dropped.report.dropped.map { it.kind }.toSet())
        val marked = projector.convertToString(ConvertOptions(retention = Retention(insertions = Keep.Mark, deletions = Keep.Mark)))
        assertTrue(marked.projection.markdown.contains("{--deleted"))
        assertTrue(marked.projection.markdown.contains("{++inserted++}"))
        assertEquals(1, marked.projection.images.size)
    }

    @Test
    fun mergedAndOmittedCellsKeepTheirLogicalColumns() {
        val body = table(
            row(cell(paragraph(run("A"))) + cell(paragraph(run("B"))) + cell(paragraph(run("C")))),
            row(cell(paragraph(run("A+B")), """<w:gridSpan w:val="2"/>""") + cell(paragraph(run("C value")))),
            row(cell(paragraph(run("B value"))), """<w:gridBefore w:val="1"/><w:gridAfter w:val="1"/>"""),
        )
        assertEquals("| A | B | C |\n| --- | --- | --- |\n| A+B |  | C value |\n|  | B value |  |", DocxProjector(pkg(body)).convertToString(ConvertOptions.legacy()).projection.markdown)
    }

    @Test
    fun resolvesListNumberingFromStyles() {
        val styles = """<w:styles xmlns:w="$WORD">
            <w:style w:type="paragraph" w:styleId="Base"><w:pPr>${number(0)}</w:pPr></w:style>
            <w:style w:type="paragraph" w:styleId="Derived"><w:basedOn w:val="Base"/></w:style>
            </w:styles>"""
        val numbering = listNumbering("""<w:pStyle w:val="Base"/>""")
        val style = """<w:pStyle w:val="Derived"/>"""
        val body = paragraph(run("Top"), number(0)) +
            paragraph(run("Inherited level"), style) +
            paragraph(run("Direct level"), style + """<w:numPr><w:ilvl w:val="0"/></w:numPr>""") +
            paragraph(run("Disabled"), style + """<w:numPr><w:numId w:val="0"/></w:numPr>""") +
            paragraph(run("Other list"), style + """<w:numPr><w:numId w:val="2"/></w:numPr>""")
        val projector = DocxProjector(pkg(body, parts = mapOf("word/styles.xml" to styles, "word/numbering.xml" to numbering)))
        assertEquals(
            "1. Top\n\n    4. Inherited level\n\n2. Direct level\n\nDisabled\n\n7. Other list",
            projector.project().markdown,
        )
    }

    @Test
    fun preservesNumberedHeadingAndListStructure() {
        val heading = number(0) + """<w:outlineLvl w:val="0"/>"""
        val body = paragraph("<w:r><w:t>First</w:t><w:br/><w:t>heading</w:t></w:r>", heading) +
            paragraph(run("Second heading"), heading) +
            paragraph("<w:r><w:t>Item</w:t><w:br/><w:br/><w:t>continuation</w:t></w:r>", number(0)) +
            paragraph(run("Next item"), number(0))
        val projector = DocxProjector(pkg(body, parts = mapOf("word/numbering.xml" to listNumbering())))
        val expected = "# 1. First heading\n\n# 2. Second heading\n\n3. Item\n\n   continuation\n\n4. Next item"
        for (features in listOf(Features(), Features(inferHeadings = true))) {
            val options = ConvertOptions(features = features)
            assertEquals(expected, projector.convertToString(options).projection.markdown)
            val sink = StringBuilder()
            assertTrue(projector.convert(MarkdownSink.appending(sink), options).complete)
            assertEquals(expected, sink.toString())
        }
    }

    @Test
    fun rendersTableCellListsByTableFormat() {
        val body = table(row(cell(
            paragraph(run("One"), number(0)) + paragraph(run("Child"), number(1)) +
                paragraph(run("Two"), number(0)) + paragraph(run("After")),
        ) + cell(paragraph(run("Three"), number(0)))))
        val projector = DocxProjector(pkg(body, parts = mapOf("word/numbering.xml" to listNumbering())))
        val html = "<table><tr><td><ol><li>One<ol start=\"4\"><li>Child</li></ol></li><li>Two</li></ol>" +
            "<p>After</p></td><td><ol start=\"3\"><li>Three</li></ol></td></tr></table>"
        assertEquals(html, projector.project().markdown)
        assertEquals(html, projector.convertToString(ConvertOptions(features = Features(inferHeadings = true))).projection.markdown)

        val gfm = projector.convertToString(ConvertOptions(style = OutputStyle(tableStyle = TableStyle.Gfm)))
        assertTrue(gfm.projection.markdown.endsWith("| 1. One 4. Child 2. Two After | 3. Three |"))
        assertEquals(4, gfm.report.warnings.single { it.code == WarningCode.FlattenedTableList }.count)

        val single = DocxProjector(pkg(
            table(row(cell(paragraph(run("Single"), number(0))))),
            parts = mapOf("word/numbering.xml" to listNumbering()),
        ))
        assertEquals("<table><tr><td><ol><li>Single</li></ol></td></tr></table>", single.project().markdown)
    }

    @Test
    fun readsBatchImagesFromOneOrderedSnapshot() {
        val opened = pkg(paragraph(picture), image = true)
        val replacement = pkg(paragraph(run("Changed"))).file
        val projection = DocxProjector(opened).project()
        val id = projection.images.single().id
        val cancelled = CancellationException("Stop consuming")
        assertSame(cancelled, assertThrows(CancellationException::class.java) {
            DocxProjector.readImages(opened, listOf(id), projection.imageSources) { throw cancelled }
        })
        val seen = mutableListOf<String>()
        DocxProjector.readImages(opened, listOf(id, id), projection.imageSources) { payload ->
            assertTrue(PNG.contentEquals(payload.bytes))
            seen.add(payload.reference.id)
            if (seen.size == 1) replacement.copyTo(opened.file, overwrite = true)
        }
        assertEquals(listOf(id, id), seen)
        DocxProjector.readImages(opened, emptyList(), projection.imageSources) { error("No image requested") }
        val batchError = assertThrows(DocumentException::class.java) {
            DocxProjector.readImages(opened, listOf(id), projection.imageSources) { error("Stale source read") }
        }
        val singleError = assertThrows(DocumentException::class.java) {
            DocxProjector.readImage(opened, id, projection.imageSources)
        }
        assertEquals("document_invalid", batchError.code)
        assertEquals(batchError.code, singleError.code)
        assertEquals(batchError.message, singleError.message)
    }

    @Test
    fun literalProseAndTableLinksUseContextualEscaping() {
        val body = paragraph(run("Q &lt; R &amp;copy;")) +
            paragraph(run("***")) + paragraph(run("___")) +
            paragraph(run("before") + run(" ", "<w:b/>") + run("  middle") + run(" after *words*")) +
            table(row(cell(paragraph(run("A"))) + cell(paragraph(run("B")))),
                row(cell(paragraph("""<w:hyperlink r:id="link"><w:r><w:t>site</w:t></w:r></w:hyperlink>""")) +
                    cell(paragraph(run("line&#13;two")))))
        val links = rel("link", "hyperlink", "https://example.test/a path?q=x|y", external = true)
        assertEquals(
            "Q &lt; R &amp;copy;\n\n\\*\\*\\*\n\n\\_\\_\\_\n\nbefore   middle after \\*words\\*\n\n" + "|  |  |\n| --- | --- |\n| A | B |\n| [site](https://example.test/a%20path?q=x%7Cy) | line two |",
            DocxProjector(pkg(body, relationships = links)).project().markdown,
        )
    }

    @Test
    fun rendersDirectFormattingAndLiteralMath() {
        val styles = """<w:styles xmlns:w="$WORD"><w:style w:styleId="Strong"><w:rPr><w:b/><w:i/><w:strike/></w:rPr></w:style></w:styles>"""
        val direct = """<w:rStyle w:val="Strong"/><w:b w:val="0"/><w:i w:val="0"/><w:strike w:val="0"/>"""
        val marker = "$".repeat(2)
        val formula = paragraph(run(marker + "\\begin{align}a&amp;=b\\end{align}" + marker, "<w:i/>"))
        val projector = DocxProjector(pkg(paragraph(run("plain", direct)) + formula, parts = mapOf("word/styles.xml" to styles)))
        assertEquals("plain\n\n" + marker + "\\\\begin{align}a&=b\\\\end{align}" + marker, projector.project().markdown)
    }

    @Test
    fun nativeMathDoesNotRevealTextHiddenByACharacterStyle() {
        val styles = """<w:styles xmlns:w="$WORD"><w:style w:styleId="Hidden"><w:rPr><w:vanish/></w:rPr></w:style></w:styles>"""
        val equation = """<m:oMath><m:r><m:t>x</m:t></m:r><m:r><w:rPr><w:rStyle w:val="Hidden"/></w:rPr><m:t>hidden</m:t></m:r></m:oMath>"""
        val projector = DocxProjector(pkg(paragraph(equation), parts = mapOf("word/styles.xml" to styles)))
        val conversion = projector.convertToString(ConvertOptions(features = Features(mathAsLatex = true)))
        assertEquals("\$x\$", conversion.projection.markdown)
        assertEquals(1, conversion.report.dropped.single { it.kind == DroppedKind.HiddenText }.count)
    }

    @Test
    fun selectsAlternateContentBranch() {
        val body = paragraph("""
            <mc:AlternateContent>
              <mc:Choice Requires="unknown"><w:r><w:t>unsupported</w:t></w:r></mc:Choice>
              <mc:Choice Requires="w"><w:r><w:t>selected</w:t></w:r></mc:Choice>
              <mc:Fallback><w:r><w:t>discarded fallback</w:t></w:r></mc:Fallback>
            </mc:AlternateContent>
        """) + paragraph("""
            <mc:AlternateContent>
              <mc:Choice Requires="unknown"><w:r><w:t>unsupported</w:t></w:r></mc:Choice>
              <mc:Fallback><w:r><w:t>fallback</w:t></w:r></mc:Fallback>
            </mc:AlternateContent>
        """)
        assertEquals("selected\n\nfallback", DocxProjector(pkg(body)).project().markdown)
    }

    @Test
    fun resolvesRelocatedPartsInReadingOrder() {
        val styles = """<w:styles xmlns:w="$WORD"><w:style w:styleId="Title"><w:pPr><w:outlineLvl w:val="0"/></w:pPr></w:style></w:styles>"""
        val body = paragraph(run("heading"), """<w:pStyle w:val="Title"/>""") +
            paragraph(run("left ") + picture + run(" right"))
        val projector = DocxProjector(pkg(
            body, part = "content/main.xml", image = true,
            parts = mapOf("content/style2.xml" to styles, "word/document.xml" to document(paragraph(run("unused")))),
            relationships = rel("style", "styles", "style2.xml"),
        ))
        val result = projector.convertToString(ConvertOptions(imageResolver = ImageResolver { "images/p.png" }))
        assertEquals("# heading\n\nleft ![p.png](images/p.png) right", result.projection.markdown)
        assertEquals(1, result.report.imagesMaterialized.size)
    }

    @Test
    fun requiresReadableDocumentSource() {
        val invalid = pkg("", documentXml = """<w:document xmlns:w="$WORD"/>""")
        assertEquals("word/document.xml", assertThrows(DocumentException::class.java) { DocxProjector(invalid).project() }.part)
        val first = pkg(paragraph(run("first")))
        val second = pkg(paragraph(run("second")))
        second.file.copyTo(first.file, overwrite = true)
        val stopped = DocxProjector(first).convertToString(ConvertOptions(partialOutput = PartialOutput.Allow))
        assertFalse(stopped.report.complete)
        assertEquals(0, stopped.report.blocksWritten)
        assertEquals("second", DocxProjector(DocxPackageReader.open(first.file)).project().markdown)
    }

    @Test
    fun blockAltChunkAndNestedTableReportTheirDegradation() {
        val inner = table(row(cell(paragraph(run("A"))) + cell(paragraph(run("B")))), row(cell(paragraph(run("C")))))
        val body = paragraph(run("before")) + """<w:altChunk r:id="chunk"/>""" +
            table(row(cell(paragraph(run("left")) + inner + paragraph(run("right")))))
        val projector = DocxProjector(pkg(body))
        val complete = projector.convertToString(ConvertOptions.legacy())
        assertEquals("before\n\n［不支持对象］\n\n| left ［嵌套表格： A ｜ B； C］ right |\n| --- |", complete.projection.markdown)
        assertEquals(setOf(WarningCode.UnsupportedObjectPlaceholder, WarningCode.FlattenedNestedTable, WarningCode.FlattenedTable), complete.report.warnings.map { it.code }.toSet())
        val dropped = projector.convertToString(ConvertOptions(retention = Retention(unsupported = Keep.Drop)))
        assertEquals(1, dropped.report.dropped.single { it.kind == DroppedKind.UnsupportedObject }.count)
    }

    @Test
    fun honorsNumberingRestartPolicy() {
        val body = paragraph(run("parent"), number(0)) + paragraph(run("child"), number(1)) +
            paragraph(run("sibling"), number(0)) + paragraph(run("child again"), number(1))
        fun markdown(restart: String): String {
            val numbering = """<w:numbering xmlns:w="$WORD"><w:abstractNum w:abstractNumId="1">
                <w:lvl w:ilvl="0"><w:numFmt w:val="bullet"/></w:lvl>
                <w:lvl w:ilvl="1"><w:numFmt w:val="decimal"/>$restart</w:lvl>
                </w:abstractNum><w:num w:numId="1"><w:abstractNumId w:val="1"/></w:num></w:numbering>"""
            return DocxProjector(pkg(
                body, parts = mapOf("word/num2.xml" to numbering), relationships = rel("number", "numbering", "num2.xml"),
            )).project().markdown
        }
        assertEquals("- parent\n\n    1. child\n\n- sibling\n\n    1. child again", markdown(""))
        assertEquals("- parent\n\n    1. child\n\n- sibling\n\n    2. child again", markdown("""<w:lvlRestart w:val="0"/>"""))
    }

    @Test
    fun handlesMissingNotesAndSeparators() {
        val notes = """<w:footnotes xmlns:w="$WORD"><w:footnote w:type="separator" w:id="-1"><w:p/></w:footnote></w:footnotes>"""
        val body = paragraph(run("note") + """<w:r><w:footnoteReference w:id="5"/></w:r>""")
        val projector = DocxProjector(pkg(body, parts = mapOf("word/footnotes.xml" to notes), relationships = rel("note", "footnotes", "footnotes.xml")))
        assertEquals("note", projector.convertToString(ConvertOptions.legacy()).projection.markdown)
        val anchored = projector.convertToString(ConvertOptions(features = Features(footnoteAnchors = true)))
        assertEquals("note[5](#doc2md-footnote-5)\n\n## 脚注\n\n<a id=\"doc2md-footnote-5\"></a>[5] ［脚注正文缺失］", anchored.projection.markdown)
        assertEquals(listOf(Warning(WarningCode.MissingNote, 1)), anchored.report.warnings)
    }

    @Test
    fun checksBudgetAndCancellationDuringProjection() {
        val body = table(row(cell(paragraph(run("x".repeat(60)))) + cell(paragraph(picture))))
        val projector = DocxProjector(pkg(body, image = true))
        val stopped = projector.convertToString(ConvertOptions(
            budget = Budget(maxBytesPerTable = 40), partialOutput = PartialOutput.Allow,
            imageResolver = ImageResolver { error("Cell after an over-budget cell reached the resolver") },
        ))
        assertEquals(StopReason.BudgetExceeded, stopped.report.stopReason)
        assertEquals(0, stopped.report.blocksWritten)
        val signal = CancellationException("before conversion")
        val actual = assertThrows(CancellationException::class.java) {
            DocxProjector(pkg("")).convertToString(ConvertOptions(cancellation = CancellationCheck { throw signal }))
        }
        assertSame(signal, actual)
    }

    @Test
    fun trailingWhitespaceDoesNotConsumeTheRemainingOutputBudget() {
        val body = paragraph(run("A")) + paragraph(run("B   "))
        val conversion = DocxProjector(pkg(body)).convertToString(ConvertOptions(budget = Budget(maxProjectionBytes = 4)))
        assertEquals("A\n\nB", conversion.projection.markdown)
        assertEquals(4L, conversion.report.bytesWritten)
    }

    @Test
    fun preservesWordSymbolsAndHyphensInOrder() {
        val body = paragraph(run("A") + """<w:r><w:noBreakHyphen/><w:t>B</w:t><w:softHyphen/>
            <w:sym w:font="Wingdings" w:char="F0FC"/><w:sym w:font="Symbol" w:char="F061"/>
            <w:sym w:font="Wingdings 2" w:char="00A3"/><w:sym w:font="Wingdings 2" w:char="009E"/>
            <w:sym w:font="Unknown" w:char="F0FC"/></w:r>""")
        val result = DocxProjector(pkg(body)).convertToString()
        assertEquals("A‑B­✔α⬜⦿［符号：Unknown:F0FC］", result.projection.markdown)
        assertEquals(listOf(Warning(WarningCode.UnsupportedSymbol, 1)), result.report.warnings)
    }

    @Test
    fun resolvesForwardBookmarkLinksWithinParts() {
        val link = """<w:hyperlink w:anchor="same">""" + run("jump", "<w:b/>") + "</w:hyperlink>"
        val bookmark = """<w:bookmarkStart w:id="1" w:name="same"/>"""
        val body = paragraph(link) + paragraph(bookmark + run("target")) + paragraph(bookmark + run("duplicate")) +
            paragraph("""<w:hyperlink w:anchor="missing">""" + run("lost") + "</w:hyperlink>") +
            """<w:sectPr><w:headerReference r:id="hdr"/></w:sectPr>"""
        val header = """<w:hdr xmlns:w="$WORD" xmlns:r="$REL">""" +
            paragraph(link) + paragraph(bookmark + run("header target")) + "</w:hdr>"
        val projector = DocxProjector(pkg(body, parts = mapOf("word/header.xml" to header), relationships = rel("hdr", "header", "header.xml")))
        val result = projector.convertToString()
        val ids = Regex("""id="(doc2md-bookmark-[0-9a-f]+)"""").findAll(result.projection.markdown).map { it.groupValues[1] }.toList()
        assertEquals(2, ids.size)
        assertEquals(2, ids.toSet().size)
        for (id in ids) assertTrue(result.projection.markdown.contains("[**jump**](#$id)"))
        assertTrue(result.projection.markdown.contains("\n\nlost\n\n"))
        assertTrue(Warning(WarningCode.DuplicateBookmark, 1) in result.report.warnings)
        assertTrue(Warning(WarningCode.MissingBookmark, 1) in result.report.warnings)
        assertTrue(Warning(WarningCode.HeaderFooterRelocated, 1) in result.report.warnings)
    }

    @Test
    fun resolvesEmbeddedAndExternalImageSources() {
        val vml = """<w:r><w:pict><v:shape xmlns:v="urn:schemas-microsoft-com:vml"><v:imagedata r:id="pic" title="old"/></v:shape></w:pict></w:r>"""
        val external = """<w:r><a:blip r:link="remote"/><a:blip r:link="bad"/><a:blip r:embed="missing"/></w:r>"""
        val relationships = rel("remote", "image", "https://example.test/a.png?q=1&amp;a=2", external = true) +
            rel("bad", "image", "file:///some-image.png", external = true)
        val projector = DocxProjector(pkg(paragraph(run("before") + vml + picture + external + run("after")), relationships = relationships, image = true))
        var calls = 0
        val result = projector.convertToString(ConvertOptions(imageResolver = ImageResolver { calls++; "local.png" }))
        assertEquals(1, calls)
        assertEquals(1, result.report.stats.images)
        assertEquals("before![old](local.png) ![p.png](local.png) ![外链图片](https://example.test/a.png?q=1&amp;a=2) ［图片缺失］ ［图片缺失］after", result.projection.markdown)
        assertEquals(listOf(Warning(WarningCode.ExternalImage, 1), Warning(WarningCode.MissingImage, 2)), result.report.warnings)
        val withoutExternal = projector.convertToString(ConvertOptions(features = Features(externalImages = false)))
        assertTrue(Warning(WarningCode.ExternalImageOmitted, 1) in withoutExternal.report.warnings)
    }

    @Test
    fun preservesMultilevelNumberingTemplates() {
        val definitions = """<w:numbering xmlns:w="$WORD"><w:abstractNum w:abstractNumId="1">
            <w:lvl w:ilvl="0"><w:numFmt w:val="lowerRoman"/><w:lvlText w:val="(%1)"/></w:lvl>
            <w:lvl w:ilvl="1"><w:numFmt w:val="decimalZero"/><w:lvlText w:val="%1.%2"/></w:lvl>
            </w:abstractNum><w:num w:numId="1"><w:abstractNumId w:val="1"/></w:num></w:numbering>"""
        fun item(level: Int, text: String) = paragraph(run(text), """<w:numPr><w:ilvl w:val="$level"/><w:numId w:val="1"/></w:numPr>""")
        val body = item(0, "parent") + item(1, "child") + item(1, "next") + item(0, "parent again") + item(1, "reset")
        val projector = DocxProjector(pkg(body, parts = mapOf("word/numbering.xml" to definitions)))
        assertEquals("(i\\) parent\n\n    i\\.01 child\n\n    i\\.02 next\n\n(ii\\) parent again\n\n    ii\\.01 reset", projector.project().markdown)
        val decimal = projector.convertToString(ConvertOptions(style = OutputStyle(numberingStyle = NumberingStyle.Decimal)))
        assertTrue(decimal.projection.markdown.startsWith("1. parent"))
        assertEquals(listOf(Warning(WarningCode.NumberingSimplified, 5)), decimal.report.warnings)
    }

    @Test
    fun preservesEndnotesAndLinkFormatting() {
        val notes = """<w:endnotes xmlns:w="$WORD"><w:endnote w:id="1">""" +
            paragraph(run("important note")) + "</w:endnote></w:endnotes>"
        val body = paragraph("""<w:hyperlink r:id="link">""" + run("bold", "<w:b/>") +
            """</w:hyperlink><w:r><w:endnoteReference w:id="1"/></w:r>""")
        val projector = DocxProjector(pkg(body, parts = mapOf("word/endnotes.xml" to notes),
            relationships = rel("link", "hyperlink", "https://example.test", true) + rel("note", "endnotes", "endnotes.xml")))
        val result = projector.convertToString()
        assertTrue(result.projection.markdown.startsWith("[**bold**](https://example.test)[1](#doc2md-endnote-1)"))
        assertTrue(result.projection.markdown.endsWith("important note"))
        assertTrue(result.report.warnings.isEmpty())
        assertEquals(1, projector.convertToString(ConvertOptions.legacy()).report.dropped.single { it.kind == DroppedKind.Endnote }.count)
    }

    @Test
    fun preservesComplexTableStructure() {
        val nested = table(row(cell(paragraph(run("nested")))))
        val primary = cell(paragraph(run("first", "<w:b/>")) + paragraph(run("&lt;script&gt;")) + nested,
            """<w:hMerge w:val="restart"/><w:vMerge w:val="restart"/>""")
        val body = table(
            row(primary + cell("", """<w:hMerge/><w:vMerge w:val="restart"/>"""), "<w:tblHeader/>"),
            row(cell("", """<w:gridSpan w:val="2"/><w:vMerge/>"""), "<w:tblHeader/>"),
        )
        val projector = DocxProjector(pkg(body))
        val expected = """<table><tr><th colspan="2" rowspan="2"><p><strong>first</strong></p><p>&lt;script&gt;</p><table><tr><td><p>nested</p></td></tr></table></th></tr><tr></tr></table>"""
        assertEquals(expected, projector.project().markdown)
        assertEquals(expected, projector.convertToString(ConvertOptions(style = OutputStyle(tableStyle = TableStyle.Html))).projection.markdown)
        val flattened = projector.convertToString(ConvertOptions(style = OutputStyle(tableStyle = TableStyle.Gfm)))
        assertTrue(Warning(WarningCode.FlattenedTable, 1) in flattened.report.warnings)
        assertTrue(flattened.projection.markdown.contains("**first**"))
        assertTrue(flattened.projection.markdown.contains("［嵌套表格： nested］"))
        val blocks = mutableListOf<String>()
        val report = projector.convert(MarkdownSink { blocks.add(it.toString()) })
        assertEquals(listOf(expected), blocks)
        assertEquals(expected.toByteArray().size.toLong(), report.bytesWritten)
    }

    @Test
    fun appliesTableFormatAndOutputBudget() {
        val simple = table(row(cell(paragraph(run("data")))))
        val projector = DocxProjector(pkg(simple))
        assertEquals("|  |\n| --- |\n| data |", projector.project().markdown)
        val html = "<table><tr><td><p>data</p></td></tr></table>"
        val style = OutputStyle(tableStyle = TableStyle.Html)
        val bytes = html.toByteArray().size.toLong()
        assertEquals(html, projector.convertToString(ConvertOptions(style = style, budget = Budget(maxBytesPerTable = bytes))).projection.markdown)
        val stopped = projector.convertToString(ConvertOptions(style = style, budget = Budget(maxBytesPerTable = bytes - 1), partialOutput = PartialOutput.Allow))
        assertEquals(StopReason.BudgetExceeded, stopped.report.stopReason)
        assertEquals(0, stopped.report.blocksWritten)
    }

    @Test
    fun imageValidationUsesConfiguredSingleAndCumulativeLimits() {
        val size = PNG.size.toLong()
        assertEquals(1, DocumentImageValidator.validate(PNG, ImageBudget(maxImageBytes = size, maxEdge = 1, maxPixels = 1)).width)
        assertThrows(DocumentException::class.java) {
            DocumentImageValidator.validate(PNG, ImageBudget(maxImageBytes = size - 1))
        }
        assertThrows(IllegalArgumentException::class.java) { Budget(maxXmlDepth = 0) }
        assertThrows(IllegalArgumentException::class.java) { ImageBudget(maxSvgNodes = -1) }
        val projector = DocxProjector(pkg(paragraph(run("before")) + paragraph(picture), image = true))
        val result = projector.convertToString(ConvertOptions(
            features = Features(validateImages = true), budget = Budget(imageBudget = ImageBudget(maxTotalImageBytes = size - 1)),
            partialOutput = PartialOutput.Allow, imageResolver = ImageResolver { error("Over-budget image reached resolver") },
        ))
        assertEquals(StopReason.BudgetExceeded, result.report.stopReason)
        assertEquals("before", result.projection.markdown)
    }

    @Test
    fun reportsLayoutBreaksAndDropsOnce() {
        val body = paragraph(run("A") + """<w:r><w:br w:type="page"/><w:t>B</w:t><w:br w:type="column"/>
            <w:t>C</w:t></w:r><w:del><w:r><w:sym w:font="Wingdings" w:char="F0FC"/>
            <a:blip r:link="remote"/></w:r></w:del>""")
        val projector = DocxProjector(pkg(body, relationships = rel("remote", "image", "https://example.test/a.png", true)))
        val options = ConvertOptions(features = Features(inferHeadings = true), imageResolver = ImageResolver { error("Hidden image resolved") })
        val result = projector.convertToString(options)
        assertEquals("A\nB\nC", result.projection.markdown)
        assertEquals(listOf(Warning(WarningCode.LayoutBreak, 2)), result.report.warnings)
        assertEquals(2, result.report.dropped.single { it.kind == DroppedKind.DeletedRevision }.count)
        val sink = StringBuilder()
        assertEquals(result.report, projector.convert(MarkdownSink.appending(sink), options))
        assertEquals(result.projection.markdown, sink.toString())
    }

    @Test
    fun expandedMarkupConsumesTheBudgetBeforeLaterImageCallbacks() {
        val bookmark = """<w:bookmarkStart w:id="1" w:name="target"/>"""
        val out = paragraph(run("start")) + paragraph(bookmark + run("target")) + paragraph(picture)
        val projector = DocxProjector(pkg(out, image = true))
        val options = ConvertOptions(
            budget = Budget(maxProjectionBytes = 45), partialOutput = PartialOutput.Allow,
            imageResolver = ImageResolver { error("Image after an oversized bookmark reached resolver") },
        )
        val result = projector.convertToString(options)
        assertEquals("start", result.projection.markdown)
        assertEquals(StopReason.BudgetExceeded, result.report.stopReason)
        val firstCell = cell(paragraph(run("too long".repeat(12))) + paragraph(run("nested")))
        val body = table(row(firstCell + cell(paragraph(picture))))
        val tableLimit = DocxProjector(pkg(body, image = true)).convertToString(options.copy(budget = Budget(maxBytesPerTable = 70)))
        assertEquals("", tableLimit.projection.markdown)
        assertEquals(StopReason.BudgetExceeded, tableLimit.report.stopReason)

        val template = "%1.".repeat(20)
        val numbering = """<w:numbering xmlns:w="$WORD"><w:abstractNum w:abstractNumId="1">
            <w:lvl w:ilvl="0"><w:numFmt w:val="upperRoman"/><w:lvlText w:val="$template"/></w:lvl>
            </w:abstractNum><w:num w:numId="1"><w:abstractNumId w:val="1"/></w:num></w:numbering>"""
        val numbered = paragraph(run("item"), """<w:numPr><w:ilvl w:val="0"/><w:numId w:val="1"/></w:numPr>""")
        val numberingLimit = DocxProjector(pkg(
            paragraph(run("start")) + numbered + paragraph(picture),
            image = true, parts = mapOf("word/numbering.xml" to numbering),
        )).convertToString(options)
        assertEquals("start", numberingLimit.projection.markdown)
        assertEquals(StopReason.BudgetExceeded, numberingLimit.report.stopReason)
    }

    @Test
    fun nestedNumberingUsesTheWidthOfTheParentMarker() {
        val numbering = listNumbering().replace("<w:start w:val=\"1\"/>", "<w:start w:val=\"100\"/>")
        val body = paragraph(run("Parent"), number(0)) + paragraph(run("Child"), number(1)) +
            paragraph(run("Next"), number(0))
        val projector = DocxProjector(pkg(body, parts = mapOf("word/numbering.xml" to numbering)))
        assertEquals("100. Parent\n\n     4. Child\n\n101. Next", projector.project().markdown)
    }

    @Test
    fun preservesImagesAndPunctuationAroundLinks() {
        val destination = "https://example.com/details"
        val link = """<w:hyperlink r:id="link">${run("Details")}$picture</w:hyperlink>"""
        val content = paragraph(run("Look!") + link)
        val options = ConvertOptions(imageResolver = ImageResolver { "images/p.png" })
        val relationships = rel("link", "hyperlink", destination, external = true)
        val projector = DocxProjector(pkg(content, relationships = relationships, image = true))
        assertEquals("Look\\![Details![p.png](images/p.png)]($destination)", projector.convertToString(options).projection.markdown)

        val html = DocxProjector(pkg(table(row(cell(content))), relationships = relationships, image = true))
            .convertToString(options.copy(style = OutputStyle(tableStyle = TableStyle.Html))).projection.markdown
        assertTrue(html.contains("""Look!<a href="$destination">Details<img src="images/p.png" alt="p.png"></a>"""))
    }

    @Test
    fun countsRenderedHtmlCells() {
        val first = row(cell(paragraph(run("M")), """<w:vMerge w:val="restart"/>"""))
        val continuation = row(cell(paragraph(""), "<w:vMerge/>"))
        val projector = DocxProjector(pkg(table(first, continuation, continuation, continuation, continuation)))
        val html = projector.project().markdown
        val exact = html.toByteArray().size.toLong()
        assertTrue(html.contains("rowspan=\"5\""))
        assertEquals(html, projector.convertToString(ConvertOptions(budget = Budget(maxBytesPerTable = exact))).projection.markdown)
        val oversized = projector.convertToString(ConvertOptions(
            budget = Budget(maxBytesPerTable = exact - 1), partialOutput = PartialOutput.Allow,
        ))
        assertEquals(StopReason.BudgetExceeded, oversized.report.stopReason)
        assertEquals("", oversized.projection.markdown)
    }

    @Test
    fun preservesPartialOutputWithHeadingInference() {
        val projector = DocxProjector(pkg(paragraph(run("Before")) + paragraph(run("This exceeds the paragraph budget"))))
        val result = projector.convertToString(ConvertOptions(
            features = Features(inferHeadings = true), budget = Budget(maxTextPerParagraph = 10), partialOutput = PartialOutput.Allow,
        ))
        assertEquals("Before", result.projection.markdown)
        assertEquals(1, result.report.blocksWritten)
        assertEquals(StopReason.BudgetExceeded, result.report.stopReason)
    }

    @Test
    fun appliesParagraphMarkRevisionPolicy() {
        val deletedMark = """<w:rPr><w:del w:id="1" w:author="Reviewer"/></w:rPr>"""
        val first = paragraph(run("Before "), deletedMark)
        val second = paragraph(run("after."))
        val projector = DocxProjector(pkg(first + second))
        assertEquals("Before after.", projector.project().markdown)
        val marked = projector.convertToString(ConvertOptions(retention = Retention(deletions = Keep.Mark)))
        assertEquals("Before {--¶--}\n\nafter.", marked.projection.markdown)
        val separateCells = DocxProjector(pkg(table(row(cell(first) + cell(second)))))
        assertTrue(separateCells.project().markdown.contains("| Before | after. |"))
        val sameCell = DocxProjector(pkg(table(row(cell(first + second)))))
        assertEquals("<table><tr><td><p>Before after.</p></td></tr></table>", sameCell.project().markdown)
    }

    @Test
    fun resolvesStyleLinkedNumbering() {
        val numbering = """<w:numbering xmlns:w="$WORD">
            <w:abstractNum w:abstractNumId="0"><w:numStyleLink w:val="Alias"/></w:abstractNum>
            <w:abstractNum w:abstractNumId="1"><w:styleLink w:val="Alias"/>
                <w:lvl w:ilvl="0"><w:start w:val="7"/><w:numFmt w:val="decimal"/><w:lvlText w:val="%1."/></w:lvl>
            </w:abstractNum>
            <w:num w:numId="1"><w:abstractNumId w:val="0"/></w:num>
            <w:num w:numId="2"><w:abstractNumId w:val="1"/></w:num>
            <w:num w:numId="3"><w:abstractNumId w:val="0"/><w:lvlOverride w:ilvl="0"><w:startOverride w:val="21"/></w:lvlOverride></w:num>
        </w:numbering>"""
        val styles = """<w:styles xmlns:w="$WORD"><w:style w:type="numbering" w:styleId="Alias">
            <w:pPr>${number(0).replace("w:val=\"1\"", "w:val=\"2\"")}</w:pPr>
        </w:style></w:styles>"""
        val body = paragraph(run("Via style"), number(0)) +
            paragraph(run("Overridden"), number(0).replace("w:val=\"1\"", "w:val=\"3\""))
        val parts = mapOf("word/numbering.xml" to numbering, "word/styles.xml" to styles)
        val projector = DocxProjector(pkg(body, parts = parts))
        assertEquals("7. Via style\n\n<!-- -->\n\n21. Overridden", projector.project().markdown)
        val cyclic = DocxProjector(pkg(paragraph(run("Via style"), number(0)), parts = parts +
            ("word/styles.xml" to styles.replace("w:val=\"2\"", "w:val=\"1\""))))
        assertEquals("- Via style", cyclic.project().markdown)
    }

    @Test
    fun rendersComplexScriptAndIntrawordEmphasis() {
        val styles = """<w:styles xmlns:w="$WORD">
          <w:style w:type="character" w:styleId="Base"><w:rPr><w:bCs/></w:rPr></w:style>
          <w:style w:type="character" w:styleId="Derived"><w:basedOn w:val="Base"/><w:rPr><w:cs/><w:i/></w:rPr></w:style>
        </w:styles>"""
        val complex = paragraph(run("Direct", "<w:bCs/><w:i/><w:cs/>")) +
            paragraph(run("Inherited", """<w:rStyle w:val="Derived"/>"""))
        val projector = DocxProjector(pkg(complex, parts = mapOf("word/styles.xml" to styles)))
        assertEquals("**Direct**\n\n**Inherited**", projector.project().markdown)

        val word = paragraph(run("Un") + run("split", "<w:i/>") + run("able"))
        val emphasized = DocxProjector(pkg(word)).convertToString(ConvertOptions(style = OutputStyle(emphasisMarker = "_")))
        assertEquals("Un*split*able", emphasized.projection.markdown)
    }

    private fun pkg(
        body: String,
        part: String = "word/document.xml",
        parts: Map<String, String> = emptyMap(),
        relationships: String = "",
        image: Boolean = false,
        documentXml: String = document(body),
    ): DocxPackage {
        val file = scratch.newFile()
        val contentTypes = """<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Override PartName="/$part" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/></Types>"""
        val partRels = part.substringBeforeLast('/') + "/_rels/" + part.substringAfterLast('/') + ".rels"
        val relationshipsWithImage = relationships + if (image) rel("pic", "image", "../media/p.png") else ""
        ZipOutputStream(file.outputStream()).use { zip ->
            zip.entry("[Content_Types].xml", contentTypes.toByteArray())
            zip.entry("_rels/.rels", rels(rel("main", "officeDocument", part)).toByteArray())
            zip.entry(part, documentXml.toByteArray())
            if (relationshipsWithImage.isNotEmpty()) zip.entry(partRels, rels(relationshipsWithImage).toByteArray())
            parts.forEach { (path, text) -> zip.entry(path, text.toByteArray()) }
            if (image) zip.entry("media/p.png", PNG)
        }
        return DocxPackageReader.open(file)
    }

    private fun ZipOutputStream.entry(path: String, bytes: ByteArray) {
        putNextEntry(ZipEntry(path))
        write(bytes)
        closeEntry()
    }

    private fun document(body: String): String =
        """<w:document xmlns:w="$WORD" xmlns:r="$REL" xmlns:a="$DRAWING" xmlns:mc="$MC" xmlns:m="$MATH" xmlns:unknown="urn:example:future"><w:body>$body</w:body></w:document>"""

    private fun run(text: String, props: String = "") = "<w:r>" + properties("rPr", props) + "<w:t>$text</w:t></w:r>"
    private fun paragraph(content: String, props: String = "") = "<w:p>" + properties("pPr", props) + "$content</w:p>"
    private fun row(content: String, props: String = "") = "<w:tr>" + properties("trPr", props) + "$content</w:tr>"
    private fun cell(content: String, props: String = "") = "<w:tc>" + properties("tcPr", props) + "$content</w:tc>"
    private fun table(vararg rows: String) = "<w:tbl>" + rows.joinToString("") + "</w:tbl>"

    private fun properties(tag: String, props: String): String =
        if (props.isEmpty()) "" else "<w:$tag>$props</w:$tag>"

    private fun number(level: Int): String =
        """<w:numPr><w:ilvl w:val="$level"/><w:numId w:val="1"/></w:numPr>"""

    private fun listNumbering(levelStyle: String = "") = """<w:numbering xmlns:w="$WORD">
        <w:abstractNum w:abstractNumId="1">
            <w:lvl w:ilvl="0"><w:start w:val="1"/><w:numFmt w:val="decimal"/><w:lvlText w:val="%1."/></w:lvl>
            <w:lvl w:ilvl="1"><w:start w:val="4"/><w:numFmt w:val="decimal"/>$levelStyle<w:lvlText w:val="%2."/></w:lvl>
        </w:abstractNum>
        <w:abstractNum w:abstractNumId="2">
            <w:lvl w:ilvl="0"><w:start w:val="7"/><w:numFmt w:val="decimal"/><w:lvlText w:val="%1."/></w:lvl>
        </w:abstractNum>
        <w:num w:numId="1"><w:abstractNumId w:val="1"/></w:num>
        <w:num w:numId="2"><w:abstractNumId w:val="2"/></w:num>
        </w:numbering>"""

    private fun rel(id: String, type: String, target: String, external: Boolean = false): String {
        val mode = if (external) " TargetMode=\"External\"" else ""
        return """<Relationship Id="$id" Type="$REL/$type" Target="$target"$mode/>"""
    }

    private fun rels(content: String) =
        """<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">$content</Relationships>"""

    private companion object {
        const val WORD = "http://schemas.openxmlformats.org/wordprocessingml/2006/main"
        const val REL = "http://schemas.openxmlformats.org/officeDocument/2006/relationships"
        const val DRAWING = "http://schemas.openxmlformats.org/drawingml/2006/main"
        const val MC = "http://schemas.openxmlformats.org/markup-compatibility/2006"
        const val MATH = "http://schemas.openxmlformats.org/officeDocument/2006/math"
        const val picture = """<w:r><a:blip r:embed="pic"/></w:r>"""
        val PNG: ByteArray = Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAAAAAA6fptVAAAACklEQVR4nGOYCQAAmwCarS5ItAAAAABJRU5ErkJggg==")
    }
}
