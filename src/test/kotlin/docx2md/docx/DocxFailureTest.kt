package docx2md.docx

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.util.concurrent.CancellationException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** 部件级 XML 错误、未定义实体和单次转换的取消信号。 */
class DocxFailureTest {

    // ---- XML 异常包装 ----

    @Test
    fun malformedDocumentXmlCarriesPartAndPosition() {
        val pkg = openPackage(documentXml = "<w:document><w:body><w:p></w:body></w:document>")

        val error = runCatching { DocxProjector(pkg).project() }.exceptionOrNull()

        assertTrue("expected DocumentException but was $error", error is DocumentException)
        error as DocumentException
        assertEquals("document_invalid", error.code)
        assertEquals("word/document.xml", error.part)
        assertNotNull("kxml2 提供行列号，必须保留", error.line)
        assertNotNull("cause 必须保留原始异常", error.cause)
    }

    @Test
    fun malformedStylesXmlPointsAtStylesPart() {
        val file = writePackage(extraParts = mapOf("word/styles.xml" to "<w:styles><w:style></w:styles>"))

        val error = runCatching { DocxPackageReader.open(file) }.exceptionOrNull()

        assertTrue("expected DocumentException but was $error", error is DocumentException)
        error as DocumentException
        assertEquals("document_invalid", error.code)
        assertEquals("word/styles.xml", error.part)
        assertNotNull(error.line)
    }

    @Test
    fun undefinedEntityIsReportedAsUnsupportedDtdNotCorruption() {
        // 合法 XML，但使用了未定义的 DTD 实体：kxml2 报 unresolved。归到 document_invalid
        // 会让调用方误判文件损坏，因此单列错误码（docs/06 §5.3）。
        val pkg = openPackage(body = "<w:p><w:r><w:t>&x;</w:t></w:r></w:p>")

        val error = runCatching { DocxProjector(pkg).project() }.exceptionOrNull()

        assertTrue("expected DocumentException but was $error", error is DocumentException)
        error as DocumentException
        assertEquals("document_unsupported_dtd", error.code)
        assertEquals("word/document.xml", error.part)
    }

    @Test
    fun documentTypeDeclarationIsRejectedInTheProlog() {
        val xml = "<?xml version=\"1.0\"?><!-- preface --><!DOCTYPE w:document>" +
            DOCUMENT_PREFIX + DOCUMENT_SUFFIX
        val pkg = openPackage(documentXml = xml)
        val error = assertThrows(DocumentException::class.java) { DocxProjector(pkg).project() }
        assertEquals("document_unsupported_dtd", error.code)
        assertEquals("word/document.xml", error.part)
        assertNotNull(error.line)
    }

    @Test
    fun conflictingEncodingDeclarationIsAnInvalidXmlFailure() {
        val xml = "<?xml version=\"1.0\" encoding=\"UTF-16\"?>" + DOCUMENT_PREFIX + DOCUMENT_SUFFIX
        val pkg = openPackage(documentXml = xml)
        val error = assertThrows(DocumentException::class.java) { DocxProjector(pkg).project() }
        assertEquals("document_invalid", error.code)
        assertEquals("word/document.xml", error.part)
        assertEquals(docx2md.Docx2MdMessages.DOCX_XML_INVALID_ENCODING, error.message)
    }

    // ---- 取消 ----

    @Test
    fun cancellationPropagatesUnwrapped() {
        val pkg = openPackage(body = "<w:p><w:r><w:t>正文</w:t></w:r></w:p>")
        val signal = CancellationCheck { throw CancellationException("stop") }

        val error = runCatching { DocxProjector(pkg).project(signal) }.exceptionOrNull()

        assertTrue("取消必须原样传播，实际为 $error", error is CancellationException)
        assertNull("取消不得包装为 DocumentException", error as? DocumentException)
    }

    @Test
    fun cancellationIsScopedToSingleCall() {
        val pkg = openPackage(body = "<w:p><w:r><w:t>正文</w:t></w:r></w:p>")
        val projector = DocxProjector(pkg)

        runCatching { projector.project(CancellationCheck { throw CancellationException("stop") }) }

        // 同一实例的下一次调用使用新信号：先前取消不得残留
        val projection = projector.project(CancellationCheck.None)

        assertEquals("正文", projection.markdown)
    }

    // ---- 素材 ----

    private fun openPackage(
        documentXml: String? = null,
        body: String = "",
        extraParts: Map<String, String> = emptyMap(),
    ): DocxPackage = DocxPackageReader.open(writePackage(documentXml, body, extraParts))

    private fun writePackage(
        documentXml: String? = null,
        body: String = "",
        extraParts: Map<String, String> = emptyMap(),
    ): java.io.File {
        val file = Files.createTempFile("docx2md-failure", ".docx").toFile()
        ZipOutputStream(file.outputStream()).use { zip ->
            entry(zip, "[Content_Types].xml", CONTENT_TYPES)
            entry(zip, "_rels/.rels", ROOT_RELS)
            entry(zip, "word/document.xml", documentXml ?: DOCUMENT_PREFIX + body + DOCUMENT_SUFFIX)
            extraParts.forEach { (name, value) -> entry(zip, name, value) }
        }
        return file
    }

    private fun entry(zip: ZipOutputStream, name: String, value: String) {
        zip.putNextEntry(ZipEntry(name))
        zip.write(value.toByteArray(Charsets.UTF_8))
        zip.closeEntry()
    }

    private companion object {
        const val DOCUMENT_PREFIX =
            "<w:document xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\"><w:body>"
        const val DOCUMENT_SUFFIX = "</w:body></w:document>"

        val CONTENT_TYPES = """
            <Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
              <Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/>
            </Types>
        """.trimIndent()
        const val ROOT_RELS =
            """<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"/>"""
    }
}
