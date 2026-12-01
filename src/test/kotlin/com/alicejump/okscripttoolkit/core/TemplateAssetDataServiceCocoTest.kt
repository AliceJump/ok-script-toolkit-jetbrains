package com.alicejump.okscripttoolkit.core

import com.alicejump.okscripttoolkit.TestTmp
import com.intellij.openapi.project.Project
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class TemplateAssetDataServiceCocoTest {
    @Test
    fun `temporary BMP promotion preserves pixels and normal import retains format`() {
        val root = TestTmp.create("ok-coco-bmp-promotion")
        val service = serviceAt(root)
        val target = root.resolve("ok_templates").apply { mkdirs() }
        val image = java.awt.image.BufferedImage(3, 2, java.awt.image.BufferedImage.TYPE_INT_RGB)
        for (y in 0..1) for (x in 0..2) image.setRGB(x, y, (120 + x + y shl 16) or (40 + y shl 8) or (7 + x))
        val source = root.resolve("shot.bmp")
        assertTrue(javax.imageio.ImageIO.write(image, "bmp", source))
        assertEquals(1, service.importImages(listOf(source), target, convertBmp = true))
        val promoted = javax.imageio.ImageIO.read(target.resolve("1.png"))
        assertEquals(3 to 2, promoted.width to promoted.height)
        for (y in 0..1) for (x in 0..2) assertEquals(image.getRGB(x, y), promoted.getRGB(x, y))
        assertEquals(1, service.importImages(listOf(source), target))
        assertTrue(source.readBytes().contentEquals(target.resolve("2.bmp").readBytes()))
        assertFalse(target.resolve("coco_annotations.json").exists())
    }

    @Test
    fun `first import reads target reservations without registering images`() {
        val root = TestTmp.create("ok-coco-import-first")
        val target = root.resolve("ok_templates").apply { mkdirs() }
        val original = """{"images":[{"id":1,"file_name":"1.png","width":3,"height":2}],"categories":[{"id":1,"name":"old"}],"annotations":[{"id":1,"image_id":1,"category_id":1,"bbox":[0,0,1,1]}]}"""
        val file = target.resolve("coco_annotations.json").apply { writeText(original) }
        val source = root.resolve("source.png")
        javax.imageio.ImageIO.write(java.awt.image.BufferedImage(3, 2, java.awt.image.BufferedImage.TYPE_INT_RGB), "png", source)
        val project = Proxy.newProxyInstance(Project::class.java.classLoader, arrayOf(Project::class.java)) { _, _, _ -> null } as Project
        val service = TemplateAssetDataService(project).also { it.templateRenderer = TestTemplateRenderer }
        val changed = mutableListOf<java.nio.file.Path>()
        AnnotationDataChanges.subscribe { changed.add(it) }.use {
            assertEquals(1, service.importImages(listOf(source), target))
        }
        assertTrue(target.resolve("2.png").isFile)
        assertEquals(listOf(target.resolve("2.png").toPath()), changed)
        assertEquals(original, file.readText())
        service.load(root.absolutePath, "ok_templates")
        assertTrue(service.listImages().single().annotations.isEmpty())
    }

    @Test
    fun `invalid template source refuses export without changing existing assets`() {
        val root = TestTmp.create("ok-coco-invalid-export")
        val target = root.resolve("ok_templates").apply { mkdirs() }
        target.resolve("coco_annotations.json").writeText("{" )
        val service = serviceAt(root)
        val assets = root.resolve("assets").apply { mkdirs() }
        val existing = assets.resolve("coco_annotations.json").apply { writeText("existing") }
        kotlin.test.assertFailsWith<IllegalStateException> {
            service.saveToAssets(assets.absolutePath, false, null) { _, _ -> }
        }
        assertEquals("existing", existing.readText())
    }


    private fun serviceAt(root: java.io.File): TemplateAssetDataService {
        val project = Proxy.newProxyInstance(
            Project::class.java.classLoader,
            arrayOf(Project::class.java),
        ) { _, _, _ -> null } as Project
        return TemplateAssetDataService(project).also { it.templateRenderer = TestTemplateRenderer }.also { it.load(root.absolutePath, "ok_templates") }
    }

    @Test
    fun `serialize then parse round-trips coco data`() {
        val coco = CocoData()
        val img = coco.addImage("shot_001.png", 1920, 1080)
        val cat = coco.getOrCreateCategory("battle_icon")
        coco.addAnnotation(img.id, cat.id, intArrayOf(10, 20, 30, 40))
        val cat2 = coco.getOrCreateCategory("hp_bar")
        coco.addAnnotation(img.id, cat2.id, intArrayOf(1, 2, 3, 4))

        val restored = TemplateAssetDataService.parseCoco(TemplateAssetDataService.serializeCoco(coco))

        assertEquals(1, restored.images.size)
        assertEquals("shot_001.png", restored.images[0].fileName)
        assertEquals(1920, restored.images[0].width)
        assertEquals(listOf("battle_icon", "hp_bar"), restored.categories.map { it.name })
        assertEquals(2, restored.annotations.size)
        assertTrue(restored.annotations[0].bbox.contentEquals(intArrayOf(10, 20, 30, 40)))
        assertEquals(cat.id, restored.annotations[0].categoryId)
        assertEquals(img.id, restored.annotations[0].imageId)
        assertEquals(cat2.id, restored.annotations[1].categoryId)
        assertEquals(30 * 40, restored.annotations[0].area)
    }

    @Test
    fun `parse reinitializes next ids from max`() {
        val coco = CocoData()
        val img = coco.addImage("a.png", 10, 10)
        val cat = coco.getOrCreateCategory("c")
        val ann = coco.addAnnotation(img.id, cat.id, intArrayOf(0, 0, 5, 5))

        val restored = TemplateAssetDataService.parseCoco(TemplateAssetDataService.serializeCoco(coco))
        // 新增图片/标注的 id 应接在已有最大 id 之后，而不是与旧 id 冲突
        val img2 = restored.addImage("b.png", 10, 10)
        val ann2 = restored.addAnnotation(img.id, cat.id, intArrayOf(1, 1, 2, 2))
        assertEquals(img.id + 1, img2.id)
        assertEquals(ann.id + 1, ann2.id)
    }

    @Test
    fun `serialize writes structural keys for plain JSON tree`() {
        val coco = CocoData()
        val img = coco.addImage("a.png", 4, 4)
        val cat = coco.getOrCreateCategory("c")
        coco.addAnnotation(img.id, cat.id, intArrayOf(0, 0, 4, 4))
        val root = TemplateAssetDataService.serializeCoco(coco)
        assertTrue(root.get("images").isArray)
        assertTrue(root.get("categories").isArray)
        assertTrue(root.get("annotations").isArray)
        assertEquals(0, root.get("annotations")[0].get("iscrowd").asInt())
    }

    @Test
    fun `replaceAnnotations then save-load round trip keeps boxes`() {
        // 模拟标注编辑器的写回路径：整体替换某图标注后应完整保留
        val coco = CocoData()
        val img = coco.addImage("a.png", 100, 100)
        val cat = coco.getOrCreateCategory("c")
        coco.addAnnotation(img.id, cat.id, intArrayOf(0, 0, 1, 1))

        val restored = TemplateAssetDataService.parseCoco(TemplateAssetDataService.serializeCoco(coco))
        restored.setAnnotationsForImage(img.id, emptyList())
        restored.addAnnotation(img.id, cat.id, intArrayOf(5, 6, 7, 8))
        restored.addAnnotation(img.id, cat.id, intArrayOf(9, 10, 11, 12))

        val reloaded = TemplateAssetDataService.parseCoco(TemplateAssetDataService.serializeCoco(restored))
        val boxes = reloaded.annotationsForImage(img.id).map { it.bbox.toList() }
        assertEquals(listOf(listOf(5, 6, 7, 8), listOf(9, 10, 11, 12)), boxes)
    }

    @Test
    fun `supercategory survives a round trip and new categories write empty string`() {
        val source = TemplateAssetDataService.parseCoco(
            com.fasterxml.jackson.databind.ObjectMapper().readTree(
                """
                {"images":[],"annotations":[],"categories":[
                  {"id":1,"name":"imported","supercategory":"ui"},
                  {"id":2,"name":"plain","supercategory":null}
                ]}
                """.trimIndent(),
            ),
        )
        assertEquals("ui", source.categories.first { it.name == "imported" }.supercategory)
        assertEquals("", source.categories.first { it.name == "plain" }.supercategory)

        val roundTripped = TemplateAssetDataService.parseCoco(TemplateAssetDataService.serializeCoco(source))
        assertEquals("ui", roundTripped.categories.first { it.name == "imported" }.supercategory)

        val fresh = CocoData()
        fresh.getOrCreateCategory("new_cat")
        val node = TemplateAssetDataService.serializeCoco(fresh)
        assertEquals("", node.get("categories")[0].get("supercategory").asText())
    }

    @Test
    fun `image lookup list and delete match the full filename`() {
        val root = TestTmp.create("ok-coco-key")
        val templates = root.resolve("ok_templates").apply { mkdirs() }
        val diskFile = templates.resolve("shot_001.png").apply { writeBytes(byteArrayOf()) }
        val coco = CocoData()
        val image = coco.addImage("Shot_001.PNG", 10, 20)
        val category = coco.getOrCreateCategory("icon")
        coco.addAnnotation(image.id, category.id, intArrayOf(1, 2, 3, 4))
        templates.resolve("coco_annotations.json")
            .writeText(TemplateAssetDataService.serializeCoco(coco).toPrettyString())

        // 这些方法只使用项目路径参数，不查询 Project；代理让测试走真实服务路径。
        val project = Proxy.newProxyInstance(
            Project::class.java.classLoader,
            arrayOf(Project::class.java),
        ) { _, _, _ -> null } as Project
        val service = TemplateAssetDataService(project).also { it.templateRenderer = TestTemplateRenderer }
        service.load(root.absolutePath, "ok_templates")

        assertEquals("shot_001", coco.filenameKey("nested\\SHOT_001.PNG"))
        assertEquals(image, service.getImageEntryForFile("shot_001.png"))
        assertEquals(image, service.getImageEntryForFile("SHOT_001.PNG"))
        assertEquals(null, service.getImageEntryForFile("shot_001"))
        val jpg = service.addImageEntry("SHOT_001.jpg", 99, 99)
        assertNotEquals(image.id, jpg.id)
        val listed = service.listImages().single()
        assertEquals(10, listed.width, "大小写不一致时仍须读到 COCO 宽度")
        assertEquals(20, listed.height)
        assertEquals(1, listed.annotations.size)

        assertTrue(service.deleteImage(diskFile))
        assertTrue(!diskFile.exists())
        assertEquals(null, service.getImageEntryForFile("shot_001.png"))
        assertEquals(jpg.id, service.getImageEntryForFile("SHOT_001.jpg")?.id)
        val afterDelete = com.fasterxml.jackson.databind.ObjectMapper().readTree(
            templates.resolve("coco_annotations.json"),
        )
        assertEquals(1, afterDelete.get("images").size())
        assertEquals("SHOT_001.jpg", afterDelete.get("images")[0].get("file_name").asText())
        assertEquals(0, afterDelete.get("annotations").size())
        assertEquals(0, afterDelete.get("categories").size())
    }

    @Test
    fun `image dimensions can be read from a header without decoding pixels`() {
        val root = TestTmp.create("ok-coco-header-size")
        val templates = root.resolve("ok_templates").apply { mkdirs() }
        val image = templates.resolve("header-only.png")
        val encoded = java.io.ByteArrayOutputStream().also { out ->
            javax.imageio.ImageIO.write(java.awt.image.BufferedImage(7, 5, java.awt.image.BufferedImage.TYPE_INT_RGB), "png", out)
        }.toByteArray()
        image.writeBytes(encoded.copyOfRange(0, 33)) // PNG signature + IHDR; no pixel data to decode.

        val coco = CocoData()
        coco.addImage(image.name, 0, 0)
        templates.resolve("coco_annotations.json")
            .writeText(TemplateAssetDataService.serializeCoco(coco).toPrettyString())

        val service = serviceAt(root)
        assertEquals(7 to 5, service.readImageHeaderSize(image))
        val listed = service.listImages().single()
        assertEquals(7 to 5, listed.width to listed.height)
    }

    @Test
    fun `annotation edits save all images as one COCO update`() {
        val root = TestTmp.create("ok-coco-annotation-save")
        val service = serviceAt(root)
        val old = service.addImageEntry("old.png", 100, 80)
        assertTrue(service.saveAnnotationEdits(listOf(
            CocoAnnotationEdit("old.png", null, listOf("old-category" to intArrayOf(1, 2, 3, 4))),
            CocoAnnotationEdit("new.png", 50 to 40, listOf("new-category" to intArrayOf(5, 6, 7, 8))),
        )))

        val restored = serviceAt(root)
        assertNotNull(restored.getImageEntryForFile("old.png"))
        assertEquals(listOf(1, 2, 3, 4), restored.getAnnotationsForImage(old.id).single().bbox.toList())
        val newImage = restored.getImageEntryForFile("new.png")!!
        assertEquals(50 to 40, newImage.width to newImage.height)
        assertEquals(listOf(5, 6, 7, 8), restored.getAnnotationsForImage(newImage.id).single().bbox.toList())
    }

    @Test
    fun `swapping annotations writes the other images boxes to each destination`() {
        val root = TestTmp.create("ok-coco-annotation-swap")
        val service = serviceAt(root)
        val source = service.addImageEntry("source.png", 200, 100)
        val target = service.addImageEntry("target.png", 100, 50)
        val sourceCategory = service.getOrCreateCategory("source-mark")
        val targetCategory = service.getOrCreateCategory("target-mark")
        service.replaceAnnotationsForImage(source.id, listOf(sourceCategory.id to intArrayOf(20, 10, 40, 20)))
        service.replaceAnnotationsForImage(target.id, listOf(targetCategory.id to intArrayOf(30, 10, 20, 10)))
        assertTrue(service.save())

        val edits = AnnotationSwap.editsForSwap(
            "source.png", AnnotationSwap.Size(200, 100), listOf("source-mark" to intArrayOf(20, 10, 40, 20)),
            "target.png", AnnotationSwap.Size(100, 50), listOf("target-mark" to intArrayOf(30, 10, 20, 10)),
        )
        assertEquals(listOf("source.png", "target.png"), edits.map { it.fileName })
        assertTrue(service.saveAnnotationEdits(edits))

        val restored = serviceAt(root)
        val names = restored.categories().associate { it.id to it.name }
        val sourceAnnotation = restored.getAnnotationsForImage(source.id).single()
        val targetAnnotation = restored.getAnnotationsForImage(target.id).single()
        assertEquals("target-mark", names[sourceAnnotation.categoryId])
        assertEquals(listOf(60, 20, 40, 20), sourceAnnotation.bbox.toList())
        assertEquals("source-mark", names[targetAnnotation.categoryId])
        assertEquals(listOf(10, 5, 20, 10), targetAnnotation.bbox.toList())
    }

    @Test
    fun `swap save rejects snapshots changed in memory or on disk`() {
        val root = TestTmp.create("ok-coco-annotation-swap-snapshot")
        val service = serviceAt(root)
        val source = service.addImageEntry("source.png", 10, 10)
        val target = service.addImageEntry("target.png", 10, 10)
        val category = service.getOrCreateCategory("mark")
        service.replaceAnnotationsForImage(source.id, listOf(category.id to intArrayOf(1, 1, 2, 2)))
        assertTrue(service.save())
        val expected = mapOf(
            "source.png" to listOf("mark" to intArrayOf(1, 1, 2, 2)),
            "target.png" to emptyList<Pair<String, IntArray>>(),
        )
        val edits = AnnotationSwap.editsForSwap(
            "source.png", AnnotationSwap.Size(10, 10), expected.getValue("source.png"),
            "target.png", AnnotationSwap.Size(10, 10), emptyList(),
        )
        val cocoFile = root.resolve("ok_templates/coco_annotations.json")
        val sizes = swapSizes(root)

        // Another in-IDE editor saved new boxes for the target through the shared service.
        assertTrue(service.saveAnnotationEdits(listOf(
            CocoAnnotationEdit("target.png", null, listOf("mark" to intArrayOf(3, 3, 1, 1))),
        )))
        val afterInIdeEdit = cocoFile.readText()
        assertEquals(CocoAnnotationData.SwapSaveResult.CHANGED, service.saveSwapEdits(expected, sizes, edits))
        assertEquals(afterInIdeEdit, cocoFile.readText())

        // The stale service still matches its own memory; only the external write on disk differs.
        val stale = serviceAt(root)
        val staleExpected = mapOf(
            "source.png" to listOf("mark" to intArrayOf(1, 1, 2, 2)),
            "target.png" to listOf("mark" to intArrayOf(3, 3, 1, 1)),
        )
        assertTrue(serviceAt(root).saveAnnotationEdits(listOf(
            CocoAnnotationEdit("source.png", null, listOf("mark" to intArrayOf(9, 9, 1, 1))),
            CocoAnnotationEdit("target.png", null, emptyList()),
        )))
        val afterExternalEdit = cocoFile.readText()
        assertEquals(CocoAnnotationData.SwapSaveResult.CHANGED, stale.saveSwapEdits(staleExpected, sizes, edits))
        assertEquals(afterExternalEdit, cocoFile.readText())

        val fresh = serviceAt(root)
        val current = mapOf(
            "source.png" to listOf("mark" to intArrayOf(9, 9, 1, 1)),
            "target.png" to emptyList<Pair<String, IntArray>>(),
        )
        val freshEdits = AnnotationSwap.editsForSwap(
            "source.png", AnnotationSwap.Size(10, 10), current.getValue("source.png"),
            "target.png", AnnotationSwap.Size(10, 10), emptyList(),
        )
        assertEquals(CocoAnnotationData.SwapSaveResult.SAVED, fresh.saveSwapEdits(current, sizes, freshEdits))
        val restored = serviceAt(root)
        assertTrue(restored.getAnnotationsForImage(source.id).isEmpty())
        assertEquals(listOf(9, 9, 1, 1), restored.getAnnotationsForImage(target.id).single().bbox.toList())
    }

    /** Placeholder images without a readable header, so the size comes from COCO. */
    private fun swapSizes(root: java.io.File): Map<java.io.File, Pair<Int, Int>> {
        val dir = root.resolve("ok_templates").apply { mkdirs() }
        return listOf("source.png", "target.png").associate { name ->
            dir.resolve(name).apply { if (!exists()) writeBytes(byteArrayOf(1)) } to (10 to 10)
        }
    }

    @Test
    fun `swap save rejects other COCO changes, a deleted COCO file and replaced images`() {
        val root = TestTmp.create("ok-coco-annotation-swap-whole")
        val service = serviceAt(root)
        service.addImageEntry("source.png", 10, 10)
        service.addImageEntry("target.png", 10, 10)
        service.addImageEntry("third.png", 10, 10)
        assertTrue(service.save())
        val expected = mapOf(
            "source.png" to emptyList<Pair<String, IntArray>>(),
            "target.png" to emptyList<Pair<String, IntArray>>(),
        )
        val edits = AnnotationSwap.editsForSwap(
            "source.png", AnnotationSwap.Size(10, 10), emptyList(),
            "target.png", AnnotationSwap.Size(10, 10), emptyList(),
        )
        val cocoFile = root.resolve("ok_templates/coco_annotations.json")
        val sizes = swapSizes(root)

        // An external writer touched only a third image; the stale memory must not overwrite it.
        assertTrue(serviceAt(root).saveAnnotationEdits(listOf(
            CocoAnnotationEdit("third.png", null, listOf("mark" to intArrayOf(1, 1, 1, 1))),
        )))
        val afterThirdEdit = cocoFile.readText()
        assertEquals(CocoAnnotationData.SwapSaveResult.CHANGED, service.saveSwapEdits(expected, sizes, edits))
        assertEquals(afterThirdEdit, cocoFile.readText())

        val deleted = serviceAt(root)
        assertTrue(cocoFile.delete())
        assertEquals(CocoAnnotationData.SwapSaveResult.CHANGED, deleted.saveSwapEdits(expected, sizes, edits))
        assertFalse(cocoFile.exists(), "a deleted COCO file must not be recreated from stale memory")

        assertTrue(deleted.save())
        val replaced = serviceAt(root)
        val target = root.resolve("ok_templates/target.png")
        javax.imageio.ImageIO.write(java.awt.image.BufferedImage(4, 3, java.awt.image.BufferedImage.TYPE_INT_RGB), "png", target)
        assertEquals(4 to 3, replaced.swapImageSize(target), "the image header wins over stale COCO dimensions")
        val beforeReplace = cocoFile.readText()
        assertEquals(CocoAnnotationData.SwapSaveResult.CHANGED, replaced.saveSwapEdits(expected, sizes, edits))
        assertEquals(beforeReplace, cocoFile.readText())

        // A deleted image must not pass by falling back to its COCO size.
        assertTrue(target.delete())
        assertEquals(10 to 10, replaced.swapImageSize(target))
        assertEquals(CocoAnnotationData.SwapSaveResult.CHANGED, replaced.saveSwapEdits(expected, sizes, edits))
        assertEquals(beforeReplace, cocoFile.readText())
    }

    @Test
    fun `failed annotation write leaves in-memory COCO unchanged`() {
        val root = TestTmp.create("ok-coco-annotation-failure")
        val service = serviceAt(root)
        val old = service.addImageEntry("old.png", 100, 80)
        val category = service.getOrCreateCategory("before")
        service.replaceAnnotationsForImage(old.id, listOf(category.id to intArrayOf(1, 2, 3, 4)))
        service.save()

        // 让目标路径变成目录：写入临时文件能成功，最终替换必然失败。
        val target = root.resolve("ok_templates/coco_annotations.json")
        assertTrue(target.delete())
        assertTrue(target.mkdir())
        assertFalse(service.saveAnnotationEdits(listOf(
            CocoAnnotationEdit("old.png", null, listOf("after" to intArrayOf(5, 6, 7, 8))),
        )))
        assertEquals(listOf("before"), service.categories().map { it.name })
        assertEquals(listOf(1, 2, 3, 4), service.getAnnotationsForImage(old.id).single().bbox.toList())
        assertTrue(target.isDirectory)
        assertTrue(root.resolve("ok_templates").listFiles()?.none { it.name.endsWith(".tmp") } == true)
    }

    @Test
    fun `new annotation image without dimensions is rejected without mutation`() {
        val root = TestTmp.create("ok-coco-annotation-size")
        val service = serviceAt(root)
        assertFalse(service.saveAnnotationEdits(listOf(
            CocoAnnotationEdit("missing.png", null, listOf("icon" to intArrayOf(1, 2, 3, 4))),
        )))
        assertEquals(null, service.getImageEntryForFile("missing.png"))
        assertTrue(service.categories().isEmpty())
    }

    /**
     * 截图 / 导入 / 临时截图都**只把文件放进模板目录**，不写 `coco_annotations.json`：
     * 图片条目由标注保存流程按需补登记。旧的 `registerImageAndSave` 已删除，
     * 这里守住"导入这条路径不碰 COCO"。
     */
    @Test
    fun `importing images copies files without touching coco`() {
        val root = TestTmp.create("ok-coco-import-no-coco")
        val source = root.resolve("source.png")
        javax.imageio.ImageIO.write(java.awt.image.BufferedImage(3, 2,
            java.awt.image.BufferedImage.TYPE_INT_RGB), "png", source)
        val targetDir = root.resolve("ok_templates").apply { mkdirs() }
        val coco = targetDir.resolve("coco_annotations.json")
        // 已有登记过的 1.png（磁盘上没有）⇒ 新导入必须避开这个序号。
        val before = """{"images":[{"id":1,"file_name":"1.png","width":10,"height":10}],"annotations":[],"categories":[]}"""
        coco.writeText(before)
        val service = serviceAt(root)

        assertEquals(1, service.importImages(listOf(source), targetDir))
        assertTrue(targetDir.resolve("2.png").isFile, "文件按下一个空序号落盘")
        assertEquals(before, coco.readText(), "导入必须让 coco_annotations.json 逐字节不变")
        assertEquals(null, service.getImageEntryForFile("2.png"), "导入的图片不进 COCO")
    }

    @Test
    fun `import copies the file even when the coco path is unwritable`() {
        val root = TestTmp.create("ok-coco-import-coco-dir")
        val service = serviceAt(root)
        val source = root.resolve("source.png")
        javax.imageio.ImageIO.write(java.awt.image.BufferedImage(2, 2,
            java.awt.image.BufferedImage.TYPE_INT_RGB), "png", source)
        val targetDir = root.resolve("ok_templates").apply { mkdirs() }
        // 标注文件不可写（被占成目录）不该影响导入 —— 导入本来就不碰 COCO。
        assertTrue(targetDir.resolve("coco_annotations.json").mkdir())

        assertEquals(1, service.importImages(listOf(source), targetDir))
        assertTrue(targetDir.resolve("1.png").isFile)
        assertTrue(targetDir.resolve("coco_annotations.json").isDirectory, "导入不去动那个占位的目录")
    }

    @Test
    fun `successful import skips orphan filenames and leaves coco untouched`() {
        val root = TestTmp.create("ok-coco-import-success")
        val service = serviceAt(root)
        val source = root.resolve("source.png")
        javax.imageio.ImageIO.write(java.awt.image.BufferedImage(3, 2,
            java.awt.image.BufferedImage.TYPE_INT_RGB), "png", source)
        val targetDir = root.resolve("ok_templates").apply { mkdirs() }
        targetDir.resolve("1.png").writeBytes(byteArrayOf(1))

        assertEquals(1, service.importImages(listOf(source), targetDir))
        assertTrue(targetDir.resolve("2.png").isFile)
        val restored = serviceAt(root)
        assertEquals(null, restored.getImageEntryForFile("2.png"), "导入的图片不进 COCO")
        assertFalse(targetDir.resolve("coco_annotations.json").exists(), "导入不该凭空造出标注文件")
    }

    /** 验收项「保存标注时补上缺失的图片条目」：导入后没登记的图，保存标注时才进 COCO。 */
    @Test
    fun `saving annotations registers an image that import left unregistered`() {
        val root = TestTmp.create("ok-coco-import-then-annotate")
        val service = serviceAt(root)
        val source = root.resolve("source.png")
        javax.imageio.ImageIO.write(java.awt.image.BufferedImage(3, 2,
            java.awt.image.BufferedImage.TYPE_INT_RGB), "png", source)
        val targetDir = root.resolve("ok_templates").apply { mkdirs() }
        assertEquals(1, service.importImages(listOf(source), targetDir))
        assertEquals(null, service.getImageEntryForFile("1.png"))

        assertTrue(service.saveAnnotationEdits(listOf(
            CocoAnnotationEdit("1.png", 3 to 2, listOf("icon" to intArrayOf(0, 0, 1, 1))),
        )))
        val restored = serviceAt(root)
        val image = assertNotNull(restored.getImageEntryForFile("1.png"), "保存标注时补登记图片条目")
        assertEquals(3 to 2, image.width to image.height)
        assertEquals(1, restored.getAnnotationsForImage(image.id).size)
    }

    @Test
    fun `failed delete restores image file and COCO entry`() {
        val root = TestTmp.create("ok-coco-delete-failure")
        val service = serviceAt(root)
        val targetDir = root.resolve("ok_templates").apply { mkdirs() }
        val imageFile = targetDir.resolve("shot.png").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val image = service.addImageEntry(imageFile.name, 10, 10)
        assertTrue(service.save())
        val coco = targetDir.resolve("coco_annotations.json")
        assertTrue(coco.delete())
        assertTrue(coco.mkdir())

        assertFalse(service.deleteImage(imageFile))
        assertTrue(imageFile.exists())
        assertEquals(image, service.getImageEntryForFile(imageFile.name))
        assertTrue(targetDir.listFiles()?.none { it.name.startsWith(".ok-delete-") } == true)
    }
}
