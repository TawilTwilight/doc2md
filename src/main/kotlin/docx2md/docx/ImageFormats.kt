package docx2md.docx

/**
 * 图片格式嗅探与像素尺寸（docx 嵌入与显示尺寸用）。
 * WEBP 仅识别格式；尺寸缺失时调用方使用默认比例。
 */
object ImageFormats {

    enum class Format { PNG, JPEG, GIF, WEBP, HEIC, HEIF, HEIC_SEQUENCE, HEIF_SEQUENCE }

    data class Info(val format: Format, val width: Int?, val height: Int?)

    fun sniff(bytes: ByteArray): Info? = sniff(bytes, allowHeif = true)

    internal fun sniff(bytes: ByteArray, allowHeif: Boolean): Info? = when {
        bytes.size > 24 && bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() &&
            bytes[2] == 0x4E.toByte() && bytes[3] == 0x47.toByte() ->
            Info(Format.PNG, pngWidth(bytes), pngHeight(bytes))
        bytes.size > 4 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() ->
            jpegSize(bytes)?.let { (w, h) -> Info(Format.JPEG, w, h) } ?: Info(Format.JPEG, null, null)
        bytes.size > 10 && bytes[0] == 'G'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() ->
            Info(Format.GIF, leShort(bytes, 6), leShort(bytes, 8))
        bytes.size > 12 && bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() && bytes[8] == 'W'.code.toByte() &&
            bytes[9] == 'E'.code.toByte() && bytes[10] == 'B'.code.toByte() && bytes[11] == 'P'.code.toByte() ->
            Info(Format.WEBP, null, null)
        allowHeif -> HeifImage.inspect(bytes)?.info
        else -> null
    }

    private fun u32be(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xFF) shl 24) or ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 8) or (bytes[offset + 3].toInt() and 0xFF)

    private fun u16be(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xFF) shl 8) or (bytes[offset + 1].toInt() and 0xFF)

    private fun leShort(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)

    private fun pngWidth(bytes: ByteArray): Int? = runCatching { u32be(bytes, 16) }.getOrNull()
    private fun pngHeight(bytes: ByteArray): Int? = runCatching { u32be(bytes, 20) }.getOrNull()

    /** 扫描 SOF0–SOF15（跳过 DHT C4 / JPG C8 / DAC CC）段取高宽。 */
    private fun jpegSize(bytes: ByteArray): Pair<Int, Int>? {
        var i = 2
        while (i + 9 < bytes.size) {
            if (bytes[i] != 0xFF.toByte()) {
                i++
                continue
            }
            val marker = bytes[i + 1].toInt() and 0xFF
            if (marker == 0xD8 || marker in 0x01..0x7F || marker == 0xFF) {
                i++
                continue
            }
            if (marker in 0xD0..0xD9) {
                i += 2
                continue
            }
            if (i + 4 > bytes.size) return null
            val length = u16be(bytes, i + 2)
            if (marker in 0xC0..0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC) {
                if (i + 9 <= bytes.size) {
                    val height = u16be(bytes, i + 5)
                    val width = u16be(bytes, i + 7)
                    return width to height
                }
                return null
            }
            i += 2 + length
        }
        return null
    }
}
