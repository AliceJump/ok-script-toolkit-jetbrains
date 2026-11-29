package com.alicejump.okscripttoolkit.core

import com.alicejump.okscripttoolkit.TestTmp
import com.alicejump.okscripttoolkit.settings.OkScriptToolkitSettings
import com.fasterxml.jackson.databind.ObjectMapper
import com.intellij.openapi.project.Project
import com.intellij.util.messages.MessageBus
import java.awt.image.BufferedImage
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OkProjectDataServiceRuntimeTest {
    @Test
    fun `a completed null probe disables main Split until a successful legacy probe restores it`() {
        assertFailedProbeAndRecovery { null }
    }

    @Test
    fun `a thrown probe failure disables main Split until a successful legacy probe restores it`() {
        assertFailedProbeAndRecovery { throw IllegalStateException("interpreter unavailable") }
    }

    private fun assertFailedProbeAndRecovery(probe: (String) -> WindowConfig?) {
        Fixture().use { fixture ->
            val entered = CountDownLatch(1)
            val finish = CountDownLatch(1)
            val pending = fixture.probe { root ->
                entered.countDown()
                check(finish.await(5, TimeUnit.SECONDS))
                probe(root)
            }
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                fixture.assertLoaded(defaultEnabled = true, diagnostic = false)
            } finally {
                finish.countDown()
                pending.get(5, TimeUnit.SECONDS)
            }

            fixture.assertLoaded(defaultEnabled = false, diagnostic = true)
            // Repeated reads use the completed failed result rather than treating it as unprobed.
            fixture.assertLoaded(defaultEnabled = false, diagnostic = true)

            val legacy = assertNotNull(ScreenshotCapture(fixture.project).windowConfigFromProbe(
                ObjectMapper().readTree("""{"ok":true}""")))
            assertTrue(legacy.templateFolderResolved)
            fixture.probe { legacy }.get(5, TimeUnit.SECONDS)
            fixture.assertLoaded(defaultEnabled = true, diagnostic = false)
        }
    }

    /** Real service completion and source selection; only the external Python call is replaced. */
    private class Fixture : AutoCloseable {
        val root = TestTmp.create("runtime-completed-probe").toPath()
        private val services = mutableMapOf<Class<*>, Any>()
        @Volatile private var disposed = false
        private val bus = Proxy.newProxyInstance(MessageBus::class.java.classLoader,
            arrayOf(MessageBus::class.java)) { _, method, _ ->
            if (method.name == "syncPublisher") OkDataChangeListener { } else null
        } as MessageBus
        val project = Proxy.newProxyInstance(Project::class.java.classLoader,
            arrayOf(Project::class.java)) { _, method, args ->
            when (method.name) {
                "getService" -> services[args!![0]]
                "getBasePath" -> root.toString()
                "isDisposed" -> disposed
                "getMessageBus" -> bus
                else -> null
            }
        } as Project
        private val service: OkProjectDataService
        private val mainCrop = root.resolve("assets/templates/button_20x12_2_3.png")
        private val customCrop = root.resolve("ok_tasks/assets/templates/custom_only_20x12_2_3.png")
        private val original = root.resolve("assets/original.png")

        init {
            services[OkScriptToolkitSettings::class.java] = OkScriptToolkitSettings(project).also {
                it.state.okScriptProjectPath = root.toString()
            }
            services[ProjectConventionConfig::class.java] = ProjectConventionConfig(project)
            service = OkProjectDataService(project)
            png(original, 20, 12)
            png(mainCrop, 4, 2)
            png(mainCrop.resolveSibling("default_only_20x12_2_3.png"), 4, 2)
            png(customCrop, 4, 2)
            Files.writeString(root.resolve("assets/coco_annotations.json"), """{
                "images":[{"id":1,"file_name":"original.png","width":20,"height":12}],
                "categories":[{"id":1,"name":"button"}],
                "annotations":[{"id":1,"image_id":1,"category_id":1,"bbox":[2,3,4,2]}]
            }""")
        }

        fun probe(readConfig: (String) -> WindowConfig?): CompletableFuture<*> {
            val queue = OkProjectDataService::class.java.getDeclaredField("cocoProbes").apply {
                isAccessible = true
            }.get(service) as ConfigProbeQueue
            assertTrue(queue.request(root.toString(), force = true, resolvedRoot = null))
            return OkProjectDataService::class.java.getDeclaredMethod("startCocoFeatureProbe",
                String::class.java, Function1::class.java).apply { isAccessible = true }
                .invoke(service, root.toString(), readConfig) as CompletableFuture<*>
        }

        @Suppress("UNCHECKED_CAST")
        fun assertLoaded(defaultEnabled: Boolean, diagnostic: Boolean) {
            val sources = OkProjectDataService::class.java.getDeclaredMethod("runtimeTemplateSources", Path::class.java)
                .apply { isAccessible = true }.invoke(service, root) as List<RuntimeTemplateSources.Source>
            val diagnostics = mutableListOf<Pair<Path, Throwable>>()
            val features = RuntimeTemplateSources.load(sources) { folder, error -> diagnostics += folder to error }
            assertEquals(if (defaultEnabled) mainCrop else original, features.getValue("button").imagePath)
            assertEquals(defaultEnabled, "default_only" in features)
            if (!defaultEnabled) assertNull(features.getValue("button").referenceGeometry)
            assertEquals(customCrop, features.getValue("custom_only").imagePath)
            assertEquals(if (defaultEnabled) listOf(mainCrop.parent, customCrop.parent) else listOf(customCrop.parent),
                service.splitTemplateFolders())
            if (diagnostic) {
                assertEquals(root, diagnostics.single().first)
                assertTrue(diagnostics.single().second.message.orEmpty().contains("config.py"))
            } else {
                assertTrue(diagnostics.isEmpty())
            }
            assertFalse(disposed)
        }

        override fun close() { disposed = true }

        private fun png(file: Path, width: Int, height: Int) {
            Files.createDirectories(file.parent)
            assertTrue(ImageIO.write(BufferedImage(width, height, BufferedImage.TYPE_INT_RGB), "png", file.toFile()))
        }
    }
}
