package docx2md.docx

/** 读取 ISO BMFF 中的品牌和主图属性。像素数据保持原样。 */
internal object HeifImage {
    data class Metadata(val info: ImageFormats.Info, val hasPrimaryImageData: Boolean)

    fun inspect(bytes: ByteArray, validateData: Boolean = false): Metadata? = try {
        Reader(bytes).inspect(validateData)
    } catch (_: InvalidBox) {
        null
    }

    private class InvalidBox : Exception(null, null, false, false)

    private data class Box(val type: String, val payload: Int, val end: Int) {
        val size: Int get() = end - payload
    }

    private data class Extent(val offset: Long, val length: Long)
    private data class ItemLocation(val method: Int, val extents: List<Extent>)

    private class Reader(private val bytes: ByteArray) {
        fun inspect(validateData: Boolean): Metadata? {
            val boxes = boxes(0, bytes.size).iterator()
            var format: ImageFormats.Format? = null
            var dimensions: Pair<Int, Int>? = null
            var hasMeta = false
            var hasMovie = false
            var imageLocation: ItemLocation? = null
            var itemData: Box? = null
            while (boxes.hasNext()) {
                val box = boxes.next()
                if (format == null) {
                    if (box.type in PADDING) continue
                    if (box.type != "ftyp") return null
                    format = readFormat(box) ?: return null
                    continue
                }
                when (box.type) {
                    "meta" -> if (!hasMeta) {
                        if (box.size < 4) throw InvalidBox()
                        var primary: Long? = null
                        var properties: Box? = null
                        var locations: Box? = null
                        for (child in boxes(box.payload + 4, box.end)) {
                            when (child.type) {
                                "pitm" -> primary = readPrimaryItem(child)
                                "iprp" -> properties = child
                                "iloc" -> locations = child
                                "idat" -> itemData = child
                            }
                        }
                        dimensions = if (primary != null && properties != null) readDimensions(properties, primary) else null
                        if (validateData && primary != null && locations != null) imageLocation = readLocation(locations, primary)
                        hasMeta = true
                    }
                    "moov" -> if (format == ImageFormats.Format.HEIC_SEQUENCE || format == ImageFormats.Format.HEIF_SEQUENCE) {
                        hasMovie = true
                    }
                }
            }
            if (format == null || !(hasMeta || hasMovie)) return null
            val hasPrimaryImageData = imageLocation?.hasDataIn(itemData) == true
            return Metadata(ImageFormats.Info(format, dimensions?.first, dimensions?.second), hasPrimaryImageData)
        }

        private fun readLocation(box: Box, primary: Long): ItemLocation? {
            var position = box.payload
            fun take(width: Int): Long {
                if (width !in 0..8 || width > box.end - position) throw InvalidBox()
                return unsigned(position, width).also {
                    if (it < 0) throw InvalidBox()
                    position += width
                }
            }

            val version = take(1).toInt()
            if (version !in 0..2) return null
            take(3)
            val sizes = take(2).toInt()
            val offsetSize = sizes ushr 12
            val lengthSize = (sizes ushr 8) and 15
            val baseSize = (sizes ushr 4) and 15
            val indexSize = if (version == 0) 0 else sizes and 15
            val idWidth = if (version < 2) 2 else 4
            val count = take(idWidth)
            val minItemBytes = idWidth + 4 + baseSize + if (version == 0) 0 else 2
            if (count > (box.end - position) / minItemBytes) throw InvalidBox()
            var location: ItemLocation? = null
            repeat(count.toInt()) {
                val id = take(idWidth)
                val method = if (version == 0) 0 else take(2).toInt() and 15
                val local = take(2) == 0L
                val base = take(baseSize)
                val extentCount = take(2).toInt()
                val extentSize = indexSize + offsetSize + lengthSize
                if (extentCount > 0 && (extentSize == 0 && extentCount > 1 ||
                        extentSize > 0 && extentCount > (box.end - position) / extentSize)
                ) throw InvalidBox()
                val extents = if (id == primary && local && method in 0..1) ArrayList<Extent>() else null
                repeat(extentCount) {
                    take(indexSize)
                    val offset = take(offsetSize)
                    val length = take(lengthSize)
                    if (extents != null) {
                        if (offset > Long.MAX_VALUE - base) throw InvalidBox()
                        extents.add(Extent(base + offset, length))
                    }
                }
                if (extents != null) {
                    if (location != null) throw InvalidBox()
                    location = ItemLocation(method, extents)
                }
            }
            if (position != box.end) throw InvalidBox()
            return location
        }

        private fun ItemLocation.hasDataIn(itemData: Box?): Boolean {
            if (extents.isEmpty()) return false
            fun Extent.fits(start: Int, end: Int): Boolean = offset >= start && offset < end && length <= end - offset
            return when (method) {
                0 -> {
                    val mediaData = boxes(0, bytes.size).filter { it.type == "mdat" }.iterator()
                    var current = if (mediaData.hasNext()) mediaData.next() else return false
                    for (extent in extents.sortedBy { it.offset }) {
                        while (current.end <= extent.offset && mediaData.hasNext()) current = mediaData.next()
                        if (!extent.fits(current.payload, current.end)) return false
                    }
                    true
                }
                1 -> itemData != null && extents.all { it.fits(0, itemData.size) }
                else -> false
            }
        }

        private fun readFormat(box: Box): ImageFormats.Format? {
            if (box.size < 8 || box.size % 4 != 0) throw InvalidBox()
            val major = fourCC(box.payload)
            val compatible = (box.payload + 8 until box.end step 4).asSequence().map(::fourCC)
            val brands = sequenceOf(major) + compatible
            var generic: ImageFormats.Format? = null
            var native: ImageFormats.Format? = null
            var avif = false
            for (brand in brands) {
                when (brand) {
                    "heic", "heix", "heim", "heis" -> if (native == null) native = ImageFormats.Format.HEIC
                    "hevc", "hevx", "hevm", "hevs" -> if (native == null) native = ImageFormats.Format.HEIC_SEQUENCE
                    "mif1" -> if (generic == null) generic = ImageFormats.Format.HEIF
                    "msf1" -> if (generic == null) generic = ImageFormats.Format.HEIF_SEQUENCE
                    "avif", "avis" -> avif = true
                }
            }
            if (major == "avif" || major == "avis") return null
            return native ?: generic.takeUnless { avif }
        }

        private fun readPrimaryItem(box: Box): Long? {
            if (box.size < 6) throw InvalidBox()
            return when (u8(box.payload)) {
                0 -> unsigned(box.payload + 4, 2)
                1 -> if (box.size >= 8) unsigned(box.payload + 4, 4) else throw InvalidBox()
                else -> null
            }
        }

        private fun readDimensions(container: Box, primary: Long): Pair<Int, Int>? {
            val children = boxes(container.payload, container.end)
            val properties = children.firstOrNull { it.type == "ipco" } ?: return null
            val indices = children.filter { it.type == "ipma" }.flatMap { associated(it, primary).asSequence() }.toSet()
            var size: Pair<Int, Int>? = null
            var rotated = false
            boxes(properties.payload, properties.end).forEachIndexed { index, box ->
                if (index + 1 !in indices) return@forEachIndexed
                when (box.type) {
                    "ispe" -> {
                        if (box.size != 12 || u8(box.payload) != 0 || size != null) throw InvalidBox()
                        val width = unsigned(box.payload + 4, 4)
                        val height = unsigned(box.payload + 8, 4)
                        if (width !in 1..Int.MAX_VALUE.toLong() || height !in 1..Int.MAX_VALUE.toLong()) throw InvalidBox()
                        size = width.toInt() to height.toInt()
                    }
                    "irot" -> {
                        if (box.size != 1) throw InvalidBox()
                        if (u8(box.payload) and 1 != 0) rotated = !rotated
                    }
                }
            }
            return size?.let { if (rotated) it.second to it.first else it }
        }

        private fun associated(box: Box, primary: Long): Set<Int> {
            if (box.size < 8) throw InvalidBox()
            val idWidth = when (u8(box.payload)) {
                0 -> 2
                1 -> 4
                else -> return emptySet()
            }
            val indexWidth = if (u8(box.payload + 3) and 1 != 0) 2 else 1
            val mask = if (indexWidth == 2) 0x7fff else 0x7f
            val count = unsigned(box.payload + 4, 4)
            var cursor = box.payload + 8
            if (count > (box.end - cursor) / (idWidth + 1)) throw InvalidBox()
            val indices = HashSet<Int>()
            repeat(count.toInt()) {
                if (box.end - cursor < idWidth + 1) throw InvalidBox()
                val item = unsigned(cursor, idWidth)
                cursor += idWidth
                val length = u8(cursor++)
                if (box.end - cursor < length * indexWidth) throw InvalidBox()
                if (item == primary) {
                    repeat(length) { index ->
                        val property = unsigned(cursor + index * indexWidth, indexWidth).toInt() and mask
                        if (property != 0) indices.add(property)
                    }
                }
                cursor += length * indexWidth
            }
            if (cursor != box.end) throw InvalidBox()
            return indices
        }

        private fun boxes(start: Int, end: Int): Sequence<Box> = sequence {
            var offset = start
            while (offset < end) {
                val remaining = end - offset
                if (remaining < 8) throw InvalidBox()
                val declared = unsigned(offset, 4)
                val header = if (declared == 1L) 16 else 8
                if (remaining < header) throw InvalidBox()
                val size = when (declared) {
                    0L -> remaining.toLong()
                    1L -> {
                        if (unsigned(offset + 8, 4) != 0L) throw InvalidBox()
                        unsigned(offset + 12, 4)
                    }
                    else -> declared
                }
                if (size < header || size > remaining) throw InvalidBox()
                val next = offset + size.toInt()
                yield(Box(fourCC(offset + 4), offset + header, next))
                offset = next
            }
        }

        private fun fourCC(offset: Int): String = String(bytes, offset, 4, Charsets.US_ASCII)
        private fun u8(offset: Int): Int = bytes[offset].toInt() and 0xff

        private fun unsigned(offset: Int, width: Int): Long {
            var value = 0L
            repeat(width) { value = (value shl 8) or u8(offset + it).toLong() }
            return value
        }
    }

    private val PADDING = setOf("free", "skip", "wide")
}
