package com.alicejump.okscripttoolkit.ui

import java.nio.file.Path

internal data class ResourcePublishPlans<T : Any, P : Any>(val template: T?, val positions: P?)

internal fun publishRootsMatch(root: Path, currentRoot: Path?, templateRoot: Path?, positionRoot: Path?): Boolean {
    val expected = root.toAbsolutePath().normalize()
    return currentRoot?.toAbsolutePath()?.normalize() == expected &&
        listOfNotNull(templateRoot, positionRoot).all { it.toAbsolutePath().normalize() == expected }
}

/** 用户先完成全部配置；位置拒绝覆盖或发布失败后，不启动模板写入。 */
internal fun <T : Any, P : Any> publishSelectedResources(
    templateSelected: Boolean,
    positionsSelected: Boolean,
    configureTemplate: () -> T?,
    configurePositions: () -> P?,
    publishPositions: (plan: P, beforeWrite: () -> Boolean) -> Boolean,
    publishTemplate: (T) -> Unit,
    completePositionsOnly: () -> Unit,
    preparePlans: (ResourcePublishPlans<T, P>) -> ResourcePublishPlans<T, P>? = { it },
) {
    val template = if (templateSelected) configureTemplate() ?: return else null
    val positions = if (positionsSelected) configurePositions() ?: return else null
    var plans = ResourcePublishPlans(template, positions)
    fun prepare(): Boolean {
        plans = preparePlans(plans) ?: return false
        return true
    }
    if (!prepare()) return
    if (positions != null && !publishPositions(positions, ::prepare)) return
    plans.template?.let(publishTemplate) ?: completePositionsOnly()
}
