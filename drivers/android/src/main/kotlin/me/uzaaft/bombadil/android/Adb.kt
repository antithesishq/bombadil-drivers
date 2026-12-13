package me.uzaaft.bombadil.android

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.Objects
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal fun sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

internal fun isTruthyEnv(env: String?): Boolean =
    env != null && env.trim().lowercase() in setOf("1", "true", "yes")

internal fun shellSingleQuote(value: String): String = "'" + value.replace("'", "'\"'\"'") + "'"

internal fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
internal fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull
internal fun JsonObject.long(key: String): Long? = (this[key] as? JsonPrimitive)?.longOrNull
internal fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull
internal fun JsonObject.dbl(key: String): Double? = (this[key] as? JsonPrimitive)?.doubleOrNull

internal fun readFully(input: InputStream, dst: ByteArray, length: Int): Boolean {
    var offset = 0
    while (offset < length) {
        val n = input.read(dst, offset, length - offset)
        if (n <= 0) return false
        offset += n
    }
    return true
}

/** Runs `adb` against one device. */
class Adb(
    val serial: String,
    private val adb: String = "adb",
    private val server: InetSocketAddress? = if (adb == "adb" && listOf(
        "ADB_SERVER_SOCKET", "ANDROID_ADB_SERVER_ADDRESS", "ANDROID_ADB_SERVER_PORT",
    ).none { System.getenv(it) != null }) InetSocketAddress("127.0.0.1", 5037) else null,
) {
    @Volatile private var cancelled = false
    private val activeProcesses = mutableSetOf<Process>()
    private var capture: Socket? = null

    fun run(vararg args: String, timeoutSeconds: Long = 60): String =
        read(*args, timeoutSeconds = timeoutSeconds) { it.readBytes().toString(Charsets.UTF_8) }

    fun <T> read(vararg args: String, timeoutSeconds: Long = 60, consume: (InputStream) -> T): T {
        val command = listOf(adb, "-s", serial) + args
        val process = synchronized(this) {
            check(!cancelled) { "cancelled" }
            ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.PIPE).start().also { activeProcesses += it }
        }
        process.outputStream.close()
        val stderr = StringBuilder()
        val stderrReader = Thread { stderr.append(process.errorStream.bufferedReader().readText()) }.apply { isDaemon = true; start() }
        val timedOut = AtomicBoolean(false)
        val killer = timeoutScheduler.schedule({
            if (process.isAlive) {
                timedOut.set(true)
                process.destroyForcibly()
            }
        }, timeoutSeconds.coerceAtLeast(1L), TimeUnit.SECONDS)
        val stdout: T
        try {
            stdout = try {
                process.inputStream.use { input ->
                    consume(input).also { input.transferTo(OutputStream.nullOutputStream()) }
                }
            } catch (e: Exception) {
                if (timedOut.get()) error("timed out after ${timeoutSeconds}s: ${command.joinToString(" ")}")
                if (cancelled) error("cancelled")
                throw e
            }
            check(process.waitFor(timeoutSeconds, TimeUnit.SECONDS) && !timedOut.get()) {
                "timed out after ${timeoutSeconds}s: ${command.joinToString(" ")}"
            }
        } finally {
            killer.cancel(false)
            if (process.isAlive) process.destroyForcibly()
            synchronized(this) { activeProcesses.remove(process) }
            stderrReader.join(5_000)
        }
        check(!cancelled) { "cancelled" }
        check(process.exitValue() == 0) {
            "`${command.joinToString(" ")}` exited with ${process.exitValue()}: $stderr${if (stdout is String) stdout else ""}".trim()
        }
        return stdout
    }

    /** Streams a capture directly from the default ADB server, falling back to `adb exec-out`. */
    fun <T> screencap(png: Boolean = false, consume: (InputStream) -> T): T {
        fun fallback() = read("exec-out", "screencap", *if (png) arrayOf("-p") else emptyArray(), timeoutSeconds = 10, consume = consume)
        val endpoint = server ?: return fallback()
        val socket = synchronized(this) {
            check(!cancelled) { "cancelled" }
            Socket().also { capture = it }
        }
        try {
            try {
                socket.connect(endpoint, 10_000)
            } catch (_: ConnectException) {
                check(!cancelled) { "cancelled" }
                return fallback()
            }
            socket.soTimeout = 10_000
            socket.tcpNoDelay = true
            val input = socket.getInputStream().buffered()
            val output = socket.getOutputStream()
            fun request(service: String, allowRejection: Boolean = false): Boolean {
                val bytes = service.toByteArray(Charsets.UTF_8)
                require(bytes.size <= 0xffff) { "ADB request too long" }
                output.write("%04x".format(bytes.size).toByteArray(Charsets.US_ASCII))
                output.write(bytes)
                output.flush()
                val status = input.readNBytes(4).toString(Charsets.US_ASCII)
                if (status == "FAIL") {
                    val length = input.readNBytes(4).toString(Charsets.US_ASCII).toInt(16)
                    val message = input.readNBytes(length)
                    check(message.size == length) { "truncated ADB error" }
                    if (allowRejection) return false
                    error("ADB $service: ${message.toString(Charsets.UTF_8)}")
                }
                check(status == "OKAY") { "invalid or truncated ADB status: $status" }
                return true
            }
            request("host:transport:$serial")
            if (!request(if (png) "shell,v2,raw:screencap -p" else "shell,v2,raw:screencap", allowRejection = true)) {
                socket.close()
                return fallback()
            }
            val stdout = ShellOutput(input)
            val result = consume(stdout)
            stdout.transferTo(OutputStream.nullOutputStream())
            check(!cancelled) { "cancelled" }
            return result
        } finally {
            socket.close()
            synchronized(this) { if (capture === socket) capture = null }
        }
    }

    @Synchronized fun cancel() {
        cancelled = true
        activeProcesses.toList().forEach { runCatching { it.destroyForcibly() } }
        capture?.close()
    }

    @Synchronized fun resume() {
        cancelled = false
    }

    fun shell(command: String, timeoutSeconds: Long = 60) = run("exec-out", command, timeoutSeconds = timeoutSeconds)

    fun startProcess(vararg args: String, mergeError: Boolean = false): Process {
        check(!cancelled) { "cancelled" }
        return ProcessBuilder(listOf(adb, "-s", serial) + args).redirectErrorStream(mergeError).start()
    }

    /** Returns `(hostPort, ownedForward)` for `localabstract:<socketName>`, reusing an existing forward if present. */
    internal fun forwardAbstract(socketName: String, timeoutSeconds: Long = 5): Pair<Int, Boolean> {
        val existing = run("forward", "--list", timeoutSeconds = timeoutSeconds).lines()
            .map { it.trim().split(Regex("\\s+")) }
            .firstOrNull {
                it.size == 3 && it[0] == serial && it[1].startsWith("tcp:") &&
                    it[1].removePrefix("tcp:").toIntOrNull() != null &&
                    it[2] == "localabstract:$socketName"
            }
        return if (existing != null) existing[1].removePrefix("tcp:").toInt() to false
        else run("forward", "tcp:0", "localabstract:$socketName", timeoutSeconds = timeoutSeconds).trim().toInt() to true
    }

    internal fun removeForward(port: Int) {
        runCatching { run("forward", "--remove", "tcp:$port", timeoutSeconds = 3) }
    }

    internal fun resolvePids(packageName: String): Set<Int> = runCatching {
        shell("pidof $packageName", timeoutSeconds = 3).trim().split(Regex("\\s+")).mapNotNull { it.toIntOrNull() }.toSet()
    }.getOrDefault(emptySet())

    internal fun resolvePid(packageName: String): Int? = resolvePids(packageName).firstOrNull()

    /** Pushes [bytes] to [remotePath] unless `sha256sum` on device already matches. */
    internal fun pushIfChanged(bytes: ByteArray, remotePath: String, prefix: String, suffix: String): Boolean {
        val existing = runCatching { shell("sha256sum $remotePath 2>/dev/null", timeoutSeconds = 5) }.getOrNull()
        if (existing != null && existing.trim().startsWith(sha256Hex(bytes))) return true
        val temp = File.createTempFile(prefix, suffix)
        return try {
            temp.writeBytes(bytes)
            run("push", temp.path, remotePath, timeoutSeconds = 30)
            true
        } finally {
            temp.delete()
        }
    }

    companion object {
        fun claim(serials: List<String>): Adb {
            val directory = File(System.getProperty("java.io.tmpdir"), "bombadil-adb-locks").apply { mkdirs() }
            for (serial in serials) {
                val safeName = serial.replace(Regex("[^A-Za-z0-9._-]"), "_")
                val channel = FileChannel.open(File(directory, safeName).toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE)
                val lock = channel.tryLock()
                if (lock != null) {
                    heldLocks += lock
                    return Adb(serial)
                }
                channel.close()
            }
            error("all devices are in use by other drivers: ${serials.joinToString()}")
        }

        private val heldLocks = mutableListOf<FileLock>()
        private val timeoutScheduler = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "bombadil-adb-timeout").apply { isDaemon = true }
        }
    }
}

private class ShellOutput(private val input: InputStream) : InputStream() {
    private var remaining = 0
    private var exited = false
    private val stderr = ByteArrayOutputStream()

    override fun read(): Int {
        val b = ByteArray(1)
        return if (read(b, 0, 1) == -1) -1 else b[0].toInt() and 255
    }

    override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
        Objects.checkFromIndexSize(offset, length, bytes.size)
        if (length == 0) return 0
        while (remaining == 0) {
            if (exited) return -1
            val header = input.readNBytes(5)
            check(header.size == 5) { "truncated ADB shell packet header" }
            val size = (header[1].toLong() and 255) or ((header[2].toLong() and 255) shl 8) or
                ((header[3].toLong() and 255) shl 16) or ((header[4].toLong() and 255) shl 24)
            check(size <= Int.MAX_VALUE) { "invalid ADB shell packet length: $size" }
            remaining = size.toInt()
            when (header[0].toInt()) {
                1 -> Unit
                2 -> {
                    val buf = ByteArray(8192)
                    while (remaining > 0) {
                        val n = input.read(buf, 0, minOf(buf.size, remaining))
                        check(n > 0) { "truncated ADB shell stderr" }
                        stderr.write(buf, 0, minOf(n, 65536 - stderr.size()))
                        remaining -= n
                    }
                }
                3 -> {
                    check(remaining == 1) { "invalid ADB shell exit packet" }
                    val status = input.read()
                    check(status >= 0) { "truncated ADB shell exit" }
                    check(status == 0) { "screencap exited with $status: ${stderr.toString(Charsets.UTF_8)}" }
                    check(input.read() == -1) { "unexpected data after ADB shell exit" }
                    remaining = 0
                    exited = true
                }
                else -> error("unexpected ADB shell channel: ${header[0]}")
            }
        }
        val n = input.read(bytes, offset, minOf(length, remaining))
        check(n > 0) { "truncated ADB shell stdout" }
        remaining -= n
        return n
    }
}
