package docx2md.docx

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** 保留策略、功能开关和输出样式的转换行为。 */
class DocxOptionsTest {

    // ---- 保留策略 ----

    @Test
    fun 默认丢弃修订删除与隐藏文字() {
        val body = para(
            run("保留") +
                "<w:del w:id=\"1\" w:author=\"a\"><w:r><w:delText>删除</w:delText></w:r></w:del>" +
                run("隐藏", "<w:vanish/>"),
        )

        assertEquals("保留", convert(body, ConvertOptions()))
    }

    @Test
    fun deletions_Keep_保留修订删除内容() {
        val body = para(run("保留") + del("删除"))

        assertEquals(
            "保留删除",
            convert(body, ConvertOptions(retention = Retention(deletions = Keep.Keep))),
        )
    }

    @Test
    fun insertions_Drop_丢弃修订插入内容() {
        val body = para(run("A") + "<w:ins w:id=\"1\" w:author=\"a\">" + run("B") + "</w:ins>")

        assertEquals("AB", convert(body, ConvertOptions()))
        assertEquals("A", convert(body, ConvertOptions(retention = Retention(insertions = Keep.Drop))))
    }

    @Test
    fun hiddenText_Keep_保留隐藏文字() {
        val body = para(run("显示") + run("隐藏", "<w:vanish/>"))

        assertEquals("显示", convert(body, ConvertOptions()))
        assertEquals(
            "显示隐藏",
            convert(body, ConvertOptions(retention = Retention(hiddenText = Keep.Keep))),
        )
    }

    @Test
    fun unsupported_Drop_不输出占位符() {
        val body = para(run("A") + boxed("框内"))

        assertEquals("A［不支持对象］", convert(body, ConvertOptions()))
        assertEquals("A", convert(body, ConvertOptions(retention = Retention(unsupported = Keep.Drop))))
    }

    @Test
    fun math_Drop_不输出占位符() {
        val body = para(run("前") + "<m:oMath><m:r><m:t>E=mc2</m:t></m:r></m:oMath>" + run("后"))

        assertEquals("前［不支持对象］后", convert(body, ConvertOptions.legacy()))
        assertEquals("前后", convert(body, ConvertOptions(retention = Retention(math = Keep.Drop))))
    }

    @Test
    fun 嵌套的不支持容器只插一次占位符() {
        // 共享 opaque 计数：文本框里的公式若各自判定，会插入两次 ［不支持对象］
        val body = para(run("A") + boxedFormula())

        assertEquals("A［不支持对象］", convert(body, ConvertOptions()))
    }

    @Test
    fun fieldInstructions_开启后保留域代码() {
        val body = para(field(" PAGE ", "1"))

        assertEquals("1", convert(body, ConvertOptions()))
        // 指令前导空白经默认的段首剥离去掉（stripLeadingPrefix = true）
        assertEquals(
            "PAGE 1",
            convert(body, ConvertOptions(retention = Retention(fieldInstructions = true))),
        )
    }

    @Test
    fun fieldResults_Drop_丢弃域结果() {
        val body = para(field(" PAGE ", "1"))

        assertEquals(
            "PAGE",
            convert(
                body,
                ConvertOptions(retention = Retention(fieldInstructions = true, fieldResults = Keep.Drop)),
            ),
        )
    }

    // ---- 功能开关 ----

    @Test
    fun hyperlinks_关闭后链接退化为纯文本() {
        val parts = mapOf("word/_rels/document.xml.rels" to RELS_ONE_LINK)
        val body = para("<w:hyperlink r:id=\"rId1\">" + run("站点") + "</w:hyperlink>")

        assertEquals("[站点](https://example.com/x)", convert(body, ConvertOptions(), parts))
        assertEquals(
            "站点",
            convert(body, ConvertOptions(features = Features(hyperlinks = false)), parts),
        )
    }

    @Test(timeout = 5_000)
    fun 禁用超链接时标题保留链接文字() {
        val body = "<w:p><w:pPr><w:outlineLvl w:val=\"0\"/></w:pPr>" +
            "<w:hyperlink r:id=\"rId1\">" + run("标题") + "</w:hyperlink></w:p>"

        val md = convert(
            body,
            ConvertOptions(features = Features(hyperlinks = false)),
            mapOf("word/_rels/document.xml.rels" to RELS_ONE_LINK),
        )

        assertEquals("# 标题", md)
    }

    @Test
    fun literalListHeuristics_关闭后保留字面符号() {
        val body = para(run("• 项目"), pPr = "<w:ind w:left=\"420\"/>")

        assertEquals("- 项目", convert(body, ConvertOptions()))
        assertEquals(
            "• 项目",
            convert(body, ConvertOptions(features = Features(literalListHeuristics = false))),
        )
    }

    @Test
    fun stripLeadingPrefix_关闭后保留段首空白() {
        val body = para(run("  前导"))

        assertEquals("前导", convert(body, ConvertOptions()))
        assertEquals(
            "  前导",
            convert(body, ConvertOptions(features = Features(stripLeadingPrefix = false))),
        )
    }

    // ---- 输出风格 ----

    @Test
    fun bulletMarker_改变无序列表标记() {
        val body = para(run("• 项目"), pPr = "<w:ind w:left=\"420\"/>")

        assertEquals("* 项目", convert(body, ConvertOptions(style = OutputStyle(bulletMarker = "*"))))
        assertEquals("+ 项目", convert(body, ConvertOptions(style = OutputStyle(bulletMarker = "+"))))
    }

    @Test
    fun orderedMarker_改变序号后缀() {
        val parts = mapOf("word/numbering.xml" to NUMBERING)
        val body = para(run("项目"), pPr = numPr(1, 0))

        assertEquals("1. 项目", convert(body, ConvertOptions(), parts))
        assertEquals(
            "1) 项目",
            convert(body, ConvertOptions(style = OutputStyle(orderedMarker = ")")), parts),
        )
    }

    @Test
    fun emphasisMarker_改变强调标记() {
        val body = para(run("粗", "<w:b/>")) + para(run("斜", "<w:i/>"))

        assertEquals("**粗**\n\n*斜*", convert(body, ConvertOptions()))
        assertEquals(
            "__粗__\n\n_斜_",
            convert(body, ConvertOptions(style = OutputStyle(emphasisMarker = "_"))),
        )
    }

    @Test
    fun listIndent_改变列表缩进() {
        val parts = mapOf("word/numbering.xml" to NUMBERING)
        val body = para(run("一级"), pPr = numPr(1, 0)) + para(run("二级"), pPr = numPr(1, 1))

        assertEquals("1. 一级\n\n    1. 二级", convert(body, ConvertOptions(), parts))
        assertEquals(
            "1. 一级\n\n   1. 二级",
            convert(body, ConvertOptions(style = OutputStyle(listIndent = "  ")), parts),
        )
    }

    @Test
    fun 复选框字面列表跟随_bulletMarker() {
        val body = para(run("☑ 已完成"), pPr = "<w:ind w:left=\"420\"/>")

        assertEquals("- [x] 已完成", convert(body, ConvertOptions()))
        assertEquals(
            "* [x] 已完成",
            convert(body, ConvertOptions(style = OutputStyle(bulletMarker = "*"))),
        )
    }

    // ---- 参数校验：未接线不得静默生效 ----

    @Test
    fun 未接线的保留策略在构造时失败() {
        val error = assertThrows(IllegalArgumentException::class.java) {
            ConvertOptions(retention = Retention(comments = Keep.Mark))
        }
        assertTrue("消息须点名字段：${error.message}", error.message!!.contains("retention.comments"))
    }

    @Test
    fun 非法输出风格在构造时失败() {
        // 白名单而非自由字符串：`•` 会产出无法解析的列表，调用方要到渲染时才察觉
        assertThrows(IllegalArgumentException::class.java) {
            ConvertOptions(style = OutputStyle(bulletMarker = "•"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            ConvertOptions(style = OutputStyle(emphasisMarker = "**"))
        }
        assertThrows(IllegalArgumentException::class.java) {
            ConvertOptions(style = OutputStyle(thematicBreak = "-*_"))
        }
    }

    @Test
    fun setextFormatsFirstTwoLevelsAndKeepsDeeperAtxHeadings() {
        val body = (1..3).joinToString("") { level ->
            para(run("标题$level"), pPr = """<w:pStyle w:val="Heading$level"/>""")
        }
        val options = ConvertOptions(style = OutputStyle(headingStyle = HeadingStyle.Setext))
        assertEquals("标题1\n===\n\n标题2\n---\n\n### 标题3", convert(body, options))
    }

    @Test
    fun emptyBottomBorderParagraphUsesTheConfiguredThematicBreak() {
        val border = """<w:pBdr><w:bottom w:val="single"/></w:pBdr>"""
        val body = para(run("前文")) + para("", border) + para(run("带边框的正文"), border)
        assertEquals("前文\n\n带边框的正文", convert(body, ConvertOptions()))
        val options = ConvertOptions(features = Features(thematicBreaks = true), style = OutputStyle(thematicBreak = "* * *"))
        assertEquals("前文\n\n* * *\n\n带边框的正文", convert(body, options))
    }

    // ---- 夹具 ----

    private fun convert(
        body: String,
        options: ConvertOptions,
        extraParts: Map<String, String> = emptyMap(),
    ): String {
        val pkg = openPackage(body, extraParts)
        try {
            return DocxProjector(pkg).convertToString(options).projection.markdown
        } finally {
            pkg.file.delete()
        }
    }

    private fun del(text: String): String =
        "<w:del w:id=\"1\" w:author=\"a\"><w:r><w:delText>$text</w:delText></w:r></w:del>"

    private fun boxed(text: String): String =
        "<w:r><w:txbxContent><w:p><w:r><w:t>$text</w:t></w:r></w:p></w:txbxContent></w:r>"

    private fun boxedFormula(): String =
        "<w:r><w:txbxContent><w:p>" +
            "<m:oMath><m:r><m:t>x</m:t></m:r></m:oMath>" +
            "</w:p></w:txbxContent></w:r>"

    /** 完整域：begin → 指令 → separate → 结果 → end。 */
    private fun field(instruction: String, result: String): String =
        "<w:r><w:fldChar w:fldCharType=\"begin\"/></w:r>" +
            "<w:r><w:instrText xml:space=\"preserve\">$instruction</w:instrText></w:r>" +
            "<w:r><w:fldChar w:fldCharType=\"separate\"/></w:r>" +
            run(result) +
            "<w:r><w:fldChar w:fldCharType=\"end\"/></w:r>"

    private fun doc(body: String): String = """
        <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"
                    xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"
                    xmlns:m="http://schemas.openxmlformats.org/officeDocument/2006/math">
          <w:body>$body</w:body>
        </w:document>
    """.trimIndent()

    private fun para(runsXml: String, pPr: String = ""): String =
        "<w:p>${if (pPr.isEmpty()) "" else "<w:pPr>$pPr</w:pPr>"}$runsXml</w:p>"

    private fun run(text: String, rPr: String = ""): String =
        "<w:r>${if (rPr.isEmpty()) "" else "<w:rPr>$rPr</w:rPr>"}<w:t xml:space=\"preserve\">$text</w:t></w:r>"

    private fun numPr(numId: Int, ilvl: Int): String =
        "<w:numPr><w:ilvl w:val=\"$ilvl\"/><w:numId w:val=\"$numId\"/></w:numPr>"

    private fun openPackage(body: String, extraParts: Map<String, String>): DocxPackage {
        val file = Files.createTempFile("docx2md-options", ".docx").toFile()
        ZipOutputStream(file.outputStream()).use { zip ->
            entry(zip, "[Content_Types].xml", CONTENT_TYPES)
            entry(zip, "_rels/.rels", ROOT_RELS)
            entry(zip, "word/document.xml", doc(body))
            extraParts.forEach { (name, value) -> entry(zip, name, value) }
        }
        return DocxPackageReader.open(file)
    }

    private fun entry(zip: ZipOutputStream, name: String, value: String) {
        zip.putNextEntry(ZipEntry(name))
        zip.write(value.toByteArray(Charsets.UTF_8))
        zip.closeEntry()
    }

    private companion object {
        val CONTENT_TYPES = """
            <Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
              <Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/>
            </Types>
        """.trimIndent()

        const val ROOT_RELS =
            """<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"/>"""

        val RELS_ONE_LINK = """
            <Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
              <Relationship Id="rId1" Target="https://example.com/x" TargetMode="External"/>
            </Relationships>
        """.trimIndent()

        /** 两个层级的有序列表：验证缩进与序号后缀各自独立生效。 */
        val NUMBERING = """
            <w:numbering xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
              <w:abstractNum w:abstractNumId="0">
                <w:lvl w:ilvl="0"><w:numFmt w:val="decimal"/></w:lvl>
                <w:lvl w:ilvl="1"><w:numFmt w:val="decimal"/></w:lvl>
              </w:abstractNum>
              <w:num w:numId="1"><w:abstractNumId w:val="0"/></w:num>
            </w:numbering>
        """.trimIndent()
    }
}
