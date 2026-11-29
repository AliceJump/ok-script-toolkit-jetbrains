package com.alicejump.okscripttoolkit.core

import com.alicejump.okscripttoolkit.OkScriptToolkitBundle
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.util.UUID

internal data class TemplateFileMove(
    val destination: Path, val staged: Path?, val backup: Path, val expected: TemplateFileRevision,
    val changed: () -> RuntimeException,
    var hadOriginal: Boolean = false, var installed: TemplateFileRevision? = null,
)

class PublishedTemplateBackupsChangedException(val paths: List<Path>, val details: List<String>) : IllegalStateException(
    OkScriptToolkitBundle.message("templateAsset.exportBackupsChanged", paths.joinToString(", "), details.joinToString("; ")),
)

internal fun verifyTemplateBackups(backups: List<Pair<Path, TemplateFileRevision>>, paths: List<Path>) {
    val changed = backups.mapNotNull { (file, expected) ->
        try { if (readTemplateFileRevision(file) != expected) file.toString() else null }
        catch (error: Exception) { "$file: $error" }
    }
    if (changed.isNotEmpty()) throw PublishedTemplateBackupsChangedException(paths, changed)
}

/** Normal directory creation inherits destination permissions; native Split loaders skip directories. */
internal fun prepareTemplateFileWorkspace(
    directory: Path,
    createLink: (Path, Path) -> Unit = { source, target -> Files.createLink(target, source); Unit },
): Path {
    Files.createDirectories(directory)
    val workspace = Files.createDirectory(directory.resolve(".ok-toolkit-publish-${UUID.randomUUID()}"))
    val probe = workspace.resolve("link-source")
    val linked = workspace.resolve("link-target")
    try {
        Files.write(probe, byteArrayOf(), CREATE_NEW, WRITE)
        createLink(probe, linked)
        Files.delete(linked)
        Files.delete(probe)
        return workspace
    } catch (error: Exception) {
        workspace.toFile().deleteRecursively()
        throw IllegalStateException(OkScriptToolkitBundle.message("templateAsset.exportHardLinksUnavailable", directory), error)
    }
}

/** Probe each original too: a readable file owned by someone else may not permit hard links. */
internal fun probeTemplateFileRestoration(
    file: Path,
    workspace: Path,
    createLink: (Path, Path) -> Unit = { source, target -> Files.createLink(target, source); Unit },
) {
    val probe = workspace.resolve("restore-probe-${UUID.randomUUID()}")
    var linked = false
    try {
        createLink(file, probe)
        linked = true
    } catch (error: Exception) {
        throw IllegalStateException(OkScriptToolkitBundle.message("templateAsset.exportHardLinksUnavailable", file), error)
    } finally { if (linked) Files.delete(probe) }
}

internal fun linkTemplateFileWithoutReplacing(source: Path, target: Path, changed: () -> RuntimeException) {
    try { Files.createLink(target, source) }
    catch (_: FileAlreadyExistsException) { throw changed() }
}

internal fun commitTemplateFile(
    move: TemplateFileMove,
    workspace: Path,
    readRevision: (Path) -> TemplateFileRevision = ::readTemplateFileRevision,
    moveEntry: (Path, Path) -> Unit = { source, target -> Files.move(source, target); Unit },
) {
    val current = requireTemplateFileRevision(move.destination, move.expected, move.changed, readRevision)
    if (current != TemplateFileRevision.Missing) {
        Files.createDirectories(move.backup.parent)
        moveEntry(move.destination, move.backup)
        move.hadOriginal = true
        requireTemplateFileRevision(move.backup, move.expected, move.changed, readRevision)
    }
    if (move.staged == null) return
    val temporary = workspace.resolve(".ok-toolkit-install-${UUID.randomUUID()}.tmp")
    var created = false
    try {
        Files.newOutputStream(temporary, CREATE_NEW, WRITE).use { output ->
            created = true
            Files.copy(move.staged, output)
        }
        val installed = readTemplateFileRevision(temporary)
        linkTemplateFileWithoutReplacing(temporary, move.destination, move.changed)
        move.installed = installed
    } finally { if (created) Files.deleteIfExists(temporary) }
}

/** Capture the public entry before checking it, so a later replacement is never unlinked by mistake. */
internal fun rollbackTemplateFile(
    move: TemplateFileMove,
    workspace: Path,
    moveEntry: (Path, Path) -> Unit = { source, target -> Files.move(source, target); Unit },
) {
    if (move.installed != null) {
        val quarantine = workspace.resolve("rollback-${UUID.randomUUID()}")
        val captured = try { moveEntry(move.destination, quarantine); true } catch (_: NoSuchFileException) { false }
        if (captured) {
            if (readTemplateFileRevision(quarantine) != move.installed) {
                linkTemplateFileWithoutReplacing(quarantine, move.destination, move.changed)
                Files.delete(quarantine)
                throw move.changed()
            }
            Files.delete(quarantine)
        }
    }
    if (move.hadOriginal) {
        linkTemplateFileWithoutReplacing(move.backup, move.destination, move.changed)
        Files.delete(move.backup)
    }
}
