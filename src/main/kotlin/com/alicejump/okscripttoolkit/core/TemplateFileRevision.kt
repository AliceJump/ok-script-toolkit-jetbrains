package com.alicejump.okscripttoolkit.core

import com.alicejump.okscripttoolkit.OkScriptToolkitBundle
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.security.MessageDigest

sealed interface TemplateFileRevision {
    data object Missing : TemplateFileRevision
    data class Present(val identity: Any?, val size: Long, val modified: FileTime, val sha256: String) : TemplateFileRevision
}

data class TemplateFileSnapshot(val bytes: ByteArray, val revision: TemplateFileRevision)

class TemplateFileChangedDuringReadException(val file: Path) : IllegalStateException(
    OkScriptToolkitBundle.message("templateAsset.exportReadChanged", file),
)

class TemplateFileNotRegularException(val file: Path) : IllegalArgumentException(
    OkScriptToolkitBundle.message("templateAsset.exportNotRegularFile", file),
)

/** Hash one stable version, keeping identity comparable across our own rename/link operations. */
private fun readTemplateFile(file: Path, includeBytes: Boolean): TemplateFileSnapshot {
    val before = try { Files.readAttributes(file, BasicFileAttributes::class.java, NOFOLLOW_LINKS) }
    catch (_: NoSuchFileException) { return TemplateFileSnapshot(byteArrayOf(), TemplateFileRevision.Missing) }
    if (!before.isRegularFile) throw TemplateFileNotRegularException(file)
    val hash = MessageDigest.getInstance("SHA-256")
    val content = if (includeBytes) ByteArrayOutputStream() else null
    Files.newInputStream(file, NOFOLLOW_LINKS).use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            hash.update(buffer, 0, count)
            content?.write(buffer, 0, count)
        }
    }
    val after = try { Files.readAttributes(file, BasicFileAttributes::class.java, NOFOLLOW_LINKS) }
    catch (_: NoSuchFileException) { null }
    if (after == null || !after.isRegularFile || before.fileKey() != after.fileKey() ||
        before.size() != after.size() || before.lastModifiedTime() != after.lastModifiedTime()) {
        throw TemplateFileChangedDuringReadException(file)
    }
    return TemplateFileSnapshot(content?.toByteArray() ?: byteArrayOf(),
        TemplateFileRevision.Present(before.fileKey(), before.size(), before.lastModifiedTime(), hash.digest().joinToString("") { "%02x".format(it) }))
}

fun readTemplateFileSnapshot(file: Path): TemplateFileSnapshot = readTemplateFile(file, true)

fun readTemplateFileRevision(file: Path): TemplateFileRevision = readTemplateFile(file, false).revision

/** Short pre-capture validation; the privately captured backup still receives a full hash check. */
internal fun requireTemplateFileMetadata(file: Path, expected: TemplateFileRevision, changed: () -> RuntimeException) {
    val current = try { Files.readAttributes(file, BasicFileAttributes::class.java, NOFOLLOW_LINKS) }
    catch (_: NoSuchFileException) { null }
    if (current == null) {
        if (expected != TemplateFileRevision.Missing) throw changed()
        return
    }
    if (!current.isRegularFile || expected !is TemplateFileRevision.Present || current.fileKey() != expected.identity ||
        current.size() != expected.size || current.lastModifiedTime() != expected.modified) throw changed()
}

class TemplateEnumRevisionChangedException(val file: Path) : IllegalStateException(
    OkScriptToolkitBundle.message("templateAsset.exportEnumChanged", file),
)

internal fun requireTemplateFileRevision(
    file: Path,
    expected: TemplateFileRevision,
    changed: () -> RuntimeException,
    readRevision: (Path) -> TemplateFileRevision = ::readTemplateFileRevision,
): TemplateFileRevision {
    val current = try { readRevision(file) } catch (_: TemplateFileChangedDuringReadException) { throw changed() }
    catch (_: TemplateFileNotRegularException) { throw changed() } catch (_: NoSuchFileException) {
        val confirmed = try { readRevision(file) } catch (_: TemplateFileChangedDuringReadException) { throw changed() }
        catch (_: TemplateFileNotRegularException) { throw changed() } catch (retryError: NoSuchFileException) {
            val attributes = try { Files.readAttributes(file, BasicFileAttributes::class.java, NOFOLLOW_LINKS) }
            catch (_: NoSuchFileException) { null }
            if (attributes == null) throw changed()
            throw retryError
        }
        if (confirmed == TemplateFileRevision.Missing) throw changed()
        confirmed
    }
    if (current != expected) throw changed()
    return current
}

internal fun requireEnumRevision(
    file: Path,
    expected: TemplateFileRevision,
    readRevision: (Path) -> TemplateFileRevision = ::readTemplateFileRevision,
) {
    requireTemplateFileRevision(file, expected, { TemplateEnumRevisionChangedException(file) }, readRevision)
}
