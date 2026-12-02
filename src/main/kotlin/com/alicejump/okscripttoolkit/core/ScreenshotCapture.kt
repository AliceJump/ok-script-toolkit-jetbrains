package com.alicejump.okscripttoolkit.core

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.alicejump.okscripttoolkit.settings.OkScriptToolkitSettings
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.util.ui.UIUtil
import java.io.File
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** Recheck numbered names after reserving the exact physical destination. */
internal fun captureNextNumberedScreenshot(
    directory: Path,
    nextImageName: (Path) -> String,
    isCancelled: () -> Boolean = { false },
    capture: (Path) -> String?,
): String? {
    val physicalDirectory = resolveTemplatePhysicalPath(directory)
    while (true) {
        if (isCancelled()) return ScreenshotCapture.CANCELLED
        val name = nextImageName(physicalDirectory)
        val output = physicalDirectory.resolve("$name.png")
        var retry = false
        val result = TemplateExportLocks.withResources(output) {
            if (isCancelled()) return@withResources ScreenshotCapture.CANCELLED
            if (nextImageName(physicalDirectory) != name) {
                retry = true
                return@withResources null
            }
            Files.createDirectories(physicalDirectory)
            capture(output)
        }
        // withResources releases the stale candidate before selecting another name.
        if (!retry) return result
    }
}

/** The worker may replace its private file; installing a screenshot must never replace a public file. */
internal fun captureScreenshotToNewFile(
    outputPath: Path,
    cleanup: (Path) -> Unit = { directory ->
        Files.walk(directory).use { paths ->
            paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
        }
    },
    capture: (Path) -> Boolean,
): Path? {
    val absolute = outputPath.toAbsolutePath().normalize()
    val directory = resolveTemplatePhysicalPath(requireNotNull(absolute.parent))
    val destination = directory.resolve(absolute.fileName)
    if (Files.exists(destination, LinkOption.NOFOLLOW_LINKS)) throw FileAlreadyExistsException(destination.toString())
    Files.createDirectories(directory)
    val staging = Files.createTempDirectory(directory, ".ok-screenshot-")
    try {
        val stagedFile = staging.resolve(destination.fileName)
        if (!capture(stagedFile)) return null
        check(Files.isRegularFile(stagedFile, LinkOption.NOFOLLOW_LINKS)) { "file not created" }
        // No REPLACE_EXISTING: the provider exclusively creates the destination even if a writer arrived mid-capture.
        Files.copy(stagedFile, destination)
        return destination
    } finally {
        try {
            cleanup(staging)
        } catch (failure: Exception) {
            Logger.getInstance(ScreenshotCapture::class.java).warn("Could not remove screenshot staging: $staging", failure)
        }
    }
}

/**
 * 游戏窗口截图采集（对齐 VSCode 版 handleScreenshot + probeWindowConfig）：
 * 优先用 probe_window_config.py 自动读取项目 config.py 的窗口匹配配置，
 * 失败回退手输标题正则；capture_game_window.py 截图到 ok_templates。
 */
class ScreenshotCapture(private val project: Project) {

    companion object {
        /** [captureInteractive] 的用户取消标记 */
        const val CANCELLED = "cancelled"

        private val LOG = Logger.getInstance(ScreenshotCapture::class.java)
        private val JSON = ObjectMapper()

        /** ok-script 项目根：显式设置优先；仅未设置时检测工作区。 */
        fun detectProjectDir(project: Project): String {
            val settings = OkScriptToolkitSettings.getInstance(project)
            // 自动检测谓词不必在这里写：便捷重载统一处理，三个消费点共用同一份
            // （这里 / TaskLauncherToolWindowFactory / ProjectConventionConfig）。
            val dir = ProjectDirResolution.resolve(
                configured = settings.okScriptProjectPath(),
                basePath = project.basePath.orEmpty(),
                homeDir = System.getProperty("user.home").orEmpty(),
            )
            if (dir.isBlank()) {
                LOG.warn(
                    "No project dir found (settings='${settings.okScriptProjectPath()}', " +
                        "basePath='${project.basePath}')"
                )
            } else {
                LOG.info("Project dir resolved: $dir")
            }
            return dir
        }

        /** Python 解释器：设置 -> 项目 .venv -> PATH 上的 python */
        fun detectPythonPath(projectDir: String, project: Project): String {
            val settings = OkScriptToolkitSettings.getInstance(project)
            val configured = settings.okScriptPython()
            if (configured.isNotBlank()) {
                LOG.info("Python path from settings: $configured")
                return configured
            }
            if (projectDir.isNotBlank()) {
                val venvWin = Paths.get(projectDir, ".venv", "Scripts", "python.exe").toFile()
                if (venvWin.exists()) {
                    LOG.info("Python path from venv (win): ${venvWin.absolutePath}")
                    return venvWin.absolutePath
                }
                val venvUnix = Paths.get(projectDir, ".venv", "bin", "python").toFile()
                if (venvUnix.exists()) {
                    LOG.info("Python path from venv (unix): ${venvUnix.absolutePath}")
                    return venvUnix.absolutePath
                }
            }
            LOG.info("Python path fallback: python")
            return "python"
        }
    }

    /**
     * 探测项目窗口匹配配置（AST 解析，不导入模块，10s 超时）。
     * 对齐 VSCode 版 probeWindowConfig。
     */
    fun probeWindowConfig(projectDir: String, pythonPath: String): WindowConfig? {
        val scriptDir = PythonScriptLocator.findScriptDir()
        val script = Paths.get(scriptDir, "probe_window_config.py").toFile()
        if (!script.exists()) {
            LOG.warn("probe_window_config.py not found in $scriptDir")
            return null
        }
        LOG.info("Probing window config: python=$pythonPath, script=${script.absolutePath}, projectDir=$projectDir")
        return try {
            val process = ProcessBuilder(pythonPath, script.absolutePath, projectDir)
                .directory(File(projectDir.ifBlank { "." }))
                .redirectErrorStream(false)
                .start()

            // 必须**先 waitFor 再读流**。原先的顺序是先 readText() 再 waitFor(timeout)：
            // readText() 会一直阻塞到子进程关闭管道，也就是"超时上限根本管不住它"——
            // 脚本卡住时这里会永久挂住调用线程，10s 超时形同虚设。
            // 现在改成：并发起两个抽干线程（避免大输出把管道写满导致双向死锁）-> waitFor -> 收集。
            val stdoutFuture = CompletableFuture.supplyAsync {
                process.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            }
            val stderrFuture = CompletableFuture.supplyAsync {
                process.errorStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            }

            val completed = process.waitFor(10, TimeUnit.SECONDS)
            if (!completed) {
                process.destroyForcibly()
                // 给进程一点时间真正退出，再取消读取线程，避免读到半截内容
                process.waitFor(5, TimeUnit.SECONDS)
                stdoutFuture.cancel(true)
                stderrFuture.cancel(true)
                LOG.warn("probe_window_config timed out")
                return null
            }

            val stdout = runCatching { stdoutFuture.get(5, TimeUnit.SECONDS) }.getOrDefault("")
            val stderr = runCatching { stderrFuture.get(5, TimeUnit.SECONDS) }.getOrDefault("")
            if (process.exitValue() != 0) {
                LOG.warn("probe_window_config failed (exit=${process.exitValue()}): $stderr")
                return null
            }
            val lastJson = stdout.lineSequence().lastOrNull { it.trim().startsWith("{") }
            if (lastJson == null) {
                LOG.warn("probe_window_config: no JSON in stdout: $stdout")
                return null
            }
            LOG.info("probe_window_config output: $lastJson")
            val node: JsonNode = JSON.readTree(lastJson)
            if (!node.path("ok").asBoolean(false)) {
                LOG.warn("probe_window_config returned ok=false: $lastJson")
                return null
            }
            windowConfigFromProbe(node)
        } catch (e: Exception) {
            LOG.warn("probe_window_config failed", e)
            null
        }
    }

    internal fun windowConfigFromProbe(node: JsonNode): WindowConfig? {
        if (!node.path("ok").asBoolean(false)) return null
        return WindowConfig(
            exe = node.path("exe")?.let { n ->
                when {
                    n.isArray -> n.mapNotNull { el -> el.takeIf { it.isTextual && it.asText().isNotBlank() }?.asText() }
                        .takeIf { it.isNotEmpty() }
                    n.isTextual && n.asText().isNotBlank() -> listOf(n.asText())
                    else -> null
                }
            },
            title = node.path("title")?.takeIf { it.isTextual && it.asText().isNotBlank() }?.asText(),
            hwndClass = node.path("hwnd_class")?.takeIf { it.isTextual && it.asText().isNotBlank() }?.asText(),
            // 探针解不出来时给的是 JSON `null`（AST 里掺了变量），`asText()` 会把它变成字面量
            // 字符串 "null" —— 所以必须用 `isTextual` 判，不能只看非空。
            cocoFeatureJson = node.path("coco_feature_json")
                ?.takeIf { it.isTextual && it.asText().isNotBlank() }?.asText(),
            templateFolder = node.path("template_folder")
                ?.takeIf { it.isTextual }?.asText(),
            templateFolderDeclared = node.path("template_folder_declared").asBoolean(false),
            templateFolderResolved = node.path("template_folder_resolved").asBoolean(true),
            labelEnumRelativePath = node.path("label_enum_relative_path")
                ?.takeIf { it.isTextual && it.asText().isNotBlank() }?.asText(),
            topHwndClass = node.path("top_hwnd_class")?.takeIf { it.isTextual && it.asText().isNotBlank() }?.asText(),
            titleIsRegex = node.path("title_is_regex").asBoolean(false),
            captureMethod = node.path("capture_method")?.takeIf { it.isTextual && it.asText().isNotBlank() }?.asText(),
            args = node.path("args")?.let { n ->
                when {
                    n.isArray -> n.mapNotNull { el -> el.takeIf { it.isTextual }?.asText() }.takeIf { it.isNotEmpty() }
                    n.isTextual && n.asText().isNotBlank() -> listOf(n.asText())
                    else -> null
                }
            },
        ).also { LOG.info("Detected window config: ${it.describe()}") }
    }

    internal fun buildCaptureConfigPayload(windowConfig: WindowConfig?, titleRegex: String?): String =
        JSON.writeValueAsString(
            linkedMapOf(
                "exe" to windowConfig?.exe,
                "title" to (windowConfig?.title ?: titleRegex),
                "hwnd_class" to windowConfig?.hwndClass,
                "top_hwnd_class" to windowConfig?.topHwndClass,
                "title_is_regex" to (windowConfig?.titleIsRegex == true || (windowConfig == null && !titleRegex.isNullOrBlank())),
            ),
        )

    /**
     * 执行截图，项目内复用专用解释器及 WGC 会话，每张图请求新帧。
     * 截图方式由 [methodOverride]（面板临时指定）或设置项 captureMethod 决定，
     * 通过管道传给 capture_game_window.py；不传时脚本默认 auto。
     * 成功返回输出文件，失败返回 null（原因写入 [error]）。
     */

    fun capture(
        projectDir: String,
        pythonPath: String,
        outputPath: Path,
        windowConfig: WindowConfig?,
        titleRegex: String?,
        error: StringBuilder,
        /** 非 null 时本次截图强制走该方式（面板「硬前台」勾选传 foreground），覆盖设置项 */
        methodOverride: String? = null,
    ): Path? {
        val started = System.nanoTime()
        return try {
            val script = Paths.get(PythonScriptLocator.findScriptDir(), "capture_game_window.py").toFile()
            if (!script.exists()) {
                error.append(OkScriptToolkitBundle0.message("screenshot.scriptNotFound"))
                return null
            }
            val configJson = buildCaptureConfigPayload(windowConfig, titleRegex)
            val method = methodOverride?.takeIf { it.isNotBlank() }
                ?.let { OkScriptToolkitSettings.normalizeCaptureMethod(it) }
                ?: OkScriptToolkitSettings.getInstance(project).captureMethod()
            LOG.info("capture.request python=$pythonPath project=$projectDir method=$method output=$outputPath")
            captureScreenshotToNewFile(outputPath) { stagedFile ->
                val result = project.getService(ScreenshotWorkerService::class.java)
                    .capture(pythonPath, script.absolutePath, projectDir, stagedFile, configJson, method)
                if (!result.ok) error.append(result.error)
                result.ok
            }
        } catch (e: Exception) {
            LOG.warn("capture failed", e)
            error.append(e.message ?: e.javaClass.simpleName)
            null
        } finally {
            LOG.info("capture.durationMs=" + ((System.nanoTime() - started) / 1_000_000))
        }
    }

    /**
     * 一次完整的交互式采集：后台探测窗口配置 → 无可用配置时提示手输标题正则 → 截图落盘。
     *
     * 供素材面板与临时截图面板共用（对齐 VSCode 版 screenshotCapture.ts 的抽取）。
     * **可在后台线程调用**：需要弹输入框时内部会切到 EDT。
     *
     * @param onProbed 探测到可用窗口配置时回调（已切到 EDT），供调用方更新状态栏
     * @return 成功返回 null；用户取消返回 [CANCELLED]；失败返回错误描述
     */
    fun captureInteractive(
        outputPath: Path,
        /** 非 null 时本次截图强制走该方式（面板「硬前台」勾选传 foreground），覆盖设置项 */
        methodOverride: String? = null,
        onProbed: ((WindowConfig) -> Unit)? = null,
    ): String? {
        val projectDir = detectProjectDir(project)
        val projectRoot = projectDir.ifBlank { project.basePath.orEmpty() }
        if (projectRoot.isBlank()) return OkScriptToolkitBundle0.message("taskLauncher.noProject")
        if (!ProjectDirResolution.isExistingDirectory(projectRoot)) {
            return OkScriptToolkitBundle0.message("projectDir.invalid", projectRoot)
        }
        val pythonPath = detectPythonPath(projectRoot, project)
        val script = Paths.get(PythonScriptLocator.findScriptDir(), "capture_game_window.py").toFile()
        if (!script.exists()) return OkScriptToolkitBundle0.message("screenshot.scriptNotFound")
        val probed = try {
            val reply = project.getService(ScreenshotWorkerService::class.java)
                .probe(pythonPath, script.absolutePath, projectRoot)
            if (!reply.ok) return reply.error
            reply.configJson?.let { windowConfigFromProbe(JSON.readTree(it)) }
        } catch (e: Exception) {
            LOG.warn("capture probe failed", e)
            return e.message ?: e.javaClass.simpleName
        }
        val usable = probed?.hasPrimaryTarget() == true

        var config: WindowConfig? = null
        var titleRegex: String? = null
        if (usable) {
            config = probed
            onProbed?.let { callback -> UIUtil.invokeLaterIfNeeded { callback(probed!!) } }
        } else {
            val input = UIUtil.invokeAndWaitIfNeeded<String?> {
                Messages.showInputDialog(
                    project,
                    OkScriptToolkitBundle0.message("templateAsset.screenshotPrompt"),
                    OkScriptToolkitBundle0.message("templateAsset.screenshot"),
                    Messages.getInformationIcon(),
                    "",
                    null,
                )
            }
            if (input == null) return CANCELLED
            titleRegex = input.trim()
        }

        val error = StringBuilder()
        val result = capture(projectRoot, pythonPath, outputPath, config, titleRegex, error, methodOverride)
        return if (result == null) {
            error.toString().ifBlank { OkScriptToolkitBundle0.message("templateAsset.screenshotFailed", "") }
        } else {
            null
        }
    }

}

/** 避免与 ui 包互相依赖的最小 bundle 引用 */
private object OkScriptToolkitBundle0 {
    /** 单参数与带占位符两种调用形态都支持（MessageFormat 参数） */
    fun message(key: String, vararg params: Any): String =
        com.alicejump.okscripttoolkit.OkScriptToolkitBundle.message(key, *params)
}

/** 窗口匹配配置（probe_window_config.py 的解析结果） */
data class WindowConfig(
    val exe: List<String>? = null,
    val title: String? = null,
    val hwndClass: String? = null,
    /**
     * `config.py` 的 `template_matching.coco_feature_json` —— **运行时模板库**路径
     * （ok 框架自己也是读这一项）。相对项目根或绝对路径，原样返回、不做归一化。
     * 见 [CocoFeaturePath]：它和素材面板的 `<模板目录>/coco_annotations.json` 是两个不同的文件。
     */
    val cocoFeatureJson: String? = null,
    val templateFolder: String? = null,
    val templateFolderDeclared: Boolean = false,
    val labelEnumRelativePath: String? = null,
    /** False means the static probe could not determine the main Split source, not that it is disabled. */
    val templateFolderResolved: Boolean = true,
    val topHwndClass: String? = null,
    val titleIsRegex: Boolean = false,
    val captureMethod: String? = null,
    val args: List<String>? = null,
) {
    /** top_hwnd_class only selects auxiliary windows after a primary target is found. */
    internal fun hasPrimaryTarget(): Boolean =
        !exe.isNullOrEmpty() || !title.isNullOrBlank() || !hwndClass.isNullOrBlank()

    fun describe(): String = listOfNotNull(
        exe?.takeIf { it.isNotEmpty() }?.let { "exe: ${it.joinToString(", ")}" },
        title?.let { "title: $it" },
        hwndClass?.let { "class: $it" },
        topHwndClass?.let { "top_class: $it" },
    ).joinToString(" | ")
}
