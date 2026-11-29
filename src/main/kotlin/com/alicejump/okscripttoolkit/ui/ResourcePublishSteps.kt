package com.alicejump.okscripttoolkit.ui

import com.alicejump.okscripttoolkit.core.TemplateExportFormat
import com.alicejump.okscripttoolkit.core.TemplateExportLocks
import com.alicejump.okscripttoolkit.core.TemplateExportReservation
import com.alicejump.okscripttoolkit.core.resolveTemplatePhysicalPath
import java.nio.file.Path

internal data class ResourcePublishPlans<T : Any, P : Any>(val template: T?, val positions: P?)

/** Own a combined group's reservation until it is handed to the template worker. */
internal class TemplatePublishReservationHolder : AutoCloseable {
    private var reservation: TemplateExportReservation? = null

    fun covers(plan: TemplatePublishPlan): Boolean {
        val additional = if (plan.format == TemplateExportFormat.SPLIT) listOf(plan.target.resolve("templates")) else emptyList()
        val keys = (listOfNotNull(plan.target, plan.enumFile?.let(Path::of)) + additional).map(::resolveTemplatePhysicalPath)
        return reservation?.let { current -> keys.all { key -> current.keys.any { key.startsWith(it) } } } == true
    }

    fun reserve(plan: TemplatePublishPlan) {
        val enum = plan.enumFile?.let(Path::of)
        val additional = if (plan.format == TemplateExportFormat.SPLIT) listOf(plan.target.resolve("templates")) else emptyList()
        if (covers(plan)) return
        close()
        reservation = TemplateExportLocks.reserve(plan.target, enum, additional)
    }

    fun take(): TemplateExportReservation? = reservation.also { reservation = null }

    override fun close() {
        reservation?.close()
        reservation = null
    }
}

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
