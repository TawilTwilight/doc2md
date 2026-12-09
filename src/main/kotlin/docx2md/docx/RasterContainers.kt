package docx2md.docx

/** 容器级校验，检查尺寸和块边界。压缩像素继续由相应的解码器处理。 */
internal object RasterContainers {
    fun gif(bytes: ByteArray): ImageFormats.Info? {
        if (bytes.size < 14 || fourCC(bytes, 0) != "GIF8" ||
            String(bytes, 4, 2, Charsets.US_ASCII) !in setOf("7a", "9a")
        ) return null
        val width = little(bytes, 6, 2)
        val height = little(bytes, 8, 2)
        if (width == 0 || height == 0) return null
        var offset = 13 + gifPaletteSize(u8(bytes, 10))
        var frames = 0
        while (offset < bytes.size) {
            when (u8(bytes, offset++)) {
                0x21 -> {
                    if (offset == bytes.size) return null
                    offset = gifSubBlocks(bytes, offset + 1) ?: return null
                }
                0x2c -> {
                    if (bytes.size - offset < 9) return null
                    val left = little(bytes, offset, 2)
                    val top = little(bytes, offset + 2, 2)
                    val w = little(bytes, offset + 4, 2)
                    val h = little(bytes, offset + 6, 2)
                    if (w == 0 || h == 0 || left + w > width || top + h > height) return null
                    offset += 9 + gifPaletteSize(u8(bytes, offset + 8))
                    if (bytes.size - offset < 2 || u8(bytes, offset) !in 2..8 || u8(bytes, offset + 1) == 0) return null
                    offset = gifSubBlocks(bytes, offset + 1) ?: return null
                    frames++
                }
                0x3b -> return if (offset == bytes.size && frames > 0) ImageFormats.Info(ImageFormats.Format.GIF, width, height) else null
                else -> return null
            }
        }
        return null
    }

    private fun gifPaletteSize(flags: Int): Int =
        if (flags and 0x80 == 0) 0 else 3 shl ((flags and 7) + 1)

    private fun gifSubBlocks(bytes: ByteArray, start: Int): Int? {
        var offset = start
        while (offset < bytes.size) {
            val size = u8(bytes, offset++)
            if (size == 0) return offset
            if (size > bytes.size - offset) return null
            offset += size
        }
        return null
    }

    fun webp(bytes: ByteArray): ImageFormats.Info? {
        if (bytes.size < 20 || fourCC(bytes, 0) != "RIFF" || fourCC(bytes, 8) != "WEBP" ||
            little(bytes, 4, 4) != bytes.size - 8
        ) return null
        return try {
            var canvas: Size? = null
            var image: Size? = null
            var animated = false
            var animationHeader = false
            var frames = 0
            for (chunk in chunks(bytes, 12, bytes.size)) {
                when (chunk.type) {
                    "VP8X" -> {
                        if (chunk.start != 20 || chunk.size != 10) return null
                        animated = u8(bytes, chunk.start) and 2 != 0
                        canvas = Size(little(bytes, chunk.start + 4, 3) + 1, little(bytes, chunk.start + 7, 3) + 1)
                    }
                    "ANIM" -> {
                        if (!animated || animationHeader || chunk.size != 6) return null
                        animationHeader = true
                    }
                    "ANMF" -> {
                        if (!animationHeader || !validWebpFrame(bytes, chunk, checkNotNull(canvas))) return null
                        frames++
                    }
                    "VP8 ", "VP8L" -> {
                        if (animated || image != null) return null
                        image = imageSize(bytes, chunk) ?: return null
                    }
                }
            }
            val size = if (animated && frames > 0) {
                canvas
            } else {
                image?.takeIf { canvas == null || it == canvas }
            } ?: return null
            ImageFormats.Info(ImageFormats.Format.WEBP, size.width, size.height)
        } catch (_: InvalidChunk) {
            null
        }
    }

    private fun validWebpFrame(bytes: ByteArray, frame: Chunk, canvas: Size): Boolean {
        if (frame.size < 16) return false
        val left = 2 * little(bytes, frame.start, 3)
        val top = 2 * little(bytes, frame.start + 3, 3)
        val declared = Size(little(bytes, frame.start + 6, 3) + 1, little(bytes, frame.start + 9, 3) + 1)
        if (left + declared.width > canvas.width || top + declared.height > canvas.height) return false
        var image: Size? = null
        for (chunk in chunks(bytes, frame.start + 16, frame.end)) {
            if (chunk.type == "VP8 " || chunk.type == "VP8L") {
                if (image != null) return false
                image = imageSize(bytes, chunk) ?: return false
            }
        }
        return image == declared
    }

    private fun imageSize(bytes: ByteArray, chunk: Chunk): Size? {
        val start = chunk.start
        return when (chunk.type) {
            "VP8 " -> if (chunk.size > 10 && u8(bytes, start) and 1 == 0 && little(bytes, start + 3, 3) == 0x2a019d) {
                Size(little(bytes, start + 6, 2) and 0x3fff, little(bytes, start + 8, 2) and 0x3fff)
            } else null
            "VP8L" -> if (chunk.size > 5 && u8(bytes, start) == 0x2f) {
                val bits = little(bytes, start + 1, 4)
                if (bits ushr 29 == 0) Size((bits and 0x3fff) + 1, ((bits ushr 14) and 0x3fff) + 1) else null
            } else null
            else -> null
        }?.takeIf { it.width > 0 && it.height > 0 }
    }

    private class InvalidChunk : Exception(null, null, false, false)
    private data class Size(val width: Int, val height: Int)
    private data class Chunk(val type: String, val start: Int, val size: Int) {
        val end: Int get() = start + size
    }

    private fun chunks(bytes: ByteArray, start: Int, end: Int): Sequence<Chunk> = sequence {
        var offset = start
        while (offset < end) {
            if (end - offset < 8) throw InvalidChunk()
            val size = little(bytes, offset + 4, 4)
            val data = offset + 8
            if (size < 0 || size > end - data || size % 2 > end - data - size) throw InvalidChunk()
            yield(Chunk(fourCC(bytes, offset), data, size))
            offset = data + size + size % 2
        }
    }

    private fun fourCC(bytes: ByteArray, offset: Int): String = String(bytes, offset, 4, Charsets.US_ASCII)
    private fun u8(bytes: ByteArray, offset: Int): Int = bytes[offset].toInt() and 0xff

    private fun little(bytes: ByteArray, offset: Int, width: Int): Int {
        var result = 0
        repeat(width) { i -> result = result or (u8(bytes, offset + i) shl (8 * i)) }
        return result
    }
}
