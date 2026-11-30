package com.alicejump.okscripttoolkit.core

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.ObjectNode
import com.intellij.openapi.diagnostic.Logger
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/**
 * 角色技能数据的写回（对齐 VSCode 版 mutateCharacter）：
 * 原子写入（.bak 备份 -> tmp -> 回读校验 -> rename）、技能增删改
 * （含自定义技能的改名与重名检查）、自定义技能标记 _ok_lang_hints_custom。
 *
 * 同步技能（`_ok_lang_hints_custom != true`）的保护粒度见 [SyncedSkillPolicy]：
 * **可改数值与效果，仅标识/语义字段锁定**；不可删除、不可改名。
 */
object CharacterDataMutations {

    private val LOG = Logger.getInstance(CharacterDataMutations::class.java)
    private val JSON = ObjectMapper()

    class MutationException(message: String) : Exception(message)

    /**
     * 原子写 JSON：.bak 备份 -> tmp 写入 -> 回读校验 -> 原子替换（不支持 ATOMIC_MOVE 的文件系统优雅降级）。
     *
     * 备份放系统临时目录（[AtomicWritePaths]），**不再**写进用户的 `ok_templates/` 源码树。
     * `.tmp` 仍留在目标同目录 —— 跨文件系统的 `ATOMIC_MOVE` 会退化成复制，原子性就没了。
     */
    fun atomicWriteJson(path: Path, root: JsonNode) {
        val target = path.toFile()
        AtomicWritePaths.backupTarget(target)?.let { backup ->
            Files.copy(target.toPath(), backup.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
        val tmp = AtomicWritePaths.tempBeside(target)
        try {
            JSON.writerWithDefaultPrettyPrinter().writeValue(tmp, root)
            // 回读校验
            JSON.readTree(tmp)
            try {
                Files.move(
                    tmp.toPath(),
                    target.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            LOG.info("Atomically wrote ${target.absolutePath}")
        } finally {
            Files.deleteIfExists(tmp.toPath())
        }
    }

    /**
     * 校验技能 ID 唯一性（排除自身），冲突抛 MutationException。
     *
     * 读 id 一律走 [textOrNull]：显式 `"skill_id": null` 必须被当成**没有 id**，
     * 而不是字面量字符串 `"null"` —— 后者会与真实 id 撞上，也会让写入路径与
     * 读取路径（[CharacterDataService] 对空 id 会生成 `<characterId>_skill_N`）
     * 对同一个技能得出不同结论。
     */
    private fun ensureSkillIdFree(skills: ArrayNode, skillId: String, excludeSelf: String?) {
        for (skill in skills) {
            val id = skill.get("skill_id").textOrNull()
            if (id == skillId && id != excludeSelf) {
                throw MutationException("Duplicate skill_id: $skillId")
            }
        }
    }

    /** 按 id 定位技能。id 读取规则同 [ensureSkillIdFree]（显式 null 视为无 id）。 */
    private fun findSkill(skills: ArrayNode, skillId: String): ObjectNode? =
        skills.firstOrNull { it.get("skill_id").textOrNull() == skillId } as? ObjectNode

    private fun skillFile(path: String): Triple<ObjectNode, ArrayNode, File> {
        val file = File(path)
        if (!file.exists()) throw MutationException("Skill file not found: $path")
        val root = JSON.readTree(file) as? ObjectNode
            ?: throw MutationException("Skill file root is not an object: $path")
        val skills = root.get("skills") as? ArrayNode
            ?: throw MutationException("Skill file has no skills array: $path")
        return Triple(root, skills, file)
    }

    /**
     * 数值字段。真实数据里 `stagger_value` / `spirit_cost` **124/124 都是 int**，
     * 早先整张表单按字符串写回会把它们变成 `"12"` —— 与本项目的其余文件不一致。
     */
    private val NUMERIC_SKILL_FIELDS = setOf("stagger_value", "spirit_cost")

    /** 按字段类型写入（对齐 VSCode 的 optionalString / finiteNumber）。 */
    private fun writeSkillField(node: ObjectNode, key: String, raw: String) {
        if (key !in NUMERIC_SKILL_FIELDS) {
            if (raw.isNotBlank()) node.put(key, raw) else node.remove(key)
            return
        }
        val text = raw.trim()
        text.toLongOrNull()?.let { node.put(key, it); return }
        val asDouble = text.toDoubleOrNull()
        if (asDouble != null && !asDouble.isNaN() && !asDouble.isInfinite()) node.put(key, asDouble)
        else node.put(key, 0)
    }

    /**
     * 表单写回技能节点。`effects` 是对象数组（124/124 技能都带这个字段），
     * 由多选器产出 JSON 数组，走 EffectParamCodec；其余字段按类型写入。
     */
    private fun applySkillForm(node: ObjectNode, form: Map<String, String>) {
        for ((key, raw) in form) {
            if (key == "effects") node.set<JsonNode>("effects", EffectParamCodec.parse(raw))
            else writeSkillField(node, key, raw)
        }
    }

    /** 新增技能：表单字段写入 skills 数组并标记 _ok_lang_hints_custom。 */
    fun addSkill(
        path: String,
        skillId: String,
        form: Map<String, String>,
    ) {
        val (root, skills, file) = skillFile(path)
        ensureSkillIdFree(skills, skillId, excludeSelf = null)
        val node = skills.addObject()
        // 先写表单、再落 skill_id：表单里也有 skill_id（与入参同源），但入参是
        // 经过非空校验的权威值，不能被表单的空值 remove 语义覆盖掉。
        applySkillForm(node, form.filterKeys { it != "skill_id" })
        node.put("skill_id", skillId)
        node.put("_ok_lang_hints_custom", true)
        // 对齐 VSCode：新技能默认无强化
        if (!node.has("has_enhancement")) node.put("has_enhancement", false)
        atomicWriteJson(file.toPath(), root)
    }

    /**
     * 更新技能。
     *
     * 同步技能**不是整个禁止更新**，而是只保护标识/语义字段
     * （见 [SyncedSkillPolicy]）：数值与效果照常写入。这与 VSCode 的
     * `updateSkill` 一致 —— 那边非 custom 时把五个标识字段还原为原值，
     * 其余字段正常落盘。
     *
     * `skillId` 是**定位键**（原 ID）；表单里的 `skill_id` 是**目标 ID**，
     * 两者不同即表示改名，需查重（对齐 VSCode `characterPanel.ts:406-408`）。
     * 同步技能的表单已被 [SyncedSkillPolicy.filterForm] 摘掉 `skill_id`，
     * 所以改名对它们天然无效 —— 这正是"标识字段锁定"的体现。
     *
     * 注意这里**不再** `put("_ok_lang_hints_custom", true)`：
     * 原先那行在"同步技能一律抛错"的前提下不可达，一旦放开限制就会把
     * 同步技能悄悄改标成自定义技能，从此逃过后续所有同步保护。
     * VSCode 侧同样不在 updateSkill 里写这个标记。
     */
    fun updateSkill(
        path: String,
        skillId: String,
        form: Map<String, String>,
    ) {
        val (root, skills, file) = skillFile(path)
        val skill = findSkill(skills, skillId)
            ?: throw MutationException("Skill not found: $skillId")
        val custom = skill.get("_ok_lang_hints_custom")?.asBoolean(false) == true
        val synced = SyncedSkillPolicy.isSynced(custom)
        val effective = SyncedSkillPolicy.filterForm(form, synced)
        val requestedId = effective["skill_id"]?.trim().orEmpty()
        if (requestedId.isNotEmpty() && requestedId != skillId) {
            ensureSkillIdFree(skills, requestedId, excludeSelf = skillId)
        }
        // skill_id 单独落盘：applySkillForm 对空字符串走 `remove` 语义，
        // 会把 ID 这个必填标识整个删掉。空输入一律视为"未修改"。
        applySkillForm(skill, effective.filterKeys { it != "skill_id" })
        if (requestedId.isNotEmpty()) skill.put("skill_id", requestedId)
        atomicWriteJson(file.toPath(), root)
    }

    // ── 强化组编辑（enhancement 增删改，兼容单数/复数字段）────────────

    /**
     * form 键：name / trigger_text / enhancement_effect / trigger_effects /
     * trigger_effect_mode / effects / visible_pulse。
     *
     * 对齐 VSCode 的 `sanitizeEnhancement(data, existing)`：**以既有节点为底**
     * （`...existing` 展开），只覆盖对话框里出现的字段。真实数据里
     * `effects`（强化产出，79/79 都有）、`enhancement_visible_pulse`、
     * `trigger_condition.effects` 都是全量字段，早先按空节点重建会把它们整片抹掉。
     */
    private fun enhancementNode(form: Map<String, String>, existing: JsonNode? = null): ObjectNode {
        val node = if (existing is ObjectNode) existing.deepCopy() else JSON.createObjectNode()
        node.put("name", form["name"] ?: "")
        node.put("enhancement_effect", form["enhancement_effect"] ?: "")
        node.put("enhancement_visible_pulse", form["visible_pulse"].isTrue())

        val trigger = node.get("trigger_condition") as? ObjectNode ?: JSON.createObjectNode()
        trigger.put("text", form["trigger_text"] ?: "")
        // 触发依赖效果：真实数据一律是 { all: [...] } / { any: [...] } 且元素为字符串
        val mode = if (form["trigger_effect_mode"].equals("any", ignoreCase = true)) "any" else "all"
        val triggerArray = JSON.createArrayNode()
        parseIdList(form["trigger_effects"]).forEach { triggerArray.add(it) }
        trigger.set<JsonNode>("effects", JSON.createObjectNode().set(mode, triggerArray))
        node.set<JsonNode>("trigger_condition", trigger)

        // 强化产出效果：[{ effect_id, ... }]。按 effect_id 复用既有对象，
        // 这样 value / duration / target / count 这些对话框不编辑的字段不会丢。
        val previous = mutableMapOf<String, ObjectNode>()
        (node.get("effects") as? ArrayNode)?.forEach { item ->
            val id = item.get("effect_id").textOrNull()
            if (item is ObjectNode && !id.isNullOrBlank()) previous[id] = item
        }
        val output = JSON.createArrayNode()
        // form["effects"] 可能是 JSON 数组（多选器产出）或「A,B,C」纯 ID 串。
        for (item in EffectParamCodec.parse(form["effects"])) {
            if (item !is ObjectNode) { output.add(item); continue }
            val id = item.get("effect_id").textOrNull().orEmpty()
            // 以既有对象为底再覆盖，保住多选器没暴露的字段（如 inferred）。
            val base = previous[id]?.deepCopy() ?: JSON.createObjectNode()
            item.fieldNames().forEach { key -> base.set<JsonNode>(key, item.get(key)) }
            output.add(base)
        }
        node.set<JsonNode>("effects", output)
        return node
    }

    /** 逗号 / 分号 / 换行分隔的效果 ID 列表（保持输入顺序，去重）。 */
    private fun parseIdList(raw: String?): List<String> =
        raw.orEmpty().split(',', ';', '\n', '\r', '，', '、')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()

    private fun String?.isTrue(): Boolean = this.equals("true", ignoreCase = true)

    fun addEnhancement(path: String, skillId: String, form: Map<String, String>) {
        val (root, skills, file) = skillFile(path)
        val skill = findSkill(skills, skillId)
            ?: throw MutationException("Skill not found: $skillId")
        val enhancements = skill.get("enhancements") as? ArrayNode
        if (enhancements != null) {
            enhancements.add(enhancementNode(form))
        } else {
            skill.putNull("enhancement")
            skill.set<JsonNode>("enhancements", JSON.createArrayNode().add(enhancementNode(form)))
            skill.remove("enhancement")
        }
        skill.put("has_enhancement", true)
        atomicWriteJson(file.toPath(), root)
    }

    fun updateEnhancement(path: String, skillId: String, index: Int, form: Map<String, String>) {
        val (root, skills, file) = skillFile(path)
        val skill = findSkill(skills, skillId)
            ?: throw MutationException("Skill not found: $skillId")
        val enhancements = skill.get("enhancements") as? ArrayNode
        if (enhancements == null || index < 0 || index >= enhancements.size()) {
            throw MutationException("Invalid enhancement index: $index")
        }
        // 以原节点为底改写，未编辑的字段（effects / 可见脉冲 / 未知键）原样保留
        enhancements.set(index, enhancementNode(form, enhancements.get(index)))
        skill.put("has_enhancement", true)
        atomicWriteJson(file.toPath(), root)
    }

    fun deleteEnhancement(path: String, skillId: String, index: Int) {
        val (root, skills, file) = skillFile(path)
        val skill = findSkill(skills, skillId)
            ?: throw MutationException("Skill not found: $skillId")
        val enhancements = skill.get("enhancements") as? ArrayNode
        if (enhancements == null || index < 0 || index >= enhancements.size()) {
            throw MutationException("Invalid enhancement index: $index")
        }
        enhancements.remove(index)
        if (enhancements.isEmpty) skill.put("has_enhancement", false)
        atomicWriteJson(file.toPath(), root)
    }


    /** 删除技能：仅允许删除自定义技能。 */
    fun deleteSkill(path: String, skillId: String) {
        val (root, skills, file) = skillFile(path)
        val skill = findSkill(skills, skillId)
            ?: throw MutationException("Skill not found: $skillId")
        if (skill.get("_ok_lang_hints_custom")?.asBoolean(false) != true) {
            throw MutationException("Skill '$skillId' is synced and cannot be deleted")
        }
        val idx = skills.indexOf(skill)
        if (idx < 0) throw MutationException("Skill not found: $skillId")
        skills.remove(idx)
        atomicWriteJson(file.toPath(), root)
    }
}
