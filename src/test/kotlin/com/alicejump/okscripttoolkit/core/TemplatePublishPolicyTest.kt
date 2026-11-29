package com.alicejump.okscripttoolkit.core

import com.alicejump.okscripttoolkit.TestTmp
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TemplatePublishPolicyTest {
    private fun png(file: Path, width: Int = 3, height: Int = 2) {
        Files.createDirectories(file.parent)
        assertTrue(ImageIO.write(BufferedImage(width, height, BufferedImage.TYPE_INT_RGB), "png", file.toFile()))
    }

    @Test
    fun `Split target must match enabled runtime folder and custom remains available`() {
        val root = TestTmp.create("template-publish-target").toPath()
        assertTrue(TemplatePublishPolicy.acceptsSplit(root, "assets", null))
        assertTrue(TemplatePublishPolicy.acceptsSplit(root, "assets",
            WindowConfig(templateFolder = root.resolve("assets/../assets/templates").toString(), templateFolderDeclared = true)))
        for (folder in listOf(null, "", "features", root.resolve("outside").toString())) {
            val config = WindowConfig(templateFolder = folder, templateFolderDeclared = true)
            assertFalse(TemplatePublishPolicy.acceptsSplit(root, "assets", config), folder)
            assertTrue(TemplatePublishPolicy.acceptsSplit(root, "ok_tasks/assets", config), folder)
        }
    }

    @Test
    fun `Packed warning uses actual enabled folder for the selected source without changing it`() {
        val root = TestTmp.create("template-publish-shadow").toPath()
        val main = root.resolve("features")
        val custom = root.resolve("ok_tasks/assets/templates")
        png(main.resolve("button_20x12_2_3.png"))
        val before = Files.readAllBytes(main.resolve("button_20x12_2_3.png"))
        val configured = WindowConfig(templateFolder = "features", templateFolderDeclared = true)
        assertEquals(main, TemplatePublishPolicy.packedShadowFolder(root, "assets", configured))
        assertNull(TemplatePublishPolicy.packedShadowFolder(root, "ok_tasks/assets", configured))
        png(custom.resolve("button_20x12_2_3.png"))
        val disabled = WindowConfig(templateFolderDeclared = true)
        assertNull(TemplatePublishPolicy.packedShadowFolder(root, "assets", disabled))
        assertEquals(custom, TemplatePublishPolicy.packedShadowFolder(root, "ok_tasks/assets", disabled))
        assertTrue(before.contentEquals(Files.readAllBytes(main.resolve("button_20x12_2_3.png"))))
    }

    @Test
    fun `Packed warning ignores empty directories invalid files and invalid crop geometry`() {
        val root = TestTmp.create("template-publish-invalid").toPath()
        val folder = Files.createDirectories(root.resolve("assets/templates"))
        assertNull(TemplatePublishPolicy.packedShadowFolder(root, "assets", null))
        Files.createDirectories(folder.resolve("directory_20x12_2_3.png"))
        Files.writeString(folder.resolve("broken_20x12_2_3.png"), "broken")
        assertTrue(ImageIO.write(BufferedImage(3, 2, BufferedImage.TYPE_INT_RGB), "jpeg", folder.resolve("jpeg_20x12_2_3.png").toFile()))
        png(folder.resolve("unknown.png"))
        png(folder.resolve("outside_20x12_19_3.png"))
        assertNull(TemplatePublishPolicy.packedShadowFolder(root, "assets", null))
        png(folder.resolve("valid_20x12_2_3.png"))
        assertEquals(folder, TemplatePublishPolicy.packedShadowFolder(root, "assets", null))
    }
}
