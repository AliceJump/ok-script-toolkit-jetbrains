package com.alicejump.okscripttoolkit.ui

import com.alicejump.okscripttoolkit.TestTmp
import com.alicejump.okscripttoolkit.core.ConfigurablePositionPublisher
import com.alicejump.okscripttoolkit.core.PositionPublishDefaults
import com.alicejump.okscripttoolkit.core.PositionPublisherService
import com.alicejump.okscripttoolkit.core.PositionResource
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PositionPublishConfirmationTest {
    private fun positions() = PositionResource.PublishResult(
        listOf(PositionResource.RuntimePosition("button", listOf(0.1, 0.2))), emptyList())

    @Test
    fun `a handwritten sibling appearing on retry needs its own confirmation before either file changes`() {
        for (latePhase in listOf("collect", "probe")) for (acceptNew in listOf(false, true))
            for (firstName in listOf("ScreenRatio.py", "PositionMap.py")) {
                val root = TestTmp.create("position-approved-siblings").toPath()
                val directory = Files.createDirectories(root.resolve("generated"))
                val first = Files.writeString(directory.resolve(firstName), "first handwritten content")
                val later = directory.resolve(if (firstName == "ScreenRatio.py") "PositionMap.py" else "ScreenRatio.py")
                val confirmations = mutableListOf<List<Path>>()
                var attempts = 0
                var probes = 0
                val result = publishPositionsWithConfirmation({ true }, { approved ->
                    ConfigurablePositionPublisher.publish(PositionPublisherService.Format.PYTHON, "generated", approved, {
                        attempts++
                        if (attempts == 2 && latePhase == "collect") Files.writeString(later, "later handwritten content")
                        positions()
                    }, { root }) {
                        probes++
                        if (probes == 1 && latePhase == "probe") Files.writeString(later, "later handwritten content")
                    }
                }, { it.conflicts }, { conflict ->
                    confirmations += conflict.conflicts
                    assertTrue(conflict.written.isEmpty())
                    assertEquals("first handwritten content", Files.readString(first))
                    if (confirmations.size == 1) {
                        assertEquals(listOf(first), conflict.conflicts)
                        assertFalse(Files.exists(later))
                        true
                    } else {
                        assertEquals(listOf(later), conflict.conflicts)
                        assertEquals("later handwritten content", Files.readString(later))
                        acceptNew
                    }
                })
                assertEquals(listOf(listOf(first), listOf(later)), confirmations,
                    "only the files shown in each dialog may be approved")
                assertEquals(if (acceptNew) 3 else 2, attempts)
                if (acceptNew) {
                    assertEquals(listOf(directory.resolve("ScreenRatio.py"), directory.resolve("PositionMap.py")),
                        assertNotNull(result).written)
                    assertTrue(result.conflicts.isEmpty())
                    for (file in listOf(first, later)) assertTrue(Files.readString(file).startsWith(PositionResource.GENERATED_MARKER))
                } else {
                    assertNull(result)
                    assertEquals("first handwritten content", Files.readString(first))
                    assertEquals("later handwritten content", Files.readString(later))
                }
            }
    }

    @Test
    fun `custom JSON needs its displayed confirmation while default JSON and explicit full overwrite keep their behavior`() {
        for (accept in listOf(false, true)) {
            val root = TestTmp.create("position-approved-json").toPath()
            val target = root.resolve("generated/positions.json")
            var attempts = 0
            var confirmations = 0
            val result = publishPositionsWithConfirmation({ true }, { approved ->
                ConfigurablePositionPublisher.publish(PositionPublisherService.Format.JSON, "generated/positions.json", approved,
                    { attempts++; positions() }, { root }) {
                    if (attempts == 1) {
                        Files.createDirectories(target.parent)
                        Files.writeString(target, "handwritten JSON from probe")
                    }
                }
            }, { it.conflicts }, { conflict ->
                confirmations++
                assertEquals(listOf(target), conflict.conflicts)
                assertEquals("handwritten JSON from probe", Files.readString(target))
                accept
            })
            assertEquals(1, confirmations)
            assertEquals(if (accept) 2 else 1, attempts)
            if (accept) assertEquals(listOf(target), assertNotNull(result).written)
            else {
                assertNull(result)
                assertEquals("handwritten JSON from probe", Files.readString(target))
            }
        }

        for (format in PositionPublisherService.Format.entries) {
            val root = TestTmp.create("position-explicit-full-overwrite").toPath()
            val target = if (format == PositionPublisherService.Format.JSON) "generated/positions.json" else "generated"
            val result = ConfigurablePositionPublisher.publish(format, target, true, { positions() }, { root }) { files ->
                files.forEach { Files.createDirectories(it.parent); Files.writeString(it, "manual content") }
            }
            assertTrue(result.errors.isEmpty())
            assertTrue(result.conflicts.isEmpty())
            assertEquals(if (format == PositionPublisherService.Format.JSON) 1 else 2, result.written.size)
            result.written.forEach { assertFalse(Files.readString(it).contains("manual content")) }
        }
        val root = TestTmp.create("position-default-json-confirmation").toPath()
        val result = publishPositionsWithConfirmation({ true }, { approved ->
            ConfigurablePositionPublisher.publish(PositionPublisherService.Format.JSON, PositionPublishDefaults.JSON_PATH,
                approved, { positions() }, { root }) { files ->
                Files.createDirectories(files.single().parent)
                Files.writeString(files.single(), "old default JSON")
            }
        }, { it.conflicts }, { error("default JSON does not need an overwrite dialog") })
        assertEquals(listOf(root.resolve(PositionPublishDefaults.JSON_PATH)), assertNotNull(result).written)
    }

    @Test
    fun `an unchanged conflict stops without claiming success or repeating the same approval`() {
        val file = TestTmp.create("position-no-approval-progress").toPath().resolve("ScreenRatio.py")
        var attempts = 0
        var confirmations = 0
        val result = publishPositionsWithConfirmation({ true }, {
            attempts++
            PositionPublisherService.Result(conflicts = listOf(file))
        }, { it.conflicts }, { confirmations++; true })
        assertNull(result)
        assertEquals(2, attempts)
        assertEquals(1, confirmations)
    }
}
