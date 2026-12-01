package com.alicejump.okscripttoolkit.core

import java.io.File
import java.nio.charset.StandardCharsets
import java.util.Properties
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Kotlin 侧全部三套语言包（`OkScriptToolkitBundle`、`OkScriptToolkitAnnotationBundle`、
 * `OkScriptToolkitGettingStartedBundle`）的 6 语种键对等性与 `MessageFormat` 格式安全性。
 */
class BundleParityTest {

    private val messagesDir: File get() = TestMessages.dir

    private val bundleFamilies = listOf(
        "OkScriptToolkitBundle",
        "OkScriptToolkitAnnotationBundle",
        "OkScriptToolkitGettingStartedBundle",
    )

    private val expectedSuffixes = setOf("", "_zh_CN", "_zh_TW", "_ja", "_ko", "_es")

    private fun loadProperties(file: File): Properties = Properties().also { props ->
        file.reader(StandardCharsets.UTF_8).use(props::load)
    }

    @Test
    fun `every locale bundle carries the same keys as its base bundle across all families`() {
        val allFiles = messagesDir.listFiles()?.filter { it.isFile && it.name.endsWith(".properties") }.orEmpty()
        assertTrue(allFiles.isNotEmpty(), "messages 目录不应为空：${messagesDir.path}")

        val report = StringBuilder()
        for (family in bundleFamilies) {
            val baseName = "$family.properties"
            val familyFiles = allFiles.filter {
                it.name == baseName || it.name.startsWith("${family}_")
            }.sortedBy { it.name }

            val actualSuffixes = familyFiles.map {
                it.name.removePrefix(family).removeSuffix(".properties")
            }.toSet()
            assertEquals(expectedSuffixes, actualSuffixes, "$family 必须完整包含 6 个语种文件")

            val baseKeys = loadProperties(File(messagesDir, baseName)).stringPropertyNames()
            assertTrue(baseKeys.isNotEmpty(), "基准 bundle 不应为空：$baseName")

            for (file in familyFiles) {
                if (file.name == baseName) continue
                val keys = loadProperties(file).stringPropertyNames()
                val missing = (baseKeys - keys).sorted()
                val extra = (keys - baseKeys).sorted()
                if (missing.isNotEmpty() || extra.isNotEmpty()) {
                    report.append("\n  ✗ ").append(file.name).append('\n')
                    missing.forEach { report.append("      缺少: ").append(it).append('\n') }
                    extra.forEach { report.append("      多余（不在 $baseName 里）: ").append(it).append('\n') }
                }
            }
        }

        assertTrue(
            report.isEmpty(),
            "语言包键集不一致（缺键会静默回落成英文）：$report",
        )
    }

    @Test
    fun `regression guard - a missing key really is detected`() {
        val base = setOf("a.one", "b.two")
        val locale = setOf("a.one")
        assertTrue((base - locale).isNotEmpty(), "缺键必须能被检出")
        assertTrue((base - locale) == setOf("b.two"))
    }

    @Test
    fun `messages in every bundle and locale can be formatted by MessageFormat without error`() {
        val allFiles = messagesDir.listFiles()
            ?.filter { it.isFile && it.name.endsWith(".properties") }
            ?.sortedBy { it.name }
            .orEmpty()
        assertTrue(allFiles.size >= 18, "应至少包含 3 套 × 6 语种共 18 个 properties 文件，实际：${allFiles.size}")

        val failures = StringBuilder()
        val placeholderPattern = Regex("\\{\\d+[},]")
        val sampleArgs = Array<Any>(10) { "p$it" }
        for (file in allFiles) {
            val properties = loadProperties(file)
            for (key in properties.stringPropertyNames().sorted()) {
                val value = properties.getProperty(key)
                // 传 10 个参数（覆盖 pixel.readout 的 {0}..{6} 等多参数模板），验证无裸单引号吞占位符或语法错误
                val formattedWithArgs = runCatching {
                    java.text.MessageFormat.format(value, *sampleArgs)
                }
                formattedWithArgs.exceptionOrNull()?.let { error ->
                    failures.append("\n  ✗ ").append(file.name).append(':').append(key)
                        .append(" -> ").append(error.message)
                }
                if (placeholderPattern.containsMatchIn(value)) {
                    val rendered = formattedWithArgs.getOrNull().orEmpty()
                    if (Regex("\\{\\d+}").containsMatchIn(rendered)) {
                        failures.append("\n  ✗ ").append(file.name).append(':').append(key)
                            .append(" 含未展开占位符（可能被裸单引号吞没）：").append(rendered)
                    }
                }
            }
        }

        assertTrue(
            failures.isEmpty(),
            "以下消息在 MessageFormat 下有问题（单引号需要写成 '' ）：$failures",
        )
    }
}
