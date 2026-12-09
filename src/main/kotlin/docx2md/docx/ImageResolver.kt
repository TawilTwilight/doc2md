package docx2md.docx

/**
 * 把图片保存到调用方管理的存储，并返回 Markdown 的目标地址。相同 ID 在重试时应返回同一地址。
 * 回调成功返回后，该 ID 会进入投影报告，供调用方在后续转换失败时清理。
 * 回调负责处理返回地址前的写入失败。
 */
fun interface ImageResolver {
    fun resolve(image: DocxImagePayload): String
}
