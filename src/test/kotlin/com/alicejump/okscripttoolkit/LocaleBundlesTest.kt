package com.alicejump.okscripttoolkit

import com.intellij.openapi.application.ApplicationManager
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class LocaleBundlesTest {
    @Test
    fun `absent IDE application uses JVM locale for default bundle lookup`() {
        assertNull(ApplicationManager.getApplication())
        val previous = Locale.getDefault()
        val previousDisplay = Locale.getDefault(Locale.Category.DISPLAY)
        val previousFormat = Locale.getDefault(Locale.Category.FORMAT)
        try {
            Locale.setDefault(Locale.SIMPLIFIED_CHINESE)
            assertEquals(Locale.SIMPLIFIED_CHINESE, LocaleBundles.ideLocale())
            assertEquals(
                Locale.SIMPLIFIED_CHINESE,
                LocaleBundles.bundle("messages.OkScriptToolkitAnnotationBundle").locale,
            )
        } finally {
            Locale.setDefault(previous)
            Locale.setDefault(Locale.Category.DISPLAY, previousDisplay)
            Locale.setDefault(Locale.Category.FORMAT, previousFormat)
        }
    }

    @Test
    fun `zh HK falls back to zh CN before base bundle`() {
        val bundle = LocaleBundles.bundle(
            "messages.OkScriptToolkitAnnotationBundle",
            Locale.of("zh", "HK"),
        )
        assertEquals(Locale.of("zh", "CN"), bundle.locale)
    }

    @Test
    fun `regional locale falls back to matching language bundle before base`() {
        val bundle = LocaleBundles.bundle(
            "messages.OkScriptToolkitAnnotationBundle",
            Locale.of("ja", "JP"),
        )
        assertEquals(Locale.JAPANESE, bundle.locale)
    }
}
