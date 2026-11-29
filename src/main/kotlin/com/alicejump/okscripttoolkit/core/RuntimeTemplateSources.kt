package com.alicejump.okscripttoolkit.core

import com.alicejump.okscripttoolkit.OkScriptToolkitBundle
import com.fasterxml.jackson.databind.ObjectMapper
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import javax.imageio.ImageIO

/** Main-project features win over custom scripts; Split wins over COCO within one source. */
object RuntimeTemplateSources {
    data class Source(val root: Path, val cocoFiles: List<Path>, val splitFolder: Path?)
    data class OriginalNavigation(val image: Path, val annotationIndex: Int?)

    /** Only images owned by the current editor can enter its shared authoring services. */
    fun originalNavigation(original: Path, editableImages: List<Path>): OriginalNavigation? {
        if (!Files.isRegularFile(original)) return null
        val image = original.toAbsolutePath().normalize()
        val index = editableImages.indexOfFirst { it.toAbsolutePath().normalize() == image }.takeIf { it >= 0 }
        return OriginalNavigation(image, index)
    }

    fun resolve(root: Path, cocoFiles: List<Path>, folder: String?, folderDeclared: Boolean, preferredCoco: Path? = null): List<Source> {
        val customRoot = root.resolve("ok_tasks")
        val customCoco = customRoot.resolve("assets/coco_annotations.json")
        val mainFolder = if (folderDeclared && folder.isNullOrEmpty()) null else root.resolve(folder ?: "assets/templates").normalize()
        return listOf(
            Source(root, cocoFiles.filter {
                it.toAbsolutePath().normalize() != customCoco.toAbsolutePath().normalize() ||
                    it.toAbsolutePath().normalize() == preferredCoco?.toAbsolutePath()?.normalize()
            }, mainFolder),
            Source(customRoot, listOf(customCoco), customRoot.resolve("assets/templates")),
        )
    }

    fun load(sources: List<Source>): Map<String, FeatureTemplate> {
        val result = linkedMapOf<String, FeatureTemplate>()
        for (source in sources) {
            val local = linkedMapOf<String, FeatureTemplate>()
            for (file in source.cocoFiles) local.putAll(loadCoco(file, source.root))
            source.splitFolder?.let { folder ->
                runCatching { loadSplit(folder, source.root) }.getOrNull()?.let(local::putAll)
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

    /** Only usable ordinary crops can shadow a newly published packed feature. */
    fun hasSplitTemplates(folder: Path?): Boolean {
        if (folder == null || !Files.isDirectory(folder)) return false
        return runCatching {
            Files.list(folder).use { files ->
                files.anyMatch { file ->
                    Files.isRegularFile(file, NOFOLLOW_LINKS) && runCatching { readSplitFile(file, folder, pngOnly = true) }.isSuccess
                }
            }
        }.getOrDefault(false)
    }

    private fun readSplitFile(file: Path, sourceRoot: Path, pngOnly: Boolean = false): FeatureTemplate {
        val geometry = requireNotNull(SplitTemplateFormat.parse(file.fileName.toString())) { OkScriptToolkitBundle.message("templateAsset.splitInvalidFile", file) }
        val (width, height) = ImageIO.createImageInputStream(file.toFile()).use { input ->
            requireNotNull(input) { OkScriptToolkitBundle.message("templateAsset.splitReadImage", file) }
            val readers = ImageIO.getImageReaders(input)
            require(readers.hasNext()) { OkScriptToolkitBundle.message("templateAsset.splitReadImage", file) }
            val reader = readers.next()
            try {
                require(!pngOnly || reader.formatName.equals("png", ignoreCase = true)) {
                    OkScriptToolkitBundle.message("templateAsset.splitReadImage", file)
                }
                reader.input = input
                reader.getWidth(0) to reader.getHeight(0)
            } finally { reader.dispose() }
        }
        require(width > 0 && height > 0 && geometry.x.toLong() + width <= geometry.referenceWidth &&
            geometry.y.toLong() + height <= geometry.referenceHeight) {
            OkScriptToolkitBundle.message("templateAsset.splitInvalidGeometry", file)
        }
        // This bbox is for rendering the cropped file, never for editing the source image.
        return FeatureTemplate(geometry.name, file, intArrayOf(0, 0, width, height), width, height, sourceRoot, geometry)
    }

    fun loadCoco(file: Path, sourceRoot: Path): Map<String, FeatureTemplate> {
        return cocoEntries(file, sourceRoot).associateBy { it.name }
    }

    private fun cocoEntries(file: Path, sourceRoot: Path, useSplitGeometry: Boolean = false): List<FeatureTemplate> {
        if (!Files.isRegularFile(file)) return emptyList()
        return runCatching {
            val data = ObjectMapper().readTree(file.toFile())
            val images = data.path("images").associate { it.path("id").asInt() to it.path("file_name").asText() }
            val categories = data.path("categories").associate { it.path("id").asInt() to it.path("name").asText() }
            val result = mutableListOf<FeatureTemplate>()
            for (annotation in data.path("annotations")) {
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
                result += FeatureTemplate(name, file.parent.resolve(image).normalize(), bbox, bbox[2], bbox[3], sourceRoot)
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
    fun originalForSplit(feature: FeatureTemplate, authoringFiles: List<Path>): Pair<Path, IntArray>? {
        val geometry = feature.referenceGeometry ?: return null
        val candidates = authoringFiles.flatMap { file -> cocoEntries(file, file.parent, useSplitGeometry = true) }
            .filter { it.name == feature.name && Files.isRegularFile(it.imagePath) }
            .distinctBy { it.imagePath.toAbsolutePath().normalize() to it.bbox.toList() }
        // The sole original may have been edited since the last export; still open its current box.
        if (candidates.size == 1) return candidates.single().let { it.imagePath to it.bbox }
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
        return matches.singleOrNull()?.let { it.imagePath to it.bbox }
    }
}
