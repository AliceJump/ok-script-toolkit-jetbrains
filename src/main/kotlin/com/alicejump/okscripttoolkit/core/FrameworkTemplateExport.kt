package com.alicejump.okscripttoolkit.core

import com.alicejump.okscripttoolkit.OkScriptToolkitBundle
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.node.ObjectNode
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.security.MessageDigest

/** Only private staging directories cross this boundary; publication stays in the host transaction. */
data class TemplateRenderRequest(
    val format: TemplateExportFormat,
    val sourceDirectory: Path,
    val outputDirectory: Path,
    val data: ObjectNode,
    val previousCoco: String? = null,
    val sourceHashes: Map<String, String> = emptyMap(),
)

fun interface TemplateRenderer {
    fun render(request: TemplateRenderRequest): List<String>
}

/** Calls the selected project's installed framework, without importing project configuration. */
internal object FrameworkTemplateExport {
    private val json = ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)

    fun render(project: Project, projectDirectory: String, request: TemplateRenderRequest): List<String> {
        val python = ScreenshotCapture.detectPythonPath(projectDirectory, project)
        val script = Path.of(PythonScriptLocator.findScriptDir(), "export_templates.py")
        return run(request) { requestFile ->
            PythonScriptRunner(project).runSync(
                python, script.toString(), listOf("--request", requestFile.toString()), File(projectDirectory),
                timeoutMs = 300_000,
                checkCancelled = { ProgressManager.checkCanceled() },
            )
        }
    }

    internal fun run(request: TemplateRenderRequest, execute: (Path) -> ScriptProcessOutput): List<String> {
        val output = request.outputDirectory.toAbsolutePath().normalize()
        require(!Files.exists(output, NOFOLLOW_LINKS) ||
            (Files.isDirectory(output, NOFOLLOW_LINKS) && Files.list(output).use { it.findAny().isEmpty })) {
            OkScriptToolkitBundle.message("templateAsset.nativeOutputInvalid")
        }
        Files.createDirectories(output.parent)
        val requestFile = Files.createTempFile(output.parent, ".ok-toolkit-native-", ".json")
        try {
            val body = json.createObjectNode()
            body.put("format", request.format.name.lowercase(java.util.Locale.ROOT))
            body.put("sourceDirectory", request.sourceDirectory.toAbsolutePath().normalize().toString())
            body.put("outputDirectory", output.toString())
            body.set<JsonNode>("data", request.data)
            if (request.previousCoco != null) body.put("previousCoco", request.previousCoco)
            body.set<JsonNode>("sourceHashes", json.valueToTree(request.sourceHashes))
            json.writeValue(requestFile.toFile(), body)
            val result = execute(requestFile)
            val reply = runCatching { json.readTree(result.stdout) }.getOrNull()
            if (result.isTimeout || result.exitCode != 0 || reply?.path("success")?.asBoolean() != true) {
                val details = reply?.path("error")?.asText()?.takeIf(String::isNotBlank)
                    ?: result.stderr.trim().ifBlank { result.stdout.trim() }.ifBlank {
                        if (result.isTimeout) "timeout" else "exit ${result.exitCode}"
                    }
                error(OkScriptToolkitBundle.message("templateAsset.nativeExportFailed", details))
            }
            require(reply.path("format").asText() == request.format.name.lowercase(java.util.Locale.ROOT) &&
                reply.path("files").isArray && reply.path("files").all(JsonNode::isTextual)) {
                OkScriptToolkitBundle.message("templateAsset.nativeOutputInvalid")
            }
            return validateTemplateRenderOutput(request, reply.path("files").map(JsonNode::asText))
        } finally {
            Files.deleteIfExists(requestFile)
        }
    }
}

internal fun validateTemplateRenderOutput(request: TemplateRenderRequest, files: List<String>): List<String> {
    val root = request.outputDirectory.toAbsolutePath().normalize()
    val valid = Files.isDirectory(root, NOFOLLOW_LINKS) && files.distinct().size == files.size && files.all { name ->
        val path = Path.of(name)
        val allowed = when (request.format) {
            TemplateExportFormat.SPLIT -> path.nameCount == 1 && SplitTemplateFormat.parse(name) != null
            TemplateExportFormat.PACKED -> name == "coco_annotations.json" ||
                (path.nameCount == 2 && path.getName(0).toString() == "images" && name.endsWith(".png"))
        }
        allowed && !path.isAbsolute && path.normalize() == path &&
            Files.isRegularFile(root.resolve(path), NOFOLLOW_LINKS)
    }
    require(valid) { OkScriptToolkitBundle.message("templateAsset.nativeOutputInvalid") }
    val actual = Files.walk(root).use { paths ->
        paths.filter { it != root && !Files.isDirectory(it, NOFOLLOW_LINKS) }
            .map { root.relativize(it).toString().replace('\\', '/') }.sorted().toList()
    }
    require(actual == files.sorted() &&
        (request.format != TemplateExportFormat.PACKED || "coco_annotations.json" in files)) {
        OkScriptToolkitBundle.message("templateAsset.nativeOutputInvalid")
    }
    return files
}

internal fun templateSourceHash(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

/** Native Packed records keep source IDs, so several records may refer to the same page. */
internal fun readNativePackedData(output: Path, files: List<String>, expected: CocoData): CocoData {
    val text = Files.readString(output.resolve("coco_annotations.json"))
    val parsed = runCatching { parseCocoText(text, allowSharedImageFiles = true) }.getOrNull()
    require(parsed != null && parsed.errors.isEmpty()) { OkScriptToolkitBundle.message("templateAsset.nativeOutputInvalid") }
    val data = parsed.data
    val expectedImages = expected.annotations.map { it.imageId }.toSet()
    val expectedCategories = expected.annotations.map { it.categoryId }.toSet()
    require(data.images.map { it.id }.toSet() == expectedImages &&
        data.annotations.associate { it.id to (it.imageId to it.categoryId) } ==
            expected.annotations.associate { it.id to (it.imageId to it.categoryId) } &&
        data.categories.filter { it.id in expectedCategories }.associate { it.id to it.name } ==
            expected.categories.filter { it.id in expectedCategories }.associate { it.id to it.name }) {
        OkScriptToolkitBundle.message("templateAsset.nativeOutputInvalid")
    }
    val referencedFiles = data.images.map { it.fileName }.toSet()
    require(referencedFiles == files.filter { it != "coco_annotations.json" }.toSet()) {
        OkScriptToolkitBundle.message("templateAsset.nativeOutputInvalid")
    }
    for ((file, records) in data.images.groupBy { it.fileName }) {
        val path = output.resolve(file)
        val snapshot = readTemplateFileSnapshot(path)
        val revision = requireNotNull(snapshot.revision as? TemplateFileRevision.Present) { OkScriptToolkitBundle.message("templateAsset.nativeOutputInvalid") }
        val size = templateImageValidation.dimensions(path, snapshot.bytes, revision.sha256, requirePng = true)
        require(records.all { it.width == size.width && it.height == size.height }) {
            OkScriptToolkitBundle.message("templateAsset.nativeOutputInvalid")
        }
    }
    return data
}

/** Keep accepted source fields and decimal bboxes while overlaying actual in-memory edits. */
internal fun frameworkExportData(data: CocoData, sourceText: String?): ObjectNode {
    val json = ObjectMapper()
    val current = CocoAnnotationData.serializeCoco(data)
    val source = sourceText?.let { runCatching { json.readTree(it) as? ObjectNode }.getOrNull() }
        ?: return current
    val normalized = runCatching {
        CocoAnnotationData.serializeCoco(CocoAnnotationData.parseCoco(source))
    }.getOrNull() ?: return current
    val result = source.deepCopy()
    for (name in listOf("images", "categories", "annotations")) {
        val oldRows = source.path(name).associateBy { it.path("id").asInt() }
        val normalizedRows = normalized.path(name).associateBy { it.path("id").asInt() }
        val rows = json.createArrayNode()
        for (row in current.path(name)) {
            val id = row.path("id").asInt()
            val old = oldRows[id] as? ObjectNode
            val oldNormalized = normalizedRows[id]
            val merged = old?.deepCopy() ?: json.createObjectNode()
            val referenceChanged = name == "annotations" && old != null &&
                (old.path("category_id") != row.path("category_id") || old.path("image_id") != row.path("image_id"))
            for (key in row.fieldNames()) {
                val value = row.get(key)
                if (old == null || oldNormalized?.get(key) != value || (referenceChanged && key == "bbox")) {
                    merged.set<JsonNode>(key, value)
                }
            }
            rows.add(merged)
        }
        result.set<JsonNode>(name, rows)
    }
    return result
}
