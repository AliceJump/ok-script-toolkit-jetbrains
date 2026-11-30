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
