package com.alicejump.okscripttoolkit.core

import com.alicejump.okscripttoolkit.OkScriptToolkitBundle
import com.fasterxml.jackson.databind.ObjectMapper
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.CRC32
import java.util.zip.InflaterInputStream
import javax.imageio.ImageIO
import javax.imageio.stream.ImageInputStream

/** Main-project features win over custom scripts; Split wins over COCO within one source. */
object RuntimeTemplateSources {
    data class Source(val root: Path, val cocoFiles: List<Path>, val splitFolder: Path?, val splitFolderResolved: Boolean = true)
    data class OriginalTemplate(
        val imagePath: Path,
        val bbox: IntArray,
        val annotationId: Int? = null,
        val sourceAnnotationFile: Path? = null,
    )
    data class OriginalNavigation(val image: Path, val annotationIndex: Int?, val focusAnnotationId: Int? = null)

    /** Exact Split edits require the original image and its source COCO to belong to the current editor. */
    fun originalNavigation(
        original: Path,
        editableImages: List<Path>,
        focusAnnotationId: Int? = null,
        sourceAnnotationFile: Path? = null,
        editableAnnotationFile: Path? = null,
    ): OriginalNavigation? {
        if (!Files.isRegularFile(original)) return null
        val image = original.toAbsolutePath().normalize()
        val ownsAnnotation = focusAnnotationId == null ||
            (sourceAnnotationFile != null && editableAnnotationFile != null && runCatching {
                Files.isRegularFile(sourceAnnotationFile) && Files.isRegularFile(editableAnnotationFile) &&
                    Files.isSameFile(sourceAnnotationFile, editableAnnotationFile)
            }.getOrDefault(false))
        val index = if (ownsAnnotation) {
            editableImages.indexOfFirst { it.toAbsolutePath().normalize() == image }.takeIf { it >= 0 }
        } else null
        return OriginalNavigation(image, index, focusAnnotationId.takeIf { index != null })
    }

    fun resolve(root: Path, cocoFiles: List<Path>, folder: String?, folderDeclared: Boolean, preferredCoco: Path? = null,
                folderResolved: Boolean = true): List<Source> {
        val customRoot = root.resolve("ok_tasks")
        val customCoco = customRoot.resolve("assets/coco_annotations.json")
        val mainFolder = if (!folderResolved || (folderDeclared && folder.isNullOrEmpty())) null
            else root.resolve(folder ?: "assets/templates").normalize()
        return listOf(
            Source(root, cocoFiles.filter {
                it.toAbsolutePath().normalize() != customCoco.toAbsolutePath().normalize() ||
                    it.toAbsolutePath().normalize() == preferredCoco?.toAbsolutePath()?.normalize()
            }, mainFolder, folderResolved),
            Source(customRoot, listOf(customCoco), customRoot.resolve("assets/templates")),
        )
    }

    fun load(sources: List<Source>, onError: (Path, Throwable) -> Unit = { _, _ -> }): Map<String, FeatureTemplate> {
        val result = linkedMapOf<String, FeatureTemplate>()
        for (source in sources) {
            val local = linkedMapOf<String, FeatureTemplate>()
            for (file in source.cocoFiles) local.putAll(loadCoco(file, source.root))
            if (!source.splitFolderResolved) onError(source.root,
                IllegalStateException(OkScriptToolkitBundle.message("templateAsset.splitConfigUnresolved")))
            source.splitFolder?.takeIf { source.splitFolderResolved }?.let { folder ->
                runCatching { loadSplit(folder, source.root) }.onFailure { onError(folder, it) }.getOrNull()?.let(local::putAll)
            }
            for ((name, feature) in local) result.putIfAbsent(name, feature)
        }
        return result
    }

    fun loadSplit(folder: Path, sourceRoot: Path): Map<String, FeatureTemplate> {
        if (!Files.isDirectory(folder)) return emptyMap()
        val result = linkedMapOf<String, FeatureTemplate>()
        Files.list(folder).use { files ->
            files.filter { Files.isRegularFile(it) }.sorted().forEach { file ->
                val feature = readSplitFile(file, sourceRoot)
                require(feature.name !in result) {
                    OkScriptToolkitBundle.message("templateAsset.splitInvalidGeometry", file)
                }
                result[feature.name] = feature
            }
        }
        return result
    }

    /** Only a completely valid Split source can shadow Packed; invalid sources report their error to the caller. */
    fun hasSplitTemplates(folder: Path?): Boolean {
        return folder != null && loadSplit(folder, folder).isNotEmpty()
    }

    private fun readSplitFile(file: Path, sourceRoot: Path): FeatureTemplate {
        val geometry = requireNotNull(SplitTemplateFormat.parse(file.fileName.toString())) { OkScriptToolkitBundle.message("templateAsset.splitInvalidFile", file) }
        val image = readCompleteImage(file)
        val (width, height) = try { image.width to image.height } finally { image.flush() }
        require(width > 0 && height > 0 && geometry.x.toLong() + width <= geometry.referenceWidth &&
            geometry.y.toLong() + height <= geometry.referenceHeight) {
            OkScriptToolkitBundle.message("templateAsset.splitInvalidGeometry", file)
        }
        // This bbox is for rendering the cropped file, never for editing the source image.
        return FeatureTemplate(geometry.name, file, intArrayOf(0, 0, width, height), width, height, sourceRoot, geometry)
    }

    /** Shared by runtime loading and Split export so damaged source pixels are never republished. */
    internal fun readCompleteImage(file: Path): BufferedImage = readCompleteImage(file, null)

    /** Export validation decodes the exact bytes whose digest is passed to the native renderer. */
    internal fun readCompleteImage(file: Path, bytes: ByteArray?): BufferedImage = readCompleteImage(file, bytes, requirePng = false)

    /** Native template artifacts must be PNG containers, regardless of ImageIO's format sniffing. */
    internal fun readCompletePng(file: Path): BufferedImage = readCompleteImage(file, null, requirePng = true)

    internal fun readCompletePng(file: Path, bytes: ByteArray): BufferedImage = readCompleteImage(file, bytes, requirePng = true)

    private fun readCompleteImage(file: Path, bytes: ByteArray?, requirePng: Boolean): BufferedImage = try {
        ImageIO.createImageInputStream(bytes?.let(::ByteArrayInputStream) ?: file.toFile()).use { input ->
            requireNotNull(input) { OkScriptToolkitBundle.message("templateAsset.splitReadImage", file) }
            JpegExifOrientation.requireUnoriented(input)
            validatePngStream(input, file, requirePng)
            val readers = ImageIO.getImageReaders(input)
            require(readers.hasNext()) { OkScriptToolkitBundle.message("templateAsset.splitReadImage", file) }
            val reader = readers.next()
            try {
                val jpegWarnings = mutableListOf<String>()
                if (reader.formatName.equals("JPEG", ignoreCase = true)) {
                    reader.addIIOReadWarningListener { _, warning -> jpegWarnings += warning }
                }
                reader.input = input
                // Header dimensions alone also succeed for broken/truncated pixel data.
                // Decode before this source is allowed to shadow a working Packed entry.
                val image = requireNotNull(reader.read(0)) { OkScriptToolkitBundle.message("templateAsset.splitReadImage", file) }
                val damaged = jpegWarnings.filterNot(::harmlessJpegWarning)
                if (damaged.isNotEmpty()) {
                    image.flush()
                    throw IllegalArgumentException("${OkScriptToolkitBundle.message("templateAsset.splitReadImage", file)}: ${damaged.joinToString("; ")}")
                }
                image
            } finally { reader.dispose() }
        }
    } catch (error: IOException) {
        throw IllegalArgumentException(OkScriptToolkitBundle.message("templateAsset.splitReadImage", file), error)
    }

    private fun harmlessJpegWarning(warning: String): Boolean = warning in setOf(
        // JDK 21 / native cv2 decode identical full pixels when only EOI is absent.
        // Missing entropy additionally emits a corrupt-data warning and is rejected.
        "Truncated File - Missing EOI marker",
        "Embedded color profile is invalid; ignored",
        "JFIF markers not allowed in JFIF JPEG thumbnail; ignored",
    ) || Regex("Corrupt JPEG data: [0-9]+ extraneous bytes before marker 0xd9").matches(warning)

    private fun validatePngStream(input: ImageInputStream, file: Path, requirePng: Boolean) {
        val signature = ByteArray(8)
        input.readFully(signature)
        if (!signature.contentEquals(byteArrayOf(137.toByte(), 80, 78, 71, 13, 10, 26, 10))) {
            require(!requirePng) { OkScriptToolkitBundle.message("templateAsset.nativeOutputInvalid") }
            input.seek(0)
            return
        }
        // ImageIO ignores chunk CRCs and can stop after the final row before
        // checking the zlib trailer. Validate both before accepting this source.
        val buffer = ByteArray(64 * 1024)
        val type = ByteArray(4)
        val compressed = ByteArrayOutputStream()
        var expected: Long? = null
        while (true) {
            var remaining = input.readUnsignedInt()
            input.readFully(type)
            val name = String(type, Charsets.US_ASCII)
            if (name == "IHDR") require(remaining == 13L && expected == null) {
                OkScriptToolkitBundle.message("templateAsset.splitReadImage", file)
            }
            val checksum = CRC32().also { it.update(type) }
            while (remaining > 0) {
                val length = minOf(remaining, buffer.size.toLong()).toInt()
                input.readFully(buffer, 0, length)
                checksum.update(buffer, 0, length)
                if (name == "IHDR") expected = pngScanlineBytes(buffer, file)
                if (name == "IDAT") compressed.write(buffer, 0, length)
                remaining -= length
            }
            require(input.readUnsignedInt() == checksum.value) { OkScriptToolkitBundle.message("templateAsset.splitReadImage", file) }
            if (name == "IEND") break
        }
        val expectedSize = requireNotNull(expected) { OkScriptToolkitBundle.message("templateAsset.splitReadImage", file) }
        var decoded = 0L
        InflaterInputStream(ByteArrayInputStream(compressed.toByteArray())).use { pixels ->
            while (true) {
                val count = pixels.read(buffer)
                if (count < 0) break
                require(count.toLong() <= expectedSize - decoded) { OkScriptToolkitBundle.message("templateAsset.splitReadImage", file) }
                decoded += count
            }
        }
        require(decoded == expectedSize) { OkScriptToolkitBundle.message("templateAsset.splitReadImage", file) }
        input.seek(0)
    }

    private fun pngScanlineBytes(header: ByteArray, file: Path): Long {
        val width = ByteBuffer.wrap(header, 0, 4).int.toLong()
        val height = ByteBuffer.wrap(header, 4, 4).int.toLong()
        val depth = header[8].toInt()
        val color = header[9].toInt()
        val channels = mapOf(0 to 1, 2 to 3, 3 to 1, 4 to 2, 6 to 4)[color]
        val depths = if (color == 0) listOf(1, 2, 4, 8, 16) else if (color == 3) listOf(1, 2, 4, 8) else listOf(8, 16)
        require(width > 0 && height > 0 && channels != null && depth in depths &&
            header[10].toInt() == 0 && header[11].toInt() == 0 && header[12].toInt() in 0..1) {
            OkScriptToolkitBundle.message("templateAsset.splitReadImage", file)
        }
        val passes = if (header[12].toInt() == 1) listOf(intArrayOf(0, 0, 8, 8), intArrayOf(4, 0, 8, 8),
            intArrayOf(0, 4, 4, 8), intArrayOf(2, 0, 4, 4), intArrayOf(0, 2, 2, 4), intArrayOf(1, 0, 2, 2), intArrayOf(0, 1, 1, 2))
        else listOf(intArrayOf(0, 0, 1, 1))
        var expected = 0L
        for ((x, y, stepX, stepY) in passes) {
            val passWidth = ((width - x + stepX - 1) / stepX).coerceAtLeast(0)
            val passHeight = ((height - y + stepY - 1) / stepY).coerceAtLeast(0)
            if (passWidth == 0L || passHeight == 0L) continue
            val rowBytes = (passWidth * channels * depth + 7) / 8 + 1
            require(rowBytes <= (Long.MAX_VALUE - expected) / passHeight) { OkScriptToolkitBundle.message("templateAsset.splitReadImage", file) }
            expected += rowBytes * passHeight
        }
        return expected
    }

    fun loadCoco(file: Path, sourceRoot: Path): Map<String, FeatureTemplate> {
        return cocoEntries(file, sourceRoot).associateBy { it.name }
    }

    private fun cocoEntries(file: Path, sourceRoot: Path, useSplitGeometry: Boolean = false): List<FeatureTemplate> {
        if (!Files.isRegularFile(file)) return emptyList()
        return runCatching {
            val data = ObjectMapper().readTree(file.toFile())
            val sourceAnnotationFile = if (useSplitGeometry) file.toRealPath() else null
            val images = data.path("images").associate { it.path("id").asInt() to it.path("file_name").asText() }
            val categories = data.path("categories").associate { it.path("id").asInt() to it.path("name").asText() }
            val result = mutableListOf<FeatureTemplate>()
            for ((sourceAnnotationIndex, annotation) in data.path("annotations").withIndex()) {
                val name = categories[annotation.path("category_id").asInt()] ?: continue
                val image = images[annotation.path("image_id").asInt()] ?: continue
                val box = annotation.path("bbox")
                val bbox = if (useSplitGeometry) {
                    if (!box.isArray || box.size() != 4 || box.any { !it.isNumber || !it.asDouble().isFinite() }) continue
                    val values = box.map { it.asDouble() }
                    val ends = listOf(values[0], values[1], values[0] + values[2], values[1] + values[3]).map(Math::rint)
                    if (ends.any { it < 0 || it > Int.MAX_VALUE || !it.isFinite() }) continue
                    val (x, y, right, bottom) = ends.map(Double::toInt)
                    if (right <= x || bottom <= y) continue
                    intArrayOf(x, y, right - x, bottom - y)
                } else {
                    // Preserve the legacy packed preview and original-lookup coordinate semantics.
                    if (!box.isArray || box.size() < 4) continue
                    val packed = IntArray(4) { box[it].asDouble().toInt() }
                    if (packed[2] <= 0 || packed[3] <= 0) continue
                    packed
                }
                val annotationId = annotation.path("id").takeIf { it.isIntegralNumber && it.canConvertToInt() }?.asInt()
                result += FeatureTemplate(name, file.parent.resolve(image).normalize(), bbox, bbox[2], bbox[3], sourceRoot,
                    sourceAnnotationId = annotationId, sourceAnnotationFile = sourceAnnotationFile,
                    sourceAnnotationIndex = sourceAnnotationIndex)
            }
            result
        }.getOrDefault(emptyList())
    }

    /** Resolve only the matching authoring source; a runtime crop cannot stand in for its original. */
    fun original(name: String, sourceRoot: Path, templatesDirectory: String): Pair<Path, IntArray>? {
        val file = sourceRoot.resolve(templatesDirectory).resolve("coco_annotations.json")
        val entry = cocoEntries(file, sourceRoot).firstOrNull { it.name == name } ?: return null
        return if (Files.isRegularFile(entry.imagePath)) entry.imagePath to entry.bbox else null
    }

    /** A crop's output directory says nothing about the original authoring directory. */
    fun originalForSplit(feature: FeatureTemplate, authoringFiles: List<Path>): OriginalTemplate? {
        val geometry = feature.referenceGeometry ?: return null
        val seen = mutableMapOf<Int?, MutableList<FeatureTemplate>>()
        val candidates = authoringFiles.flatMap { file -> cocoEntries(file, file.parent, useSplitGeometry = true) }
            .filter { it.name == feature.name && Files.isRegularFile(it.imagePath) }
            .filter { candidate ->
                // A matching crop cannot identify a row; only aliases of the same source row collapse.
                // real paths resolve symlinks, but only isSameFile also recognizes hard links.
                val sameIndex = seen.getOrPut(candidate.sourceAnnotationIndex) { mutableListOf() }
                val duplicate = candidate.sourceAnnotationIndex != null && sameIndex.any { prior ->
                    runCatching {
                        prior.sourceAnnotationFile != null && candidate.sourceAnnotationFile != null &&
                            Files.isSameFile(prior.sourceAnnotationFile, candidate.sourceAnnotationFile) &&
                            Files.isSameFile(prior.imagePath, candidate.imagePath)
                    }.getOrDefault(false)
                }
                if (!duplicate) sameIndex += candidate
                !duplicate
            }
        val matches = candidates.filter { candidate ->
                candidate.bbox.contentEquals(intArrayOf(geometry.x, geometry.y, feature.width, feature.height)) &&
                    runCatching {
                        ImageIO.createImageInputStream(candidate.imagePath.toFile()).use { input ->
                            if (input == null) false else {
                                val readers = ImageIO.getImageReaders(input)
                                if (!readers.hasNext()) false else {
                                    val reader = readers.next()
                                    try {
                                        reader.input = input
                                        reader.getWidth(0) == geometry.referenceWidth && reader.getHeight(0) == geometry.referenceHeight
                                    } finally { reader.dispose() }
                                }
                            }
                        }
                    }.getOrDefault(false)
            }
        return matches.singleOrNull()?.let {
            // The editor must select this exact source row, even when another row shares its name.
            val annotationId = it.sourceAnnotationId ?: return null
            val annotationFile = it.sourceAnnotationFile ?: return null
            runCatching {
                val image = readCompleteImage(it.imagePath)
                try {
                    if (image.width == geometry.referenceWidth && image.height == geometry.referenceHeight)
                        OriginalTemplate(it.imagePath, it.bbox, annotationId, annotationFile) else null
                } finally { image.flush() }
            }.getOrNull()
        }
    }
}
