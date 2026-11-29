package com.alicejump.okscripttoolkit.core

import com.fasterxml.jackson.databind.ObjectMapper
import com.intellij.openapi.project.Project
import java.lang.reflect.Proxy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WindowConfigProbeTest {
    private val capture = ScreenshotCapture(Proxy.newProxyInstance(Project::class.java.classLoader,
        arrayOf(Project::class.java)) { _, _, _ -> null } as Project)
    private val json = ObjectMapper()

    @Test
    fun `unresolved template paths retain window and COCO fields without becoming an omitted source`() {
        val config = assertNotNull(capture.windowConfigFromProbe(json.readTree("""{
            "ok":true,"exe":["game.exe"],"title":"Game","hwnd_class":"GameWindow",
            "coco_feature_json":"runtime/features.json","label_enum_relative_path":"data/Labels.py",
            "template_folder":null,"template_folder_declared":true,"template_folder_resolved":false
        }""")))
        assertFalse(config.templateFolderResolved)
        assertTrue(config.templateFolderDeclared)
        assertNull(config.templateFolder)
        assertEquals(listOf("game.exe"), config.exe)
        assertEquals("Game", config.title)
        assertEquals("GameWindow", config.hwndClass)
        assertEquals("runtime/features.json", config.cocoFeatureJson)
        assertEquals("data/Labels.py", config.labelEnumRelativePath)
    }

    @Test
    fun `omitted old payloads disabled sources and literal paths stay distinguishable`() {
        val omitted = assertNotNull(capture.windowConfigFromProbe(json.readTree("""{"ok":true}""")))
        assertTrue(omitted.templateFolderResolved)
        assertFalse(omitted.templateFolderDeclared)
        for (folder in listOf("null", "\"\"", "\"runtime/crops\"")) {
            val config = assertNotNull(capture.windowConfigFromProbe(json.readTree("""{
                "ok":true,"template_folder":$folder,"template_folder_declared":true,"template_folder_resolved":true
            }""")))
            assertTrue(config.templateFolderResolved)
            assertTrue(config.templateFolderDeclared)
            assertEquals(json.readTree(folder).takeIf { it.isTextual }?.asText(), config.templateFolder)
        }
        assertNull(capture.windowConfigFromProbe(json.readTree("""{"ok":false}""")))
    }
}
