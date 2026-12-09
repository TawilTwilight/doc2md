package docx2md.docx

import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 四层预算的对抗样本（[docs/04](../docs/04-optimization.md) §4 第一段第 3 步验收）。
 *
 * 每个用例都要求**在分配前触发对应闸门**：测试构造的规模刚好越过阈值，断言抛
 * [DocumentException] 且错误码为 `document_too_complex`、消息指向被触发的维度。
 *
 * 大规模夹具使用临时 DOCX，每个用例都验证此前写入的块保持完整。
 */
class DocxBudgetTest {

    @Test
    fun paragraphWithTooManyRunsIsRejected() {
        val runs = "<w:r><w:t>x</w:t></w:r>".repeat(5_000)
        val error = failureFor(body = "<w:p>$runs</w:p>")
        assertEquals("document_too_complex", error.code)
        assertEquals(docx2md.Docx2MdMessages.DOCX_PARAGRAPH_OVER_LIMIT, error.message)
    }

    @Test
    fun paragraphWithTooMuchTextIsRejected() {
        val error = failureFor(body = "<w:p><w:r><w:t>${"字".repeat(100_001)}</w:t></w:r></w:p>")
        assertEquals("document_too_complex", error.code)
        assertEquals(docx2md.Docx2MdMessages.DOCX_PARAGRAPH_OVER_LIMIT, error.message)
    }

    @Test
    fun rowWithTooManyColumnsIsRejected() {
        val row = "<w:tr>" + "<w:tc><w:p><w:r><w:t>c</w:t></w:r></w:p></w:tc>".repeat(129) + "</w:tr>"
        val error = failureFor(body = "<w:tbl>$row</w:tbl>")
        assertEquals("document_too_complex", error.code)
        assertEquals(docx2md.Docx2MdMessages.DOCX_TABLE_OVER_LIMIT, error.message)
    }

    @Test
    fun tableWithTooManyRowsIsRejected() {
        // 每行单格：总格数远低于 maxCellsPerTable，只有行数闸门能拦住
        val row = "<w:tr><w:tc><w:p><w:r><w:t>r</w:t></w:r></w:p></w:tc></w:tr>"
        val error = failureFor(body = "<w:tbl>" + row.repeat(2_001) + "</w:tbl>")
        assertEquals("document_too_complex", error.code)
        assertEquals(docx2md.Docx2MdMessages.DOCX_TABLE_OVER_LIMIT, error.message)
    }

    @Test
    fun tableWithTooManyCellsIsRejected() {
        // 130 行 × 100 列 = 13 000 格：行数与列数都合规，只有总格数闸门能拦住
        val cell = "<w:tc><w:p><w:r><w:t>c</w:t></w:r></w:p></w:tc>"
        val row = "<w:tr>" + cell.repeat(100) + "</w:tr>"
        val error = failureFor(body = "<w:tbl>" + row.repeat(130) + "</w:tbl>")
        assertEquals("document_too_complex", error.code)
        assertEquals(docx2md.Docx2MdMessages.DOCX_TABLE_OVER_LIMIT, error.message)
    }

    @Test
    fun oversizedCellIsRejectedBeforeTableBudget() {
        // 4 段 × 60 000 汉字 ≈ 720 KB：低于整表 1 MiB，高于单元格 256 KiB，
        // 且每段低于 maxTextPerParagraph——只有 L3 能拦住
        val paragraph = "<w:p><w:r><w:t>${"字".repeat(60_000)}</w:t></w:r></w:p>"
        val cell = "<w:tc>$paragraph$paragraph$paragraph$paragraph</w:tc>"
        val error = failureFor(body = "<w:tbl><w:tr>$cell</w:tr></w:tbl>")
        assertEquals("document_too_complex", error.code)
        // 单元格超限由 BoundedMarkdown 抛出，统一归为设备上限
        assertEquals(docx2md.Docx2MdMessages.DOCX_OVER_DEVICE_LIMIT, error.message)
    }

    @Test
    fun millionEmptyRunsStopAtTheStructuralBudget() {
        val error = failureFor("<w:p>" + "<w:r/>".repeat(1_000_000) + "</w:p>", prefix = true)
        assertEquals("document_too_complex", error.code)
        assertEquals(docx2md.Docx2MdMessages.DOCX_STRUCTURE_NODES_TOO_MANY, error.message)
    }

    @Test
    fun hundredThousandTextRunsStopAtTheParagraphBudget() {
        val runs = "<w:r><w:t>x</w:t></w:r>".repeat(100_000)
        val error = failureFor("<w:p>$runs</w:p>", prefix = true)
        assertEquals("document_too_complex", error.code)
        assertEquals(docx2md.Docx2MdMessages.DOCX_PARAGRAPH_OVER_LIMIT, error.message)
    }

    @Test
    fun tenThousandCellsInARowStopAtTheColumnBudget() {
        val cells = "<w:tc><w:p/></w:tc>".repeat(10_000)
        val error = failureFor("<w:tbl><w:tr>$cells</w:tr></w:tbl>", prefix = true)
        assertEquals("document_too_complex", error.code)
        assertEquals(docx2md.Docx2MdMessages.DOCX_TABLE_OVER_LIMIT, error.message)
    }

    @Test
    fun tenMebibyteCellStopsAtTheCellOutputBudget() {
        val text = "x".repeat(80 * 1024)
        val paragraphs = "<w:p><w:r><w:t>$text</w:t></w:r></w:p>".repeat(128)
        val error = failureFor("<w:tbl><w:tr><w:tc>$paragraphs</w:tc></w:tr></w:tbl>", prefix = true)
        assertEquals("document_too_complex", error.code)
        assertEquals(docx2md.Docx2MdMessages.DOCX_OVER_DEVICE_LIMIT, error.message)
    }

    private fun failureFor(body: String, prefix: Boolean = false): DocumentException {
        val file = Files.createTempFile("docx2md-budget", ".docx").toFile()
        try {
            ZipOutputStream(file.outputStream()).use { zip ->
                entry(zip, "[Content_Types].xml", CONTENT_TYPES)
                entry(zip, "_rels/.rels", ROOT_RELS)
                zip.putNextEntry(ZipEntry("word/document.xml"))
                zip.write("<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\"><w:body>".toByteArray())
                if (prefix) zip.write("<w:p><w:r><w:t>前文</w:t></w:r></w:p>".toByteArray())
                zip.write(body.toByteArray())
                zip.write("</w:body></w:document>".toByteArray())
                zip.closeEntry()
            }
            val pkg = DocxPackageReader.open(file)
            val chunks = ArrayList<String>()
            val error = org.junit.Assert.assertThrows(DocumentException::class.java) {
                DocxProjector(pkg).convert(MarkdownSink { chunks.add(it.toString()) })
            }
            assertEquals(if (prefix) listOf("前文") else emptyList<String>(), chunks)
            assertEquals(chunks.size, error.partial.blocksWritten)
            return error
        } finally {
            file.delete()
        }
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
