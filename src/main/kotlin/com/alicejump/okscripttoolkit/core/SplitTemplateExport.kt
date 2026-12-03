package com.alicejump.okscripttoolkit.core

import com.alicejump.okscripttoolkit.OkScriptToolkitBundle
import com.fasterxml.jackson.databind.ObjectMapper
import java.awt.color.ColorSpace
import java.awt.image.BufferedImage
import java.awt.image.IndexColorModel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Locale

enum class TemplateExportFormat { PACKED, SPLIT }

/** Per-export operations keep fault injection local while exercising the complete export transaction. */
internal data class SplitTemplateFileOperations(
    val commit: (TemplateFileMove, Path) -> Unit = { move, workspace -> commitTemplateFile(move, workspace) },
    val rollback: (TemplateFileMove, Path) -> TemplateRollbackCapture? = { move, workspace -> rollbackTemplateFile(move, workspace) },
    val readExistingRevision: (Path) -> TemplateFileRevision = ::readTemplateFileRevision,
    val sameExistingFile: (Path, Path) -> Boolean = Files::isSameFile,
)

/** A reservation can span UI preparation and a worker without depending on thread-local state. */
class TemplateExportReservation internal constructor(internal val keys: List<Path>) : AutoCloseable {
    internal var closed = false
    internal var users = 0
    override fun close() = TemplateExportLocks.release(this)
}

/** Both formats share the same destination and optional enum, so only one may publish at a time. */
internal object TemplateExportLocks {
    private val active = mutableSetOf<TemplateExportReservation>()

    private fun keys(target: Path, enumFile: Path?, additionalResources: List<Path>) =
        (listOfNotNull(target, enumFile) + additionalResources).map(::resolveTemplatePhysicalPath).distinct().sortedBy { it.toString() }

    fun reserve(target: Path, enumFile: Path? = null, additionalResources: List<Path> = emptyList()): TemplateExportReservation {
        val keys = keys(target, enumFile, additionalResources)
        synchronized(active) {
            val busy = keys.firstOrNull { key -> active.any { reservation -> reservation.keys.any { held -> key.startsWith(held) || held.startsWith(key) } } }
            if (busy != null) error(message("templateAsset.exportBusy", busy))
            return TemplateExportReservation(keys).also(active::add)
        }
    }

    internal fun release(reservation: TemplateExportReservation) = synchronized(active) {
        reservation.closed = true
        if (reservation.users == 0) active.remove(reservation)
        Unit
    }

    fun <T> withResources(target: Path, enumFile: Path? = null, additionalResources: List<Path> = emptyList(),
        reservation: TemplateExportReservation? = null, action: () -> T): T {
        val owned = reservation ?: reserve(target, enumFile, additionalResources)
        try {
            val requested = keys(target, enumFile, additionalResources)
            synchronized(active) {
                check(!owned.closed && owned in active && requested.all { key -> owned.keys.any(key::startsWith) }) {
                    message("templateAsset.exportOptionsChanged")
                }
                owned.users++
            }
            try { return action() } finally {
                synchronized(active) {
                    owned.users--
                    if (owned.closed && owned.users == 0) active.remove(owned)
                }
            }
        } finally { if (reservation == null) owned.close() }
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
        renderer: TemplateRenderer,
    ): Unit = export(data, sourceFolder, targetFolder, sourceText, enumFile, writeEnum, expectedEnumRevision = null,
        onProgress = onProgress, renderer = renderer)

    fun export(
        data: CocoData,
        sourceFolder: Path,
        targetFolder: Path,
        sourceText: String? = null,
        enumFile: Path? = null,
        writeEnum: ((Path, List<String>) -> Unit)? = null,
        expectedEnumRevision: TemplateFileRevision?,
        beforeCommit: () -> Unit = {},
        reservation: TemplateExportReservation? = null,
        onProgress: (Int, Int) -> Unit = { _, _ -> },
        renderer: TemplateRenderer,
    ): Unit = export(data, sourceFolder, targetFolder, sourceText, enumFile, writeEnum, expectedEnumRevision,
        beforeCommit, reservation, onProgress, SplitTemplateFileOperations(), renderer)

    internal fun export(
        data: CocoData,
        sourceFolder: Path,
        targetFolder: Path,
        sourceText: String? = null,
        enumFile: Path? = null,
        writeEnum: ((Path, List<String>) -> Unit)? = null,
        expectedEnumRevision: TemplateFileRevision?,
        beforeCommit: () -> Unit = {},
        reservation: TemplateExportReservation? = null,
        onProgress: (Int, Int) -> Unit = { _, _ -> },
        fileOperations: SplitTemplateFileOperations,
        renderer: TemplateRenderer,
    ): Unit = TemplateExportLocks.withResources(targetFolder, enumFile, listOf(targetFolder.resolve("templates")), reservation) {
        val source = resolveTemplatePhysicalPath(sourceFolder)
        val requestedOutput = targetFolder.resolve("templates")
        val output = resolveTemplatePhysicalPath(requestedOutput)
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
        val nameCounts = data.annotations.groupingBy { categories[it.categoryId] }.eachCount()
        val pixelSources = data.annotations.asSequence().filter { annotation ->
            categories[annotation.categoryId]?.let { name -> nameCounts.getValue(name) > 1 && !name.startsWith("box_") } == true
        }.mapNotNull { images[it.imageId]?.fileName }.map { sourceFolder.resolve(it).normalize() }.toSet()
        onProgress(0, data.annotations.size)
        Files.createDirectories(output)
        val stage = Files.createTempDirectory(output, ".ok-toolkit-split-")
        var enumStage: Path? = null
        var preserve = false
        val workspaces = linkedMapOf<Path, Path>()
        val moves = mutableListOf<TemplateFileMove>()
        try {
            val rendered = stage.resolve("new")
            val seen = linkedMapOf<String, String>()
            val folded = mutableSetOf<String>()
            val dimensions = mutableMapOf<String, Pair<Int, Int>>()
            val duplicateHashes = mutableMapOf<String, ByteArray>()
            val sourceHashes = mutableMapOf<String, String>()
            val pathHashes = mutableMapOf<Path, String>()
            var previousSource: Path? = null
            var previousImage: BufferedImage? = null
            var previousDimensions: TemplateImageDimensions? = null
            var previousHash = ""
            for ((index, annotation) in data.annotations.withIndex()) {
                onProgress(index, data.annotations.size)
                val info = images[annotation.imageId] ?: error(message("templateAsset.sourceInvalid"))
                val name = categories[annotation.categoryId] ?: error(message("templateAsset.sourceInvalid"))
                val imagePath = sourceFolder.resolve(info.fileName).normalize()
                require(isPathInsideRoot(sourceFolder.toString(), imagePath.toString())) { message("templateAsset.splitSourceOverlap") }
                if (previousSource != imagePath) {
                    val sourceBytes = Files.readAllBytes(imagePath)
                    previousHash = templateSourceHash(sourceBytes)
                    require(pathHashes.putIfAbsent(imagePath, previousHash)?.let { it == previousHash } != false) {
                        message("templateAsset.nativeSourceChanged", info.fileName)
                    }
                    previousImage?.flush()
                    previousImage = if (imagePath in pixelSources) RuntimeTemplateSources.readCompleteImage(imagePath, sourceBytes) else null
                    previousDimensions = previousImage?.let { TemplateImageDimensions(it.width, it.height) }
                        ?: templateImageValidation.dimensions(imagePath, sourceBytes, previousHash)
                    previousSource = imagePath
                }
                sourceHashes[info.id.toString()] = previousHash
                val sourceDimensions = checkNotNull(previousDimensions)
                val bbox = rawBoxes[annotation.id] ?: annotation.bbox.map(Int::toDouble)
                require(bbox.size == 4 && bbox.all(Double::isFinite)) { message("templateAsset.splitInvalidGeometry", name) }
                // Math.rint matches Python round's ties-to-even rule; round the endpoints.
                val coordinates = listOf(bbox[0], bbox[1], bbox[0] + bbox[2], bbox[1] + bbox[3]).map(Math::rint)
                require(coordinates.all { it.isFinite() && it >= 0 && it <= Int.MAX_VALUE }) {
                    message("templateAsset.splitInvalidGeometry", name)
                }
                val (x1, y1, x2, y2) = coordinates.map(Double::toInt)
                require(name.isNotEmpty() && x2 > x1 && y2 > y1 && x2 <= sourceDimensions.width && y2 <= sourceDimensions.height) {
                    message("templateAsset.splitInvalidGeometry", name)
                }
                val filename = SplitTemplateFormat.filename(name, sourceDimensions.width, sourceDimensions.height, x1, y1)
                val size = (x2 - x1) to (y2 - y1)
                // Unique names need no crop. Repeated names compare RGB samples without
                // PNG encoding; box_ output is white and the framework ignores alpha.
                val hash = if (nameCounts.getValue(name) > 1 && !name.startsWith("box_"))
                    cropRgbHash(checkNotNull(previousImage), x1, y1, size.first, size.second) else null
                val prior = seen[name]
                if (prior != null) {
                    require(prior == filename && dimensions.getValue(prior) == size &&
                        (hash == null || duplicateHashes.getValue(name).contentEquals(hash))) {
                        message("templateAsset.splitDuplicate", name)
                    }
                } else {
                    require(folded.add(SplitTemplateFormat.caseFold(filename))) { message("templateAsset.splitCollision", name) }
                    require(!Files.isDirectory(output.resolve(filename), NOFOLLOW_LINKS)) { message("templateAsset.splitInvalidFile", filename) }
                    seen[name] = filename
                    dimensions[filename] = size
                    if (hash != null) duplicateHashes[name] = hash
                }
            }
            previousImage?.flush()
            val request = TemplateRenderRequest(TemplateExportFormat.SPLIT, sourceFolder, rendered,
                frameworkExportData(data, sourceText), sourceHashes = sourceHashes)
            val nativeFiles = validateTemplateRenderOutput(request, renderer.render(request))
            require(nativeFiles.toSet() == seen.values.toSet()) { message("templateAsset.nativeOutputInvalid") }
            val unchangedFiles = mutableSetOf<String>()
            for (filename in nativeFiles) {
                val file = rendered.resolve(filename)
                val snapshot = readTemplateFileSnapshot(file)
                val revision = requireNotNull(snapshot.revision as? TemplateFileRevision.Present) { message("templateAsset.nativeOutputInvalid") }
                val size = templateImageValidation.dimensions(file, snapshot.bytes, revision.sha256, requirePng = true)
                require((size.width to size.height) == dimensions.getValue(filename)) { message("templateAsset.nativeOutputInvalid") }
                val original = existingRevisions[filename] as? TemplateFileRevision.Present
                if (original != null && original.size == revision.size && original.sha256 == revision.sha256) unchangedFiles += filename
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
                if (original in unchangedFiles) continue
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
            check(resolveTemplatePhysicalPath(requestedOutput) == output) { message("templateAsset.splitOutputChanged") }
            if (enumFile != null && resolveTemplatePhysicalPath(enumFile) != enumTarget) throw TemplateEnumRevisionChangedException(enumFile)
            // Unchanged files stay public, so verify their full version instead of a captured backup.
            require(existingFiles(output) == existing) { message("templateAsset.splitOutputChanged") }
            for (filename in unchangedFiles) requireTemplateFileRevision(output.resolve(filename), existingRevisions.getValue(filename), changed)
            for (move in moves) requireTemplateFileMetadata(move.original, move.expected, move.changed)
            try {
                for (move in moves) {
                    fileOperations.commit(move, workspaces.getValue(move.destination.parent))
                }
                require(existingFiles(output).toSet() == newFiles) { message("templateAsset.splitOutputChanged") }
                if (moves.isNotEmpty()) {
                    for (filename in unchangedFiles) requireTemplateFileRevision(output.resolve(filename), existingRevisions.getValue(filename), changed)
                }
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

    private fun cropRgbHash(image: BufferedImage, x: Int, y: Int, width: Int, height: Int): ByteArray {
        val hash = MessageDigest.getInstance("SHA-256")
        val rgbAt = splitRgbReader(image)
        val row = ByteArray(Math.multiplyExact(width, 3))
        for (dy in 0 until height) {
            for (dx in 0 until width) {
                val rgb = rgbAt(x + dx, y + dy)
                row[dx * 3] = (rgb ushr 16).toByte()
                row[dx * 3 + 1] = (rgb ushr 8).toByte()
                row[dx * 3 + 2] = rgb.toByte()
            }
            hash.update(row)
        }
        return hash.digest()
    }

    internal fun splitRgbReader(image: BufferedImage): (Int, Int) -> Int {
        val model = image.colorModel
        val channels = when (model.colorSpace.type) {
            ColorSpace.TYPE_GRAY -> 1
            ColorSpace.TYPE_RGB -> 3
            else -> 0
        }
        val bits = model.componentSize
        if (model is IndexColorModel || image.isAlphaPremultiplied || channels == 0 ||
            model.numColorComponents != channels || (0 until channels).any { bits[it] !in listOf(8, 16) }) {
            // Palette RGB is already explicit; unusual non-PNG color models retain ImageIO's conversion.
            return { x, y -> image.getRGB(x, y) }
        }
        val raster = image.raster
        val shifts = IntArray(channels) { if (bits[it] == 16) 8 else 0 }
        // cv2.imread keeps stored color samples, truncates 16-bit channels to their
        // high byte and ignores alpha. getRGB would gamma-convert gray and round / 257.
        return if (channels == 1) { x, y ->
            val value = raster.getSample(x, y, 0) ushr shifts[0]
            (value shl 16) or (value shl 8) or value
        } else { x, y ->
            ((raster.getSample(x, y, 0) ushr shifts[0]) shl 16) or
                ((raster.getSample(x, y, 1) ushr shifts[1]) shl 8) or
                (raster.getSample(x, y, 2) ushr shifts[2])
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
