package com.alicejump.okscripttoolkit.core

import com.alicejump.okscripttoolkit.TestTmp
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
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
        assertTrue(TemplatePublishPolicy.acceptsSplit(root, "assets", WindowConfig()))
        assertTrue(TemplatePublishPolicy.acceptsSplit(root, "assets",
            WindowConfig(templateFolder = root.resolve("assets/../assets/templates").toString(), templateFolderDeclared = true)))
        for (folder in listOf(null, "", "features", root.resolve("outside").toString())) {
            val config = WindowConfig(templateFolder = folder, templateFolderDeclared = true)
            assertFalse(TemplatePublishPolicy.acceptsSplit(root, "assets", config), folder)
            assertTrue(TemplatePublishPolicy.acceptsSplit(root, "ok_tasks/assets", config), folder)
        }
    }

    @Test
    fun `failed probe blocks main Split and requires Packed confirmation without disabling custom`() {
        val root = TestTmp.create("template-publish-unknown").toPath()
        png(root.resolve("assets/templates/button_20x12_2_3.png"))
        assertFalse(TemplatePublishPolicy.acceptsSplit(root, "assets", null))
        assertNull(TemplatePublishPolicy.splitFolder(root, "assets", null))
        assertEquals(TemplatePublishPolicy.PackedWarning.UnknownConfig,
            TemplatePublishPolicy.packedWarning(root, "assets", null))
        assertTrue(TemplatePublishPolicy.acceptsSplit(root, "ok_tasks/assets", null))
        assertNull(TemplatePublishPolicy.packedWarning(root, "ok_tasks/assets", null))
        png(root.resolve("ok_tasks/assets/templates/button_20x12_2_3.png"))
        assertIs<TemplatePublishPolicy.PackedWarning.ActiveSplit>(
            TemplatePublishPolicy.packedWarning(root, "ok_tasks/assets", null))
    }

    @Test
    fun `Packed warning uses actual enabled folder for the selected source without changing it`() {
        val root = TestTmp.create("template-publish-shadow").toPath()
        val main = root.resolve("features")
        val custom = root.resolve("ok_tasks/assets/templates")
        png(main.resolve("button_20x12_2_3.png"))
        val before = Files.readAllBytes(main.resolve("button_20x12_2_3.png"))
        val configured = WindowConfig(templateFolder = "features", templateFolderDeclared = true)
        assertEquals(TemplatePublishPolicy.PackedWarning.ActiveSplit(main), TemplatePublishPolicy.packedWarning(root, "assets", configured))
        assertNull(TemplatePublishPolicy.packedWarning(root, "ok_tasks/assets", configured))
        png(custom.resolve("button_20x12_2_3.png"))
        val disabled = WindowConfig(templateFolderDeclared = true)
        assertNull(TemplatePublishPolicy.packedWarning(root, "assets", disabled))
        assertEquals(TemplatePublishPolicy.PackedWarning.ActiveSplit(custom), TemplatePublishPolicy.packedWarning(root, "ok_tasks/assets", disabled))
        assertTrue(before.contentEquals(Files.readAllBytes(main.resolve("button_20x12_2_3.png"))))
    }

    @Test
    fun `Packed is blocked by an invalid Split source until every ordinary file is repaired`() {
        val root = TestTmp.create("template-publish-invalid").toPath()
        val folder = Files.createDirectories(root.resolve("assets/templates"))
        val config = WindowConfig()
        assertNull(TemplatePublishPolicy.packedWarning(root, "assets", config))
        Files.createDirectories(folder.resolve("directory_20x12_2_3.png"))
        Files.writeString(folder.resolve("broken_20x12_2_3.png"), "broken")
        Files.writeString(folder.resolve(".DS_Store"), "unknown")
        png(folder.resolve("outside_20x12_19_3.png"))
        png(folder.resolve("valid_20x12_2_3.png"))
        val warning = assertIs<TemplatePublishPolicy.PackedWarning.InvalidSplit>(TemplatePublishPolicy.packedWarning(root, "assets", config))
        assertEquals(folder, warning.folder)
        assertTrue(warning.reason.isNotBlank())
        for (name in listOf("broken_20x12_2_3.png", ".DS_Store", "outside_20x12_19_3.png")) Files.delete(folder.resolve(name))
        assertEquals(TemplatePublishPolicy.PackedWarning.ActiveSplit(folder), TemplatePublishPolicy.packedWarning(root, "assets", config))
    }

    @Test
    fun `Packed priority uses the same readable crop formats as the runtime`() {
        val root = TestTmp.create("template-publish-readable").toPath()
        val folder = Files.createDirectories(root.resolve("assets/templates"))
        assertTrue(ImageIO.write(BufferedImage(3, 2, BufferedImage.TYPE_INT_RGB), "jpeg", folder.resolve("image_20x12_2_3.png").toFile()))
        assertEquals(TemplatePublishPolicy.PackedWarning.ActiveSplit(folder), TemplatePublishPolicy.packedWarning(root, "assets", WindowConfig()))
    }
}
