package docx2md.docx

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** 流式转换的块边界、部分输出、完整性标志和接收器错误。 */
class DocxStreamingTest {

    @Test
    fun streamingOutputEqualsWholeStringProjection() {
        val pkg = openPackage(
            body = "<w:p><w:r><w:t>第一段</w:t></w:r></w:p>" +
                "<w:tbl><w:tr><w:tc><w:p><w:r><w:t>甲</w:t></w:r></w:p></w:tc>" +
                "<w:tc><w:p><w:r><w:t>乙</w:t></w:r></w:p></w:tc></w:tr></w:tbl>" +
                "<w:p><w:r><w:rPr><w:b/></w:rPr><w:t>第三段</w:t></w:r></w:p>",
        )
        val blocks = mutableListOf<String>()

        val report = DocxProjector(pkg).convert(MarkdownSink { blocks += it.toString() })

        val whole = DocxProjector(pkg).project().markdown
        assertEquals("流式拼接必须与整串投影逐字节一致", whole, blocks.joinToString(""))
        assertEquals(blocks.size, report.blocksWritten)
        assertTrue(report.complete)
        assertEquals(whole.toByteArray(Charsets.UTF_8).size.toLong(), report.bytesWritten)
    }

    @Test
    fun everyWriteIsANonBlankBlock() {
        val pkg = openPackage(body = "<w:p><w:r><w:t>甲</w:t></w:r></w:p><w:p><w:r><w:t>乙</w:t></w:r></w:p>")
        val blocks = mutableListOf<String>()

        DocxProjector(pkg).convert(MarkdownSink { blocks += it.toString() })

        assertEquals(2, blocks.size)
        // 块间隔附在块首，因此每块自身非空、且不以分隔符结尾（失败时不会留下尾随 \n\n）
        blocks.forEach { block ->
            assertTrue("块不能为空或纯空白：[$block]", block.isNotBlank())
            assertFalse("块不得以裸分隔符结尾：[$block]", block.endsWith("\n\n"))
        }
    }

    @Test
    fun allowModeReturnsIncompleteReportAtBlockBoundary() {
        val pkg = openPackage(body = "<w:p><w:r><w:t>已完成的段落</w:t></w:r></w:p>" + oversizedTable())
        val blocks = mutableListOf<String>()

        val report = DocxProjector(pkg).convert(
            MarkdownSink { blocks += it.toString() },
            ConvertOptions(partialOutput = PartialOutput.Allow),
        )

        assertFalse("超预算后不得标记为完整", report.complete)
        assertEquals(StopReason.BudgetExceeded, report.stopReason)
        // 失败前的完整块保留：一个段落
        assertEquals(1, report.blocksWritten)
        assertEquals(1, blocks.size)
        assertEquals("已完成的段落", blocks.single())
    }

    @Test
    fun conversionUsesItsOwnStricterXmlBudget() {
        val pkg = openPackage(body = "<w:p><w:r><w:t>正文</w:t></w:r></w:p>")
        val projector = DocxProjector(pkg)
        val options = ConvertOptions(budget = Budget(maxXmlBytes = 64))
        val blocks = mutableListOf<String>()
        val report = projector.convert(
            MarkdownSink { blocks += it.toString() },
            options.copy(partialOutput = PartialOutput.Allow),
        )

        assertFalse(report.complete)
        assertEquals(StopReason.BudgetExceeded, report.stopReason)
        assertTrue(blocks.isEmpty())
        val error = assertThrows(DocumentException::class.java) { projector.convertToString(options) }
        assertEquals("document_too_complex", error.code)
        assertEquals("正文", projector.project().markdown)
    }

    @Test
    fun rejectModeCarriesPartialOutputInfo() {
        val pkg = openPackage(body = "<w:p><w:r><w:t>已完成的段落</w:t></w:r></w:p>" + oversizedTable())

        val error = runCatching { DocxProjector(pkg).project() }.exceptionOrNull()

        assertTrue("expected DocumentException but was $error", error is DocumentException)
        error as DocumentException
        assertEquals("document_too_complex", error.code)
        assertEquals("已写出块数必须随异常交给调用方", 1, error.partial.blocksWritten)
        assertTrue(error.partial.bytesWritten > 0)
    }

    @Test
    fun sinkFailureIsReportedAsIoFailure() {
        val pkg = openPackage(body = "<w:p><w:r><w:t>正文</w:t></w:r></w:p>")

        val error = runCatching {
            DocxProjector(pkg).convert(MarkdownSink { throw IOException("disk full") })
        }.exceptionOrNull()

        assertTrue("expected DocumentException but was $error", error is DocumentException)
        assertEquals("document_io", (error as DocumentException).code)
        assertTrue("原始 IO 异常必须保留为 cause", error.cause is IOException)
    }

    @Test
    fun allowModeReportsSinkFailure() {
        val pkg = openPackage(body = "<w:p><w:r><w:t>正文</w:t></w:r></w:p>")

        val report = DocxProjector(pkg).convert(
            MarkdownSink { throw IOException("disk full") },
            ConvertOptions(partialOutput = PartialOutput.Allow),
        )

        assertFalse(report.complete)
        assertEquals(StopReason.IoFailure, report.stopReason)
        assertEquals(0, report.blocksWritten)
    }

    // ---- 素材 ----

    /** 单行 129 列：越过 maxColumnsPerTable（128），在 `</w:tc>` 前抛错。 */
    private fun oversizedTable(): String {
        val cell = "<w:tc><w:p><w:r><w:t>c</w:t></w:r></w:p></w:tc>"
        return "<w:tbl><w:tr>" + cell.repeat(129) + "</w:tr></w:tbl>"
    }

    private fun openPackage(body: String): DocxPackage {
        val file = Files.createTempFile("docx2md-streaming", ".docx").toFile()
        ZipOutputStream(file.outputStream()).use { zip ->
            entry(zip, "[Content_Types].xml", CONTENT_TYPES)
            entry(zip, "_rels/.rels", ROOT_RELS)
            entry(
                zip,
                "word/document.xml",
                "<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\"><w:body>" +
                    body + "</w:body></w:document>",
            )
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
