package com.alicejump.okscripttoolkit.core

import com.alicejump.okscripttoolkit.TestTmp
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.assertSame
import kotlin.test.assertNull
import kotlin.test.assertFailsWith

class ScreenshotWorkerTest {
    private fun child(mode: String): Process {
        val executable = File(System.getProperty("java.home"), "bin/java.exe")
            .takeIf { it.exists() } ?: File(System.getProperty("java.home"), "bin/java")
        val classpath = listOf(ScreenshotWorkerChild::class.java, Unit::class.java).map { type ->
            val entry = type.name.replace('.', '/') + ".class"
            val resource = requireNotNull(type.getResource("/$entry"))
            if (resource.protocol == "jar") {
                File(URI(resource.toExternalForm().removePrefix("jar:").substringBefore("!/"))).absolutePath
            } else File(resource.toURI()).absolutePath.removeSuffix(entry.replace('/', File.separatorChar))
        }.distinct().joinToString(File.pathSeparator)
        return ProcessBuilder(executable.absolutePath, "-cp", classpath,
            ScreenshotWorkerChild::class.java.name, mode).start()
    }

    @Test
    fun `background warmup coalesces triggers and shares the process with the first shot`() {
        val launched = AtomicInteger()
        val worker = ScreenshotWorker("unused", "unused", "", {}, launch = {
            launched.incrementAndGet(); child("normal")
        })
        try {
            val warming = worker.prewarm("auto")
            assertSame(warming, worker.prewarm("auto"))
            val warmed = warming.get(5, TimeUnit.SECONDS)
            assertTrue(warmed.ok)
            assertTrue(warmed.frameReady)
            assertFalse(worker.prewarm("error").get(5, TimeUnit.SECONDS).ok)
            assertTrue(worker.capture(Paths.get("shot.bmp"), null, "auto").ok)
            assertEquals(1, launched.get())
        } finally { worker.dispose() }
    }

    @Test
    fun `idle warmup exits and reopening can prewarm a new process`() {
        val launched = AtomicInteger()
        val worker = ScreenshotWorker("unused", "unused", "", {}, idleMs = 50, launch = {
            launched.incrementAndGet(); child("normal")
        })
        try {
            assertTrue(worker.prewarm("auto").get(5, TimeUnit.SECONDS).ok)
            Thread.sleep(150)
            assertTrue(worker.prewarm("auto").get(5, TimeUnit.SECONDS).ok)
            assertEquals(2, launched.get())
        } finally { worker.dispose() }
    }

    @Test
    fun `blocked output cannot prevent timeout and the next request recovers`() {
        val launched = AtomicInteger()
        val worker = ScreenshotWorker("unused", "unused", "", {}, timeoutMs = 500,
            launch = { child(if (launched.incrementAndGet() == 1) "hang" else "normal") })
        try {
            val started = System.nanoTime()
            assertFalse(worker.prewarm("auto").get(5, TimeUnit.SECONDS).ok)
            assertTrue((System.nanoTime() - started) / 1_000_000 < 4000)
            assertTrue(worker.capture(Paths.get("shot.png"), null, "auto").ok)
            assertEquals(2, launched.get())
        } finally { worker.dispose() }
    }

    @Test
    fun `full pipes are drained and consecutive shots share one process`() {
        val launched = AtomicInteger()
        val worker = ScreenshotWorker("unused", "unused", "", {},
            launch = { launched.incrementAndGet(); child("flood") })
        try {
            val probe = worker.probe()
            assertTrue(probe.ok)
            assertEquals("{\"ok\":true,\"exe\":[\"game.exe\"]}", probe.configJson)
            repeat(2) { assertTrue(worker.capture(Paths.get("shot.png"), null, "auto").ok) }
            assertEquals(1, launched.get())
        } finally { worker.dispose() }
    }

    @Test
    fun `source change restarts the interpreter and retries the same shot`() {
        val launched = AtomicInteger()
        val worker = ScreenshotWorker("unused", "unused", "", {},
            launch = { child(if (launched.incrementAndGet() == 1) "restart" else "normal") })
        try {
            assertTrue(worker.capture(Paths.get("shot.png"), null, "auto").ok)
            assertEquals(2, launched.get())
        } finally { worker.dispose() }
    }

    @Test
    fun `process failure returns promptly without a reply`() {
        val worker = ScreenshotWorker("unused", "unused", "", {}, launch = { child("exit") })
        try {
            val started = System.nanoTime()
            val reply = worker.capture(Paths.get("shot.png"), null, "auto")
            assertFalse(reply.ok)
            assertTrue(reply.error.contains("exited"))
            assertTrue((System.nanoTime() - started) / 1_000_000 < 4000)
        } finally { worker.dispose() }
    }

    @Test
    fun `closing a project cancels an in flight shot without waiting for its timeout`() {
        val started = CountDownLatch(1)
        val worker = ScreenshotWorker("unused", "unused", "", {}, launch = {
            child("hang").also { started.countDown() }
        })
        val done = CountDownLatch(1)
        val background = Thread {
            try { runCatching { worker.capture(Paths.get("shot.png"), null, "auto") } }
            finally { done.countDown() }
        }.apply { start() }
        try {
            assertTrue(started.await(5, TimeUnit.SECONDS))
            val before = System.nanoTime()
            worker.dispose()
            assertTrue((System.nanoTime() - before) / 1_000_000 < 1000)
            assertTrue(done.await(2, TimeUnit.SECONDS))
        } finally {
            worker.dispose()
            background.join(2000)
        }
    }

    @Test
    fun `cancel or timeout waits for worker exit before capture staging is removed`() {
        for (cancel in listOf(true, false)) {
            val directory = TestTmp.create("ok-screenshot-worker-exit").toPath()
            val output = directory.resolve("shot.png")
            val process = DelayedExitProcess()
            val worker = ScreenshotWorker("unused", "unused", "", {},
                timeoutMs = if (cancel) 10_000 else 100, launch = { process })
            val stagedPath = AtomicReference<Path>()
            val failure = AtomicReference<Throwable>()
            val done = CountDownLatch(1)
            val background = Thread {
                try {
                    assertNull(captureScreenshotToNewFile(output) { staged ->
                        stagedPath.set(staged)
                        Files.writeString(staged, "partial worker file")
                        worker.capture(staged, null, "auto").ok
                    })
                } catch (error: Throwable) {
                    failure.set(error)
                } finally {
                    done.countDown()
                }
            }.apply { start() }
            try {
                assertTrue(process.requestWritten.await(5, TimeUnit.SECONDS))
                if (cancel) worker.dispose()
                assertTrue(process.killRequested.await(5, TimeUnit.SECONDS))
                assertFalse(done.await(100, TimeUnit.MILLISECONDS))
                assertTrue(Files.isRegularFile(stagedPath.get()))
                process.finishExit()
                assertTrue(done.await(2, TimeUnit.SECONDS))
                failure.get()?.let { throw AssertionError("Capture failed", it) }
                assertFalse(Files.exists(output))
                Files.list(directory).use { assertEquals(0L, it.count()) }
            } finally {
                process.finishExit()
                worker.dispose()
                background.join(2000)
            }
        }
    }

    @Test
    fun `termination failure is suppressed on the original request exception`() {
        val original = IOException("request write failed")
        val stopFailure = IOException("termination failed")
        val process = DelayedExitProcess(writeFailure = original, stopFailure = stopFailure)
        val worker = ScreenshotWorker("unused", "unused", "", {}, launch = { process })
        try {
            val observed = assertFailsWith<IOException> { worker.capture(Paths.get("shot.png"), null, "auto") }
            assertSame(original, observed)
            assertEquals(listOf(stopFailure), observed.suppressed.toList())
            assertEquals(1, process.stopAttempts.get())
        } finally {
            process.finishExit()
            worker.dispose()
        }
    }

    @Test
    fun `interrupted request restores its interrupt even when termination fails`() {
        val stopFailure = IOException("termination failed")
        val process = DelayedExitProcess(stopFailure = stopFailure)
        val worker = ScreenshotWorker("unused", "unused", "", {}, launch = { process })
        val failure = AtomicReference<Throwable>()
        val interrupted = AtomicReference<Boolean>()
        val done = CountDownLatch(1)
        val background = Thread {
            try {
                worker.capture(Paths.get("shot.png"), null, "auto")
            } catch (error: Throwable) {
                failure.set(error)
                interrupted.set(Thread.currentThread().isInterrupted)
            } finally {
                done.countDown()
            }
        }.apply { start() }
        try {
            assertTrue(process.requestWritten.await(5, TimeUnit.SECONDS))
            background.interrupt()
            assertTrue(done.await(2, TimeUnit.SECONDS))
            assertTrue(failure.get() is InterruptedException)
            assertEquals(listOf(stopFailure), failure.get().suppressed.toList())
            assertEquals(true, interrupted.get())
            assertEquals(1, process.stopAttempts.get())
        } finally {
            process.finishExit()
            worker.dispose()
            background.join(2000)
        }
    }

    @Test
    fun `failed termination wait is attempted only once for the request session`() {
        val process = DelayedExitProcess(rejectStopWait = true)
        val worker = ScreenshotWorker("unused", "unused", "", {}, timeoutMs = 1, launch = { process })
        try {
            val observed = assertFailsWith<IllegalStateException> {
                worker.capture(Paths.get("shot.png"), null, "auto")
            }
            assertEquals("Screenshot worker did not exit after termination", observed.message)
            assertTrue(observed.suppressed.isEmpty())
            assertEquals(1, process.stopAttempts.get())
            assertEquals(1, process.waitAttempts.get())
        } finally {
            process.finishExit()
            worker.dispose()
        }
    }
}

/** Model the OS interval between requesting forced termination and releasing file handles. */
private class DelayedExitProcess(
    private val writeFailure: Exception? = null,
    private val stopFailure: Exception? = null,
    private val rejectStopWait: Boolean = false,
) : Process() {
    val requestWritten = CountDownLatch(1)
    val killRequested = CountDownLatch(1)
    val stopAttempts = AtomicInteger()
    val waitAttempts = AtomicInteger()
    private val exited = CountDownLatch(1)
    private val stdout = PipedInputStream()
    private val stdoutWriter = PipedOutputStream(stdout)
    private val stdin = object : ByteArrayOutputStream() {
        override fun write(bytes: ByteArray, offset: Int, length: Int) {
            writeFailure?.let { throw it }
            super.write(bytes, offset, length)
        }
        override fun flush() { requestWritten.countDown() }
    }

    override fun getOutputStream() = stdin
    override fun getInputStream() = stdout
    override fun getErrorStream() = ByteArrayInputStream(byteArrayOf())
    override fun isAlive() = exited.count != 0L
    override fun destroy() { killRequested.countDown() }
    override fun destroyForcibly(): Process {
        stopAttempts.incrementAndGet()
        destroy()
        stopFailure?.let { throw it }
        return this
    }
    override fun waitFor(): Int { exited.await(); return 1 }
    override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
        waitAttempts.incrementAndGet()
        return !rejectStopWait && exited.await(timeout, unit)
    }
    override fun exitValue(): Int {
        check(!isAlive()) { "Process has not exited" }
        return 1
    }

    fun finishExit() {
        stdoutWriter.close()
        exited.countDown()
    }
}

object ScreenshotWorkerChild {
    @JvmStatic
    fun main(args: Array<String>) {
        val mode = args.single()
        generateSequence(::readLine).forEach { line ->
            val id = Regex("\\\"id\\\":(\\d+)").find(line)!!.groupValues[1]
            when (mode) {
                "hang" -> Thread.sleep(30_000)
                "exit" -> kotlin.system.exitProcess(7)
                "restart" -> {
                    println("{\"capture_response\":$id,\"restart\":true}")
                    return
                }
                else -> {
                    if (line.contains("\"op\":\"warmup\"")) {
                        Thread.sleep(100)
                        val ok = !line.contains("\"method\":\"error\"")
                        println("{\"capture_response\":$id,\"ok\":$ok,\"frame_ready\":true,\"error\":\"warmup failed\"}")
                        return@forEach
                    }
                    if (mode == "flood") repeat(5000) {
                        System.err.println("e".repeat(100))
                        System.out.println("x".repeat(100))
                    }
                    if (line.contains("\"op\":\"probe\"")) {
                        println("{\"capture_response\":$id,\"ok\":true,\"config\":{\"ok\":true,\"exe\":[\"game.exe\"]}}")
                    } else println("{\"capture_response\":$id,\"ok\":true}")
                }
            }
        }
    }
}
