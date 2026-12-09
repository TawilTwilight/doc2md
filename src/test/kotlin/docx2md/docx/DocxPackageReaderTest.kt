package docx2md.docx

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** OPC 包校验、关系目标解析、部件路径和读取预算。 */
class DocxPackageReaderTest {

    @Test
    fun resolvesParentSegmentsInsideThePackage() {
        val root = Files.createTempDirectory("docx2md-docx-rels").toFile()
        try {
            val source = File(root, "sample.docx")
            writePackage(
                source,
                mapOf(
                    "word/document.xml" to documentXml(),
                    "word/_rels/document.xml.rels" to relationships(
                        relationship("rId1", "customXml", "../customXml/item1.xml"),
                        relationship("rId2", "header", "header1.xml"),
                        relationship("rId3", "chart", "charts/chart1.xml"),
                    ),
                    "customXml/item1.xml" to "<root/>",
                    "word/header1.xml" to "<w:hdr xmlns:w=\"http://schemas.openxmlformats.org/wordprocessingml/2006/main\"/>",
                    "word/_rels/header1.xml.rels" to relationships(relationship("rId1", "image", "media/image1.png")),
                    "word/charts/chart1.xml" to "<c:chartSpace xmlns:c=\"http://schemas.openxmlformats.org/drawingml/2006/chart\"/>",
                    "word/charts/_rels/chart1.xml.rels" to relationships(relationship("rId1", "image", "../media/image1.png")),
                    "word/media/image1.png" to "PNG",
                ),
            )

            val pkg = DocxPackageReader.open(source)

            assertEquals("word/document.xml", pkg.documentPart)
            assertEquals(
                "word/media/image1.png",
                pkg.partRelationships["word/header1.xml"]?.media?.get("rId1")?.target,
            )
            // ../media/image1.png from word/charts/ resolves up one level but stays inside word/.
            assertEquals(
                "word/media/image1.png",
                pkg.partRelationships["word/charts/chart1.xml"]?.media?.get("rId1")?.target,
            )
            // ../customXml/item1.xml resolves inside the package but stays outside the word/ projection.
            assertFalse(
                "customXml parts stay outside the word/ projection",
                pkg.partRelationships.containsKey("customXml/item1.xml"),
            )
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun normalizesRelationshipTargets() {
        val root = Files.createTempDirectory("docx2md-docx-targets").toFile()
        try {
            val source = File(root, "sample.docx")
            writePackage(
                source,
                mapOf(
                    "word/document.xml" to documentXml(),
                    "word/_rels/document.xml.rels" to relationships(
                        relationship("rId1", "image", "/word/media/image1.png"),
                        relationship("rId2", "image", "./media/image2.png"),
                        relationship("rId3", "customXml", "../../outside.xml"),
                        relationship("rId4", "hyperlink", "https://example.com/image.png", targetMode = "External"),
                        relationship("rId5", "image", "file:///etc/passwd"),
                        relationship("rId6", "image", "media//image3.png"),
                    ),
                    "word/media/image1.png" to "PNG",
                    "word/media/image2.png" to "PNG",
                ),
            )

            val pkg = DocxPackageReader.open(source)

            assertEquals("word/media/image1.png", pkg.media["rId1"]?.target)
            assertEquals("word/media/image2.png", pkg.media["rId2"]?.target)
            // Escaping, external, scheme-bearing and malformed targets are ignored per relationship
            // instead of failing the whole document.
            assertEquals(setOf("rId1", "rId2"), pkg.media.keys)
            // 外部 http/https 超链接单独保留在 hyperlinks（w:hyperlink 投影用），不入 media
            assertEquals("https://example.com/image.png", pkg.partRelationships["word/document.xml"]?.hyperlinks?.get("rId4"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun stillRejectsZipEntryNamesContainingParentSegments() {
        val root = Files.createTempDirectory("docx2md-docx-entries").toFile()
        try {
            val source = File(root, "sample.docx")
            writePackage(
                source,
                mapOf(
                    "word/document.xml" to documentXml(),
                    "word/../evil.xml" to "<root/>",
                ),
            )

            val error = runCatching { DocxPackageReader.open(source) }.exceptionOrNull()

            assertTrue("expected DocumentException but was $error", error is DocumentException)
            assertEquals("document_invalid", (error as DocumentException).code)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun decodesPercentEncodedPartNamesAndRejectsEncodedTraversal() {
        val root = Files.createTempDirectory("docx2md-docx-encoded").toFile()
        try {
            val source = File(root, "sample.docx")
            writePackage(
                source,
                mapOf(
                    "word/document.xml" to documentXml(),
                    "word/_rels/document.xml.rels" to relationships(
                        relationship("rId1", "image", "media/%E5%9B%BE%E7%89%87.png"),
                        relationship("rId2", "image", "media/100%25.png"),
                        relationship("rId3", "image", "media/100%.png"),
                        relationship("rId4", "image", "media/%2e%2e/evil.png"),
                        relationship("rId5", "image", "media%2Fimage1.png"),
                    ),
                    "word/media/图片.png" to "PNG",
                    "word/media/100%.png" to "PNG",
                ),
            )

            val pkg = DocxPackageReader.open(source)

            // %E5%9B%BE%E7%89%87 decodes to 图片 as UTF-8 bytes, not as individual chars.
            assertEquals("word/media/图片.png", pkg.media["rId1"]?.target)
            // %25 decodes to a literal percent; a producer that never encoded it still matches.
            assertEquals("word/media/100%.png", pkg.media["rId2"]?.target)
            assertEquals("word/media/100%.png", pkg.media["rId3"]?.target)
            // %2e%2e and %2F would introduce traversal or a separator once decoded.
            assertEquals(setOf("rId1", "rId2", "rId3"), pkg.media.keys)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun entrySessionReusesOneHandleAndKeepsPerEntryBudgets() {
        val root = Files.createTempDirectory("docx2md-docx-session").toFile()
        try {
            val source = File(root, "sample.docx")
            writePackage(
                source,
                mapOf(
                    "word/document.xml" to documentXml(),
                    "word/media/image1.png" to "PNG",
                ),
            )

            val pkg = DocxPackageReader.open(source)
            DocxPackageReader.openSession(pkg).use { session ->
                // XML 部件按 MAX_XML_BYTES 预算读；多次读取共享同一会话
                session.withEntry("word/document.xml") { input ->
                    assertEquals(documentXml(), input.readBytes().toString(Charsets.UTF_8))
                }
                assertTrue("PNG".toByteArray() contentEquals session.entryBytes("word/media/image1.png", 1024))
                // 预算闸门逐条目生效（document_too_complex，与会话外逐次打开同语义）
                val tooLarge = runCatching { session.entryBytes("word/media/image1.png", 1) }.exceptionOrNull()
                assertTrue("expected DocumentException but was $tooLarge", tooLarge is DocumentException)
                assertEquals("document_too_complex", (tooLarge as DocumentException).code)
                // 缺失部件返回对应的错误码。
                val missing = runCatching { session.entryBytes("word/media/missing.png", 1024) }.exceptionOrNull()
                assertTrue("expected DocumentException but was $missing", missing is DocumentException)
                assertEquals("document_invalid", (missing as DocumentException).code)
            }
        } finally {
            root.deleteRecursively()
        }
    }

    private fun writePackage(file: File, entries: Map<String, String>) {
        ZipOutputStream(file.outputStream()).use { zip ->
            entry(
                zip,
                "[Content_Types].xml",
                """
                    <Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">
                      <Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/>
                    </Types>
                """.trimIndent(),
            )
            entry(zip, "_rels/.rels", """<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"/>""")
            entries.forEach { (name, value) -> entry(zip, name, value) }
        }
    }

    private fun documentXml(): String = """
        <w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
          <w:body><w:p><w:r><w:t>正文</w:t></w:r></w:p></w:body>
        </w:document>
    """.trimIndent()

    private fun relationships(vararg values: String): String =
        """<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">${values.joinToString("")}</Relationships>"""

    private fun relationship(id: String, kind: String, target: String, targetMode: String? = null): String {
        val mode = if (targetMode == null) "" else " TargetMode=\"$targetMode\""
        return """<Relationship Id="$id" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/$kind" Target="$target"$mode/>"""
    }

    private fun entry(zip: ZipOutputStream, name: String, value: String) {
        zip.putNextEntry(ZipEntry(name))
        zip.write(value.toByteArray(Charsets.UTF_8))
        zip.closeEntry()
    }
}
