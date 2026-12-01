package com.alicejump.okscripttoolkit.core

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import java.nio.file.Files
import javax.imageio.ImageIO

/** Transaction fixture only. Framework packing, encoding and metadata have a Python oracle suite. */
internal object TestTemplateRenderer : TemplateRenderer {
    override fun render(request: TemplateRenderRequest): List<String> {
        Files.createDirectories(request.outputDirectory)
        if (request.format == TemplateExportFormat.SPLIT) {
            return Files.list(checkNotNull(request.validationDirectory)).use { paths ->
                paths.sorted().map { source ->
                    val name = source.fileName.toString()
                    Files.copy(source, request.outputDirectory.resolve(name))
                    name
                }.toList()
            }
        }
        val data = request.data.deepCopy()
        val used = data.path("annotations").map { it.path("image_id").asInt() }.toSet()
        val images = ObjectMapper().createArrayNode()
        val files = mutableListOf("coco_annotations.json")
        val target = Files.createDirectories(request.outputDirectory.resolve("images"))
        for (row in data.path("images")) {
            if (row.path("id").asInt() !in used) continue
            val image = (row as ObjectNode).deepCopy()
            val name = "${images.size()}.png"
            Files.copy(request.sourceDirectory.resolve(image.path("file_name").asText()), target.resolve(name))
            val pixels = checkNotNull(ImageIO.read(target.resolve(name).toFile()))
            try {
                image.put("width", pixels.width)
                image.put("height", pixels.height)
            } finally { pixels.flush() }
            image.put("file_name", "images/$name")
            images.add(image)
            files += "images/$name"
        }
        data.set<JsonNode>("images", images)
        Files.writeString(request.outputDirectory.resolve("coco_annotations.json"), data.toString())
        return files.sorted()
    }
}
