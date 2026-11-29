package com.alicejump.okscripttoolkit.core

import com.alicejump.okscripttoolkit.OkScriptToolkitBundle
import com.fasterxml.jackson.databind.ObjectMapper
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.Locale
import javax.imageio.ImageIO

enum class TemplateExportFormat { PACKED, SPLIT }

/** Per-export operations keep fault injection local while exercising the complete export transaction. */
internal data class SplitTemplateFileOperations(
    val commit: (TemplateFileMove, Path) -> Unit = { move, workspace -> commitTemplateFile(move, workspace) },
    val rollback: (TemplateFileMove, Path) -> TemplateRollbackCapture? = { move, workspace -> rollbackTemplateFile(move, workspace) },
    val readExistingRevision: (Path) -> TemplateFileRevision = ::readTemplateFileRevision,
    val sameExistingFile: (Path, Path) -> Boolean = Files::isSameFile,
)

/** Both formats share the same destination and optional enum, so only one may publish at a time. */
internal object TemplateExportLocks {
    private val active = mutableSetOf<Path>()

    fun <T> withResources(target: Path, enumFile: Path? = null, additionalResources: List<Path> = emptyList(), action: () -> T): T {
        val keys = (listOfNotNull(target, enumFile) + additionalResources).map(::resolveTemplatePhysicalPath).distinct().sortedBy { it.toString() }
        synchronized(active) {
            val busy = keys.firstOrNull { key -> active.any { held -> key.startsWith(held) || held.startsWith(key) } }
            if (busy != null) error(message("templateAsset.exportBusy", busy))
            active.addAll(keys)
        }
        try { return action() } finally { synchronized(active) { active.removeAll(keys.toSet()) } }
    }
}

/** Geometry is parsed from the right, so the feature identity is never rewritten. */
object SplitTemplateFormat {
    data class Geometry(val name: String, val referenceWidth: Int, val referenceHeight: Int, val x: Int, val y: Int)

    private val pattern = Regex("(.+)_([0-9]+)x([0-9]+)_([0-9]+)_([0-9]+)\\.png", RegexOption.DOT_MATCHES_ALL)
    private val invalid = Regex("[<>:\"/\\\\|?*\\x00-\\x1f]")
    private val reserved = Regex("(CON|PRN|AUX|NUL|COM[1-9¹²³]|LPT[1-9¹²³])", RegexOption.IGNORE_CASE)

    fun parse(filename: String): Geometry? {
        val match = pattern.matchEntire(filename) ?: return null
        if (invalid.containsMatchIn(filename) || reserved.matches(filename.substringBefore('.'))) return null
        val values = match.groupValues.drop(2).map { it.toIntOrNull() ?: return null }
        val (width, height, x, y) = values
        if (width <= 0 || height <= 0 || x >= width || y >= height) return null
        return Geometry(match.groupValues[1], width, height, x, y)
    }

    /** Python str.casefold, including folds such as ß -> ss and final sigma -> sigma. */
    fun caseFold(value: String): String = buildString {
        value.codePoints().forEach { code ->
            val character = String(Character.toChars(code))
            append(when (code) {
                0x0131 -> character
                0x1e9e -> "ss"
                in 0x13a0..0x13ff, in 0xab70..0xabbf -> character.uppercase(Locale.ROOT)
                else -> character.uppercase(Locale.ROOT).lowercase(Locale.ROOT)
            })
        }
    }

    fun filename(name: String, width: Int, height: Int, x: Int, y: Int): String {
        val result = "${name}_${width}x${height}_${x}_${y}.png"
        require(parse(result) != null) { message("templateAsset.splitInvalidName", name) }
        return result
    }
}

/** Native ok-script Split output, staged before any published file is replaced. */
object SplitTemplateExport {
    fun export(
        data: CocoData,
        sourceFolder: Path,
        targetFolder: Path,
        sourceText: String? = null,
        enumFile: Path? = null,
        writeEnum: ((Path, List<String>) -> Unit)? = null,
        onProgress: (Int, Int) -> Unit = { _, _ -> },
    ): Unit = export(data, sourceFolder, targetFolder, sourceText, enumFile, writeEnum, expectedEnumRevision = null, onProgress = onProgress)

    fun export(
        data: CocoData,
        sourceFolder: Path,
        targetFolder: Path,
        sourceText: String? = null,
        enumFile: Path? = null,
        writeEnum: ((Path, List<String>) -> Unit)? = null,
        expectedEnumRevision: TemplateFileRevision?,
        beforeCommit: () -> Unit = {},
        onProgress: (Int, Int) -> Unit = { _, _ -> },
    ): Unit = export(data, sourceFolder, targetFolder, sourceText, enumFile, writeEnum, expectedEnumRevision,
        beforeCommit, onProgress, SplitTemplateFileOperations())

    internal fun export(
        data: CocoData,
        sourceFolder: Path,
        targetFolder: Path,
        sourceText: String? = null,
        enumFile: Path? = null,
        writeEnum: ((Path, List<String>) -> Unit)? = null,
        expectedEnumRevision: TemplateFileRevision?,
        beforeCommit: () -> Unit = {},
        onProgress: (Int, Int) -> Unit = { _, _ -> },
        fileOperations: SplitTemplateFileOperations,
    ): Unit = TemplateExportLocks.withResources(targetFolder, enumFile, listOf(targetFolder.resolve("templates"))) {
        val source = resolveTemplatePhysicalPath(sourceFolder)
        val output = resolveTemplatePhysicalPath(targetFolder.resolve("templates"))
        require(!output.startsWith(source) && !source.startsWith(output)) {
            message("templateAsset.splitSourceOverlap")
        }
        val enumTarget = enumFile?.let(::resolveTemplatePhysicalPath)
        require(enumTarget == null || (!enumTarget.startsWith(output) && !output.startsWith(enumTarget) && !enumTarget.startsWith(source))) {
            message("templateAsset.splitEnumPathInvalid")
        }
        val existing = existingFiles(output)
        val existingRevisions = existing.associateWith { readTemplateFileRevision(output.resolve(it)) }
        val originalEnumRevision = if (enumTarget != null && writeEnum != null) expectedEnumRevision ?: readTemplateFileRevision(enumTarget) else null
        if (enumTarget != null && originalEnumRevision != null) requireEnumRevision(enumTarget, originalEnumRevision)
        val rawBoxes = sourceBboxes(sourceText, data)
        val images = data.images.associateBy { it.id }
        val categories = data.categories.associate { it.id to it.name }
        onProgress(0, data.annotations.size)
        Files.createDirectories(output)
        val stage = Files.createTempDirectory(output, ".ok-toolkit-split-")
        var enumStage: Path? = null
        var preserve = false
        val workspaces = linkedMapOf<Path, Path>()
        val moves = mutableListOf<TemplateFileMove>()
        try {
            val rendered = Files.createDirectory(stage.resolve("new"))
            val seen = linkedMapOf<String, String>()
            val folded = mutableSetOf<String>()
            var previousSource: Path? = null
            var previousImage: BufferedImage? = null
            for ((index, annotation) in data.annotations.withIndex()) {
                onProgress(index, data.annotations.size)
                val info = images[annotation.imageId] ?: error(message("templateAsset.sourceInvalid"))
                val name = categories[annotation.categoryId] ?: error(message("templateAsset.sourceInvalid"))
                val imagePath = sourceFolder.resolve(info.fileName).normalize()
                require(isPathInsideRoot(sourceFolder.toString(), imagePath.toString())) { message("templateAsset.splitSourceOverlap") }
                if (previousSource != imagePath) {
                    previousImage = try { ImageIO.read(imagePath.toFile()) } catch (error: java.io.IOException) {
                        throw IllegalStateException(message("templateAsset.splitReadImage", info.fileName), error)
                    } ?: error(message("templateAsset.splitReadImage", info.fileName))
                    previousSource = imagePath
                }
                val image = checkNotNull(previousImage)
                val bbox = rawBoxes[annotation.id] ?: annotation.bbox.map(Int::toDouble)
                require(bbox.size == 4 && bbox.all(Double::isFinite)) { message("templateAsset.splitInvalidGeometry", name) }
                // Math.rint matches Python round's ties-to-even rule; round the endpoints.
                val coordinates = listOf(bbox[0], bbox[1], bbox[0] + bbox[2], bbox[1] + bbox[3]).map(Math::rint)
                require(coordinates.all { it.isFinite() && it >= 0 && it <= Int.MAX_VALUE }) {
                    message("templateAsset.splitInvalidGeometry", name)
                }
                val (x1, y1, x2, y2) = coordinates.map(Double::toInt)
                require(name.isNotEmpty() && x2 > x1 && y2 > y1 && x2 <= image.width && y2 <= image.height) {
                    message("templateAsset.splitInvalidGeometry", name)
                }
                val filename = SplitTemplateFormat.filename(name, image.width, image.height, x1, y1)
                val crop = BufferedImage(x2 - x1, y2 - y1, BufferedImage.TYPE_INT_RGB)
                for (y in 0 until crop.height) for (x in 0 until crop.width) {
                    crop.setRGB(x, y, if (name.startsWith("box_")) 0xffffff else image.getRGB(x + x1, y + y1))
                }
                val bytes = ByteArrayOutputStream().use { buffer ->
                    check(ImageIO.write(crop, "png", buffer)) { message("templateAsset.splitReadImage", info.fileName) }
                    buffer.toByteArray()
                }
                val prior = seen[name]
                if (prior != null) {
                    require(prior == filename && Files.readAllBytes(rendered.resolve(prior)).contentEquals(bytes)) {
                        message("templateAsset.splitDuplicate", name)
                    }
                } else {
                    require(folded.add(SplitTemplateFormat.caseFold(filename))) { message("templateAsset.splitCollision", name) }
                    require(!Files.isDirectory(output.resolve(filename), NOFOLLOW_LINKS)) { message("templateAsset.splitInvalidFile", filename) }
                    Files.write(rendered.resolve(filename), bytes)
                    seen[name] = filename
                }
            }
            var stagedEnum: Path? = null
            if (enumTarget != null && writeEnum != null) {
                require(!Files.exists(enumTarget, NOFOLLOW_LINKS) || Files.isRegularFile(enumTarget, NOFOLLOW_LINKS)) {
                    message("templateAsset.splitEnumPathInvalid")
                }
                Files.createDirectories(enumTarget.parent)
                enumStage = Files.createTempDirectory(enumTarget.parent, ".ok-toolkit-enum-")
                stagedEnum = enumStage.resolve("new").resolve(enumTarget.fileName)
                Files.createDirectories(stagedEnum.parent)
                writeEnum(stagedEnum, seen.keys.sorted())
            }
            onProgress(data.annotations.size, data.annotations.size)
            // Revalidate before committing in case another editor added an unrelated file.
            require(existingFiles(output) == existing) {
                message("templateAsset.splitOutputChanged")
            }
            Files.createDirectories(output)
            val changed = { IllegalStateException(message("templateAsset.splitOutputChanged")) }
            val newFiles = seen.values.toSet()
            val replacements = mutableMapOf<String, String>()
            for (filename in newFiles) {
                if (filename in existingRevisions) { replacements[filename] = filename; continue }
                val current = fileOperations.readExistingRevision(output.resolve(filename))
                if (current !is TemplateFileRevision.Present) continue
                val original = existing.firstOrNull { old ->
                    SplitTemplateFormat.caseFold(old) == SplitTemplateFormat.caseFold(filename) &&
                        fileOperations.sameExistingFile(output.resolve(old), output.resolve(filename))
                }
                if (original != null) replacements[original] = filename
            }
            for (original in existing) {
                val replacement = replacements[original]
                moves += TemplateFileMove(output.resolve(replacement ?: original), replacement?.let(rendered::resolve),
                    stage.resolve("old").resolve(original), existingRevisions.getValue(original), changed, original = output.resolve(original))
            }
            for (filename in newFiles - replacements.values.toSet()) {
                moves += TemplateFileMove(output.resolve(filename), rendered.resolve(filename), stage.resolve("old").resolve(filename), TemplateFileRevision.Missing, changed)
            }
            if (enumTarget != null && stagedEnum != null) {
                moves += TemplateFileMove(enumTarget, stagedEnum, enumStage!!.resolve("old").resolve(enumTarget.fileName), originalEnumRevision!!,
                    { TemplateEnumRevisionChangedException(enumTarget) })
            }
            // Every target filesystem must support safe install and restoration before any old file moves.
            for (move in moves) workspaces.getOrPut(move.destination.parent) { prepareTemplateFileWorkspace(move.destination.parent) }
            for (move in moves) prepareTemplateFileMove(move, workspaces.getValue(move.destination.parent))
            for (move in moves) if (move.expected != TemplateFileRevision.Missing) {
                probeTemplateFileRestoration(move.original, workspaces.getValue(move.destination.parent))
            }
            beforeCommit()
            // Keep the final callback next to capture. Full content checks still follow each capture.
            require(existingFiles(output) == existing) { message("templateAsset.splitOutputChanged") }
            for (move in moves) requireTemplateFileMetadata(move.original, move.expected, move.changed)
            try {
                for (move in moves) {
                    fileOperations.commit(move, workspaces.getValue(move.destination.parent))
                }
                require(existingFiles(output).toSet() == newFiles) { message("templateAsset.splitOutputChanged") }
            } catch (error: Throwable) {
                val failures = mutableListOf<Throwable>()
                val retained = mutableListOf<TemplateRollbackCapture>()
                for (move in moves.asReversed()) try {
                    fileOperations.rollback(move, workspaces.getValue(move.destination.parent))?.let(retained::add)
                } catch (rollbackError: Throwable) { failures += rollbackError }
                if (failures.isNotEmpty()) {
                    preserve = true
                    val summary = message("templateAsset.splitRollbackFailed", (listOfNotNull(stage, enumStage) + workspaces.values).joinToString(", "))
                    val details = (failures.map { it.message ?: it.toString() } + retained.map { "${it.file} → ${it.captured}" }).joinToString("\n")
                    throw IllegalStateException("$summary\n$details", error)
                        .also { failure -> failures.forEach(failure::addSuppressed) }
                }
                if (retained.isNotEmpty()) {
                    preserve = true
                    throw TemplateExportRolledBackException(retained, error)
                }
                throw error
            }
            // Commit is complete. Keep detected edits through old descriptors without undoing new output.
            try {
                verifyTemplateBackups(moves.filter { it.hadOriginal }.map { it.backup to it.expected },
                    listOfNotNull(stage, enumStage) + workspaces.values)
            } catch (error: Exception) { preserve = true; throw error }
        } finally {
            moves.forEach(::discardPreparedTemplateFile)
            if (!preserve) {
                stage.toFile().deleteRecursively()
                enumStage?.toFile()?.deleteRecursively()
                workspaces.values.forEach { it.toFile().deleteRecursively() }
            }
        }
    }

    private fun existingFiles(folder: Path): List<String> {
        if (!Files.exists(folder, NOFOLLOW_LINKS)) return emptyList()
        require(Files.isDirectory(folder, NOFOLLOW_LINKS)) { message("templateAsset.splitInvalidFile", folder) }
        return Files.list(folder).use { entries ->
            entries.filter { !Files.isDirectory(it, NOFOLLOW_LINKS) }.map { file ->
                require(Files.isRegularFile(file, NOFOLLOW_LINKS) && SplitTemplateFormat.parse(file.fileName.toString()) != null) {
                    message("templateAsset.splitInvalidFile", file.fileName)
                }
                file.fileName.toString()
            }.sorted().toList()
        }
    }

    /** Keep decimal coordinates from the loaded source only while the in-memory row still matches it. */
    private fun sourceBboxes(text: String?, data: CocoData): Map<Int, List<Double>> {
        if (text == null) return emptyMap()
        val source = runCatching { ObjectMapper().readTree(text) }.getOrNull() ?: return emptyMap()
        val current = data.annotations.associateBy { it.id }
        return source.path("annotations").mapNotNull { row ->
            val annotation = current[row.path("id").asInt()] ?: return@mapNotNull null
            val bbox = row.path("bbox").takeIf { it.isArray && it.size() == 4 }?.map { it.asDouble() } ?: return@mapNotNull null
            if (row.path("image_id").asInt() != annotation.imageId || row.path("category_id").asInt() != annotation.categoryId ||
                AnnotationGeometry.roundBbox(bbox)?.contentEquals(annotation.bbox) != true) return@mapNotNull null
            annotation.id to bbox
        }.toMap()
    }

}

/** Install or restore a completed file without a check-then-rename replacement window. */
internal fun linkSplitFileWithoutReplacing(source: Path, target: Path) {
    linkTemplateFileWithoutReplacing(source, target) { IllegalStateException(message("templateAsset.splitOutputChanged")) }
}

private fun message(key: String, vararg arguments: Any): String = OkScriptToolkitBundle.message(key, *arguments)
