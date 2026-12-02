package com.alicejump.okscripttoolkit.core

import com.alicejump.okscripttoolkit.OkScriptToolkitBundle
import com.alicejump.okscripttoolkit.settings.OkScriptToolkitSettings
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.SerializationFeature
import com.fasterxml.jackson.databind.node.ObjectNode
import com.intellij.openapi.components.Service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import java.io.File
import java.util.Locale
import java.nio.charset.CharacterCodingException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.Paths

private val JSON = ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT)

// ── Service ──────────────────────────────────────────────────────

@Service(Service.Level.PROJECT)
class TemplateAssetDataService(private val project: Project) : CocoAnnotationData() {
    companion object {
        private val LOG = Logger.getInstance(TemplateAssetDataService::class.java)

        fun serializeCoco(coco: CocoData): ObjectNode = CocoAnnotationData.serializeCoco(coco)
        fun parseCoco(root: JsonNode): CocoData = CocoAnnotationData.parseCoco(root)
        fun cocoPath(projectDir: String, templatesDir: String): Path = CocoAnnotationData.cocoPath(projectDir, templatesDir)
        fun templateDir(projectDir: String, templatesDir: String): Path = CocoAnnotationData.templateDir(projectDir, templatesDir)
    }

    private var projectDir: String = ""
    internal var templateRenderer: TemplateRenderer? = null
    internal var templateRendererFactory: (String) -> TemplateRenderer = { directory ->
        TemplateRenderer { request -> FrameworkTemplateExport.render(project, directory, request) }
    }

    @Synchronized
    override fun load(projectDir: String, templatesDir: String): CocoData {
        this.projectDir = projectDir
        return super.load(projectDir, templatesDir)
    }

    /**
     * Split 导出交由 [SplitTemplateExport]；API 默认保留旧打包格式以兼容现有调用。
     * Packed 由当前项目的 ok-script 原生生成器写入私有暂存目录。
     * 保留框架元数据、来源 ID 与既有页面分配，再统一提交图片、COCO 和可选枚举。
     * 在后台线程调用；onProgress 汇报 (done, total)。
     */
    fun saveToAssets(
        targetFolder: String,
        generateEnum: Boolean,
        enumPath: String?,
        format: TemplateExportFormat = TemplateExportFormat.PACKED,
        onProgress: (Int, Int) -> Unit,
    ) = saveToAssets(targetFolder, generateEnum, enumPath, format, expectedEnumRevision = null, onProgress = onProgress)

    fun saveToAssets(
        targetFolder: String,
        generateEnum: Boolean,
        enumPath: String?,
        format: TemplateExportFormat,
        expectedEnumRevision: TemplateFileRevision?,
        enumClassName: String? = null,
        beforeCommit: () -> Unit = {},
        reservation: TemplateExportReservation? = null,
        onProgress: (Int, Int) -> Unit,
    ) {
        val source = captureExportSource()
        // 枚举输出路径**先算出来、先校验，在所有写入之前**：越界就抛，此时 assets/COCO
        // 一个字节都还没动。放到写完 COCO 之后再校验的话，用户会看到"一半成功" ——
        // 资产已经更新、枚举没生成，而且文件被丢到了项目外面。
        //
        // `takeIf { it.isNotBlank() }` 是**必须的防御**，不是风格问题：调用方若传进来一个
        // 空串（"用户留空 = 跳过"），下面的 `enumPath ?: 默认` 判断不出来（空串不是 null），
        // 会一路传到 `File("")` 上 —— 那是个看不出原因的 FileNotFoundException。
        val enumFile = if (generateEnum) {
            enumPath?.takeIf { it.isNotBlank() } ?: Paths.get(targetFolder, "LabelEnum.py").toString()
        } else {
            null
        }
        if (enumFile != null) {
            require(isPathInsideRoot(source.projectDirectory, enumFile)) {
                OkScriptToolkitBundle.message("templateAsset.exportEnumPathInvalid")
            }
        }

        if (format == TemplateExportFormat.SPLIT) {
            require(isPathInsideRoot(source.projectDirectory, Paths.get(targetFolder, "templates").toString())) {
                OkScriptToolkitBundle.message("templateAsset.splitSourceOverlap")
            }
            val snapshot = source.snapshot
            val requireSourceUnchanged = sourceSnapshotGuard(source)
            var renderedSourceHashes: Map<String, String>? = null
            try {
                SplitTemplateExport.export(
                    snapshot.data, source.physicalDirectory, Paths.get(targetFolder), snapshot.revision,
                    enumFile?.let(Paths::get),
                    { staged, labels -> generateLabelEnum(staged.toString(), labels, enumFile!!, enumClassName) },
                    expectedEnumRevision = expectedEnumRevision,
                    beforeCommit = {
                        beforeCommit()
                        requireSourceUnchanged()
                        requireSourceImagesUnchanged(source, checkNotNull(renderedSourceHashes))
                    },
                    reservation = reservation,
                    onProgress = onProgress,
                    renderer = TemplateRenderer { request ->
                        renderedSourceHashes = request.sourceHashes.toMap()
                        source.renderer.render(request).also { requireSourceUnchanged() }
                    },
                )
            } catch (published: PublishedTemplateBackupsChangedException) {
                AnnotationDataChanges.notify(Paths.get(targetFolder, "templates"))
                throw published
            }
            AnnotationDataChanges.notify(Paths.get(targetFolder, "templates"))
            return
        }

        TemplateExportLocks.withResources(Paths.get(targetFolder), enumFile?.let(Paths::get),
            additionalResources = listOf(Paths.get(targetFolder, "images")), reservation = reservation) {
            val enumTarget = enumFile?.let(Paths::get)
            val originalEnumRevision = enumTarget?.let { expectedEnumRevision ?: readTemplateFileRevision(it) }
            if (enumTarget != null && originalEnumRevision != null) requireEnumRevision(enumTarget, originalEnumRevision)
            savePackedToAssets(source, targetFolder, enumFile, originalEnumRevision, enumClassName, beforeCommit, onProgress)
        }
    }

    private fun savePackedToAssets(source: ExportSource, targetFolder: String, enumFile: String?, originalEnumRevision: TemplateFileRevision?, enumClassName: String?, beforeCommit: () -> Unit, onProgress: (Int, Int) -> Unit) {
        val requestedTarget = Paths.get(targetFolder)
        val requestedImages = requestedTarget.resolve("images")
        val requestedEnum = enumFile?.let(Paths::get)
        val targetDir = resolveTemplatePhysicalPath(requestedTarget)
        val targetImagesDir = targetDir.resolve("images")
        val enumTarget = requestedEnum?.let(::resolveTemplatePhysicalPath)
        val physicalImages = resolveTemplatePhysicalPath(targetImagesDir)
        val enumRelativeInImages = enumTarget
            ?.takeIf { it != physicalImages && it.startsWith(physicalImages) }?.let(physicalImages::relativize)
        val enumInImages = enumRelativeInImages != null
        fun requireMovableImages() {
            require(!enumInImages || !templateDirectoryIsLink(targetImagesDir)) {
                OkScriptToolkitBundle.message("templateAsset.exportLinkedImagesEnum", targetImagesDir)
            }
            val movingLink = requestedEnum?.let { templatePathLinkInside(it, physicalImages) }
            require(movingLink == null) { OkScriptToolkitBundle.message("templateAsset.exportEnumInternalLink", movingLink!!) }
        }
        requireMovableImages()

        val snapshot = source.snapshot
        val requireSourceUnchanged = sourceSnapshotGuard(source)
        val nativeData = frameworkExportData(snapshot.data, snapshot.revision)
        val sourceDirectory = source.physicalDirectory
        val physicalSource = source.physicalDirectory
        val cocoTarget = targetDir.resolve("coco_annotations.json")
        val sourceFiles = snapshot.data.images.map { sourceDirectory.resolve(it.fileName) } +
            listOf(source.annotationFile)
        fun requireSourceFilesPreserved() {
            val physicalCoco = resolveTemplatePhysicalPath(cocoTarget)
            require(sourceFiles.none { file ->
                val source = resolveTemplatePhysicalPath(file)
                source.startsWith(physicalImages) || source == physicalCoco || source == enumTarget
            }) { OkScriptToolkitBundle.message("templateAsset.splitSourceOverlap") }
        }
        requireSourceFilesPreserved()
        val previousCoco = if (Files.isRegularFile(cocoTarget)) {
            try { Files.readString(cocoTarget) }
            catch (_: CharacterCodingException) { null }
        } else null

        // 图片与 COCO 写进目标目录内；枚举稍后在其目标目录所在卷单独暂存。
        Files.createDirectories(targetDir)
        val stagingRoot = Files.createTempDirectory(targetDir, ".ok-toolkit-export-")
        val stagedNative = stagingRoot.resolve("native")
        val stagedImagesDir = stagedNative.resolve("images")
        var nativeWorkspace: Path? = null
        var enumStagingRoot: Path? = null
        var enumWorkspace: Path? = null
        var protectedEnum: TemplateFileMove? = null
        var preserveStaging = false
        try {
        val total = snapshot.data.annotations.size
        onProgress(0, total)
        // A target may be a harmless child of the authoring folder. Native code
        // still requires a separate root; retain target-volume staging for commit.
        val nativeOutput = if (stagedNative.startsWith(physicalSource) || physicalSource.startsWith(stagedNative)) {
            nativeWorkspace = Files.createTempDirectory(".ok-toolkit-native-")
            val temporary = resolveTemplatePhysicalPath(nativeWorkspace!!)
            if (temporary.startsWith(physicalSource) || physicalSource.startsWith(temporary)) {
                Files.delete(nativeWorkspace)
                nativeWorkspace = Files.createTempDirectory(checkNotNull(physicalSource.parent), ".ok-toolkit-native-")
            }
            nativeWorkspace!!.resolve("output")
        } else stagedNative
        val referencedIds = snapshot.data.annotations.map { it.imageId }.toSet()
        val sourceHashes = snapshot.data.images.filter { it.id in referencedIds }.associate { image ->
            val source = sourceDirectory.resolve(image.fileName).normalize()
            require(isPathInsideRoot(sourceDirectory.toString(), source.toString())) {
                OkScriptToolkitBundle.message("templateAsset.splitSourceOverlap")
            }
            image.id.toString() to templateSourceHash(Files.readAllBytes(source))
        }
        val request = TemplateRenderRequest(TemplateExportFormat.PACKED, sourceDirectory,
            nativeOutput, nativeData, previousCoco, sourceHashes)
        val renderedFiles = source.renderer.render(request)
        requireSourceUnchanged()
        val nativeFiles = validateTemplateRenderOutput(request, renderedFiles)
        val croppedCoco = readNativePackedData(nativeOutput, nativeFiles, snapshot.data)
        if (nativeOutput != stagedNative) {
            for (name in nativeFiles) {
                val staged = stagedNative.resolve(name)
                Files.createDirectories(staged.parent)
                Files.copy(nativeOutput.resolve(name), staged)
            }
        }
        val stagedCoco = stagedNative.resolve("coco_annotations.json")
        Files.createDirectories(stagedImagesDir)
        val completed = total
        onProgress(completed, total)

        var stagedEnum: Path? = null
        if (enumFile != null) {
            val usedCategories = croppedCoco.annotations.map { it.categoryId }.toSet()
            val labels = croppedCoco.categories.filter { it.id in usedCategories }.map { it.name }.sorted()
            stagedEnum = if (enumInImages) {
                stagedImagesDir.resolve(enumRelativeInImages!!)
            } else {
                // enumTarget 可能位于另一卷；临时文件与旧版备份都放到它的父目录。
                val enumParent = enumTarget!!.toAbsolutePath().normalize().parent
                Files.createDirectories(enumParent)
                enumStagingRoot = Files.createTempDirectory(enumParent, ".ok-toolkit-enum-")
                enumStagingRoot!!.resolve("new").resolve(enumTarget.fileName)
            }
            generateLabelEnum(stagedEnum.toString(), labels, enumFile, enumClassName)
        }

        // UI 的进度回调会检查取消；最后一次回调后仍可能在生成 COCO/枚举期间取消。
        onProgress(completed, total)

        // 备份旧产物再逐项替换；任何提交错误都逆序恢复。提交开始后不再检查取消。
        if (enumTarget != null && originalEnumRevision != null) requireEnumRevision(enumTarget, originalEnumRevision)
        data class ExportMove(
            val destination: Path,
            val staged: Path,
            val backup: Path,
            var hadOriginal: Boolean = false,
            var installed: Boolean = false,
            val protectedFile: TemplateFileMove? = null,
        )
        val moves = mutableListOf(
            ExportMove(targetImagesDir, stagedImagesDir, stagingRoot.resolve("old-images")),
            ExportMove(cocoTarget, stagedCoco, stagingRoot.resolve("old-coco.json")),
        )
        if (enumTarget != null && stagedEnum != null && !enumInImages) {
            val backup = enumStagingRoot!!.resolve("old").resolve(enumTarget.fileName)
            enumWorkspace = prepareTemplateFileWorkspace(enumTarget.toAbsolutePath().parent)
            if (originalEnumRevision != TemplateFileRevision.Missing) probeTemplateFileRestoration(enumTarget, enumWorkspace)
            protectedEnum = TemplateFileMove(
                enumTarget, stagedEnum, backup, originalEnumRevision!!, { TemplateEnumRevisionChangedException(enumTarget) },
            )
            prepareTemplateFileMove(protectedEnum, enumWorkspace)
            moves.add(ExportMove(enumTarget, stagedEnum, backup, protectedFile = protectedEnum))
        }
        for (move in moves) {
            move.destination.parent?.let { Files.createDirectories(it) }
            Files.createDirectories(move.backup.parent)
        }
        beforeCommit()
        requireSourceUnchanged()
        requireSourceImagesUnchanged(source, sourceHashes)
        check(resolveTemplatePhysicalPath(requestedTarget) == targetDir && resolveTemplatePhysicalPath(requestedImages) == physicalImages) {
            OkScriptToolkitBundle.message("templateAsset.exportOptionsChanged")
        }
        if (requestedEnum != null && resolveTemplatePhysicalPath(requestedEnum) != enumTarget) throw TemplateEnumRevisionChangedException(requestedEnum)
        requireMovableImages()
        requireSourceFilesPreserved()
        if (enumTarget != null && originalEnumRevision != null) {
            requireTemplateFileMetadata(enumTarget, originalEnumRevision) { TemplateEnumRevisionChangedException(enumTarget) }
        }
        try {
            for (move in moves) {
                if (move.protectedFile != null) {
                    commitTemplateFile(move.protectedFile, enumWorkspace!!)
                    continue
                }
                val movingEnumDirectory = enumInImages && move.destination == targetImagesDir
                if (movingEnumDirectory) requireTemplateFileMetadata(enumTarget!!, originalEnumRevision!!) { TemplateEnumRevisionChangedException(enumTarget) }
                if (Files.exists(move.destination)) {
                    Files.move(move.destination, move.backup)
                    move.hadOriginal = true
                    if (movingEnumDirectory) requireTemplateFileRevision(move.backup.resolve(enumRelativeInImages!!), originalEnumRevision!!,
                        { TemplateEnumRevisionChangedException(enumTarget!!) })
                }
                Files.move(move.staged, move.destination)
                move.installed = true
            }
        } catch (error: Throwable) {
            val rollbackErrors = mutableListOf<String>()
            val retained = mutableListOf<TemplateRollbackCapture>()
            for (move in moves.asReversed()) {
                try {
                    if (move.protectedFile != null) {
                        rollbackTemplateFile(move.protectedFile, enumWorkspace!!)?.let(retained::add)
                        continue
                    }
                    if (move.installed) {
                        Files.move(move.destination, move.staged)
                    }
                    if (move.hadOriginal) Files.move(move.backup, move.destination)
                    if (move.installed && enumInImages && move.destination == targetImagesDir) {
                        retained += TemplateRollbackCapture(enumTarget!!, stagedEnum!!)
                    }
                } catch (rollbackError: Throwable) {
                    rollbackErrors.add(rollbackError.toString())
                }
            }
            if (rollbackErrors.isNotEmpty()) {
                preserveStaging = true
                val backupLocations = listOfNotNull(stagingRoot, enumStagingRoot, enumWorkspace).joinToString(", ")
                throw IllegalStateException(
                    "Export failed and rollback was incomplete; backups remain at $backupLocations: ${(rollbackErrors + retained.map { "${it.file} → ${it.captured}" }).joinToString("; ")}",
                    error,
                )
            }
            if (retained.isNotEmpty()) {
                preserveStaging = true
                throw TemplateExportRolledBackException(retained, error)
            }
            throw error
        }
        val enumBackups = mutableListOf<Pair<Path, TemplateFileRevision>>()
        for (move in moves) {
            if (move.protectedFile?.hadOriginal == true) enumBackups += move.backup to move.protectedFile.expected
            if (enumInImages && move.destination == targetImagesDir && move.hadOriginal) {
                enumBackups += move.backup.resolve(enumRelativeInImages!!) to originalEnumRevision!!
            }
        }
        try { verifyTemplateBackups(enumBackups, listOfNotNull(stagingRoot, enumStagingRoot, enumWorkspace)) }
        catch (error: Exception) { preserveStaging = true; throw error }
        } finally {
            protectedEnum?.let(::discardPreparedTemplateFile)
            cleanupExportDirectory(nativeWorkspace)
            // 回滚不完整时保留备份以便人工恢复；清理失败不改变已完成的提交结果。
            if (!preserveStaging) {
                cleanupExportDirectory(stagingRoot)
                cleanupExportDirectory(enumStagingRoot)
                cleanupExportDirectory(enumWorkspace)
            }
        }
    }

    /** A moved images entry can be a link to shared data outside this private workspace. */
    private fun cleanupExportDirectory(directory: Path?) {
        if (directory == null) return
        fun remove(entry: Path) {
            if (Files.isDirectory(entry, NOFOLLOW_LINKS) && !templateDirectoryIsLink(entry)) {
                Files.newDirectoryStream(entry).use { children -> children.forEach(::remove) }
            }
            Files.deleteIfExists(entry)
        }
        runCatching { remove(directory) }.onFailure { LOG.warn("Failed to clean template export staging: $directory", it) }
    }

    private data class ExportSource(
        val projectDirectory: String,
        val snapshot: CocoAnnotationSnapshot,
        val directory: Path,
        val physicalDirectory: Path,
        val annotationFile: Path,
        val physicalAnnotationFile: Path,
        val renderer: TemplateRenderer,
    )

    /** load() uses this monitor too: a snapshot, its files and its Python environment form one unit. */
    @Synchronized
    private fun captureExportSource(): ExportSource {
        check(readErrors.isEmpty()) { OkScriptToolkitBundle.message("templateAsset.sourceInvalid") }
        val directory = projectDir
        val snapshot = annotationSnapshot()
        val renderer = templateRenderer ?: templateRendererFactory(directory)
        val sourceDirectory = checkNotNull(templateFolder)
        val sourceFile = checkNotNull(annotationFile)
        return ExportSource(directory, snapshot, sourceDirectory, resolveTemplatePhysicalPath(sourceDirectory),
            sourceFile, resolveTemplatePhysicalPath(sourceFile), renderer)
    }

    /** Keep the paths protected by an export tied to the accepted authoring snapshot. */
    private fun sourceSnapshotGuard(captured: ExportSource): () -> Unit {
        val expected = captured.snapshot
        val sourceFile = captured.annotationFile
        val physicalSource = captured.physicalAnnotationFile
        val source = readTemplateFileSnapshot(physicalSource)
        val changed = { IllegalStateException(OkScriptToolkitBundle.message("templateAsset.exportSourceChanged")) }
        val acceptedText = expected.revision
        if (acceptedText == null) {
            if (source.revision != TemplateFileRevision.Missing) throw changed()
        } else if (source.revision == TemplateFileRevision.Missing ||
            !source.bytes.contentEquals(acceptedText.toByteArray(Charsets.UTF_8))) throw changed()
        val expectedData = serializeCoco(expected.data)
        return {
            if (resolveTemplatePhysicalPath(sourceFile) != physicalSource ||
                resolveTemplatePhysicalPath(captured.directory) != captured.physicalDirectory) throw changed()
            synchronized(this) {
                // A shared service can load another project while this export owns its frozen source.
                if (annotationFile?.let(::resolveTemplatePhysicalPath) == physicalSource &&
                    templateFolder?.let(::resolveTemplatePhysicalPath) == captured.physicalDirectory) {
                    val current = annotationSnapshot()
                    if (current.revision != expected.revision || serializeCoco(current.data) != expectedData) throw changed()
                }
            }
            requireTemplateFileRevision(physicalSource, source.revision, changed)
        }
    }

    /** Check the exact image bytes accepted by the renderer after the final user callback. */
    private fun requireSourceImagesUnchanged(source: ExportSource, hashes: Map<String, String>) {
        val changed = { IllegalStateException(OkScriptToolkitBundle.message("templateAsset.exportSourceChanged")) }
        for (image in source.snapshot.data.images) {
            val expected = hashes[image.id.toString()] ?: continue
            val physical = resolveTemplatePhysicalPath(source.physicalDirectory.resolve(image.fileName))
            if (!physical.startsWith(source.physicalDirectory)) throw changed()
            val actual = try { readTemplateFileRevision(physical) }
            catch (_: TemplateFileChangedDuringReadException) { throw changed() }
            catch (_: TemplateFileNotRegularException) { throw changed() }
            catch (_: NoSuchFileException) { throw changed() }
            if (actual !is TemplateFileRevision.Present || actual.sha256 != expected) throw changed()
        }
    }

    /**
     * 由分类标签生成 Python 枚举文件（对齐 VSCode 版 generateLabelEnum）。
     *
     * 标签来自用户输入的分类名，会**直接拼进 Python 源码**，所以两处都必须处理：
     *
     * 1. **值**走 [pythonStringLiteral] 显式转义（不能直接用 Jackson 的 writeValueAsString ——
     *    JSON 与 Python 的单引号转义规则不重合）；
     * 2. **成员名**走 [memberNameFor] 规范化成合法标识符。分类名带空格 / 连字符 / 中文时，
     *    `    洗手 台 = '...'` 这种行会让整个文件 `SyntaxError`，用户拿到的枚举文件直接不能用。
     */
    fun generateLabelEnum(filePath: String, labels: List<String>, originalFilePath: String = filePath, enumClassName: String? = null) {
        val file = File(filePath)
        file.parentFile?.mkdirs()
        // 类名走取值链：**个人偏好（IDE 设置）> 项目约定 `labelEnum.name` > 文件名推导**。
        // 解耦的意义：文件可以叫 feature_labels.py，而类叫 FeatureList。
        // （旧写法只有 basename 一条路，想叫 FeatureList 就必须把文件命名成 FeatureList.py。）
        //
        // ⚠️ 个人覆盖会改掉写进源码的类名，而项目的代码按名字 import。那道闸不在这一层：
        // 覆盖前的确认在 `ui/TemplatePublishFlow`（UI 层）做，见 [LabelEnumGuard]。
        val rawClassName = enumClassName ?: OkScriptToolkitSettings.getInstance(project).labelEnumName(originalFilePath).value
        // 类名同样进源码：非法标识符直接退回一个安全的默认名，而不是生成坏文件。
        // 走 `writableClassName` 而**不是**内联一个正则 —— 面板的写入前校验要用**同一个**函数
        // 算"将要写入的类名"，两处各写一遍会让警告内容与实际写进去的东西不符。
        val className = LabelEnumGuard.writableClassName(rawClassName)
        // 发布先写临时文件；引号风格必须从实际覆盖的目标读取。
        val originalFile = File(originalFilePath)
        val quote = labelEnumQuote(if (originalFile.exists()) originalFile.readText(Charsets.UTF_8) else "")
        val content = buildString {
            append("from enum import Enum\n\n\n")
            append("class ").append(className).append("(str, Enum):\n")
            if (labels.isEmpty()) {
                // 空枚举的类体不能什么都没有 —— 否则是 IndentationError: expected an indented block
                append("    pass\n")
            }
            val usedMemberNames = mutableSetOf<String>()
            for (label in labels) {
                val baseName = memberNameFor(label)
                var memberName = baseName
                var suffix = 2
                while (memberName in usedMemberNames) memberName = "${baseName}_${suffix++}"
                usedMemberNames.add(memberName)
                append("    ").append(memberName).append(" = ").append(pythonStringLiteral(label, quote)).append('\n')
            }
        }
        file.writeText(content, Charsets.UTF_8)
    }


}

/** 枚举成员只使用 ASCII 字母开头，避免 Enum 将前导下划线解释为私有或保留名。 */
private val PYTHON_ENUM_MEMBER = Regex("[A-Za-z][A-Za-z0-9_]*")

/**
 * 把一段用户输入变成合法的 Python 字符串字面量（含选定的引号）。
 *
 * 为什么不用 Jackson 的 `writeValueAsString`：JSON 与 Python 的字符串转义规则**不完全重合**。
 * JSON 里单引号无需转义，而 Python 单引号字面量里 `\'` 是必需的。所以这里逐字符显式转义。
 *
 * 与 VSCode 版 `templateAssetData.ts` 的 `pythonStringLiteral` 是同一份规则，
 * 改动需两端同步（本仓库的"跨仓一致性"约定）。
 */
internal fun pythonStringLiteral(value: String, quote: Char = '\''): String {
    require(quote == '\'' || quote == '"')
    val out = StringBuilder(value.length + 2)
    out.append(quote)
    for (ch in value) {
        when (ch) {
            '\\' -> out.append("\\\\")
            '\'', '"' -> {
                if (ch == quote) out.append('\\')
                out.append(ch)
            }
            '\n' -> out.append("\\n")
            '\r' -> out.append("\\r")
            '\t' -> out.append("\\t")
            else -> if (ch.code < 0x20 || ch.code == 0x7f) {
                // 控制字符（\x00-\x1f 与 \x7f）一律走 \xNN，避免源文件里出现裸控制字符
                out.append("\\x").append(ch.code.toString(16).padStart(2, '0'))
            } else {
                out.append(ch)
            }
        }
    }
    out.append(quote)
    return out.toString()
}

/** 沿用已有成员值的主要引号风格；数量相同时取首个，空文件默认单引号。 */
internal fun labelEnumQuote(source: String): Char {
    // 按字符串和注释扫描，避免把文档字符串中的赋值示例当成成员。
    val triple = "\"\"\"|'''"
    // 普通字符整段消费，外层使用占有量词，避免长字符串使 JVM 正则递归栈溢出。
    val tokens = Regex("""#[^\r\n]*|($triple)(?:[^\\'\"]+|\\[\s\S]|(?!\1)['\"])*+\1|(["'])(?:[^\\'\"\r\n]+|\\[\s\S]|(?!\2)['\"])*+\2""")
    val assignment = Regex("""[ \t]+[_\p{javaUnicodeIdentifierStart}][_\p{javaUnicodeIdentifierPart}]*[ \t]*(?::[^=\r\n]+)?=[ \t]*[rRuU]?""")
    val quotes = tokens.findAll(source).mapNotNull { token ->
        val quote = token.groups[2]?.value?.single() ?: return@mapNotNull null
        val lineStart = source.lastIndexOf('\n', token.range.first - 1) + 1
        quote.takeIf { assignment.matches(source.substring(lineStart, token.range.first)) }
    }.toList()
    val singles = quotes.count { it == '\'' }
    val doubles = quotes.size - singles
    return when {
        singles == doubles -> quotes.firstOrNull() ?: '\''
        singles > doubles -> '\''
        else -> '"'
    }
}

/**
 * 把分类名转成合法的 Python 枚举成员名。
 *
 * Python 标识符不允许空格、连字符、数字开头；非 ASCII 中文虽然**语法上**能当标识符，
 * 但枚举成员会被 `LabelEnum.洗手台` 这样引用，中文成员名在大多数工具链里都是坑，
 * 因此统一规范化成 `cat_<hex>` 形式的纯 ASCII 名。
 *
 * **成员名与值相互独立**：值保留原始标签（[pythonStringLiteral]），
 * 所以 `LabelEnum.cat_6d17_53f0.value == '洗手台'` 依然成立 —— 规范化不丢信息。
 */
internal fun memberNameFor(label: String): String {
    // 逐码点替换，避免非 BMP 字符在 JS 与 JVM 上分别变成两个和一个下划线。
    val codepoints = label.codePoints().toArray()
    val ascii = buildString {
        for (codepoint in codepoints) {
            append(
                if (codepoint in 65..90 || codepoint in 97..122 || codepoint in 48..57 || codepoint == 95)
                    codepoint.toChar() else '_'
            )
        }
    }
    if (PYTHON_ENUM_MEMBER.matches(ascii)) {
        // Enum.mro 是内建方法名，不能用作成员名。
        return if (ascii in LabelEnumGuard.PYTHON_KEYWORDS || ascii == "mro") "${ascii}_" else ascii
    }

    // 数字开头、前导下划线（Enum 的私有/保留名）及全非 ASCII 标签统一编码。
    // 保留原始值，编码只影响源码中的成员名。
    val suffix = codepoints.joinToString("_") { it.toString(16) }
    val prefix = if (ascii.firstOrNull()?.isDigit() == true) "n" else "cat"
    val candidate = if (suffix.isEmpty()) prefix else "${prefix}_$suffix"
    return candidate
}
