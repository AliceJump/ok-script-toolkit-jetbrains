package com.alicejump.okscripttoolkit.core

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import java.awt.image.BufferedImage
import java.nio.file.Files
import javax.imageio.ImageIO

/** Transaction fixture only. Framework packing, encoding and metadata have a Python oracle suite. */
internal object TestTemplateRenderer : TemplateRenderer {
    override fun render(request: TemplateRenderRequest): List<String> {
        Files.createDirectories(request.outputDirectory)
        if (request.format == TemplateExportFormat.SPLIT) {
            val categories = request.data.path("categories").associate { it.path("id").asInt() to it.path("name").asText() }
            val files = mutableSetOf<String>()
            for (info in request.data.path("images")) {
                val annotations = request.data.path("annotations").filter { it.path("image_id") == info.path("id") }
                if (annotations.isEmpty()) continue
                val source = request.sourceDirectory.resolve(info.path("file_name").asText())
                val image = RuntimeTemplateSources.readCompleteImage(source)
                try {
                    val rgbAt = SplitTemplateExport.splitRgbReader(image)
                    for (annotation in annotations) {
                        val name = categories.getValue(annotation.path("category_id").asInt())
                        val (x, y, w, h) = annotation.path("bbox").map(JsonNode::asDouble)
                        val (x1, y1, x2, y2) = listOf(x, y, x + w, y + h).map { Math.rint(it).toInt() }
                        val crop = BufferedImage(x2 - x1, y2 - y1, BufferedImage.TYPE_INT_RGB)
                        try {
                            for (dy in 0 until crop.height) for (dx in 0 until crop.width) {
                                crop.setRGB(dx, dy, if (name.startsWith("box_")) 0xffffff else rgbAt(x1 + dx, y1 + dy))
                            }
                            val filename = SplitTemplateFormat.filename(name, image.width, image.height, x1, y1)
                            check(ImageIO.write(crop, "png", request.outputDirectory.resolve(filename).toFile()))
                            files += filename
                        } finally { crop.flush() }
                    }
                } finally { image.flush() }
            }
            return files.sorted()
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
