package com.alicejump.okscripttoolkit.core

import com.alicejump.okscripttoolkit.OkScriptToolkitBundle
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.WRITE
import java.util.UUID

internal fun resolveTemplatePhysicalPath(value: Path): Path {
    val absolute = value.toAbsolutePath().normalize()
    if (Files.exists(absolute)) return absolute.toRealPath()
    val parent = absolute.parent ?: return absolute
    return resolveTemplatePhysicalPath(parent).resolve(absolute.fileName)
}

private fun opaqueDirectoryLink(attributes: BasicFileAttributes): Boolean =
    System.getProperty("os.name").startsWith("Windows", ignoreCase = true) && attributes.isDirectory && attributes.isOther

internal fun templateDirectoryIsLink(file: Path): Boolean {
    val attributes = try { Files.readAttributes(file, BasicFileAttributes::class.java, NOFOLLOW_LINKS) }
    catch (_: NoSuchFileException) { return false }
    return attributes.isSymbolicLink || opaqueDirectoryLink(attributes)
}

/** Enum writes remain strict; read-only policy checks can follow an opaque directory's final target. */
internal fun templatePathLinkInside(file: Path, directory: Path, followOpaqueDirectories: Boolean = false,
    isOpaqueDirectoryLink: (BasicFileAttributes) -> Boolean = ::opaqueDirectoryLink): Path? {
    val absolute = file.toAbsolutePath().normalize()
    var current = absolute.root
    val pending = java.util.ArrayDeque(absolute.map(Path::toString))
    val visited = mutableSetOf<Path>()
    while (pending.isNotEmpty()) {
        val component = pending.removeFirst()
        if (component == ".") continue
        if (component == "..") { current = current.parent ?: current; continue }
        val entry = current.resolve(component)
        val attributes = try { Files.readAttributes(entry, BasicFileAttributes::class.java, NOFOLLOW_LINKS) }
        catch (_: NoSuchFileException) { return null }
        val opaque = isOpaqueDirectoryLink(attributes)
        if (attributes.isSymbolicLink || opaque) {
            val physicalEntry = entry.parent.toRealPath().resolve(entry.fileName)
            if (physicalEntry.startsWith(directory)) return physicalEntry
            if (opaque) {
                require(followOpaqueDirectories) {
                    OkScriptToolkitBundle.message("templateAsset.exportEnumOpaqueLink", physicalEntry)
                }
                // NIO exposes no junction target string. This mode checks the observable
                // entry and final target, without claiming to inspect hidden intermediate hops.
                current = entry.toRealPath()
                continue
            }
            if (!visited.add(physicalEntry)) entry.toRealPath() // The final enum may not exist yet.
            val target = Files.readSymbolicLink(entry)
            current = if (target.isAbsolute) target.root else entry.parent
            target.map(Path::toString).asReversed().forEach(pending::addFirst)
        } else current = entry
    }
    return null
}

internal data class TemplateFileMove(
    val destination: Path, val staged: Path?, val backup: Path, val expected: TemplateFileRevision,
    val changed: () -> RuntimeException,
    var hadOriginal: Boolean = false, var installed: TemplateFileRevision? = null,
    var preflighted: Boolean = false, var prepared: Pair<Path, TemplateFileRevision>? = null,
    val original: Path = destination,
)

data class TemplateRollbackCapture(val file: Path, val captured: Path)

class TemplateExportRolledBackException(val captures: List<TemplateRollbackCapture>, cause: Throwable) : IllegalStateException(
    OkScriptToolkitBundle.message("templateAsset.exportRolledBackFilesKept", captures.joinToString(", ") { "${it.file} → ${it.captured}" }, cause.toString()), cause,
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

/** All large reads and installation copies precede the final project configuration callback. */
internal fun prepareTemplateFileMove(
    move: TemplateFileMove,
    workspace: Path,
    readRevision: (Path) -> TemplateFileRevision = ::readTemplateFileRevision,
) {
    requireTemplateFileRevision(move.original, move.expected, move.changed, readRevision)
    Files.createDirectories(move.backup.parent)
    if (move.staged == null) { move.preflighted = true; return }
    val temporary = workspace.resolve(".ok-toolkit-install-${UUID.randomUUID()}.tmp")
    var created = false
    try {
        Files.newOutputStream(temporary, CREATE_NEW, WRITE).use { output ->
            created = true
            Files.copy(move.staged, output)
        }
        move.prepared = temporary to readTemplateFileRevision(temporary)
        move.preflighted = true
    } catch (error: Throwable) { if (created) Files.deleteIfExists(temporary); throw error }
}

internal fun discardPreparedTemplateFile(move: TemplateFileMove) {
    move.prepared?.let { (file, _) -> runCatching { Files.deleteIfExists(file) } }
    move.prepared = null
}

internal fun commitTemplateFile(
    move: TemplateFileMove,
    workspace: Path,
    readRevision: (Path) -> TemplateFileRevision = ::readTemplateFileRevision,
    moveEntry: (Path, Path) -> Unit = { source, target -> Files.move(source, target); Unit },
) {
    if (!move.preflighted) prepareTemplateFileMove(move, workspace, readRevision)
    try {
        requireTemplateFileMetadata(move.original, move.expected, move.changed)
        if (move.expected != TemplateFileRevision.Missing) {
            try { moveEntry(move.original, move.backup) }
            catch (error: NoSuchFileException) {
                requireTemplateFileMetadata(move.original, move.expected, move.changed)
                throw error
            }
            move.hadOriginal = true
            requireTemplateFileRevision(move.backup, move.expected, move.changed, readRevision)
        }
        move.prepared?.let { (temporary, revision) ->
            linkTemplateFileWithoutReplacing(temporary, move.destination, move.changed)
            move.installed = revision
        }
    } finally { discardPreparedTemplateFile(move) }
}

private fun restoreCapturedEntry(move: TemplateFileMove, quarantine: Path, error: Throwable) {
    try {
        // A directory has no portable atomic no-replace rename. Keep it at its exact recovery
        // location rather than check a public name and risk replacing a newer external entry.
        if (!Files.readAttributes(quarantine, BasicFileAttributes::class.java, NOFOLLOW_LINKS).isRegularFile) throw error
        linkTemplateFileWithoutReplacing(quarantine, move.destination, move.changed)
        Files.delete(quarantine)
    } catch (restoreError: Throwable) {
        throw IllegalStateException(OkScriptToolkitBundle.message("templateAsset.exportCapturedEntryKept", move.destination, quarantine, restoreError.toString()), restoreError)
    }
}

/** Capture the public entry before checking it, so a later replacement is never unlinked by mistake. */
internal fun rollbackTemplateFile(
    move: TemplateFileMove,
    workspace: Path,
    readRevision: (Path) -> TemplateFileRevision = ::readTemplateFileRevision,
    moveEntry: (Path, Path) -> Unit = { source, target -> Files.move(source, target); Unit },
): TemplateRollbackCapture? {
    var retained: TemplateRollbackCapture? = null
    if (move.installed != null) {
        val publicEntry = try { Files.readAttributes(move.destination, BasicFileAttributes::class.java, NOFOLLOW_LINKS) }
        catch (_: NoSuchFileException) { null }
        if (publicEntry != null && !publicEntry.isRegularFile) throw move.changed()
        val quarantine = workspace.resolve("rollback-${UUID.randomUUID()}")
        val captured = try { moveEntry(move.destination, quarantine); true } catch (_: NoSuchFileException) { false }
        if (captured) {
            val current = try { readRevision(quarantine) }
            catch (error: Throwable) { restoreCapturedEntry(move, quarantine, error); throw error }
            if (current != move.installed) {
                val error = move.changed()
                restoreCapturedEntry(move, quarantine, error)
                throw error
            }
            // An open external descriptor can write after the comparison. Retain this pathname
            // on failed publication while restoring the previous public output.
            retained = TemplateRollbackCapture(move.destination, quarantine)
        }
    }
    if (move.hadOriginal) {
        try {
            linkTemplateFileWithoutReplacing(move.backup, move.original, move.changed)
            Files.delete(move.backup)
        } catch (error: Throwable) {
            if (retained != null) throw IllegalStateException(OkScriptToolkitBundle.message("templateAsset.exportCapturedEntryKept",
                move.destination, retained.captured, error.toString()), error)
            throw error
        }
    }
    return retained
}
