package com.alicejump.okscripttoolkit.core

import com.fasterxml.jackson.databind.ObjectMapper
import java.io.File
import java.nio.file.Path
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.CompletableFuture

/** 截图专用解释器，复用导入开销；每个请求有独立时限，闲置后释放进程。 */
internal class ScreenshotWorker(
    private val python: String,
    private val script: String,
    private val projectDir: String,
    private val log: (String) -> Unit,
    private val timeoutMs: Long = 30_000,
    private val idleMs: Long = 60_000,
    private val launch: (() -> Process)? = null,
) {
    data class Reply(val id: Long, val ok: Boolean, val error: String = "", val restart: Boolean = false,
                     val configJson: String? = null, val frameReady: Boolean = false)
    private data class Session(val process: Process, val replies: LinkedBlockingQueue<Reply>)
    private val json = ObjectMapper()
    @Volatile private var session: Session? = null
    private var nextId = 0L
    @Volatile private var disposed = false
    private val scheduler = ScheduledThreadPoolExecutor(1) { task ->
        Thread(task, "ok-script-capture-idle").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }
    private var idle: ScheduledFuture<*>? = null
    private val warmupLock = Any()
    private var warming: Pair<String, CompletableFuture<Reply>>? = null

    fun capture(output: Path, windowConfigJson: String?, method: String): Reply = request(mapOf(
        "output_path" to output.toString(), "window_config" to windowConfigJson?.let { json.readTree(it) },
        "method" to method,
    ))

    fun probe(): Reply = request(mapOf("op" to "probe"))

    fun prewarm(method: String): CompletableFuture<Reply> = synchronized(warmupLock) {
        warming?.takeIf { it.first == method }?.let { return@synchronized it.second }
        val job = CompletableFuture.supplyAsync { request(mapOf("op" to "warmup", "method" to method)) }
        warming = method to job
        job.whenComplete { _, _ -> synchronized(warmupLock) {
            if (warming?.second === job) warming = null
        } }
        job
    }

    @Synchronized
    private fun request(payload: Map<String, Any?>): Reply {
        check(!disposed) { "Screenshot worker disposed" }
        idle?.cancel(false)
        var inFlight: Session? = null
        var stopAttempted: Session? = null
        fun stopOnce(current: Session?) {
            if (current == null || current === stopAttempted) return
            stopAttempted = current
            stop(current)
        }
        try {
            repeat(2) {
                val current = session ?: start().also {
                    session = it
                    if (disposed) {
                        stopOnce(it)
                        error("Screenshot worker disposed")
                    }
                }
                inFlight = current
                val id = ++nextId
                val request = json.writeValueAsString(payload + mapOf("id" to id, "project_dir" to projectDir))
                current.process.outputStream.write((request + "\n").toByteArray(Charsets.UTF_8))
                current.process.outputStream.flush()
                val reply = current.replies.poll(timeoutMs, TimeUnit.MILLISECONDS)
                if (reply == null) {
                    stopOnce(current)
                    return Reply(id, false, "Screenshot worker timed out")
                }
                if (reply.restart) {
                    stopOnce(current)
                } else {
                    if (reply.id != id || disposed) {
                        stopOnce(current)
                        return Reply(id, false, reply.error.ifBlank { "Screenshot worker exited" })
                    }
                    return reply
                }
            }
            return Reply(nextId, false, "Screenshot sources changed repeatedly")
        } catch (e: Exception) {
            try {
                stopOnce(inFlight ?: session)
            } catch (stopFailure: Exception) {
                if (stopFailure !== e) e.addSuppressed(stopFailure)
            } finally {
                if (e is InterruptedException) Thread.currentThread().interrupt()
            }
            throw e
        } finally {
            if (!disposed && session != null) {
                try {
                    idle = scheduler.schedule({ synchronized(this) { stop() } }, idleMs, TimeUnit.MILLISECONDS)
                } catch (e: java.util.concurrent.RejectedExecutionException) {
                    if (!disposed) throw e
                }
            }
        }
    }

    fun dispose() {
        disposed = true
        idle?.cancel(false)
        val current = session
        session = null
        current?.process?.destroyForcibly()
        current?.replies?.offer(Reply(-1, false, "Screenshot worker disposed"))
        scheduler.shutdownNow()
    }

    private fun start(): Session {
        val builder = ProcessBuilder(python, script, "--serve").directory(File(projectDir.ifBlank { "." }))
        builder.environment()["PYTHONIOENCODING"] = "utf-8"
        builder.environment()["PYTHONUTF8"] = "1"
        val process = launch?.invoke() ?: builder.start()
        val replies = LinkedBlockingQueue<Reply>()
        Thread {
            try {
                runCatching {
                    process.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                        reader.forEachLine { line ->
                            val node = runCatching { json.readTree(line) }.getOrNull()
                            if (node != null && node.has("capture_response")) {
                                replies.offer(Reply(node.path("capture_response").asLong(), node.path("ok").asBoolean(),
                                    node.path("error").asText(""), node.path("restart").asBoolean(),
                                    node.get("config")?.toString(), node.path("frame_ready").asBoolean()))
                            } else log(line)
                        }
                    }
                }
            } finally {
                replies.offer(Reply(-1, false, "Screenshot worker exited"))
            }
        }.apply { name = "ok-script-capture-stdout"; isDaemon = true; start() }
        Thread {
            runCatching {
                process.errorStream.bufferedReader(Charsets.UTF_8).use { reader -> reader.forEachLine(log) }
            }
        }.apply { name = "ok-script-capture-stderr"; isDaemon = true; start() }
        return Session(process, replies)
    }

    private fun stop(current: Session? = session) {
        idle?.cancel(false)
        if (session === current) session = null
        val process = current?.process ?: return
        process.destroyForcibly()
        // request/idle run in the background. dispose remains non-blocking, and request retains
        // its own session so it can await exit even after dispose cleared the shared reference.
        // A caller may delete capture staging as soon as this request completes.
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        var interrupted = false
        try {
            while (process.isAlive) {
                val remaining = deadline - System.nanoTime()
                check(remaining > 0) { "Screenshot worker did not exit after termination" }
                try {
                    check(process.waitFor(remaining, TimeUnit.NANOSECONDS)) { "Screenshot worker did not exit after termination" }
                } catch (_: InterruptedException) {
                    interrupted = true
                }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }
}
