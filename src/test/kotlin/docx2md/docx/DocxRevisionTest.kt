package docx2md.docx

import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** 当前段落及字符属性的作用域、修订输出和 XML 文本事件。 */
class DocxRevisionTest {

    @Test
    fun 修订前属性在前不覆盖其后的有效属性() {
        val body = "<w:p><w:pPr>" +
            pPrChange(style = "Normal") +
            "<w:pStyle w:val=\"Heading1\"/>" +
            "</w:pPr>" + run("标题") + "</w:p>"

        assertEquals("# 标题", markdown(body))
    }

    @Test
    fun 修订前属性在后不覆盖已生效的属性() {
        val body = "<w:p><w:pPr>" +
            "<w:pStyle w:val=\"Heading1\"/>" +
            pPrChange(style = "Normal") +
            "</w:pPr>" + run("标题") + "</w:p>"

        assertEquals("# 标题", markdown(body))
    }

    @Test
    fun 修订前属性不取消编号() {
        val body = "<w:p><w:pPr>" +
            "<w:pPrChange w:id=\"1\" w:author=\"a\" w:date=\"2026-01-01T00:00:00Z\">" +
            "<w:pPr><w:numPr><w:numId w:val=\"0\"/></w:numPr></w:pPr>" +
            "</w:pPrChange>" +
            numPr(1, 0) +
            "</w:pPr>" + run("项") + "</w:p>"

        assertEquals("1. 项", markdown(body, extraParts = mapOf("word/numbering.xml" to NUMBERING)))
    }

    @Test
    fun 修订前字符属性不影响当前加粗() {
        val body = para(
            "<w:r><w:rPr><w:b/>" +
                "<w:rPrChange w:id=\"1\" w:author=\"a\"><w:rPr><w:b w:val=\"0\"/></w:rPr></w:rPrChange>" +
                "</w:rPr><w:t>粗</w:t></w:r>",
        )

        assertEquals("**粗**", markdown(body))
    }

    @Test
    fun 段落标记的字符属性不作用于正文run() {
        // w:pPr/w:rPr 描述段落标记自身（用于行高与段落符号），不是任何 run 的格式
        val body = "<w:p><w:pPr><w:rPr><w:b/></w:rPr></w:pPr>" + run("正文") + "</w:p>"

        assertEquals("正文", markdown(body))
    }

    @Test
    fun 嵌套的生效属性全部保留() {
        // 两个 pPrChange 夹一个 w:ind：外层属性在两次内层弹出后仍须生效
        val body = "<w:p><w:pPr>" +
            pPrChange(style = "Normal") +
            "<w:ind w:left=\"420\"/>" +
            pPrChange(style = "Normal") +
            "</w:pPr>" + run("• 项") + "</w:p>"

        assertEquals("- 项", markdown(body))
    }

    @Test
    fun CDATA_内容按普通文本处理() {
        // kxml2 把 CDSECT 合并进 TEXT（docs/07 M1）；契约要求 CDATA 与 TEXT 同路径，
        // 第三方生成器可能用 CDATA 包裹含 < > & 的文本
        val body = para(
            run("前") + "<w:r><w:t><![CDATA[中<文>&符号]]></w:t></w:r>" + run("后"),
        )

        assertEquals("前中&lt;文&gt;&amp;符号后", markdown(body))
    }

    @Test
    fun insertionsAndDeletionsCanBePreservedAsCriticMarkup() {
        val deleted = "<w:del><w:r><w:delText>旧文</w:delText></w:r></w:del>"
        val inserted = "<w:ins>${run("新")}${run("文")}</w:ins>"
        val body = para(run("前") + deleted + inserted + run("后"))
        assertEquals("前新文后", markdown(body))
        val options = ConvertOptions(retention = Retention(insertions = Keep.Mark, deletions = Keep.Mark))
        assertEquals("前{--旧文--}{++新文++}后", markdown(body, options = options))
    }

    // ---- 夹具 ----

    private fun markdown(
        body: String,
        extraParts: Map<String, String> = emptyMap(),
        options: ConvertOptions = ConvertOptions(),
    ): String {
        val file = Files.createTempFile("docx2md-revision", ".docx").toFile()
        try {
            ZipOutputStream(file.outputStream()).use { zip ->
                entry(zip, "[Content_Types].xml", CONTENT_TYPES)
                entry(zip, "_rels/.rels", ROOT_RELS)
                entry(zip, "word/document.xml", doc(body))
                extraParts.forEach { (name, value) -> entry(zip, name, value) }
            }
            return DocxProjector(DocxPackageReader.open(file)).convertToString(options).projection.markdown
        } finally {
            file.delete()
        }
    }

    private fun pPrChange(style: String): String =
        "<w:pPrChange w:id=\"1\" w:author=\"a\" w:date=\"2026-01-01T00:00:00Z\">" +
            "<w:pPr><w:pStyle w:val=\"$style\"/></w:pPr>" +
            "</w:pPrChange>"

    private fun numPr(numId: Int, ilvl: Int): String =
        "<w:numPr><w:ilvl w:val=\"$ilvl\"/><w:numId w:val=\"$numId\"/></w:numPr>"

    private fun doc(body: String): String = """
        <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
          <w:body>$body</w:body>
        </w:document>
    """.trimIndent()

    private fun para(runsXml: String, pPr: String = ""): String =
        "<w:p>${if (pPr.isEmpty()) "" else "<w:pPr>$pPr</w:pPr>"}$runsXml</w:p>"

    private fun run(text: String): String = "<w:r><w:t xml:space=\"preserve\">$text</w:t></w:r>"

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

        val NUMBERING = """
            <w:numbering xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
              <w:abstractNum w:abstractNumId="0">
                <w:lvl w:ilvl="0"><w:numFmt w:val="decimal"/></w:lvl>
              </w:abstractNum>
              <w:num w:numId="1"><w:abstractNumId w:val="0"/></w:num>
            </w:numbering>
        """.trimIndent()
    }
}
