package com.alicejump.okscripttoolkit.core

import com.alicejump.okscripttoolkit.OkScriptToolkitBundle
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

/** Hash one stable version, keeping identity comparable across our own rename/link operations. */
fun readTemplateFileRevision(file: Path): TemplateFileRevision {
    val before = try { Files.readAttributes(file, BasicFileAttributes::class.java, NOFOLLOW_LINKS) }
    catch (_: NoSuchFileException) { return TemplateFileRevision.Missing }
    require(before.isRegularFile) { OkScriptToolkitBundle.message("templateAsset.exportNotRegularFile", file) }
    val hash = MessageDigest.getInstance("SHA-256")
    Files.newInputStream(file, NOFOLLOW_LINKS).use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            hash.update(buffer, 0, count)
        }
    }
    val after = try { Files.readAttributes(file, BasicFileAttributes::class.java, NOFOLLOW_LINKS) }
    catch (_: NoSuchFileException) { null }
    check(after != null && after.isRegularFile && before.fileKey() == after.fileKey() &&
        before.size() == after.size() && before.lastModifiedTime() == after.lastModifiedTime()) {
        OkScriptToolkitBundle.message("templateAsset.exportReadChanged", file)
    }
    return TemplateFileRevision.Present(before.fileKey(), before.size(), before.lastModifiedTime(), hash.digest().joinToString("") { "%02x".format(it) })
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
    val current = try { readRevision(file) } catch (_: NoSuchFileException) {
        val confirmed = try { readRevision(file) } catch (retryError: NoSuchFileException) {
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
