package com.alicejump.okscripttoolkit.ui

import com.alicejump.okscripttoolkit.AnnotationUiBundle
import com.alicejump.okscripttoolkit.OkScriptToolkitBundle
import com.alicejump.okscripttoolkit.core.LabelEnumGuard
import com.alicejump.okscripttoolkit.core.OkProjectDataService
import com.alicejump.okscripttoolkit.core.SaveToAssetsFlow
import com.alicejump.okscripttoolkit.core.ScreenshotCapture
import com.alicejump.okscripttoolkit.core.TemplateAssetDataService
import com.alicejump.okscripttoolkit.core.TemplateEnumRevisionChangedException
import com.alicejump.okscripttoolkit.core.TemplateExportFormat
import com.alicejump.okscripttoolkit.core.TemplateFileRevision
import com.alicejump.okscripttoolkit.core.TemplateFileSnapshot
import com.alicejump.okscripttoolkit.core.TemplatePublishPolicy
import com.alicejump.okscripttoolkit.core.WindowConfig
import com.alicejump.okscripttoolkit.core.isPathInsideRoot
import com.alicejump.okscripttoolkit.core.labelEnumPathInputError
import com.alicejump.okscripttoolkit.core.normalizeLabelEnumFile
import com.alicejump.okscripttoolkit.core.readTemplateFileRevision
import com.alicejump.okscripttoolkit.core.readTemplateFileSnapshot
import com.alicejump.okscripttoolkit.core.resolveTemplatePhysicalPath
import com.alicejump.okscripttoolkit.settings.OkScriptToolkitSettings
import com.intellij.openapi.components.service
import com.intellij.openapi.progress.ProgressManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.ByteBuffer

internal class TemplatePublishValidationException(val validation: TemplatePublishPolicy.Validation) : IllegalStateException(
    OkScriptToolkitBundle.message("templateAsset.exportOptionsChanged"),
)

internal data class TemplatePublishPlan(
    val root: Path,
    val targetName: String,
    val enumFile: String?,
    val format: TemplateExportFormat,
    val templatesDirectory: String,
    val confirmedPackedWarnings: Set<TemplatePublishPolicy.PackedWarning> = emptySet(),
    val expectedEnumRevision: TemplateFileRevision? = null,
    val enumClassName: String? = null,
    val enumPhysicalPath: Path? = null,
    val approvedPositionOutputs: List<TemplatePublishPolicy.OutputPath> = emptyList(),
    val approvedSplitFolders: List<Path> = emptyList(),
) {
    val target: Path get() = root.resolve(targetName)
    fun reuseFor(currentRoot: Path?): TemplatePublishPlan? =
        takeIf { currentRoot != null && root.toAbsolutePath().normalize() == currentRoot.toAbsolutePath().normalize() }

    fun validateBeforeWrite(currentRoot: () -> Path?, readConfig: () -> WindowConfig?,
                            positionOutputs: List<Path> = emptyList(),
                            approvePositionOutputs: (List<TemplatePublishPolicy.OutputPath>, List<Path>) -> Unit = { _, _ -> }): TemplatePublishPolicy.Validation {
        if (reuseFor(currentRoot()) == null) return TemplatePublishPolicy.Validation.ProjectChanged
        val config = readConfig()
        if (reuseFor(currentRoot()) == null) return TemplatePublishPolicy.Validation.ProjectChanged
        val checkedPositionOutputs = positionOutputs.ifEmpty { approvedPositionOutputs.map { it.file } }
        val resolvedPositions = mutableListOf<TemplatePublishPolicy.OutputPath>()
        for (file in checkedPositionOutputs) try {
            resolvedPositions += TemplatePublishPolicy.outputPath(file)
        } catch (error: Exception) {
            return TemplatePublishPolicy.Validation.InvalidPositionPath(file, error.message ?: error.javaClass.simpleName)
        }
        if (approvedPositionOutputs.isNotEmpty() && resolvedPositions != approvedPositionOutputs)
            return TemplatePublishPolicy.Validation.PositionOutputsChanged
        val currentSources = TemplatePublishPolicy.protectedSplitFolders(root, config)
        if (approvedPositionOutputs.isNotEmpty() && config?.templateFolderResolved == true && currentSources != approvedSplitFolders)
            return TemplatePublishPolicy.Validation.PositionOutputsChanged
        val enumPath = enumFile?.let(Path::of)
        val positionValidation = TemplatePublishPolicy.validatePositionPaths(root, resolvedPositions, config, templateOutputs())
        if (positionValidation != TemplatePublishPolicy.Validation.Ready) return positionValidation
        val validation = TemplatePublishPolicy.validate(root, targetName, format, config, confirmedPackedWarnings, enumPath)
        if (reuseFor(currentRoot()) == null) return TemplatePublishPolicy.Validation.ProjectChanged
        if (enumPath != null && (validation == TemplatePublishPolicy.Validation.Ready || validation is TemplatePublishPolicy.Validation.ConfirmPacked) &&
            (enumClassName == null || !templateEnumRevisionMatches(enumPath, expectedEnumRevision, enumPhysicalPath)))
            return TemplatePublishPolicy.Validation.EnumChanged(enumPath)
        if (validation == TemplatePublishPolicy.Validation.Ready) {
            if (!runCatching { TemplatePublishPolicy.outputPathsMatch(resolvedPositions, checkedPositionOutputs) }.getOrDefault(false))
                return TemplatePublishPolicy.Validation.PositionOutputsChanged
            if (reuseFor(currentRoot()) == null) return TemplatePublishPolicy.Validation.ProjectChanged
            approvePositionOutputs(resolvedPositions, currentSources)
        }
        return validation
    }

    /** A fresh probe precedes these final synchronous guards; no later probe or dialog can move the write boundary. */
    fun validatePositionWrite(currentRoot: () -> Path?, readConfig: () -> WindowConfig?, actualFiles: List<Path>,
                              reservationCovers: () -> Boolean): TemplatePublishPolicy.Validation {
        if (reuseFor(currentRoot()) == null) return TemplatePublishPolicy.Validation.ProjectChanged
        val config = readConfig()
        if (reuseFor(currentRoot()) == null) return TemplatePublishPolicy.Validation.ProjectChanged
        if (config == null || !config.templateFolderResolved) return TemplatePublishPolicy.Validation.PositionConfigUnavailable
        val currentSources = TemplatePublishPolicy.protectedSplitFolders(root, config)
        if (currentSources != approvedSplitFolders) return TemplatePublishPolicy.Validation.PositionOutputsChanged
        val enumPath = enumFile?.let(Path::of)
        // Strict Packed source validation can decode images; finish it before the final short guards.
        val templateValidation = TemplatePublishPolicy.validate(root, targetName, format, config, confirmedPackedWarnings, enumPath)
        if (templateValidation != TemplatePublishPolicy.Validation.Ready) return templateValidation
        if (enumPath != null && !templateEnumRevisionMatches(enumPath, expectedEnumRevision, enumPhysicalPath))
            return TemplatePublishPolicy.Validation.EnumChanged(enumPath)
        if (!runCatching { TemplatePublishPolicy.outputPathsMatch(approvedPositionOutputs, actualFiles) && reservationCovers() }.getOrDefault(false))
            return TemplatePublishPolicy.Validation.PositionOutputsChanged
        val validation = TemplatePublishPolicy.validatePositionPaths(approvedPositionOutputs, currentSources, templateOutputs())
        if (validation != TemplatePublishPolicy.Validation.Ready) return validation
        if (!runCatching { TemplatePublishPolicy.outputPathsMatch(approvedPositionOutputs, actualFiles) }.getOrDefault(false))
            return TemplatePublishPolicy.Validation.PositionOutputsChanged
        return if (reuseFor(currentRoot()) == null) TemplatePublishPolicy.Validation.ProjectChanged else TemplatePublishPolicy.Validation.Ready
    }

    private fun templateOutputs(): List<Path> =
        (if (format == TemplateExportFormat.PACKED) listOf(target.resolve("images"), target.resolve("coco_annotations.json"))
            else listOf(target.resolve("templates"))) + listOfNotNull(enumFile?.let(Path::of), enumPhysicalPath)

    fun requireBeforeCommit(currentRoot: () -> Path?, readConfig: () -> WindowConfig?) {
        val validation = validateBeforeWrite(currentRoot, readConfig)
        if (validation != TemplatePublishPolicy.Validation.Ready) throw TemplatePublishValidationException(validation)
    }

    /** Publishing owns this service instance; late panel loads cannot replace its source data. */
    fun loadData(project: Project): TemplateAssetDataService = TemplateAssetDataService(project).also {
        it.load(root.toString(), templatesDirectory)
    }
}

internal data class TemplateEnumReview(val text: String?, val revision: TemplateFileRevision, val className: String, val physicalPath: Path)

/** Pair the displayed class with the same stable file version that will be required at commit. */
internal fun readTemplateEnumForReview(file: Path, className: String,
                                       readSnapshot: (Path) -> TemplateFileSnapshot = ::readTemplateFileSnapshot): TemplateEnumReview {
    require(!Files.exists(file, NOFOLLOW_LINKS) || Files.isRegularFile(file, NOFOLLOW_LINKS)) {
        OkScriptToolkitBundle.message("templateAsset.exportNotRegularFile", file)
    }
    val physicalPath = resolveTemplatePhysicalPath(file)
    val snapshot = readSnapshot(physicalPath)
    if (resolveTemplatePhysicalPath(file) != physicalPath) throw TemplateEnumRevisionChangedException(file)
    val text = if (snapshot.revision == TemplateFileRevision.Missing) null else
        Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(snapshot.bytes)).toString()
    return TemplateEnumReview(text, snapshot.revision, LabelEnumGuard.writableClassName(className), physicalPath)
}

/** Retrying a stale plan must still offer both formats, with the prior selection as the default. */
internal fun chooseTemplateExportFormat(previous: TemplateExportFormat?, choose: (Int) -> Int?): TemplateExportFormat? =
    when (choose(if (previous == TemplateExportFormat.PACKED) 1 else 0)) {
        0 -> TemplateExportFormat.SPLIT
        1 -> TemplateExportFormat.PACKED
        else -> null
    }

/** The target picker can return to format selection without discarding its editable options. */
internal class TemplatePublishChoices(var format: TemplateExportFormat, var enumPath: String, var enumPathDecided: Boolean) {
    fun changeFormat(choose: (TemplateExportFormat) -> TemplateExportFormat?) {
        choose(format)?.let { format = it }
    }
}

internal fun templateEnumRevisionMatches(file: Path, expected: TemplateFileRevision?, physicalPath: Path?): Boolean =
    expected != null && physicalPath != null && runCatching {
        resolveTemplatePhysicalPath(file) == physicalPath && readTemplateFileRevision(physicalPath) == expected &&
            resolveTemplatePhysicalPath(file) == physicalPath
    }.getOrDefault(false)

/** 枚举设置、框架路径后备和覆盖确认共用实际发布链。 */
internal object TemplatePublishFlow {
    fun configure(project: Project, previous: TemplatePublishPlan? = null): TemplatePublishPlan? {
        val root = project.service<OkProjectDataService>().rootPath() ?: return null
        val resumed = previous?.reuseFor(root)
        val settings = OkScriptToolkitSettings.getInstance(project)
        val templatesDirectory = settings.okTemplatesDirectory()
        val data = TemplateAssetDataService(project)
        data.load(root.toString(), templatesDirectory)
        if (data.readErrors.isNotEmpty()) {
            Messages.showErrorDialog(project, message("templateAsset.sourceInvalid"), publishTitle())
            return null
        }
        if (data.listImages().none { it.annotations.isNotEmpty() }) {
            Messages.showWarningDialog(project, AnnotationUiBundle.message("publish.noTemplates"), publishTitle())
            return null
        }
        fun chooseFormat(previousFormat: TemplateExportFormat?) = chooseTemplateExportFormat(previousFormat) { initial ->
            ChooseDialog.show(project, message("templateAsset.exportFormatPrompt"), publishTitle(),
                listOf(message("templateAsset.exportSplit"), message("templateAsset.exportPacked")), initial)
        }
        val choices = TemplatePublishChoices(chooseFormat(resumed?.format) ?: return null,
            if (resumed == null) settings.labelEnumPath() else
                resumed.enumFile?.let { root.relativize(Path.of(it)).toString().replace('\\', '/') }.orEmpty(),
            resumed != null)
        val confirmed = resumed?.confirmedPackedWarnings?.toMutableSet() ?: mutableSetOf()
        if (!ProgressManager.getInstance().runProcessWithProgressSynchronously({
            val discovered = probeConfig(project, root)?.labelEnumRelativePath
            if (resumed == null && choices.enumPath.isBlank() && discovered != null && labelEnumPathInputError(discovered) == null) {
                choices.enumPath = normalizeLabelEnumFile(discovered).orEmpty()
            }
        }, message("templateAsset.exportProbeConfig"), true, project)) return null
        val targets = listOf("assets", "ok_tasks/assets")
        chooseTarget@ while (true) {
            var targetName: String
            while (true) {
                val options = SaveToAssetsFlow.options(targets,
                    SaveToAssetsFlow.choiceLine(message("templateAsset.exportEnumPathChoice"), choices.enumPath,
                        message("templateAsset.exportEnumPathNotSet")),
                    SaveToAssetsFlow.choiceLine(message("templateAsset.exportEnumNameChoice"), settings.rawLabelEnumName(),
                        message("templateAsset.exportEnumNameDerived")))
                val index = ChooseDialog.show(project, AnnotationUiBundle.message("publish.templateTarget"),
                    publishTitle(), options.labels + message("templateAsset.exportChangeFormat")) ?: return null
                if (index == options.labels.size) {
                    choices.changeFormat(::chooseFormat)
                    continue
                }
                when (options.roleOf(index)) {
                    SaveToAssetsFlow.Choice.TARGET -> {
                        val selected = targets[index]
                        val enumFile = choices.enumPath.takeIf { it.isNotBlank() }?.let { root.resolve(it).normalize() }
                        val validation = validateFresh(project, root, selected, choices.format, confirmed, enumFile) ?: return null
                        if (validation != TemplatePublishPolicy.Validation.Ready) {
                            showBlocked(project, validation)
                            continue
                        }
                        targetName = selected
                        break
                    }
                    SaveToAssetsFlow.Choice.ENUM_NAME -> {
                        val value = Messages.showInputDialog(project, message("templateAsset.exportEnumNamePrompt"),
                            publishTitle(), Messages.getQuestionIcon(), settings.rawLabelEnumName(), null) ?: continue
                        settings.setLabelEnumName(value.trim())
                    }
                    SaveToAssetsFlow.Choice.ENUM_PATH -> {
                        val value = inputPath(project, choices.enumPath) ?: continue
                        if (labelEnumPathInputError(value) != null) { invalidPath(project); continue }
                        choices.enumPath = normalizeLabelEnumFile(value).orEmpty()
                        settings.setLabelEnumPath(choices.enumPath)
                        choices.enumPathDecided = true
                    }
                }
            }
            if (SaveToAssetsFlow.needsEnumPathPrompt(choices.enumPath.takeIf { it.isNotBlank() }, choices.enumPathDecided)) {
                val value = inputPath(project, SaveToAssetsFlow.derivedEnumPath(targetName)) ?: return null
                if (labelEnumPathInputError(value) != null) { invalidPath(project); return null }
                choices.enumPath = normalizeLabelEnumFile(value).orEmpty()
                settings.setLabelEnumPath(choices.enumPath)
                choices.enumPathDecided = true
            }
            val enumFile = choices.enumPath.takeIf { it.isNotBlank() }?.let { root.resolve(it).normalize() }
            var reviewedEnum: TemplateEnumReview? = null
            if (enumFile != null) {
                if (!isPathInsideRoot(root.toString(), enumFile.toString())) { invalidPath(project); return null }
                while (true) {
                    val review = try {
                        readTemplateEnumForReview(enumFile, settings.labelEnumClassName(enumFile.toString()))
                    } catch (_: TemplateEnumRevisionChangedException) {
                        showBlocked(project, TemplatePublishPolicy.Validation.EnumChanged(enumFile))
                        continue
                    } catch (error: Exception) {
                        Messages.showErrorDialog(project, error.message ?: message("templateAsset.exportEnumPathInvalid"), publishTitle())
                        continue@chooseTarget
                    }
                    val impact = LabelEnumGuard.renameImpact(review.text, review.className)
                    if (impact != null) {
                        var references = emptyList<String>()
                        if (!ProgressManager.getInstance().runProcessWithProgressSynchronously({
                            references = scanEnumReferences(root, impact.existingClassName)
                        }, message("labelEnum.rename.title"), true, project)) return null
                        if (!templateEnumRevisionMatches(enumFile, review.revision, review.physicalPath)) {
                            showBlocked(project, TemplatePublishPolicy.Validation.EnumChanged(enumFile))
                            continue
                        }
                        val answer = Messages.showYesNoDialog(project, LabelEnumGuard.renameMessage(impact, references),
                            message("labelEnum.rename.title"), message("labelEnum.rename.overwriteAnyway"),
                            message("annotation.cancel"), Messages.getWarningIcon())
                        if (answer != Messages.YES) return null
                    }
                    if (!templateEnumRevisionMatches(enumFile, review.revision, review.physicalPath)) {
                        showBlocked(project, TemplatePublishPolicy.Validation.EnumChanged(enumFile))
                        continue
                    }
                    reviewedEnum = review
                    break
                }
            }
            val validation = validateFresh(project, root, targetName, choices.format, confirmed, enumFile, reviewedEnum?.revision,
                reviewedEnum?.physicalPath) ?: return null
            if (validation == TemplatePublishPolicy.Validation.Ready)
                return TemplatePublishPlan(root, targetName, enumFile?.toString(), choices.format, templatesDirectory,
                    confirmed.toSet(), reviewedEnum?.revision, reviewedEnum?.className, reviewedEnum?.physicalPath)
            showBlocked(project, validation)
        }
    }

    /** Called on the publishing worker immediately before the first write, after all other resource dialogs. */
    fun validateBeforeWrite(project: Project, plan: TemplatePublishPlan, positionOutputs: List<Path> = emptyList(),
                            approvePositionOutputs: (List<TemplatePublishPolicy.OutputPath>, List<Path>) -> Unit = { _, _ -> }): TemplatePublishPolicy.Validation =
        plan.validateBeforeWrite({ project.service<OkProjectDataService>().rootPath() }, { probeConfig(project, plan.root) },
            positionOutputs, approvePositionOutputs)

    /** Collect has finished. Probe once, then finish all path/version checks synchronously before returning to the writer. */
    fun validatePositionWrite(project: Project, plan: TemplatePublishPlan, actualFiles: List<Path>,
                              reservationCovers: () -> Boolean): TemplatePublishPolicy.Validation? {
        if (plan.reuseFor(project.service<OkProjectDataService>().rootPath()) == null)
            return TemplatePublishPolicy.Validation.ProjectChanged
        var config: WindowConfig? = null
        if (!ProgressManager.getInstance().runProcessWithProgressSynchronously({
            config = probeConfig(project, plan.root)
        }, message("templateAsset.exportProbeConfig"), true, project)) return null
        return plan.validatePositionWrite({ project.service<OkProjectDataService>().rootPath() }, { config }, actualFiles, reservationCovers)
    }

    /** Resolve every remaining template decision before a combined publish can write any positions. */
    fun prepareBeforeWrite(project: Project, initial: TemplatePublishPlan, allowProjectChange: Boolean,
                           positionOutputs: List<Path> = emptyList()): TemplatePublishPlan? {
        var plan = initial
        while (true) {
            var validation: TemplatePublishPolicy.Validation = TemplatePublishPolicy.Validation.Ready
            var approvedPositions = emptyList<TemplatePublishPolicy.OutputPath>()
            var approvedSources = emptyList<Path>()
            if (!ProgressManager.getInstance().runProcessWithProgressSynchronously({
                validation = validateBeforeWrite(project, plan, positionOutputs) { outputs, sources ->
                    approvedPositions = outputs
                    approvedSources = sources
                }
            }, message("templateAsset.exportProbeConfig"), true, project)) return null
            if (validation == TemplatePublishPolicy.Validation.Ready)
                return plan.copy(approvedPositionOutputs = approvedPositions, approvedSplitFolders = approvedSources)
            if (validation is TemplatePublishPolicy.Validation.PositionSplitConflict ||
                validation is TemplatePublishPolicy.Validation.PositionOutputConflict ||
                validation == TemplatePublishPolicy.Validation.PositionOutputsChanged ||
                validation == TemplatePublishPolicy.Validation.PositionConfigUnavailable ||
                validation is TemplatePublishPolicy.Validation.InvalidPositionPath) {
                showBlocked(project, validation)
                return null
            }
            plan = (resumeAfterValidation(project, plan, validation, allowProjectChange) ?: return null)
                .copy(approvedPositionOutputs = initial.approvedPositionOutputs, approvedSplitFolders = initial.approvedSplitFolders)
        }
    }

    /** Staging has finished; new choices must abort and release the exporter before showing any UI. */
    fun requireBeforeCommit(project: Project, plan: TemplatePublishPlan) =
        plan.requireBeforeCommit({ project.service<OkProjectDataService>().rootPath() }, { probeConfig(project, plan.root) })

    /** Only standalone template publishing may move to another project after its original plan becomes stale. */
    fun resumeAfterValidation(project: Project, plan: TemplatePublishPlan,
                              validation: TemplatePublishPolicy.Validation,
                              allowProjectChange: Boolean = true): TemplatePublishPlan? {
        if (plan.reuseFor(project.service<OkProjectDataService>().rootPath()) == null ||
            validation == TemplatePublishPolicy.Validation.ProjectChanged) {
            if (allowProjectChange) return configure(project)
            showProjectChanged(project)
            return null
        }
        val next = when (validation) {
            TemplatePublishPolicy.Validation.Ready -> plan
            is TemplatePublishPolicy.Validation.ConfirmPacked -> if (confirmPacked(project, validation.warning))
                plan.copy(confirmedPackedWarnings = plan.confirmedPackedWarnings + validation.warning) else null
            else -> {
                showBlocked(project, validation)
                configure(project, plan)
            }
        }
        if (!allowProjectChange && (plan.reuseFor(project.service<OkProjectDataService>().rootPath()) == null ||
                (next != null && next.reuseFor(plan.root) == null))) {
            showProjectChanged(project)
            return null
        }
        return next
    }

    private fun validateFresh(project: Project, root: Path, targetName: String, format: TemplateExportFormat,
                              confirmed: MutableSet<TemplatePublishPolicy.PackedWarning>, enumFile: Path? = null,
                              expectedEnumRevision: TemplateFileRevision? = null,
                              enumPhysicalPath: Path? = null): TemplatePublishPolicy.Validation? {
        while (true) {
            var validation: TemplatePublishPolicy.Validation = TemplatePublishPolicy.Validation.Ready
            if (!ProgressManager.getInstance().runProcessWithProgressSynchronously({
                validation = TemplatePublishPolicy.validate(root, targetName, format, probeConfig(project, root), confirmed, enumFile)
                if (enumFile != null && expectedEnumRevision != null &&
                    (validation == TemplatePublishPolicy.Validation.Ready || validation is TemplatePublishPolicy.Validation.ConfirmPacked) &&
                    !templateEnumRevisionMatches(enumFile, expectedEnumRevision, enumPhysicalPath)) validation = TemplatePublishPolicy.Validation.EnumChanged(enumFile)
            }, message("templateAsset.exportProbeConfig"), true, project)) return null
            val checked = validation
            if (checked !is TemplatePublishPolicy.Validation.ConfirmPacked) return checked
            if (!confirmPacked(project, checked.warning)) return null
            confirmed += checked.warning
            // A confirmation dialog can outlive a config edit, so check again without repeating accepted warnings.
        }
    }

    private fun probeConfig(project: Project, root: Path): WindowConfig? {
        val python = ScreenshotCapture.detectPythonPath(root.toString(), project)
        return ScreenshotCapture(project).probeWindowConfig(root.toString(), python)
    }

    private fun confirmPacked(project: Project, warning: TemplatePublishPolicy.PackedWarning): Boolean {
        val text = when (warning) {
            is TemplatePublishPolicy.PackedWarning.ActiveSplit -> message("templateAsset.exportPackedShadowed", warning.folder)
            is TemplatePublishPolicy.PackedWarning.InvalidSplit -> return false
        }
        return Messages.showYesNoDialog(project, text, publishTitle(), message("templateAsset.exportContinue"),
            message("annotation.cancel"), Messages.getWarningIcon()) == Messages.YES
    }

    fun showProjectChanged(project: Project) = showBlocked(project, TemplatePublishPolicy.Validation.ProjectChanged)

    fun showBlocked(project: Project, validation: TemplatePublishPolicy.Validation) {
        when (validation) {
            TemplatePublishPolicy.Validation.ProjectChanged -> Messages.showWarningDialog(project,
                message("templateAsset.exportProjectChanged"), publishTitle())
            is TemplatePublishPolicy.Validation.SplitUnavailable -> {
                val warning = when {
                    validation.unknownConfig -> message("templateAsset.exportProbeFailed")
                    validation.folder == null -> message("templateAsset.exportSplitDisabled")
                    else -> message("templateAsset.exportSplitInactive", validation.folder)
                }
                Messages.showWarningDialog(project, warning, publishTitle())
            }
            is TemplatePublishPolicy.Validation.InvalidPackedSource -> Messages.showErrorDialog(project,
                message("templateAsset.exportPackedInvalid", validation.warning.folder, validation.warning.reason), publishTitle())
            is TemplatePublishPolicy.Validation.PackedSplitConflict -> Messages.showWarningDialog(project,
                message("templateAsset.exportPackedSplitConflict", validation.folder), publishTitle())
            TemplatePublishPolicy.Validation.PackedConfigUnavailable -> Messages.showWarningDialog(project,
                message("templateAsset.exportPackedProbeFailed"), publishTitle())
            is TemplatePublishPolicy.Validation.ConfirmPacked -> Messages.showWarningDialog(project,
                message("templateAsset.exportOptionsChanged"), publishTitle())
            is TemplatePublishPolicy.Validation.EnumSplitConflict -> Messages.showWarningDialog(project,
                message("templateAsset.exportEnumSplitConflict", validation.folder), publishTitle())
            TemplatePublishPolicy.Validation.EnumConfigUnavailable -> Messages.showWarningDialog(project,
                message("templateAsset.exportEnumProbeFailed"), publishTitle())
            is TemplatePublishPolicy.Validation.EnumChanged -> Messages.showWarningDialog(project,
                message("templateAsset.exportEnumChanged", validation.file), publishTitle())
            is TemplatePublishPolicy.Validation.InvalidEnumPath -> invalidPath(project)
            is TemplatePublishPolicy.Validation.PositionSplitConflict -> Messages.showWarningDialog(project,
                message("templateAsset.exportPositionSplitConflict", validation.folder), publishTitle())
            is TemplatePublishPolicy.Validation.PositionOutputConflict -> Messages.showWarningDialog(project,
                message("templateAsset.exportPositionOutputConflict", validation.file, validation.templateOutput), publishTitle())
            TemplatePublishPolicy.Validation.PositionOutputsChanged -> Messages.showWarningDialog(project,
                message("templateAsset.exportOptionsChanged"), publishTitle())
            TemplatePublishPolicy.Validation.PositionConfigUnavailable -> Messages.showWarningDialog(project,
                message("templateAsset.exportPositionProbeFailed"), publishTitle())
            is TemplatePublishPolicy.Validation.InvalidPositionPath -> Messages.showErrorDialog(project,
                AnnotationUiBundle.message("position.failed", "${validation.file}: ${validation.reason}"), publishTitle())
            else -> Unit
        }
    }

    private fun inputPath(project: Project, value: String): String? = Messages.showInputDialog(project,
        message("templateAsset.exportEnumPathPrompt"), publishTitle(), Messages.getQuestionIcon(), value, null)
    private fun invalidPath(project: Project) = Messages.showWarningDialog(project,
        message("templateAsset.exportEnumPathInvalid"), publishTitle())
    private fun publishTitle() = AnnotationUiBundle.message("publish.title")
    private fun message(key: String, vararg args: Any) = OkScriptToolkitBundle.message(key, *args)
}

/** 扫描项目源码，避免把依赖与 IDE 文件当作项目引用。 */
internal fun scanEnumReferences(root: Path, name: String): List<String> {
    if (name.isBlank()) return emptyList()
    val sources = mutableListOf<Pair<String, String>>()
    val excluded = setOf(".git", ".idea", ".vscode", ".venv", "venv", "node_modules", "__pycache__")
    Files.walkFileTree(root, object : java.nio.file.SimpleFileVisitor<Path>() {
        override fun preVisitDirectory(dir: Path, attrs: java.nio.file.attribute.BasicFileAttributes) =
            if (dir != root && dir.fileName.toString() in excluded) java.nio.file.FileVisitResult.SKIP_SUBTREE
            else java.nio.file.FileVisitResult.CONTINUE
        override fun visitFile(file: Path, attrs: java.nio.file.attribute.BasicFileAttributes): java.nio.file.FileVisitResult {
            if (file.toString().endsWith(".py") && sources.size < 2000) {
                runCatching { Files.readString(file) }.getOrNull()?.let {
                    sources += root.relativize(file).toString().replace('\\', '/') to it
                }
            }
            return if (sources.size >= 2000) java.nio.file.FileVisitResult.TERMINATE else java.nio.file.FileVisitResult.CONTINUE
        }
        override fun visitFileFailed(file: Path, error: java.io.IOException) = java.nio.file.FileVisitResult.CONTINUE
    })
    return LabelEnumGuard.referencingFiles(sources, name)
}
