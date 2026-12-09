package docx2md.docx

/** Resource limits applied when image validation is enabled. Package media limits apply separately. */
data class ImageBudget(
    val maxImageBytes: Long = DocumentImageValidator.MAX_IMAGE_BYTES.toLong(),
    val maxTotalImageBytes: Long = DocumentImageValidator.MAX_TOTAL_IMAGE_BYTES.toLong(),
    val maxSvgBytes: Long = DocumentImageValidator.MAX_SVG_BYTES.toLong(),
    val maxTotalSvgBytes: Long = DocumentImageValidator.MAX_TOTAL_SVG_BYTES.toLong(),
    val maxEdge: Int = DocumentImageValidator.MAX_EDGE,
    val maxPixels: Long = DocumentImageValidator.MAX_PIXELS,
    val maxSvgNodes: Int = 20_000,
    val maxSvgDepth: Int = 64,
    val maxSvgPathBytes: Long = 1024L * 1024,
) {
    init {
        require(maxImageBytes >= 0 && maxTotalImageBytes >= 0 && maxSvgBytes >= 0 &&
            maxTotalSvgBytes >= 0 && maxSvgNodes >= 0 && maxSvgPathBytes >= 0
        ) { "Image byte and node limits must be nonnegative" }
        require(maxEdge > 0 && maxPixels > 0 && maxSvgDepth > 0) { "Image size and depth limits must be positive" }
    }

    companion object {
        val Default = ImageBudget()
    }
}
