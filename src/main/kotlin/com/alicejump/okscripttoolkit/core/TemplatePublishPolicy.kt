package com.alicejump.okscripttoolkit.core

import com.alicejump.okscripttoolkit.OkScriptToolkitBundle
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

/** Publishing is limited to the two offered asset targets; runtime configuration is never rewritten. */
internal object TemplatePublishPolicy {
    data class OutputPath(val file: Path, val physical: Path)

    sealed interface PackedWarning {
        data class ActiveSplit(val folder: Path, val identity: Path = folder.toRealPath()) : PackedWarning
        data class InvalidSplit(val folder: Path, val reason: String) : PackedWarning
    }

    sealed interface Validation {
        data object Ready : Validation
        data object ProjectChanged : Validation
        data class SplitUnavailable(val folder: Path?, val unknownConfig: Boolean) : Validation
        data class InvalidPackedSource(val warning: PackedWarning.InvalidSplit) : Validation
        data class PackedSplitConflict(val folder: Path) : Validation
        data object PackedConfigUnavailable : Validation
        data class ConfirmPacked(val warning: PackedWarning) : Validation
        data class EnumSplitConflict(val folder: Path) : Validation
        data object EnumConfigUnavailable : Validation
        data class InvalidEnumPath(val file: Path) : Validation
        data class EnumChanged(val file: Path) : Validation
        data class PositionSplitConflict(val folder: Path) : Validation
        data class PositionOutputConflict(val file: Path, val templateOutput: Path) : Validation
        data object PositionOutputsChanged : Validation
        data object PositionConfigUnavailable : Validation
        data class InvalidPositionPath(val file: Path, val reason: String) : Validation
    }

    /** Re-evaluate the current configuration and source; acknowledgements apply only to the same warning. */
    fun validate(root: Path, targetName: String, format: TemplateExportFormat, config: WindowConfig?,
                 confirmed: Set<PackedWarning> = emptySet(), enumFile: Path? = null,
                 inspectLink: (Path, Path) -> Path? = { file, directory -> templatePathLinkInside(file, directory) }): Validation {
        if (format == TemplateExportFormat.PACKED && config?.templateFolderResolved != true) return Validation.PackedConfigUnavailable
        if (enumFile != null) {
            if (config?.templateFolderResolved != true) return Validation.EnumConfigUnavailable
            if (!isPathInsideRoot(root.toString(), enumFile.toString())) return Validation.InvalidEnumPath(enumFile)
            try {
                val enumPath = physicalPath(enumFile)
                for (folder in protectedSplitFolders(root, config)) {
                    val splitPath = physicalPath(folder)
                    if (enumPath.startsWith(splitPath) || splitPath.startsWith(enumPath)) return Validation.EnumSplitConflict(folder)
                }
            } catch (_: Exception) {
                return Validation.InvalidEnumPath(enumFile)
            }
        }
        if (format == TemplateExportFormat.SPLIT) {
            return if (acceptsSplit(root, targetName, config)) Validation.Ready else
                Validation.SplitUnavailable(splitFolder(root, targetName, config), unknownConfig(targetName, config))
        }
        for (folder in protectedSplitFolders(root, config)) {
            try {
                val split = outputPath(folder)
                for (name in listOf("images", "coco_annotations.json")) {
                    val output = outputPath(root.resolve(targetName).resolve(name))
                    // Packed moves this leaf entry, even when it is a link to a different directory.
                    val replacedEntry = physicalPath(output.file.parent).resolve(output.file.fileName)
                    if (overlap(output, split) || inspectLink(folder, output.physical) != null ||
                        (replacedEntry != output.physical && inspectLink(folder, replacedEntry) != null))
                        return Validation.PackedSplitConflict(folder)
                }
            } catch (error: Exception) {
                return Validation.InvalidPackedSource(PackedWarning.InvalidSplit(folder, linkInspectionFailure(error)))
            }
        }
        val warning = packedWarning(root, targetName, checkNotNull(config)) ?: return Validation.Ready
        if (warning is PackedWarning.InvalidSplit) return Validation.InvalidPackedSource(warning)
        val accepted = confirmed.any { prior ->
            if (prior is PackedWarning.ActiveSplit && warning is PackedWarning.ActiveSplit) prior.identity == warning.identity
            else prior == warning
        }
        return if (accepted) Validation.Ready else Validation.ConfirmPacked(warning)
    }

    /** Combined publishing must protect every active Split source before any position output is written. */
    fun validatePositionOutputs(root: Path, files: List<Path>, config: WindowConfig?,
                                templateOutputs: List<Path> = emptyList()): Validation {
        val outputs = mutableListOf<OutputPath>()
        for (file in files) try {
            outputs += outputPath(file)
        } catch (error: Exception) {
            return Validation.InvalidPositionPath(file, error.message ?: error.javaClass.simpleName)
        }
        return validatePositionPaths(root, outputs, config, templateOutputs)
    }

    /** Validate the exact paths that the combined flow will retain for its final synchronous guard. */
    fun validatePositionPaths(root: Path, files: List<OutputPath>, config: WindowConfig?,
                              templateOutputs: List<Path>): Validation {
        if (files.isEmpty()) return Validation.Ready
        if (config?.templateFolderResolved != true) return Validation.PositionConfigUnavailable
        return validatePositionPaths(files, protectedSplitFolders(root, config), templateOutputs)
    }

    /** The final position guard reuses probed logical sources and resolves their current physical paths. */
    fun validatePositionPaths(files: List<OutputPath>, splitFolders: List<Path>, templateOutputs: List<Path>,
                              inspectLink: (Path, Path) -> Path? = { file, directory -> templatePathLinkInside(file, directory) }): Validation {
        for (file in files) {
            try {
                for (folder in splitFolders) {
                    if (overlap(file, outputPath(folder)) || inspectLink(folder, file.physical) != null)
                        return Validation.PositionSplitConflict(folder)
                }
                for (output in templateOutputs) {
                    val templateOutput = outputPath(output)
                    if (overlap(file, templateOutput) ||
                        inspectLink(file.file, templateOutput.physical) != null ||
                        inspectLink(output, file.physical) != null)
                        return Validation.PositionOutputConflict(file.file, output)
                }
            } catch (error: Exception) {
                return Validation.InvalidPositionPath(file.file, linkInspectionFailure(error))
            }
        }
        return Validation.Ready
    }

    private fun linkInspectionFailure(error: Exception): String =
        if (error is TemplateOpaqueDirectoryLinkException)
            OkScriptToolkitBundle.message("templateAsset.exportUnverifiableSourceLink", error.entry)
        else error.message ?: error.javaClass.simpleName

    fun outputPath(file: Path): OutputPath = OutputPath(file.toAbsolutePath().normalize(), physicalPath(file))

    fun outputPathsMatch(approved: List<OutputPath>, actual: List<Path>): Boolean = approved.size == actual.size &&
        approved.zip(actual).all { (previous, file) -> previous == outputPath(file) }

    /** Replacing a directory removes links inside its namespace even if they lead to a safe physical source. */
    private fun overlap(first: OutputPath, second: OutputPath): Boolean =
        listOf(first.file, first.physical).any { left ->
            listOf(second.file, second.physical).any { right -> left.startsWith(right) || right.startsWith(left) }
        }

    fun protectedSplitFolders(root: Path, config: WindowConfig?): List<Path> = listOfNotNull(
        splitFolder(root, "assets", config),
        splitFolder(root, "ok_tasks/assets", config),
    )

    private fun physicalPath(value: Path): Path {
        val absolute = value.toAbsolutePath().normalize()
        if (Files.exists(absolute, NOFOLLOW_LINKS)) return absolute.toRealPath()
        val parent = absolute.parent ?: return absolute
        return physicalPath(parent).resolve(absolute.fileName)
    }

    fun unknownConfig(targetName: String, config: WindowConfig?): Boolean =
        targetName != "ok_tasks/assets" && config?.templateFolderResolved != true

    fun splitFolder(root: Path, targetName: String, config: WindowConfig?): Path? {
        if (targetName == "ok_tasks/assets") return root.resolve("ok_tasks/assets/templates")
        if (config?.templateFolderResolved != true) return null
        val sources = RuntimeTemplateSources.resolve(root, emptyList(), config.templateFolder,
            config.templateFolderDeclared)
        return sources[0].splitFolder
    }

    fun acceptsSplit(root: Path, targetName: String, config: WindowConfig?): Boolean {
        val active = splitFolder(root, targetName, config) ?: return false
        return samePath(active, root.resolve(targetName).resolve("templates"))
    }

    fun packedWarning(root: Path, targetName: String, config: WindowConfig): PackedWarning? {
        val folder = splitFolder(root, targetName, config) ?: return null
        return try {
            if (RuntimeTemplateSources.hasSplitTemplates(folder)) PackedWarning.ActiveSplit(folder) else null
        } catch (error: Exception) {
            PackedWarning.InvalidSplit(folder, error.message ?: error.javaClass.simpleName)
        }
    }
}
