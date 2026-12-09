package docx2md.tools

import docx2md.docx.ConvertOptions
import docx2md.docx.Features
import docx2md.docx.Keep
import docx2md.docx.Retention

import docx2md.docx.DocxConversion
import docx2md.docx.DocxPackageReader
import docx2md.docx.DocxProjector
import docx2md.docx.DocumentException
import java.io.File
import java.security.MessageDigest
import kotlin.system.exitProcess

/**
 * 输出快照生成器：对样本清单逐份投影，把 Markdown 与结构化元数据写入快照目录。
 *
 * 参数：
 *   --sources <tsv>    collect_samples.py 产出的清单（path,size,sha256）
 *   --out <dir>        快照输出目录
 *   --allow-errors true  完成诊断快照后即使有转换失败也返回成功
 *
 * 输出：
 *   <out>/<序号>_<文件名>.md    投影结果（仅成功样本）
 *   <out>/manifest.tsv          每样本的状态、哈希、字节数、图片引用、报告摘要
 *
 * 清单按错误码记录失败样本，并记录成功样本的图片引用。
 *
 * 快照比较脚本用清单中的 `path` 列匹配样本。
 */
fun main(args: Array<String>) {
    val options = parse(args)
    val sources = File(options.getValue("sources"))
    val out = File(options.getValue("out"))
    val profile = options["profile"] ?: "default"
    val allowErrors = options["allow-errors"]?.toBooleanStrict() ?: false
    val base = when (profile) {
        "default" -> ConvertOptions()
        "legacy" -> ConvertOptions.legacy()
        "enhanced" -> ConvertOptions(
            features = Features(
                inferHeadings = true, monospaceAsCode = true, blockquoteBorders = true,
                heifImages = true, validateImages = true, thematicBreaks = true,
            ),
            retention = Retention(comments = Keep.Keep, insertions = Keep.Mark, deletions = Keep.Mark, fieldInstructions = true, hiddenText = Keep.Keep),
        )
        else -> error("未知快照配置档：$profile")
    }
    val inferHeadings = options["infer-headings"]?.toBooleanStrict() ?: base.features.inferHeadings
    val conversionOptions = base.copy(features = base.features.copy(inferHeadings = inferHeadings))
    val rows = sources.readLines(Charsets.UTF_8)
        .drop(1)
        .filter { it.isNotBlank() }
        .map { line ->
            val fields = line.split('\t')
            require(fields.size == 3) { "DOCX 语料清单列数不正确" }
            val (path, size, sha256) = fields
            val file = File(path)
            val actual = fingerprint(file)
            require(actual.first.toString() == size && actual.second.equals(sha256, ignoreCase = true)) {
                "DOCX 输入与清单指纹不符：$path"
            }
            Source(file, actual.first, actual.second)
        }
    out.mkdirs()

    val manifest = StringBuilder(
        "seq\tstatus\tmarkdown_bytes\tmarkdown_sha256\timages\terror_code\terror_message\t" +
            "source_bytes\tsource_sha256\tpath\tdropped\twarnings\tstats" +
            (if (inferHeadings) "\tinferred_headings\n" else "\n"),
    )
    var succeeded = 0
    var failed = 0

    rows.forEachIndexed { index, (file, size, sourceSha) ->
        val seq = (index + 1).toString().padStart(3, '0')
        val path = file.path
        val result = runCatching<DocxConversion> {
            val pkg = DocxPackageReader.open(file)
            require(pkg.sourceSha256 == sourceSha) { "DOCX 输入在生成快照期间发生变化：$path" }
            DocxProjector(pkg).convertToString(conversionOptions)
        }

        result.fold(
            onSuccess = { conversion ->
                val projection = conversion.projection
                val report = conversion.report
                val markdown = projection.markdown
                val bytes = markdown.toByteArray(Charsets.UTF_8)
                val name = "${seq}_${safeName(file.nameWithoutExtension)}.docx.md"
                File(out, name).writeBytes(bytes)
                val images = projection.images.joinToString(",") { image ->
                    "${image.id}:${image.mimeType}:${image.size}:${image.sourceName}"
                }
                manifest.append(
                    listOf(
                        seq, "ok", bytes.size, sha256(bytes), images.ifEmpty { "-" },
                        "-", "-", size, sourceSha, path,
                        report.dropped.joinToString(",") { "${it.kind}:${it.count}@${it.firstAtBlock}" }
                            .ifEmpty { "-" },
                        report.warnings.joinToString(",") { "${it.code}:${it.count}" }.ifEmpty { "-" },
                        report.stats.let { "p=${it.paragraphs},t=${it.tables},i=${it.images},n=${it.structureNodes}" },
                    ).joinToString("\t"),
                )
                if (inferHeadings) {
                    val headings = report.inferredHeadings.joinToString(",") { "${it.block}:${it.level}:${it.confidence}" }
                    manifest.append('\t').append(headings.ifEmpty { "-" })
                }
                manifest.append('\n')
                succeeded++
            },
            onFailure = { error ->
                val code = (error as? DocumentException)?.code ?: error::class.simpleName ?: "unknown"
                val message = (error.message ?: "").replace('\t', ' ').replace('\n', ' ')
                manifest.append(
                    listOf(
                        seq, "error", 0, "-", "-", code, message, size, sourceSha, path, "-", "-", "-",
                    ).joinToString("\t"),
                )
                if (inferHeadings) manifest.append("\t-")
                manifest.append('\n')
                failed++
            },
        )
    }

    File(out, "manifest.tsv").writeText(manifest.toString(), Charsets.UTF_8)
    println("快照完成：成功 $succeeded，失败 $failed，输出目录 $out")
    if (failed > 0 && !allowErrors) exitProcess(1)
}

private fun parse(args: Array<String>): Map<String, String> {
    val options = LinkedHashMap<String, String>()
    var index = 0
    while (index < args.size) {
        val key = args[index]
        require(key.startsWith("--")) { "未知参数：$key" }
        val value = args.getOrNull(index + 1) ?: error("参数 $key 缺少值")
        options[key.removePrefix("--")] = value
        index += 2
    }
    require("sources" in options) { "缺少 --sources" }
    require("out" in options) { "缺少 --out" }
    return options
}

private fun safeName(name: String): String =
    name.replace(Regex("[^\\p{L}\\p{N}._-]"), "_").take(75).trimEnd { it.isHighSurrogate() }

private data class Source(val file: File, val size: Long, val sha256: String)

private fun fingerprint(file: File): Pair<Long, String> {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(64 * 1024)
    var length = 0L
    file.inputStream().use { input ->
        while (true) {
            val read = input.read(buffer)
            if (read == -1) break
            digest.update(buffer, 0, read)
            length += read
        }
    }
    return length to digest.digest().joinToString("") { "%02x".format(it) }
}

private fun sha256(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
