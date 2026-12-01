package com.alicejump.okscripttoolkit.core

import com.alicejump.okscripttoolkit.OkScriptToolkitBundle
import com.alicejump.okscripttoolkit.settings.OkScriptToolkitSettings
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.intellij.DynamicBundle
import com.intellij.notification.NotificationGroupManager
import com.intellij.notification.NotificationType
import com.intellij.openapi.components.Service
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.intellij.util.ui.UIUtil
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.io.path.isDirectory
import kotlin.io.path.isRegularFile
import kotlin.io.path.name
import kotlin.io.path.readText

private val JSON = ObjectMapper()
private val LOCALE_ORDER = listOf("zh_CN", "zh_TW", "en_US", "ja_JP", "ko_KR", "es_ES")
private const val SCAN_THROTTLE_MS = 300L

/** Reserve the next probe before releasing the current one, so forced refreshes cannot be lost. */
internal class ConfigProbeQueue {
    private var runningRoot: String? = null
    private var latestRoot: String? = null
    private val forcedRoots = mutableSetOf<String>()

    @Synchronized
    fun request(root: String, force: Boolean, resolvedRoot: String?): Boolean {
        latestRoot = root
        if (force) forcedRoots.add(root)
        if (runningRoot != null) return false
        if (root !in forcedRoots && resolvedRoot == root) return false
        forcedRoots.remove(root)
        runningRoot = root
        return true
    }

    @Synchronized
    fun finish(root: String): String? {
        check(runningRoot == root)
        val next = latestRoot?.takeIf { it != root || it in forcedRoots }
        // A different latest root must not consume a pending invalidation for this one.
        // Its next request must bypass the cached result even after this queue becomes idle.
        if (next != null) forcedRoots.remove(next)
        runningRoot = next
        return next
    }
}

internal fun splitWatchedFiles(folder: Path, enumerate: (Path) -> List<Path> = { directory ->
    Files.list(directory).use { files -> files.filter { Files.isRegularFile(it) }.toList() }
}): List<Path> {
    if (!Files.isDirectory(folder)) return emptyList()
    return try {
        listOf(folder) + enumerate(folder)
    } catch (error: NoSuchFileException) {
        if (Files.notExists(folder)) emptyList() else throw error
    }
}

internal data class RuntimeFileStamp(val modified: FileTime, val size: Long, val identity: String?)

/** Compare every watched path, including additions/removals and replacement file identities. */
internal fun runtimeFileStamps(files: Collection<Path>): Map<Path, RuntimeFileStamp?> = files.associate { file ->
    file.toAbsolutePath().normalize() to try {
        val attributes = Files.readAttributes(file, BasicFileAttributes::class.java)
        RuntimeFileStamp(attributes.lastModifiedTime(), attributes.size(), attributes.fileKey()?.toString())
    } catch (_: NoSuchFileException) {
        null // A file removed after enumeration must differ from its last successful snapshot.
    }
}

data class LangNode(val value: String, val type: String)
data class LangEntry(val module: String, val key: String, val locales: Map<String, LangNode>)
data class FeatureTemplate(
    val name: String,
    val imagePath: Path,
    val bbox: IntArray,
    val width: Int,
    val height: Int,
    val sourceRoot: Path? = null,
    val referenceGeometry: SplitTemplateFormat.Geometry? = null,
    val sourceAnnotationId: Int? = null,
    val sourceAnnotationFile: Path? = null,
    val sourceAnnotationIndex: Int? = null,
)
data class EffectEntry(val id: String, val description: String, val category: String)

@Service(Service.Level.PROJECT)
class OkProjectDataService(private val project: Project) {
    private data class Snapshot(
        val modules: Map<String, Map<String, Map<String, LangNode>>>,
        val poDomains: Map<String, Map<String, Map<String, LangNode>>>,
        val features: Map<String, FeatureTemplate>,
        val effects: Map<String, EffectEntry>,
        val fileStamps: Map<Path, RuntimeFileStamp?>?,
        val settingsStamp: Long,
    )

    @Volatile
    private var snapshot = Snapshot(emptyMap(), emptyMap(), emptyMap(), emptyMap(), null, -1L)
    private val lastRefreshAttempt = AtomicLong(0L)
    private val splitLoadDiagnostics = ConcurrentHashMap<Path, String>()

    fun modules(): List<String> = current().modules.keys.sorted()

    fun keys(module: String): List<String> = current().modules[module]?.keys?.sorted().orEmpty()

    fun langEntry(module: String, key: String): LangEntry? {
        val values = current().modules[module]?.get(key)
            ?: current().modules[module]?.get(key.replace(Regex("\\s+"), ""))
            ?: return null
        return LangEntry(module, key, values)
    }

    fun poKeys(domain: String): List<String> = current().poDomains[domain]?.keys?.sorted().orEmpty()

    fun poEntry(domain: String, key: String): LangEntry? {
        val values = current().poDomains[domain]?.get(key)
            ?: current().poDomains[domain]?.get(key.replace(Regex("\\s+"), ""))
            ?: return null
        return LangEntry(domain, key, values)
    }

    fun features(): List<FeatureTemplate> = current().features.values.sortedBy { it.name }
    fun feature(name: String): FeatureTemplate? = current().features[name]

    private data class OkTemplateCocoResult(
        val imagePath: Path,
        val bbox: IntArray,
        val resolvedAt: Long,
    )

    private data class OkTemplateCocoKey(val root: Path, val templatesDir: String, val name: String)

    // 与 VSCode 版 findOkTemplateCocoEntry 对齐：从 ok_templates 素材库 COCO
    // 按模板名反查原图与原始 bbox，带 30 秒 TTL 缓存
    private val okTemplateCocoCache = ConcurrentHashMap<OkTemplateCocoKey, OkTemplateCocoResult>()
    private val okTemplateCocoMissCache = ConcurrentHashMap<OkTemplateCocoKey, Long>()

    fun findOkTemplateCocoEntry(name: String): RuntimeTemplateSources.OriginalTemplate? {
        val root = rootPath()?.toAbsolutePath()?.normalize() ?: return null
        val directory = settings().okTemplatesDirectory()
        val runtime = feature(name)
        val sources = listOf(root, root.resolve("ok_tasks"))
        if (runtime?.referenceGeometry != null) {
            // Publishing main authoring data to ok_tasks/assets does not move the original.
            return RuntimeTemplateSources.originalForSplit(runtime, listOf(
                root.resolve(directory).resolve("coco_annotations.json"),
                root.resolve("ok_tasks").resolve(Paths.get(directory).fileName).resolve("coco_annotations.json"),
            ))
        }
        for (sourceRoot in sources) {
            val templatesDir = if (sourceRoot == root) directory else Paths.get(directory).fileName.toString()
            val key = OkTemplateCocoKey(sourceRoot, templatesDir, name)
            okTemplateCocoCache[key]?.let { cached ->
                if (System.currentTimeMillis() - cached.resolvedAt < 30_000L && Files.isRegularFile(cached.imagePath)) {
                    return RuntimeTemplateSources.OriginalTemplate(cached.imagePath, cached.bbox)
                }
            }
            val miss = okTemplateCocoMissCache[key]
            if (miss != null && System.currentTimeMillis() - miss < 30_000L) continue
            val entry = RuntimeTemplateSources.original(name, sourceRoot, templatesDir)
            if (entry != null) {
                okTemplateCocoCache[key] = OkTemplateCocoResult(entry.first, entry.second, System.currentTimeMillis())
                okTemplateCocoMissCache.remove(key)
                return RuntimeTemplateSources.OriginalTemplate(entry.first, entry.second)
            }
            okTemplateCocoMissCache[key] = System.currentTimeMillis()
        }
        return null
    }
    fun effectIds(): List<String> = current().effects.keys.sorted()
    fun effect(id: String): EffectEntry? = current().effects[id]

    fun pick(entry: LangEntry, locale: String = currentLocale()): LangNode? {
        entry.locales[locale]?.let { return it }
        entry.locales["zh_CN"]?.let { return it }
        for (candidate in LOCALE_ORDER) entry.locales[candidate]?.let { return it }
        return entry.locales.values.firstOrNull()
    }

    fun currentLocale(): String {
        val configured = settings().displayLocale()
        if (configured != "auto") return configured
        // auto 跟随 **IDE 显示语言**（对齐 VS Code 的 vscode.env.language 语义），
        // 不是 JVM 默认 locale —— 英文系统装中文 IDE 时两者不同，跟随 OS 会显示错语言。
        val locale = DynamicBundle.getLocale().toLanguageTag().lowercase(Locale.ROOT)
        return when {
            locale.startsWith("zh-tw") || locale.startsWith("zh-hant") -> "zh_TW"
            locale.startsWith("zh") -> "zh_CN"
            locale.startsWith("ja") -> "ja_JP"
            locale.startsWith("ko") -> "ko_KR"
            locale.startsWith("es") -> "es_ES"
            else -> "en_US"
        }
    }

    fun rootPath(): Path? = ScreenshotCapture.detectProjectDir(project)
        .takeIf { it.isNotBlank() }?.let(Paths::get)

    /* ---------------- 运行时模板库路径（config.py 的 coco_feature_json） ---------------- */

    /** 探到的 `coco_feature_json` + 它是为哪个项目根探的（换项目要重探）。 */
    @Volatile
    private var probedWindow: Pair<String, WindowConfig?>? = null

    /** 合并并发探测；配置变更发生于探测期间时，完成后仍会重探一次。 */
    private val cocoProbes = ConfigProbeQueue()

    /**
     * 运行时模板库的候选计划（同步）。
     *
     * 取值链：**项目约定文件 `templates.cocoAnnotations` > `config.py` 的
     * `template_matching.coco_feature_json` > 依次探测两个候选（改动前的行为）**。
     * 见 [CocoFeaturePath]。
     */
    fun cocoFeaturePlan(): CocoFeaturePath.Plan {
        val root = rootPath()?.toString().orEmpty()
        // 第一次问的时候顺手在后台补齐（见 [ensureCocoFeatureProbed]）——
        // 这是唯一能既保持同步、又拿到异步探针结果的形状。
        ensureCocoFeatureProbed()
        val declared = ProjectConventionConfig.getInstance(project).load().templates.cocoAnnotationsOrNull()
        val fromPy = probedWindow?.takeIf { it.first == root }?.second?.cocoFeatureJson
        return CocoFeaturePath.plan(root, declared, fromPy)
    }

    /** 运行时模板库实际要扫描的文件（已按存在性过滤）。 */
    fun cocoFeatureFiles(): List<Path> =
        CocoFeaturePath.effectiveFiles(cocoFeaturePlan()) { it.toFile().isFile }

    /**
     * 运行时模板库的**所有**候选相对路径（含首选与探测候选），用于监听与变更归属判定。
     * 不按存在性过滤 —— 要覆盖"文件还没创建"的情况。
     */
    fun cocoFeatureRelPaths(): List<String> =
        CocoFeaturePath.relPaths(cocoFeaturePlan(), rootPath()?.toString().orEmpty())

    private fun runtimeTemplateSources(root: Path): List<RuntimeTemplateSources.Source> {
        val files = cocoFeatureFiles()
        val probe = probedWindow?.takeIf { it.first == root.toString() }
        val config = probe?.second
        return RuntimeTemplateSources.resolve(root, files, config?.templateFolder, config?.templateFolderDeclared == true,
            // A completed null result is unknown; only the initial pending probe may use the default.
            cocoFeaturePlan().preferred, folderResolved = probe == null || config?.templateFolderResolved == true)
    }

    fun splitTemplateFolders(): List<Path> {
        val root = rootPath() ?: return emptyList()
        return runtimeTemplateSources(root).mapNotNull { it.splitFolder }
    }

    /**
     * 按需在后台探测 `config.py` 的 `template_matching.coco_feature_json`。
     *
     * **为什么是"懒探测 + 后台补齐"**：值来自一次 Python 子进程调用（百毫秒级），
     * 而消费点（快照构建、变更归属判定）都是**同步**的 —— 不可能在那里 await。
     * 所以第一次问的时候按"没声明"返回（退回两个惯例位置 = 改动前的行为），
     * 同时后台拉起一次探测；探到之后作废快照并广播，下一次访问就用真实路径。
     *
     * 最坏情况只是"第一次拿到的是兜底路径"，不会坏掉 —— 这正是它能做成纯增量的原因。
     * 同项目根探过就不再探（[force] 用于 `config.py` 变化与设置变化）。
     */
    fun ensureCocoFeatureProbed(force: Boolean = false) {
        val root = rootPath()?.toString().orEmpty()
        if (root.isBlank()) return
        if (cocoProbes.request(root, force, probedWindow?.first)) startCocoFeatureProbe(root)
    }

    private fun startCocoFeatureProbe(root: String, probe: (String) -> WindowConfig? = { projectRoot ->
        val pythonPath = ScreenshotCapture.detectPythonPath(projectRoot, project)
        ScreenshotCapture(project).probeWindowConfig(projectRoot, pythonPath)
    }): CompletableFuture<WindowConfig?> =
        CompletableFuture.supplyAsync {
            runCatching { probe(root) }.getOrNull()
        }.whenComplete { config, _ ->
            val currentRoot = !project.isDisposed && rootPath()?.toString() == root
            if (currentRoot) probedWindow = root to config
            val nextRoot = cocoProbes.finish(root)
            if (project.isDisposed) return@whenComplete
            if (currentRoot) {
                // Only a result for the current project root can replace its cache or trigger a refresh.
                invalidate()
                UIUtil.invokeLaterIfNeeded {
                    if (!project.isDisposed && rootPath()?.toString() == root) {
                        project.messageBus.syncPublisher(OkDataChangeService.TOPIC).dataChanged()
                    }
                }
            }
            if (nextRoot != null) startCocoFeatureProbe(nextRoot)
        }

    @Synchronized
    fun refresh(force: Boolean = false) {
        val root = rootPath() ?: return
        val settings = settings()
        val allFiles = watchedFiles(root, settings)
        val fileStamps = runtimeFileStamps(allFiles)
        val settingsStamp = settings.stateModificationCount
        if (!force && fileStamps == snapshot.fileStamps && settingsStamp == snapshot.settingsStamp) return

        val modules = loadLangModules(root.resolve(settings.langDirectory()))
        val po = if (settings.enablePoData()) {
            loadPoDomains(root.resolve(settings.poDirectory()), settings.poDomains().toSet())
        } else {
            emptyMap()
        }
        val features = loadFeatures(root)
        val effects = loadEffects(resolve(root, settings.effectsFile()))
        snapshot = Snapshot(modules, po, features, effects, fileStamps, settingsStamp)
    }

    @Synchronized
    fun invalidate() {
        okTemplateCocoCache.clear()
        okTemplateCocoMissCache.clear()
        snapshot = snapshot.copy(fileStamps = null)
    }

    private fun current(): Snapshot {
        // 与 VSCode 版的 ACCESSOR_SCAN_INTERVAL_MS 对齐：补全/提示/hover 每次访问都会走到这里，
        // 300ms 节流避免每个按键触发一轮全量目录遍历。
        val now = System.currentTimeMillis()
        val last = lastRefreshAttempt.get()
        if (snapshot.fileStamps != null && now - last < SCAN_THROTTLE_MS) return snapshot
        if (lastRefreshAttempt.compareAndSet(last, now)) refresh()
        return snapshot
    }

    private fun settings(): OkScriptToolkitSettings = OkScriptToolkitSettings.getInstance(project)

    private fun resolve(root: Path, value: String): Path {
        val candidate = Paths.get(value)
        return if (candidate.isAbsolute) candidate else root.resolve(candidate)
    }

    private fun watchedFiles(root: Path, settings: OkScriptToolkitSettings): List<Path> {
        val files = mutableListOf<Path>()
        collectFiles(root.resolve(settings.langDirectory()), files) { it.toString().endsWith(".json", true) }
        collectFiles(root.resolve(settings.poDirectory()), files) { it.toString().endsWith(".po", true) }
        // 运行时模板库路径可配（项目约定 → config.py → 两个惯例位置），不能写死。
        for (coco in runtimeTemplateSources(root).flatMap { it.cocoFiles } + resolve(root, settings.effectsFile())) {
            if (coco.isRegularFile()) files.add(coco)
        }
        for (folder in splitTemplateFolders()) {
            files.addAll(splitWatchedFiles(folder)) // Include the directory stamp for add/remove events.
        }
        return files
    }

    private fun collectFiles(dir: Path, out: MutableList<Path>, accept: (Path) -> Boolean) {
        if (!dir.isDirectory()) return
        Files.walk(dir).use { stream -> stream.filter { it.isRegularFile() && accept(it) }.forEach(out::add) }
    }

    private fun loadLangModules(dir: Path): Map<String, Map<String, Map<String, LangNode>>> {
        if (!dir.isDirectory()) return emptyMap()
        val result = linkedMapOf<String, Map<String, Map<String, LangNode>>>()
        Files.list(dir).use { files ->
            files.filter { it.isRegularFile() && it.toString().endsWith(".json", true) }
                .sorted()
                .forEach { file ->
                    runCatching {
                        result[file.name.substringBeforeLast('.')] = parseLangJson(JSON.readTree(file.toFile()))
                    }
                }
        }
        return result
    }

    private fun parseLangJson(root: JsonNode): Map<String, Map<String, LangNode>> {
        if (!root.isObject) return emptyMap()
        val result = linkedMapOf<String, Map<String, LangNode>>()
        root.forEachField { key, localesNode ->
            if (!localesNode.isObject) return@forEachField
            val locales = linkedMapOf<String, LangNode>()
            localesNode.forEachField { locale, node ->
                when {
                    node.path("string").isTextual -> locales[locale] = LangNode(node.path("string").asText(), "string")
                    node.path("pattern").isTextual -> locales[locale] = LangNode(node.path("pattern").asText(), "pattern")
                }
            }
            if (locales.isNotEmpty()) result[key] = locales
        }
        return result
    }

    private fun loadPoDomains(
        root: Path,
        acceptedDomains: Set<String>,
    ): Map<String, Map<String, Map<String, LangNode>>> {
        if (!root.isDirectory()) return emptyMap()
        val result = linkedMapOf<String, MutableMap<String, MutableMap<String, LangNode>>>()
        Files.list(root).use { locales ->
            locales.filter(Path::isDirectory).forEach { localeDir ->
                val messageDir = localeDir.resolve("LC_MESSAGES")
                if (!messageDir.isDirectory()) return@forEach
                Files.list(messageDir).use { files ->
                    files.filter { it.isRegularFile() && it.toString().endsWith(".po", true) }
                        .forEach { file ->
                            val domain = file.name.substringBeforeLast('.')
                            if (domain !in acceptedDomains) return@forEach
                            val domainMap = result.getOrPut(domain) { linkedMapOf() }
                            parsePo(file.readText(StandardCharsets.UTF_8)).forEach { (msgid, msgstr) ->
                                val value = msgstr.ifEmpty { msgid }
                                for (key in spacedKeys(msgid)) {
                                    domainMap.getOrPut(key) { linkedMapOf() }[localeDir.name] = LangNode(value, "string")
                                }
                            }
                        }
                }
            }
        }
        return result
    }

    private fun loadFeatures(root: Path): Map<String, FeatureTemplate> {
        val failures = linkedMapOf<Path, Throwable>()
        val features = RuntimeTemplateSources.load(runtimeTemplateSources(root)) { folder, error ->
            failures[folder.toAbsolutePath().normalize()] = error
        }
        splitLoadDiagnostics.keys.removeIf { it !in failures }
        for ((folder, error) in failures) {
            val reason = error.message ?: error.javaClass.simpleName
            if (splitLoadDiagnostics.put(folder, reason) == reason) continue
            LOG.warn("Could not load Split templates from $folder", error)
            UIUtil.invokeLaterIfNeeded {
                if (!project.isDisposed && splitLoadDiagnostics[folder] == reason) {
                    NotificationGroupManager.getInstance().getNotificationGroup("okScriptToolkit")
                        .createNotification(OkScriptToolkitBundle.message("templateAsset.splitLoadFailed", folder, reason),
                            NotificationType.WARNING).notify(project)
                }
            }
        }
        return features
    }

    private fun loadEffects(file: Path): Map<String, EffectEntry> {
        if (!file.isRegularFile()) return emptyMap()
        return parseEffects(file.readText(StandardCharsets.UTF_8))
    }

    companion object {
        private val LOG = Logger.getInstance(OkProjectDataService::class.java)
        private val MSGSTR_PLURAL_OTHER = Regex("^msgstr\\[[1-9]\\d*]\\s*\"")

        /**
         * Parses GNU gettext `.po` entries aligned with `ok-script` runtime semantics:
         * - Skips `#, fuzzy` entries (which `msgfmt` omits from compiled `.mo` catalogs).
         * - Isolates `msgctxt` and `msgid_plural` sections so multiline continuations never pollute `msgid`.
         * - Captures `msgstr[0]` for plural entries while ignoring `msgstr[1..N]`.
         * - Accumulates escaped bytes across quoted strings before decoding each UTF-8 field.
         */
        fun parsePo(text: String): List<Pair<String, String>> {
            val entries = mutableListOf<Pair<String, String>>()
            var msgid: ByteArrayOutputStream? = null
            var msgstr: ByteArrayOutputStream? = null
            var section = ""
            var fuzzy = false

            fun flush() {
                val id = msgid?.toString(StandardCharsets.UTF_8)
                val value = msgstr?.toString(StandardCharsets.UTF_8)
                if (!fuzzy && !id.isNullOrEmpty()) {
                    entries += id to (value ?: "")
                }
                msgid = null
                msgstr = null
                section = ""
                fuzzy = false
            }

            text.lineSequence().forEach { raw ->
                val line = raw.trim()
                // PO whitespace does not end an entry or detach its flags/continuations.
                if (line.isEmpty()) return@forEach
                if (line.startsWith("#~")) {
                    // Obsolete entries may have ordinary #, fuzzy flags before them.
                    // Consume those flags with the discarded entry, not the next live one.
                    flush()
                    return@forEach
                }
                if (line.startsWith('#')) {
                    // Ordinary comments may separate fields or quoted continuations.
                    if (line.startsWith("#,")) {
                        if (msgid != null && msgstr != null) flush()
                        val flags = line.removePrefix("#,").split(',').map { it.trim() }
                        if ("fuzzy" in flags) fuzzy = true
                    }
                    return@forEach
                }
                when {
                    line.startsWith("msgctxt ") -> {
                        if (msgid != null) flush()
                        section = "msgctxt"
                    }
                    line.startsWith("msgid ") -> {
                        if (msgid != null && section != "msgctxt") flush()
                        msgid = ByteArrayOutputStream().apply { write(unquotePoBytes(line.removePrefix("msgid "))) }
                        msgstr = null
                        section = "msgid"
                    }
                    line.startsWith("msgid_plural ") -> {
                        section = "msgid_plural"
                    }
                    line.startsWith("msgstr ") -> {
                        msgstr = ByteArrayOutputStream().apply { write(unquotePoBytes(line.removePrefix("msgstr "))) }
                        section = "msgstr"
                    }
                    line.startsWith("msgstr[0]") -> {
                        val rest = line.removePrefix("msgstr[0]").trimStart()
                        if (rest.startsWith('"')) {
                            msgstr = ByteArrayOutputStream().apply { write(unquotePoBytes(rest)) }
                            section = "msgstr[0]"
                        }
                    }
                    MSGSTR_PLURAL_OTHER.containsMatchIn(line) -> {
                        section = "msgstr_other"
                    }
                    line.startsWith('"') -> {
                        val value = unquotePoBytes(line)
                        if (section == "msgstr" || section == "msgstr[0]") {
                            msgstr?.write(value)
                        } else if (section == "msgid") {
                            msgid?.write(value)
                        }
                    }
                }
            }
            if (msgid != null) flush()
            return entries
        }

        fun parseEffects(text: String): Map<String, EffectEntry> {
            val members = linkedMapOf<String, Pair<String, String>>()
            val descriptions = linkedMapOf<String, String>()
            var category = ""
            text.lineSequence().forEach { raw ->
                val line = raw.trim()
                Regex("^#\\s*(.+?)\\s*$").matchEntire(line)?.let { match ->
                    val candidate = match.groupValues[1].trim()
                    if (candidate.isNotBlank() && !candidate.contains('。') && candidate != "效果类型" && !candidate.startsWith("效果ID系统")) {
                        category = candidate
                    }
                    return@forEach
                }
                Regex("^([A-Z][A-Z0-9_]*)\\s*=\\s*\"([A-Z0-9_]+)\"\\s*(?:#.*)?$")
                    .matchEntire(line)
                    ?.takeIf { category.isNotBlank() }
                    ?.let { members[it.groupValues[1]] = it.groupValues[2] to category }
                Regex("^EffectType\\.([A-Z][A-Z0-9_]*)\\s*:\\s*\"([^\"]*)\",?\\s*$")
                    .matchEntire(line)
                    ?.let { descriptions[it.groupValues[1]] = it.groupValues[2] }
            }
            return members.mapNotNull { (name, member) ->
                val description = descriptions[name] ?: return@mapNotNull null
                member.first to EffectEntry(member.first, description, member.second)
            }.toMap(linkedMapOf())
        }

        private fun spacedKeys(value: String): List<String> {
            val noSpaces = value.replace(Regex("\\s+"), "")
            return if (noSpaces.isNotEmpty() && noSpaces != value) listOf(value, noSpaces) else listOf(value)
        }

        internal fun unquotePo(value: String): String = String(unquotePoBytes(value), StandardCharsets.UTF_8)

        private fun unquotePoBytes(value: String): ByteArray {
            val text = value.trim()
            if (text.length < 2 || text.first() != '"') return byteArrayOf()
            val out = ByteArrayOutputStream()
            var i = 0
            while (i < text.length) {
                while (i < text.length && text[i].isWhitespace()) i++
                if (i >= text.length) break
                if (text[i] != '"') break
                i++
                var closed = false
                while (i < text.length) {
                    val ch = text[i]
                    if (ch == '"') {
                        i++
                        closed = true
                        break
                    }
                    if (ch == '\\') {
                        if (i + 1 >= text.length) return byteArrayOf()
                        i++
                        when (val esc = text[i]) {
                            'n' -> { out.write('\n'.code); i++ }
                            't' -> { out.write('\t'.code); i++ }
                            'r' -> { out.write('\r'.code); i++ }
                            '"' -> { out.write('"'.code); i++ }
                            '\\' -> { out.write('\\'.code); i++ }
                            'a' -> { out.write(7); i++ }
                            'b' -> { out.write(8); i++ }
                            'f' -> { out.write(12); i++ }
                            'v' -> { out.write(11); i++ }
                            in '0'..'7' -> {
                                var end = i + 1
                                while (end < minOf(i + 3, text.length) && text[end] in '0'..'7') end++
                                out.write(text.substring(i, end).toInt(8))
                                i = end
                            }
                            'x' -> {
                                var end = i + 1
                                var byteValue = 0
                                while (end < text.length && text[end].isHexDigit()) {
                                    byteValue = ((byteValue shl 4) or text[end].digitToInt(16)) and 0xff
                                    end++
                                }
                                if (end > i + 1) {
                                    out.write(byteValue)
                                    i = end
                                } else {
                                    out.write(esc.code)
                                    i++
                                }
                            }
                            else -> { out.write(esc.toString().toByteArray(StandardCharsets.UTF_8)); i++ }
                        }
                    } else {
                        val start = i
                        while (i < text.length && text[i] != '"' && text[i] != '\\') i++
                        out.write(text.substring(start, i).toByteArray(StandardCharsets.UTF_8))
                    }
                }
                if (!closed) return byteArrayOf()
            }
            return out.toByteArray()
        }

        private fun Char.isHexDigit(): Boolean =
            this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'
    }
}
