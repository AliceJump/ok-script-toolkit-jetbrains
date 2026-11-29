package com.alicejump.okscripttoolkit.core

import java.nio.file.Path

/** Publishing is limited to the two offered asset targets; runtime configuration is never rewritten. */
internal object TemplatePublishPolicy {
    sealed interface PackedWarning {
        data object UnknownConfig : PackedWarning
        data class ActiveSplit(val folder: Path) : PackedWarning
        data class InvalidSplit(val folder: Path, val reason: String) : PackedWarning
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
