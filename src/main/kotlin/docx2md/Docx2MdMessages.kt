package docx2md

/** DOCX 读取与投影使用的错误文案。 */
object Docx2MdMessages {
    const val DOCX_UNREADABLE_FILE: String = "DOCX 文件不可读取"
    const val DOCX_SOURCE_CHANGED: String = "DOCX 文件在打开后已发生变化，请重新打开"
    const val DOCX_OVER_DEVICE_LIMIT: String = "DOCX 结构超过设备可处理范围"
    const val DOCX_ENCRYPTED_OR_UNSUPPORTED: String = "DOCX 加密或压缩格式不受支持"
    const val DOCX_INVALID_STRUCTURE: String = "DOCX 结构无效"
    const val DOCX_PART_MISSING: String = "DOCX 部件缺失"
    const val DOCX_PART_TOO_LARGE: String = "DOCX 部件过大"
    const val DOCX_TOO_MANY_PARTS: String = "DOCX 部件过多"
    const val DOCX_DUPLICATE_PART_PATH: String = "DOCX 部件路径重复"
    const val DOCX_COMPRESSION_UNSUPPORTED: String = "DOCX 压缩方式不受支持"
    const val DOCX_DECLARED_TOTAL_TOO_LARGE: String = "DOCX 解压后过大"
    const val DOCX_XML_PART_TOO_LARGE: String = "DOCX XML 部件过大"
    const val DOCX_MEDIA_PART_TOO_LARGE: String = "DOCX 媒体部件过大"
    const val DOCX_ACTUAL_TOTAL_TOO_LARGE: String = "DOCX 解压后超过安全限制"
    const val DOCX_OPC_PART_MISSING: String = "DOCX OPC 部件缺失"
    const val DOCX_MAIN_DOCUMENT_MISSING: String = "DOCX 主文档缺失"
    const val DOCX_TOO_MANY_STYLES: String = "DOCX 样式过多"
    const val DOCX_TOO_MANY_NUMBERING_DEFINITIONS: String = "DOCX 编号定义过多"
    const val DOCX_TOO_MANY_RELATIONSHIPS: String = "DOCX relationship 过多"
    const val DOCX_TOO_MANY_MEDIA: String = "DOCX 媒体过多"
    const val DOCX_XML_DOCDECL_FORBIDDEN: String = "DOCX XML 不允许文档声明或自定义实体"
    /** 畸形 XML（标签不闭合、截断、编码不符等）。 */
    const val DOCX_XML_MALFORMED: String = "DOCX XML 内容无效"
    const val DOCX_XML_INVALID_ENCODING: String = "DOCX XML 编码无效或与声明不一致"
    /** XML 引用了无法解析的实体。 */
    const val DOCX_XML_UNSUPPORTED_DTD: String = "DOCX XML 使用了不受支持的 DTD 实体"
    const val DOCX_INVALID_PART_PATH: String = "DOCX 路径无效"
    const val DOCX_PATH_ESCAPE: String = "DOCX 路径逃逸"
    const val DOCX_XML_TOO_DEEP: String = "DOCX XML 嵌套过深"
    const val DOCX_STRUCTURE_NODES_TOO_MANY: String = "DOCX 正文结构节点过多"
    const val DOCX_TABLE_OVER_LIMIT: String = "DOCX 表格超过安全限制"
    /** 单段落文本或文本片段数超限（L2）。 */
    const val DOCX_PARAGRAPH_OVER_LIMIT: String = "DOCX 段落超过安全限制"
    /** 文档级段落总数超限（L1）。 */
    const val DOCX_TOO_MANY_PARAGRAPHS: String = "DOCX 段落过多"
    const val DOCX_TOO_MANY_TABLES: String = "DOCX 表格过多"
    const val DOCX_IMAGE_NOT_FOUND: String = "当前文档不存在该内嵌图片"
    /** sink 自身抛错（包装为 document_io / IoFailure）。 */
    const val DOCX_SINK_FAILED: String = "写入输出失败"
    /** 文档部件读取 IO 失败。 */
    const val DOCX_IO_FAILED: String = "读取文档失败"
}
