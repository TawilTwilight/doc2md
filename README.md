# docx2md

将 `.docx` 转为 Markdown 的 Kotlin/JVM 库，支持返回字符串或按块流式写出。需要 **JDK 17+**。

- 保留标题、列表、链接、脚注和常见公式，支持提取内嵌图片。
- 简单表格输出为 GFM，含合并单元格、嵌套表格等复杂结构的表格输出为 HTML。
- 转换报告记录是否完成、内容省略和降级警告。

## 构建与引入

运行测试，并将库发布到 `build/repository` 下的本地 Maven 仓库。

```powershell
.\gradlew.bat test publishLibraryPublicationToBuildRepository
```

在 macOS 或 Linux 上使用 `./gradlew`。在调用项目的 `build.gradle.kts` 中加入以下配置，并按实际位置调整仓库路径。

```kotlin
repositories {
    maven { url = uri("../docx2md/build/repository") }
    mavenCentral()
}

dependencies {
    implementation("docx2md:docx2md:0.1.0-SNAPSHOT")
}
```

## 快速上手

```kotlin
import docx2md.docx.DocxPackageReader
import docx2md.docx.DocxProjector
import java.io.File

fun main() {
    val document = DocxPackageReader.open(File("input.docx"))
    val result = DocxProjector(document).convertToString()
    println(result.projection.markdown)
}
```

大文档可以通过 `DocxProjector.convert` 和 `MarkdownSink` 逐块写入文件或其他输出流。需要保存图片时，在 `ConvertOptions` 中传入 `ImageResolver`，由它保存图片并返回供 Markdown 引用的路径。

## 转换选项

通过 `ConvertOptions` 调整转换行为。

- 设置 `style = OutputStyle(tableStyle = TableStyle.Gfm)` 可强制输出 GFM 表格，复杂表格结构会简化。
- 设置 `features = Features(inferHeadings = true)` 可开启标题推断（Beta）。
- 默认转换失败时抛出 `DocumentException`。设置 `partialOutput = PartialOutput.Allow` 可保留已完成的块，并通过报告的 `complete` 和 `stopReason` 了解转换状态。用 `warnings` 和 `dropped` 检查内容降级或省略。

## 许可证

本项目采用 [Apache License 2.0](LICENSE)。
