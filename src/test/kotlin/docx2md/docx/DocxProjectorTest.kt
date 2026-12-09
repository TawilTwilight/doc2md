package docx2md.docx

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import docx2md.Docx2MdMessages
import org.junit.Test
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** 段落、列表、表格、链接和图片的 Markdown 投影。 */
class DocxProjectorTest {

    // ---- 素材构造 ----

    private val pngBytes = ByteArray(30).also {
        it[0] = 0x89.toByte(); it[1] = 0x50; it[2] = 0x4E; it[3] = 0x47
        it[4] = 0x0D; it[5] = 0x0A; it[6] = 0x1A; it[7] = 0x0A
    }

    private fun doc(body: String): String = """
        <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
          <w:body>$body</w:body>
        </w:document>
    """.trimIndent()

    private fun para(runsXml: String, pPr: String = ""): String =
        "<w:p>${if (pPr.isEmpty()) "" else "<w:pPr>$pPr</w:pPr>"}$runsXml</w:p>"

    private fun run(text: String, rPr: String = ""): String =
        "<w:r>${if (rPr.isEmpty()) "" else "<w:rPr>$rPr</w:rPr>"}<w:t xml:space=\"preserve\">$text</w:t></w:r>"

    private fun numPr(numId: Int, ilvl: Int): String =
        "<w:pPr><w:numPr><w:ilvl w:val=\"$ilvl\"/><w:numId w:val=\"$numId\"/></w:numPr></w:pPr>"

    private fun rels(vararg rel: String): String =
        """<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">${rel.joinToString("")}</Relationships>"""

    private fun rel(id: String, target: String, mode: String? = null): String {
        val modeXml = if (mode == null) "" else """ TargetMode="$mode""""
        return """<Relationship Id="$id" Target="$target"$modeXml/>"""
    }

    private fun openPackage(
        documentXml: String,
        extraParts: Map<String, String> = emptyMap(),
        binaryParts: Map<String, ByteArray> = emptyMap(),
    ): DocxPackage {
        val file = Files.createTempFile("docx2md", ".docx").toFile()
        ZipOutputStream(file.outputStream()).use { zip ->
            entry(zip, "[Content_Types].xml", CONTENT_TYPES)
            entry(zip, "_rels/.rels", ROOT_RELS)
            if ("word/document.xml" !in binaryParts) entry(zip, "word/document.xml", documentXml)
            extraParts.forEach { (name, value) -> entry(zip, name, value) }
            binaryParts.forEach { (name, bytes) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(bytes)
                zip.closeEntry()
            }
        }
        return DocxPackageReader.open(file)
    }

    private fun project(pkg: DocxPackage): DocxProjection = DocxProjector(pkg).project()

    @Test
    fun `UTF16 正文从字节序标记识别`() {
        val xml = "<?xml version=\"1.0\" encoding=\"UTF-16\"?>" + doc(para(run("正文😀")))
        val pkg = openPackage("", binaryParts = mapOf("word/document.xml" to xml.toByteArray(Charsets.UTF_16)))
        assertEquals("正文😀", project(pkg).markdown)
    }

    @Test
    fun `密集表超过整表字节预算`() {
        // 9_984 个单元格（低于 maxCellsPerTable）、78 行（低于 maxRowsPerTable），
        // 但每格 450 UTF-8 字节，累计超过 maxBytesPerTable（1 MiB）——只有字节闸门能拦住
        val text = "值".repeat(150)
        val cell = "<w:tc>${para(run(text))}</w:tc>"
        val row = "<w:tr>" + cell.repeat(128) + "</w:tr>"
        val pkg = openPackage(doc("<w:tbl>" + row.repeat(78) + "</w:tbl>"))
        org.junit.Assert.assertThrows(DocumentException::class.java) { project(pkg) }
    }

    @Test
    fun `每张表合规但累计超整篇投影上限`() {
        // 每表 1_999 行、约 772 KB：单表两道闸门（行数 / 字节）都合规，
        // 28 张累计超过 maxProjectionBytes（20 MiB）
        val table = "<w:tbl><w:tr>" + "<w:tc/>".repeat(128) + "</w:tr>" +
            "<w:tr/>".repeat(1_998) + "</w:tbl>"
        val pkg = openPackage(doc(table.repeat(28)))
        val failure = org.junit.Assert.assertThrows(DocumentException::class.java) { project(pkg) }
        assertEquals(Docx2MdMessages.DOCX_OVER_DEVICE_LIMIT, failure.message)
    }

    @Test
    fun `附件替换产生的真实图片 Markdown 也受单表预算约束`() {
        val imageId = "docimg_" + "a".repeat(32)
        val table = "| ${DocxProjector.imagePlaceholder(imageId)} |\n| --- |"
        val projection = DocxProjection(table, emptyList(), tableRanges = listOf(table.indices))
        val image = "![" + "x".repeat(1024 * 1024) + "](images/x.png)"
        org.junit.Assert.assertThrows(docx2md.markdown.ProjectionBudgetExceeded::class.java) {
            projection.bindImages(mapOf(imageId to image))
        }
    }

    private fun entry(zip: ZipOutputStream, name: String, value: String) {
        zip.putNextEntry(ZipEntry(name))
        zip.write(value.toByteArray(Charsets.UTF_8))
        zip.closeEntry()
    }

    // ---- 标题与内容保留 ----

    @Test
    fun projectsExplicitHeadingAndSkipsRevisionsAndHidden() {
        val pkg = openPackage(
            doc(
                para(run("标题"), "<w:pStyle w:val=\"Heading1\"/>") +
                    para(
                        run("普通") +
                            "<w:ins w:id=\"1\">" + run("新增") + "</w:ins>" +
                            "<w:del w:id=\"2\"><w:r><w:delText>删除</w:delText></w:r></w:del>" +
                            run("隐藏", "<w:vanish/>"),
                    ),
            ),
        )
        try {
            assertEquals("# 标题\n\n普通新增", project(pkg).markdown)
        } finally {
            pkg.file.delete()
        }
    }

    @Test
    fun usesExplicitHeadingsByDefault() {
        val pkg = openPackage(
            doc(para(run("看起来像标题", "<w:sz w:val=\"40\"/><w:b/>"))),
        )
        try {
            // 宁缺毋滥：无样式大字加粗不推断标题（无 #），但 run 加粗照常输出标记
            assertEquals("**看起来像标题**", project(pkg).markdown)
        } finally {
            pkg.file.delete()
        }
    }

    @Test
    fun unsupportedObjectsBecomePlaceholder() {
        val pkg = openPackage(
            doc(
                para(run("前") + "<w:oMathPara><w:oMath/></w:oMathPara>" + run("后")),
            ),
        )
        try {
            assertEquals("前［不支持对象］后", project(pkg).markdown)
        } finally {
            pkg.file.delete()
        }
    }

    // ---- 嵌套对象与制表位 ----

    @Test
    fun textboxNestedParagraphsPreserveOuterText() {
        // 文本框内嵌段落，外层段落包含正文和对象占位符。
        val body = "<w:p>" + run("前") +
            "<w:r><w:drawing><w:txbxContent>" +
            para(run("框内")) + para(run("框内二")) +
            "</w:txbxContent></w:drawing></w:r>" +
            run("后") + "</w:p>"
        val pkg = openPackage(doc(body))
        try {
            assertEquals("前［不支持对象］后", project(pkg).markdown)
        } finally {
            pkg.file.delete()
        }
    }

    @Test
    fun omitsTablesInsideTextBoxes() {
        val body = "<w:p>" + run("前") +
            "<w:r><w:drawing><w:txbxContent>" +
            "<w:tbl><w:tr><w:tc>" + para(run("表格")) + "</w:tc></w:tr></w:tbl>" +
            "</w:txbxContent></w:drawing></w:r>" +
            run("后") + "</w:p>"
        val pkg = openPackage(doc(body))
        try {
            assertEquals("前［不支持对象］后", project(pkg).markdown)
        } finally {
            pkg.file.delete()
        }
    }

    @Test
    fun distinguishesTabStopsFromTextTabs() {
        // w:pPr/w:tabs/w:tab 仅定义制表位。
        val pPr = "<w:tabs><w:tab w:val=\"left\" w:pos=\"720\"/></w:tabs><w:ind w:left=\"420\"/>"
        val pkg = openPackage(doc(para(run("内容"), pPr)))
        try {
            assertEquals("内容", project(pkg).markdown)
        } finally {
            pkg.file.delete()
        }
    }

    @Test
    fun prettyPrintedRunsPreserveTextWhitespaceOnly() {
        val pkg = openPackage(doc(para("""
            <w:r>
                <w:t>A</w:t>
                <w:t xml:space="preserve"> B </w:t>
                <w:t>C</w:t>
            </w:r>
        """.trimIndent())))

        assertEquals("A B C", project(pkg).markdown)
    }

    @Test
    fun contentTabsInsideRunsAreKept() {
        // 对照：run 内的内容 tab 不受 pPrDepth 守卫影响，照常保留。
        val pkg = openPackage(doc("<w:p><w:r><w:t>A</w:t><w:tab/><w:t>B</w:t></w:r></w:p>"))
        try {
            assertEquals("A\tB", project(pkg).markdown)
        } finally {
            pkg.file.delete()
        }
    }

    // ---- run 格式标记 ----

    @Test
    fun runMarkersGroupConsecutivelyAndWhitespaceStaysOutside() {
        val pkg = openPackage(
            doc(
                para(run("加粗一", "<w:b/>") + run("加粗二", "<w:b/>") + run("普通")) +
                    para(run(" 斜体 ", "<w:i/>")) +
                    para(run("粗斜", "<w:b/><w:i/>")) +
                    para(run("删除线", "<w:strike/>")),
            ),
        )
        try {
            assertEquals(
                "**加粗一加粗二**普通\n\n*斜体*\n\n***粗斜***\n\n~~删除线~~",
                project(pkg).markdown,
            )
        } finally {
            pkg.file.delete()
        }
    }

    @Test
    fun defaultsCharacterStyleBoldToEnabled() {
        // w:b 省略 w:val 时启用加粗，w:val="0" 时关闭加粗。
        val styles = """
            <w:styles xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
              <w:style w:type="character" w:styleId="Strong"><w:rPr><w:b/></w:rPr></w:style>
              <w:style w:type="character" w:styleId="Emph"><w:rPr><w:i/></w:rPr></w:style>
              <w:style w:type="character" w:styleId="Plain"><w:rPr><w:b w:val="0"/></w:rPr></w:style>
            </w:styles>
        """.trimIndent()
        val pkg = openPackage(
            doc(
                para(run("带样式加粗", "<w:rStyle w:val=\"Strong\"/>")) +
                    para(run("样式斜体", "<w:rStyle w:val=\"Emph\"/>")) +
                    para(run("显式关闭", "<w:rStyle w:val=\"Plain\"/>")),
            ),
            extraParts = mapOf("word/styles.xml" to styles),
        )
        try {
            assertEquals("**带样式加粗**\n\n*样式斜体*\n\n显式关闭", project(pkg).markdown)
        } finally {
            pkg.file.delete()
        }
    }

    // ---- 转义 ----

    @Test
    fun escapesLineStartStructuresAndSpecials() {
        val lines = listOf(
            "### 三个井号" to "\\### 三个井号",
            "> 引用" to "\\> 引用",
            "- 减号" to "\\- 减号",
            "+ 加号" to "\\+ 加号",
            "* 星号" to "\\* 星号",
            "1. 编号" to "1\\. 编号",
            "2024) 括号" to "2024\\) 括号",
            "---" to "\\---",
            "===" to "\\===",
            // CommonMark 将制表符和空格视为标记后的空白。
            "#\t井号Tab" to "\\#\t井号Tab",
            "-\t减号Tab" to "\\-\t减号Tab",
            "1.\t编号Tab" to "1\\.\t编号Tab",
            "=\tSetextTab" to "\\=\tSetextTab",
            "反`引`号" to "反\\`引\\`号",
            "方[括]号" to "方\\[括\\]号",
            "#井号无空格" to "#井号无空格",
        )
        val pkg = openPackage(doc(lines.joinToString("") { para(run(it.first)) }))
        try {
            assertEquals(lines.joinToString("\n\n") { it.second }, project(pkg).markdown)
        } finally {
            pkg.file.delete()
        }
    }

    @Test
    fun softBreakResetsLineStartEscaping() {
        val pkg = openPackage(
            doc(para(run("首行") + "<w:r><w:br/></w:r>" + run("> 次行引用样"))),
        )
        try {
            assertEquals("首行\n\\> 次行引用样", project(pkg).markdown)
        } finally {
            pkg.file.delete()
        }
    }

    // ---- 列表 ----

    @Test
    fun numPrOrderedCounterContinuesAndResetsDeeperLevels() {
        val numbering = """
            <w:numbering xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
              <w:abstractNum w:abstractNumId="0">
                <w:lvl w:ilvl="0"><w:numFmt w:val="decimal"/></w:lvl>
                <w:lvl w:ilvl="1"><w:numFmt w:val="decimal"/></w:lvl>
              </w:abstractNum>
              <w:abstractNum w:abstractNumId="1">
                <w:lvl w:ilvl="0"><w:numFmt w:val="bullet"/></w:lvl>
              </w:abstractNum>
              <w:num w:numId="3"><w:abstractNumId w:val="0"/></w:num>
              <w:num w:numId="7"><w:abstractNumId w:val="1"/></w:num>
            </w:numbering>
        """.trimIndent()
        val body = para(run("甲"), numPr(3, 0)) +
            para(run("乙"), numPr(3, 0)) +
            para(run("普通段落")) +
            para(run("嵌套"), numPr(3, 1)) +
            para(run("丙"), numPr(3, 0)) +
            para(run("无序"), numPr(7, 0)) +
            para(run("未映射"), numPr(99, 0))
        val pkg = openPackage(doc(body), extraParts = mapOf("word/numbering.xml" to numbering))
        try {
            assertEquals(
                listOf("1. 甲", "2. 乙", "普通段落", "    1. 嵌套", "3. 丙", "- 无序", "- 未映射")
                    .joinToString("\n\n"),
                project(pkg).markdown,
            )
        } finally {
            pkg.file.delete()
        }
    }

    @Test
    fun interleavedNumIdsHaveIndependentCounters() {
        // 各 numId 独立计数，同一列表的浅层编号重置其深层编号。
        val numbering = """
            <w:numbering xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
              <w:abstractNum w:abstractNumId="0">
                <w:lvl w:ilvl="0"><w:numFmt w:val="decimal"/></w:lvl>
                <w:lvl w:ilvl="1"><w:numFmt w:val="decimal"/></w:lvl>
              </w:abstractNum>
              <w:num w:numId="1"><w:abstractNumId w:val="0"/></w:num>
              <w:num w:numId="2"><w:abstractNumId w:val="0"/></w:num>
            </w:numbering>
        """.trimIndent()
        val body = para(run("A1"), numPr(1, 0)) +
            para(run("A深"), numPr(1, 1)) +
            para(run("B1"), numPr(2, 0)) +
            para(run("B深"), numPr(2, 1)) +
            para(run("A深续"), numPr(1, 1))
        val pkg = openPackage(doc(body), extraParts = mapOf("word/numbering.xml" to numbering))
        try {
            assertEquals(
                listOf("1. A1", "    1. A深", "<!-- -->", "1. B1", "    1. B深", "    <!-- -->", "    2. A深续")
                    .joinToString("\n\n"),
                project(pkg).markdown,
            )
        } finally {
            pkg.file.delete()
        }
    }

    @Test
    fun honorsNumberingStartsAndRestarts() {
        val numbering = """
            <w:numbering xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
              <w:abstractNum w:abstractNumId="0">
                <w:lvl w:ilvl="0"><w:start w:val="5"/><w:numFmt w:val="decimal"/></w:lvl>
                <w:lvl w:ilvl="1"><w:start w:val="3"/><w:numFmt w:val="decimal"/></w:lvl>
              </w:abstractNum>
              <w:num w:numId="1">
                <w:abstractNumId w:val="0"/>
                <w:lvlOverride w:ilvl="1">
                  <w:startOverride w:val="0"/>
                  <w:lvl w:ilvl="1"><w:start w:val="9"/><w:numFmt w:val="decimal"/></w:lvl>
                </w:lvlOverride>
              </w:num>
            </w:numbering>
        """.trimIndent()
        val body = "<w:p>${numPr(1, 0)}${run("甲")}</w:p>" +
            "<w:p>${numPr(1, 1)}${run("子项一")}</w:p>" +
            "<w:p>${numPr(1, 1)}${run("子项二")}</w:p>" +
            "<w:p>${numPr(1, 0)}${run("乙")}</w:p>" +
            "<w:p>${numPr(1, 1)}${run("重启")}</w:p>"
        val pkg = openPackage(doc(body), extraParts = mapOf("word/numbering.xml" to numbering))
        try {
            val overridden = pkg.numbering.getValue("1" to 1)
            assertEquals(0, overridden.copy(marker = "decimal").start)
            assertEquals(5, overridden.copy(start = 5).start)
            assertEquals(
                listOf("5. 甲", "    0. 子项一", "    1. 子项二", "6. 乙", "    0. 重启").joinToString("\n\n"),
                project(pkg).markdown,
            )
        } finally {
            pkg.file.delete()
        }
    }

    @Test
    fun numberingBudgetLimitsDefinitionsAndTheResolvedMap() {
        val numbering = """
            <w:numbering xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
              <w:abstractNum w:abstractNumId="0">
                <w:lvl w:ilvl="0"><w:numFmt w:val="decimal"/></w:lvl>
                <w:lvl w:ilvl="1"><w:numFmt w:val="decimal"/></w:lvl>
              </w:abstractNum>
              <w:num w:numId="1"><w:abstractNumId w:val="0"/></w:num>
              <w:num w:numId="2"><w:abstractNumId w:val="0"/></w:num>
            </w:numbering>
        """.trimIndent()
        val pkg = openPackage(doc(para(run("正文"))), extraParts = mapOf("word/numbering.xml" to numbering))
        try {
            assertEquals(4, DocxPackageReader.open(pkg.file, Budget(maxNumbering = 4)).numbering.size)
            for (limit in listOf(1, 3)) {
                val error = assertThrows(DocumentException::class.java) {
                    DocxPackageReader.open(pkg.file, Budget(maxNumbering = limit))
                }
                assertEquals("document_too_complex", error.code)
                assertEquals(Docx2MdMessages.DOCX_TOO_MANY_NUMBERING_DEFINITIONS, error.message)
                assertEquals("word/numbering.xml", error.part)
            }
        } finally {
            pkg.file.delete()
        }
    }

    @Test
    fun limitsListLevel() {
        // 异常大的 w:ilvl 按最大投影层级处理。
        val body = para(run("深层"), numPr(5, 268_435_455))
        val pkg = openPackage(doc(body))
        try {
            assertEquals("    ".repeat(9) + "- 深层", project(pkg).markdown)
        } finally {
            pkg.file.delete()
        }
    }

    @Test
    fun numIdZeroSuppressesInheritedNumbering() {
        // numId="0" 取消从段落样式继承的编号。
        val body = para(run("正文取消编号"), numPr(0, 0)) + para(run("普通"))
        val pkg = openPackage(doc(body))
        try {
            assertEquals("正文取消编号\n\n普通", project(pkg).markdown)
        } finally {
            pkg.file.delete()
        }
    }

    @Test
    fun literalSymbolListsWithIndentReconstruct() {
        val indented = "<w:ind w:left=\"%d\" w:firstLine=\"0\"/>"
        val body = para(run("• 项一"), indented.format(420)) +
            para(run("• 嵌套"), indented.format(840)) +
            para(run("☑ 已办"), indented.format(420)) +
            para(run("☐ 未办"), indented.format(420)) +
            para(run("3. 字面三"), indented.format(420)) +
            // 列表标记位于独立的文本片段。
            para(run("• ") + run("标记独立段"), indented.format(420)) +
            // 缩进不足不判列表
            para(run("• 不够缩进"), indented.format(100))
        val pkg = openPackage(doc(body))
        try {
            assertEquals(
                listOf("- 项一", "    - 嵌套", "- [x] 已办", "- [ ] 未办", "3. 字面三", "- 标记独立段", "• 不够缩进")
                    .joinToString("\n\n"),
                project(pkg).markdown,
            )
        } finally {
            pkg.file.delete()
        }
    }

    // ---- 段落前导空白 ----

    @Test
    fun trimsLeadingWhitespaceInUnindentedParagraphs() {
        val body = para(run("　　正文")) +
            para(run("　　一行") + "<w:r><w:br/></w:r>" + run("　　二行")) +
            para(run("　　保留前缀"), "<w:ind w:left=\"720\"/>")
        val pkg = openPackage(doc(body))
        try {
            assertEquals("正文\n\n一行\n二行\n\n　　保留前缀", project(pkg).markdown)
        } finally {
            pkg.file.delete()
        }
    }

    // ---- 超链接 ----

    @Test
    fun rendersSupportedHyperlinkSchemes() {
        val relsXml = rels(
            rel("rId1", "https://example.com/x", mode = "External"),
            rel("rId2", "mailto:a@b.c", mode = "External"),
        )
        val body = para("<w:hyperlink r:id=\"rId1\">" + run("站点") + "</w:hyperlink>") +
            para("<w:hyperlink r:id=\"rId2\">" + run("邮箱") + "</w:hyperlink>")
        val pkg = openPackage(doc(body), extraParts = mapOf("word/_rels/document.xml.rels" to relsXml))
        try {
            assertEquals("[站点](https://example.com/x)\n\n邮箱", project(pkg).markdown)
        } finally {
            pkg.file.delete()
        }
    }

    @Test
    fun hyperlinksPreserveExternalFragments() {
        val relsXml = rels(
            rel("rId1", "https://example.com/manual#chapter-2", mode = "External"),
            rel("rId2", "https://example.com/manual#part)", mode = "External"),
        )
        val body = para("<w:hyperlink r:id=\"rId1\">" + run("第二章") + "</w:hyperlink>") +
            para("<w:hyperlink r:id=\"rId2\">" + run("小节") + "</w:hyperlink>")
        val pkg = openPackage(doc(body), extraParts = mapOf("word/_rels/document.xml.rels" to relsXml))
        try {
            assertEquals(
                "[第二章](https://example.com/manual#chapter-2)\n\n[小节](https://example.com/manual#part\\))",
                project(pkg).markdown,
            )
        } finally {
            pkg.file.delete()
        }
    }

    @Test
    fun hyperlinkUrlWithControlCharsDegradesToPlainText() {
        // 链接目标里的字符引用解码为换行时，链接文字作为纯文本输出。
        val relsXml = rels(
            rel("rId1", "http://a&#10;> # 注入", mode = "External"),
            rel("rId2", "https://example.com/ok", mode = "External"),
            rel("rId3", "https://example.com/ok#part&#10;break", mode = "External"),
        )
        val body = para("<w:hyperlink r:id=\"rId1\">" + run("坏链") + "</w:hyperlink>") +
            para("<w:hyperlink r:id=\"rId2\">" + run("好链") + "</w:hyperlink>") +
            para("<w:hyperlink r:id=\"rId3\">" + run("坏片段") + "</w:hyperlink>")
        val pkg = openPackage(doc(body), extraParts = mapOf("word/_rels/document.xml.rels" to relsXml))
        try {
            val markdown = project(pkg).markdown
            assertEquals("坏链\n\n[好链](https://example.com/ok)\n\n坏片段", markdown)
            // 坏链不得以链接形态出现（URL 含控制字符）
            assertFalse(markdown.contains("坏链]("))
            assertFalse(markdown.contains("http://a"))
        } finally {
            pkg.file.delete()
        }
    }

    // ---- 表格 ----

    @Test
    fun rendersGfmCellText() {
        val body = "<w:tbl>" +
            "<w:tr>" +
            "<w:tc>" + para(run("表头", "<w:b/>")) + "</w:tc>" +
            "<w:tc>" + para(run("a|b")) + "</w:tc>" +
            "</w:tr>" +
            "<w:tr>" +
            "<w:tc>" + para(run("粗", "<w:b/>") + run("体")) + "</w:tc>" +
            "<w:tc>" + para(run("x") + "<w:r><w:br/></w:r>" + run("y")) + "</w:tc>" +
            "</w:tr>" +
            "</w:tbl>"
        val pkg = openPackage(doc(body))
        try {
            assertEquals(
                "| 表头 | a\\|b |\n| --- | --- |\n| **粗**体 | x y |",
                DocxProjector(pkg).convertToString(ConvertOptions.legacy()).projection.markdown,
            )
        } finally {
            pkg.file.delete()
        }
    }

    @Test
    fun multiParagraphCellIsJoinedWithSpace() {
        // GFM 单元格以空格连接多个段落。
        val body = "<w:tbl>" +
            "<w:tr>" +
            "<w:tc>" + para(run("表头")) + "</w:tc>" +
            "<w:tc>" + para(run("b")) + "</w:tc>" +
            "</w:tr>" +
            "<w:tr>" +
            "<w:tc>" + para(run("段一")) + para(run("段二")) + "</w:tc>" +
            "<w:tc>" + para(run("其他")) + "</w:tc>" +
            "</w:tr>" +
            "</w:tbl>"
        val pkg = openPackage(doc(body))
        try {
            assertEquals(
                "| 表头 | b |\n| --- | --- |\n| 段一 段二 | 其他 |",
                DocxProjector(pkg).convertToString(ConvertOptions.legacy()).projection.markdown,
            )
        } finally {
            pkg.file.delete()
        }
    }

    @Test
    fun emptyParagraphBetweenCellParagraphsIsCollapsed() {
        // 段间空段不产分隔符：A / 空 / B 连接为 "A B" 而非 "A  B"；首段为空不留前导空格
        val body = "<w:tbl>" +
            "<w:tr>" +
            "<w:tc>" + para(run("表头")) + "</w:tc>" +
            "</w:tr>" +
            "<w:tr>" +
            "<w:tc>" + para(run("A")) + para("") + para(run("B")) + "</w:tc>" +
            "</w:tr>" +
            "<w:tr>" +
            "<w:tc>" + para("") + para(run("前导")) + "</w:tc>" +
            "</w:tr>" +
            "</w:tbl>"
        val pkg = openPackage(doc(body))
        try {
            assertEquals(
                "| 表头 |\n| --- |\n| A B |\n| 前导 |",
                DocxProjector(pkg).convertToString(ConvertOptions.legacy()).projection.markdown,
            )
        } finally {
            pkg.file.delete()
        }
    }

    // ---- 图片 ----

    @Test
    fun imagePlaceholdersAreContentAddressedAndReadBack() {
        val relsXml = rels(rel("rId1", "media/image1.png"), rel("rId2", "media/fake.png"))
        val body = para("<w:r><w:drawing>" +
            "<a:graphic xmlns:a=\"http://schemas.openxmlformats.org/drawingml/2006/main\">" +
            "<a:blip r:embed=\"rId1\"/></a:graphic></w:drawing></w:r>") +
            para("<w:r><w:drawing>" +
                "<a:graphic xmlns:a=\"http://schemas.openxmlformats.org/drawingml/2006/main\">" +
                "<a:blip r:embed=\"rId2\"/></a:graphic></w:drawing></w:r>")
        val pkg = openPackage(
            doc(body),
            extraParts = mapOf("word/_rels/document.xml.rels" to relsXml),
            binaryParts = mapOf(
                "word/media/image1.png" to pngBytes,
                "word/media/fake.png" to "不是图片".toByteArray(),
            ),
        )
        try {
            val projection = project(pkg)
            val good = projection.images.single()
            assertTrue(good.id.startsWith("docimg_"))
            assertEquals("image/png", good.mimeType)
            assertEquals("image1.png", good.sourceName)
            assertTrue(projection.markdown.contains("［图片：${good.id}］"))
            assertTrue(projection.markdown.contains("［不支持图片格式］"))
            val payload = DocxProjector.readImage(pkg, good.id, projection.imageSources)
            assertTrue(payload.bytes.contentEquals(pngBytes))
            val wrongSource = mapOf(good.id to DocxImageSource("word/media/fake.png", "image/png"))
            val failure = org.junit.Assert.assertThrows(DocumentException::class.java) {
                DocxProjector.readImage(pkg, good.id, wrongSource)
            }
            assertEquals("document_image_not_found", failure.code)
            // 图片来源映射覆盖投影中的内容 ID。
            //（含产出「不支持图片格式」占位的 fake.png），好图的 target 必须指向 image1.png
            assertTrue(projection.imageSources.containsKey(good.id))
            assertEquals("word/media/image1.png", projection.imageSources[good.id]!!.target)
        } finally {
            pkg.file.delete()
        }
    }

    private companion object {
        private val CONTENT_TYPES = """
            <Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
              <Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/>
            </Types>
        """.trimIndent()
        private val ROOT_RELS = """<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"/>"""
    }
}
