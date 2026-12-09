package docx2md.docx

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** 投影报告中的丢弃、占位符警告和文档统计。 */
class DocxReportTest {

    @Test
    fun 默认配置下删除与隐藏文字计入丢弃() {
        val body = para(run("保留") + del("删一") + del("删二") + run("隐", "<w:vanish/>"))

        val report = convert(body).report

        assertEquals(2, report.dropped.single { it.kind == DroppedKind.DeletedRevision }.count)
        assertEquals(1, report.dropped.single { it.kind == DroppedKind.HiddenText }.count)
        // 域指令默认也丢弃，本夹具未含域，不应出现空类别
        assertTrue(report.dropped.none { it.kind == DroppedKind.FieldInstruction })
    }

    @Test
    fun 历史隐藏属性不影响当前正文及丢弃计数() {
        val oldHidden = """<w:rPrChange w:id="1" w:author="a"><w:rPr><w:vanish/><w:webHidden/></w:rPr></w:rPrChange>"""
        val oldVisible = """<w:rPrChange w:id="2" w:author="a"><w:rPr><w:webHidden w:val="0"/></w:rPr></w:rPrChange>"""
        val body = para(
            run("正文", """<w:vanish w:val="0"/>$oldHidden""") +
                run("隐藏", "<w:webHidden/>$oldVisible"),
        )
        val result = convert(body)

        assertEquals("正文", result.projection.markdown)
        assertEquals(1, result.report.dropped.single { it.kind == DroppedKind.HiddenText }.count)
    }

    @Test
    fun 保留内容的丢弃计数为零() {
        val body = para(run("保留") + del("删"))

        val report = convert(body, ConvertOptions(retention = Retention(deletions = Keep.Keep))).report

        assertTrue(report.dropped.none { it.kind == DroppedKind.DeletedRevision })
    }

    @Test
    fun 占位符计入警告() {
        val body = para(run("A") + boxed("框内"))

        val report = convert(body).report

        assertEquals(
            1,
            report.warnings.single { it.code == WarningCode.UnsupportedObjectPlaceholder }.count,
        )
        assertTrue(report.dropped.none { it.kind == DroppedKind.UnsupportedObject })
    }

    @Test
    fun 丢弃策略记录丢弃类别() {
        val body = para(run("A") + boxed("框内"))

        val report = convert(body, ConvertOptions(retention = Retention(unsupported = Keep.Drop))).report

        assertEquals(1, report.dropped.single { it.kind == DroppedKind.UnsupportedObject }.count)
        assertTrue(report.warnings.isEmpty())
    }

    @Test
    fun 公式占位与不支持对象占位分别计数() {
        val body = para(run("A") + "<m:oMath><m:r><m:t>x</m:t></m:r></m:oMath>" + boxed("框内"))

        val report = convert(body, ConvertOptions.legacy()).report

        assertEquals(1, report.warnings.single { it.code == WarningCode.MathPlaceholder }.count)
        assertEquals(
            1,
            report.warnings.single { it.code == WarningCode.UnsupportedObjectPlaceholder }.count,
        )
    }

    @Test
    fun 域指令丢弃可观测() {
        val body = para(field(" PAGE ", "1"))

        val report = convert(body).report

        assertEquals(1, report.dropped.single { it.kind == DroppedKind.FieldInstruction }.count)
        assertTrue(report.dropped.none { it.kind == DroppedKind.FieldResult })
    }

    @Test
    fun firstAtBlock_指向首次丢弃前已写出的块数() {
        // 第一段正常写出（blocksWritten = 1），第二段才出现丢弃
        val body = para(run("正常")) + para(del("删"))

        val report = convert(body).report

        assertEquals(1, report.dropped.single { it.kind == DroppedKind.DeletedRevision }.firstAtBlock)
    }

    @Test
    fun 统计段落表格与结构节点() {
        // 表格内的段落同样计入 paragraphs：正文 2 段 + 表内 2 格各 1 段
        val body = para(run("一")) + para(run("二")) +
            "<w:tbl><w:tr><w:tc>" + para(run("甲")) + "</w:tc>" +
            "<w:tc>" + para(run("乙")) + "</w:tc></w:tr></w:tbl>"

        val stats = convert(body).report.stats

        assertEquals(4, stats.paragraphs)
        assertEquals(1, stats.tables)
        assertEquals(0, stats.images)
        assertTrue("结构节点应覆盖全部部件", stats.structureNodes > 0)
    }

    @Test
    fun 报告不改变输出() {
        val body = para(run("一") + del("删")) + boxed("框内")

        val pkg = openPackage(body)
        try {
            val plain = DocxProjector(pkg).project().markdown
            val withReport = DocxProjector(pkg).convertToString()
            assertEquals(plain, withReport.projection.markdown)
            assertTrue(withReport.report.complete)
        } finally {
            pkg.file.delete()
        }
    }

    // ---- 夹具 ----

    private fun convert(body: String, options: ConvertOptions = ConvertOptions()): DocxConversion {
        val pkg = openPackage(body)
        try {
            return DocxProjector(pkg).convertToString(options)
        } finally {
            pkg.file.delete()
        }
    }

    private fun del(text: String): String =
        "<w:del w:id=\"1\" w:author=\"a\"><w:r><w:delText>$text</w:delText></w:r></w:del>"

    private fun boxed(text: String): String =
        "<w:r><w:txbxContent><w:p><w:r><w:t>$text</w:t></w:r></w:p></w:txbxContent></w:r>"

    private fun field(instruction: String, result: String): String =
        "<w:r><w:fldChar w:fldCharType=\"begin\"/></w:r>" +
            "<w:r><w:instrText xml:space=\"preserve\">$instruction</w:instrText></w:r>" +
            "<w:r><w:fldChar w:fldCharType=\"separate\"/></w:r>" +
            run(result) +
            "<w:r><w:fldChar w:fldCharType=\"end\"/></w:r>"

    private fun doc(body: String): String = """
        <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"
                    xmlns:m="http://schemas.openxmlformats.org/officeDocument/2006/math">
          <w:body>$body</w:body>
        </w:document>
    """.trimIndent()

    private fun para(runsXml: String, pPr: String = ""): String =
        "<w:p>${if (pPr.isEmpty()) "" else "<w:pPr>$pPr</w:pPr>"}$runsXml</w:p>"

    private fun run(text: String, rPr: String = ""): String =
        "<w:r>${if (rPr.isEmpty()) "" else "<w:rPr>$rPr</w:rPr>"}<w:t xml:space=\"preserve\">$text</w:t></w:r>"

    private fun openPackage(body: String): DocxPackage {
        val file = Files.createTempFile("docx2md-report", ".docx").toFile()
        ZipOutputStream(file.outputStream()).use { zip ->
            entry(zip, "[Content_Types].xml", CONTENT_TYPES)
            entry(zip, "_rels/.rels", ROOT_RELS)
            entry(zip, "word/document.xml", doc(body))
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
    }
}
