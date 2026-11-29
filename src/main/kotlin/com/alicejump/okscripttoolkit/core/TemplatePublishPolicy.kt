package com.alicejump.okscripttoolkit.core

import java.nio.file.Path

/** Publishing is limited to the two offered asset targets; runtime configuration is never rewritten. */
internal object TemplatePublishPolicy {
    sealed interface PackedWarning {
        data object UnknownConfig : PackedWarning
        data class ActiveSplit(val folder: Path, val identity: Path = folder.toRealPath()) : PackedWarning
        data class InvalidSplit(val folder: Path, val reason: String) : PackedWarning
    }

    sealed interface Validation {
        data object Ready : Validation
        data object ProjectChanged : Validation
        data class SplitUnavailable(val folder: Path?, val unknownConfig: Boolean) : Validation
        data class InvalidPackedSource(val warning: PackedWarning.InvalidSplit) : Validation
        data class ConfirmPacked(val warning: PackedWarning) : Validation
    }

    /** Re-evaluate the current configuration and source; acknowledgements apply only to the same warning. */
    fun validate(root: Path, targetName: String, format: TemplateExportFormat, config: WindowConfig?,
                 confirmed: Set<PackedWarning> = emptySet()): Validation {
        if (format == TemplateExportFormat.SPLIT) {
            return if (acceptsSplit(root, targetName, config)) Validation.Ready else
                Validation.SplitUnavailable(splitFolder(root, targetName, config), unknownConfig(targetName, config))
        }
        val warning = packedWarning(root, targetName, config) ?: return Validation.Ready
        if (warning is PackedWarning.InvalidSplit) return Validation.InvalidPackedSource(warning)
        val accepted = confirmed.any { prior ->
            if (prior is PackedWarning.ActiveSplit && warning is PackedWarning.ActiveSplit) prior.identity == warning.identity
            else prior == warning
        }
        return if (accepted) Validation.Ready else Validation.ConfirmPacked(warning)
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

    fun packedWarning(root: Path, targetName: String, config: WindowConfig?): PackedWarning? {
        if (unknownConfig(targetName, config)) return PackedWarning.UnknownConfig
        val folder = splitFolder(root, targetName, config) ?: return null
        return try {
            if (RuntimeTemplateSources.hasSplitTemplates(folder)) PackedWarning.ActiveSplit(folder) else null
        } catch (error: Exception) {
            PackedWarning.InvalidSplit(folder, error.message ?: error.javaClass.simpleName)
        }
    }
}
