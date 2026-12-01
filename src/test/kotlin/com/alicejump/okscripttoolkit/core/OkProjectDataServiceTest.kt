package com.alicejump.okscripttoolkit.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class OkProjectDataServiceTest {
    @Test
    fun `parse PO entries and multiline values`() {
        val entries = OkProjectDataService.parsePo(
            """
            msgid "体力.*"
            msgstr "体力[0-9]+"

            msgid "借 款 "
            "金 额"
            msgstr "Loan "
            "Amount"
            """.trimIndent(),
        ).toMap()

        assertEquals("体力[0-9]+", entries["体力.*"])
        assertEquals("Loan Amount", entries["借 款 金 额"])
    }

    @Test
    fun `parse PO skips fuzzy entries and isolates msgctxt and plural sections`() {
        val po = """
            #, fuzzy, python-format
            msgid "模糊条目"
            msgstr "不应生效"

            #, fuzzy
            msgctxt "menu"
            msgid "带上下文的模糊条目"
            msgstr "也不应生效"

            msgctxt "battle"
            "multiline_ctx"
            msgid "连携技"
            msgstr "Combo Skill"

            msgid "%d 个道具"
            msgid_plural "%d 个"
            "道具复数"
            msgstr[0] "%d item"
            " singular"
            msgstr[1] "%d items"
            " plural"
        """.trimIndent()

        val entries = OkProjectDataService.parsePo(po).toMap()
        assertFalse("模糊条目" in entries)
        assertFalse("带上下文的模糊条目" in entries)
        assertEquals("Combo Skill", entries["连携技"])
        assertEquals("%d item singular", entries["%d 个道具"])
    }

    @Test
    fun `parse PO ignores blank lines without losing fields continuations or fuzzy flags`() {
        val entries = OkProjectDataService.parsePo("""
            msgid "Open"

            msgstr "Abrir"

            #, fuzzy

            msgctxt "menu"

            msgid "Open"

            msgstr "Wrong"

            msgid "Continued"
            msgstr "Con"

            "tinued"
        """.trimIndent()).toMap()

        assertEquals(mapOf("Open" to "Abrir", "Continued" to "Continued"), entries)
    }

    @Test
    fun `parse PO preserves fields and continuations across comments with untranslated fallback`() {
        val entries = OkProjectDataService.parsePo("""
            msgid "Open"
            # translator note between fields
            msgstr "Abrir"

            msgid "Contin"
            # translator note within the source text
            "ued"
            msgstr "Tra"
            # translator note within the translation
            "ducido"

            msgid "Untranslated"
            # no translation supplied
            msgstr ""

            msgid "Missing translation field"
            # retain the source key while the entry is being edited

            msgid "After"
            msgstr "Despues"
        """.trimIndent()).toMap()

        assertEquals(mapOf(
            "Open" to "Abrir",
            "Continued" to "Traducido",
            "Untranslated" to "",
            "Missing translation field" to "",
            "After" to "Despues",
        ), entries)
    }

    @Test
    fun `parse PO does not leak obsolete fuzzy flags into following live entries`() {
        val entries = OkProjectDataService.parsePo("""
            msgid "Before"
            msgstr "Antes"

            #, fuzzy
            #~ msgctxt "old context"
            #~ msgid "Old"
            #~ msgstr "Viejo"

            msgid "Open"
            msgstr "Abrir"

            #~ #, fuzzy
            #~ msgid "Other old entry"
            #~ msgstr "Otra"

            msgid "Next"
            msgstr "Siguiente"

            #, fuzzy

            msgid "Live fuzzy"

            msgstr "Must still be skipped"

            msgid "After fuzzy"
            msgstr "Valid"
        """.trimIndent()).toMap()

        assertEquals(mapOf("Before" to "Antes", "Open" to "Abrir", "Next" to "Siguiente",
            "After fuzzy" to "Valid"), entries)
    }

    @Test
    fun `parse PO decodes numeric escape bytes across adjacent strings and continuation lines`() {
        val entries = OkProjectDataService.parsePo("""
            msgid "caf\303"
            "\251"
            msgstr "caf\xC3" "\xA9"

            msgid "mixed"
            msgstr "中文😀 caf" "\303"
            "\251"

            msgid "emoji"
            msgstr "\360\237"
            "\230\200"

            msgid "plural"
            msgid_plural "plurals"
            msgstr[0] "caf\xC3"
            "\xA9"
            msgstr[1] "ignored"
        """.trimIndent()).toMap()

        assertEquals("café", entries["café"])
        assertEquals("中文😀 café", entries["mixed"])
        assertEquals("😀", entries["emoji"])
        assertEquals("café", entries["plural"])
    }

    @Test
    fun `unquotePo consumes complete hexadecimal escapes before decoding bytes`() {
        assertEquals("\n", OkProjectDataService.unquotePo("\"\\xA\""))
        assertEquals("A", OkProjectDataService.unquotePo("\"\\x41\""))
        assertEquals("A", OkProjectDataService.unquotePo("\"\\x041\""))
        assertEquals("AG", OkProjectDataService.unquotePo("\"\\x0000041G\""))
        assertEquals("café", OkProjectDataService.unquotePo("\"caf\\303\\251\""))
    }

    @Test
    fun `unquotePo decodes escapes in single pass without corrupting literal backslash n`() {
        assertEquals("\\n", OkProjectDataService.unquotePo("\"\\\\n\""))
        assertEquals("\n", OkProjectDataService.unquotePo("\"\\n\""))
        assertEquals("foo\"bar\\baz", OkProjectDataService.unquotePo("\"foo\\\"bar\\\\baz\""))
        assertEquals("foobar", OkProjectDataService.unquotePo("\"foo\" \"bar\""))
        assertEquals("A\nB", OkProjectDataService.unquotePo("\"\\101\\n\\x42\""))
    }

    @Test
    fun `parse effects categories and descriptions`() {
        val effects = OkProjectDataService.parseEffects(
            """
            class EffectType(Enum):
                # 元素附着
                ATTACH_COLD = "ATTACH_COLD"

            # 效果描述映射
            EFFECT_DESCRIPTIONS = {
                EffectType.ATTACH_COLD: "敌人被施加寒冷元素",
            }
            """.trimIndent(),
        )

        val cold = effects.getValue("ATTACH_COLD")
        assertEquals("元素附着", cold.category)
        assertEquals("敌人被施加寒冷元素", cold.description)
        assertTrue(effects.size == 1)
    }
}
