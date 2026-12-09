package docx2md.xml

import java.io.BufferedReader
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.PushbackInputStream
import java.io.Reader
import java.io.StringReader
import java.nio.charset.CodingErrorAction

private val encodingAttribute = Regex("""\bencoding\s*=\s*(['"])(.*?)\1""")

/** XML 包部件专用。保持流式读取，非法字符及与字节序冲突的 XML 声明均拒绝。 */
internal fun strictXmlReader(input: InputStream): Reader {
    val stream = PushbackInputStream(input, 4)
    val prefix = ByteArray(4)
    var size = 0
    while (size < prefix.size) {
        val next = stream.read()
        if (next < 0) break
        prefix[size++] = next.toByte()
    }
    fun startsWith(vararg values: Int): Boolean =
        size >= values.size && values.indices.all { prefix[it].toInt() and 0xFF == values[it] }

    var bom = 0
    val charset = when {
        startsWith(0xFF, 0xFE, 0, 0) || startsWith(0, 0, 0xFE, 0xFF) -> invalidXmlEncoding()
        startsWith(0xEF, 0xBB, 0xBF) -> Charsets.UTF_8.also { bom = 3 }
        startsWith(0xFF, 0xFE) -> Charsets.UTF_16LE.also { bom = 2 }
        startsWith(0xFE, 0xFF) -> Charsets.UTF_16BE.also { bom = 2 }
        startsWith(0x3C, 0, 0x3F, 0) -> Charsets.UTF_16LE
        startsWith(0, 0x3C, 0, 0x3F) -> Charsets.UTF_16BE
        else -> Charsets.UTF_8
    }
    stream.unread(prefix, bom, size - bom)
    val decoder = charset.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
    val reader = BufferedReader(InputStreamReader(stream, decoder))
    reader.mark(6)
    val start = buildString {
        repeat(6) {
            val char = reader.read()
            if (char < 0) return@buildString
            append(char.toChar())
        }
    }
    reader.reset()
    val requiresExplicitEndian = charset != Charsets.UTF_8 && bom == 0
    if (start.length != 6 || !start.startsWith("<?xml") || start.last() !in " \t\r\n") {
        if (requiresExplicitEndian) invalidXmlEncoding()
        return reader
    }

    val declaration = buildString {
        var previous = -1
        while (true) {
            val char = reader.read()
            if (char < 0) invalidXmlEncoding()
            append(char.toChar())
            if (previous == '?'.code && char == '>'.code) break
            previous = char
        }
    }
    val declared = encodingAttribute.find(declaration)?.groupValues?.get(2)
    val valid = when {
        declared == null -> !requiresExplicitEndian
        charset.name().equals(declared, ignoreCase = true) -> true
        charset != Charsets.UTF_8 && bom == 2 -> declared.equals("UTF-16", ignoreCase = true)
        else -> false
    }
    if (!valid) invalidXmlEncoding()

    val head = StringReader(declaration)
    return object : Reader() {
        override fun read(buffer: CharArray, offset: Int, length: Int): Int {
            val read = head.read(buffer, offset, length)
            return if (read >= 0) read else reader.read(buffer, offset, length)
        }
        override fun close() = reader.close()
    }
}

internal class InvalidXmlEncoding : IOException("invalid_xml_encoding")

private fun invalidXmlEncoding(): Nothing = throw InvalidXmlEncoding()
