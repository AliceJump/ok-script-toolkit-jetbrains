package com.alicejump.okscripttoolkit

import org.junit.jupiter.api.Assumptions.assumeTrue
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.FileStore
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/** Probe independently of fixture paths, so a fixture error can never become a skipped test. */
object TestFileLinks {
    private val supportedStores = mutableSetOf<FileStore>()

    @Synchronized
    fun requireSymbolicLinks(directory: Path) {
        val store = Files.getFileStore(directory)
        if (store in supportedStores) return
        val probe = Files.createTempDirectory(directory, "symlink-capability-")
        try {
            for (isDirectory in listOf(false, true)) {
                val target = probe.resolve(if (isDirectory) "target-directory" else "target-file")
                if (isDirectory) Files.createDirectory(target) else Files.writeString(target, "probe")
                try {
                    Files.createSymbolicLink(probe.resolve(if (isDirectory) "directory-link" else "file-link"), target)
                } catch (failure: UnsupportedOperationException) {
                    assumeTrue(false, "Symbolic links are unsupported: $failure")
                } catch (failure: AccessDeniedException) {
                    assumeTrue(false, "Symbolic link creation was denied: $failure")
                } catch (failure: SecurityException) {
                    assumeTrue(false, "Symbolic link creation was denied: $failure")
                } catch (failure: FileSystemException) {
                    if (System.getProperty("os.name").startsWith("Windows")) {
                        // NIO discards ERROR_PRIVILEGE_NOT_HELD's numeric code. Confirm it
                        // with a separate native probe instead of matching localized text.
                        val code = try { windowsError(probe.resolve("native-link"), target, isDirectory) }
                        catch (confirmation: Exception) { failure.addSuppressed(confirmation); throw failure }
                        if (code in setOf(1, 5, 50, 120, 1314)) {
                            assumeTrue(false, "Symbolic links are unavailable (Win32 error $code): $failure")
                        }
                    }
                    throw failure
                }
            }
            supportedStores += store
        } finally {
            Files.walk(probe).use { entries -> entries.sorted(Comparator.reverseOrder()).forEach(Files::deleteIfExists) }
        }
    }

    fun createSymbolicLink(link: Path, target: Path): Path {
        requireSymbolicLinks(TestTmp.dir.toPath())
        // Deliberately outside the probe catch: bad fixture paths/permissions must fail.
        return Files.createSymbolicLink(link, target)
    }

    private fun windowsError(link: Path, target: Path, directory: Boolean): Int {
        val script = """
            ${'$'}ErrorActionPreference = 'Stop'
            Add-Type -TypeDefinition @'
            using System;
            using System.Runtime.InteropServices;
            public static class LinkCapability {
                [DllImport("kernel32.dll", CharSet = CharSet.Unicode, ExactSpelling = true, SetLastError = true)]
                [return: MarshalAs(UnmanagedType.I1)]
                public static extern bool CreateSymbolicLinkW(string link, string target, uint flags);
            }
            '@
            [uint32]${'$'}flags = if (${ '$' }env:OK_LINK_PROBE_DIRECTORY -eq '1') { 1 } else { 0 }
            ${'$'}ok = [LinkCapability]::CreateSymbolicLinkW(${ '$' }env:OK_LINK_PROBE_LINK, ${ '$' }env:OK_LINK_PROBE_TARGET, (${'$'}flags -bor 2))
            ${'$'}code = if (${'$'}ok) { 0 } else { [Runtime.InteropServices.Marshal]::GetLastWin32Error() }
            if (${'$'}code -eq 87) {
                ${'$'}ok = [LinkCapability]::CreateSymbolicLinkW(${ '$' }env:OK_LINK_PROBE_LINK, ${ '$' }env:OK_LINK_PROBE_TARGET, ${'$'}flags)
                ${'$'}code = if (${'$'}ok) { 0 } else { [Runtime.InteropServices.Marshal]::GetLastWin32Error() }
            }
            Write-Output "OK_LINK_PROBE_CODE=${'$'}code"
        """.trimIndent()
        val builder = ProcessBuilder("powershell.exe", "-NoLogo", "-NoProfile", "-NonInteractive", "-Command", script)
            .redirectErrorStream(true)
        builder.environment().putAll(mapOf("OK_LINK_PROBE_LINK" to link.toString(), "OK_LINK_PROBE_TARGET" to target.toString(),
            "OK_LINK_PROBE_DIRECTORY" to if (directory) "1" else "0"))
        val process = builder.start()
        try {
            if (!process.waitFor(10, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                process.waitFor(1, TimeUnit.SECONDS)
                throw IOException("Windows symbolic link capability confirmation timed out")
            }
            val output = process.inputStream.bufferedReader().use { it.readText() }
            if (process.exitValue() != 0) throw IOException("Windows symbolic link capability confirmation failed: $output")
            return Regex("(?m)^OK_LINK_PROBE_CODE=([0-9]+)\\r?$").find(output)?.groupValues?.get(1)?.toIntOrNull()
                ?: throw IOException("Windows symbolic link capability confirmation returned no error code: $output")
        } finally { process.destroy(); Files.deleteIfExists(link) }
    }
}
