package com.alicejump.okscripttoolkit.core

import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path

/** Publishing is limited to the two offered asset targets; runtime configuration is never rewritten. */
internal object TemplatePublishPolicy {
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
        data object PositionConfigUnavailable : Validation
        data class InvalidPositionPath(val file: Path, val reason: String) : Validation
    }

    /** Re-evaluate the current configuration and source; acknowledgements apply only to the same warning. */
    fun validate(root: Path, targetName: String, format: TemplateExportFormat, config: WindowConfig?,
                 confirmed: Set<PackedWarning> = emptySet(), enumFile: Path? = null): Validation {
        if (format == TemplateExportFormat.PACKED && config == null) return Validation.PackedConfigUnavailable
        if (enumFile != null) {
            if (config == null) return Validation.EnumConfigUnavailable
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
                val split = physicalPath(folder)
                for (name in listOf("images", "coco_annotations.json")) {
                    val output = physicalPath(root.resolve(targetName).resolve(name))
                    if (output.startsWith(split) || split.startsWith(output)) return Validation.PackedSplitConflict(folder)
                }
            } catch (error: Exception) {
                return Validation.InvalidPackedSource(PackedWarning.InvalidSplit(folder, error.message ?: error.javaClass.simpleName))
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
    fun validatePositionOutputs(root: Path, files: List<Path>, config: WindowConfig?): Validation {
        if (files.isEmpty()) return Validation.Ready
        if (config == null) return Validation.PositionConfigUnavailable
        for (file in files) {
            try {
                val output = physicalPath(file)
                for (folder in protectedSplitFolders(root, config)) {
                    val source = physicalPath(folder)
                    if (output.startsWith(source) || source.startsWith(output)) return Validation.PositionSplitConflict(folder)
                }
            } catch (error: Exception) {
                return Validation.InvalidPositionPath(file, error.message ?: error.javaClass.simpleName)
            }
        }
        return Validation.Ready
    }

    private fun protectedSplitFolders(root: Path, config: WindowConfig?): List<Path> = listOfNotNull(
        if (config == null) root.resolve("assets/templates") else splitFolder(root, "assets", config),
        splitFolder(root, "ok_tasks/assets", config),
    )

    private fun physicalPath(value: Path): Path {
        val absolute = value.toAbsolutePath().normalize()
        if (Files.exists(absolute, NOFOLLOW_LINKS)) return absolute.toRealPath()
        val parent = absolute.parent ?: return absolute
        return physicalPath(parent).resolve(absolute.fileName)
    }

    fun unknownConfig(targetName: String, config: WindowConfig?): Boolean =
        targetName != "ok_tasks/assets" && config == null

    fun splitFolder(root: Path, targetName: String, config: WindowConfig?): Path? {
        if (targetName == "ok_tasks/assets") return root.resolve("ok_tasks/assets/templates")
        if (config == null) return null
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
