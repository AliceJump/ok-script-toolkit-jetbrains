package com.alicejump.okscripttoolkit.core

import java.nio.file.Path

/** Publishing is limited to the two offered asset targets; runtime configuration is never rewritten. */
internal object TemplatePublishPolicy {
    fun splitFolder(root: Path, targetName: String, config: WindowConfig?): Path? {
        val sources = RuntimeTemplateSources.resolve(root, emptyList(), config?.templateFolder,
            config?.templateFolderDeclared == true)
        return sources[if (targetName == "ok_tasks/assets") 1 else 0].splitFolder
    }

    fun acceptsSplit(root: Path, targetName: String, config: WindowConfig?): Boolean {
        val active = splitFolder(root, targetName, config) ?: return false
        return samePath(active, root.resolve(targetName).resolve("templates"))
    }

    fun packedShadowFolder(root: Path, targetName: String, config: WindowConfig?): Path? =
        splitFolder(root, targetName, config)?.takeIf(RuntimeTemplateSources::hasSplitTemplates)
}
