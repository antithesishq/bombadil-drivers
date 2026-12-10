package me.uzaaft.bombadil.android

import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.ConnectException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.file.StandardOpenOption
import java.util.concurrent.TimeUnit

/** Runs `adb` against one device. */
class Adb(
    val serial: String,
    private val adb: String = "adb",
    private val server: InetSocketAddress? = if (adb == "adb" && listOf(
        "ADB_SERVER_SOCKET", "ANDROID_ADB_SERVER_ADDRESS", "ANDROID_ADB_SERVER_PORT",
    ).none { System.getenv(it) != null }) InetSocketAddress("127.0.0.1", 5037) else null,
) {
    /** Runs `adb -s <serial> <args>` and returns its stdout, failing on a nonzero exit. */
    fun run(vararg args: String, timeoutSeconds: Long = 60): String =
        read(*args, timeoutSeconds = timeoutSeconds) { it.readBytes().toString(Charsets.UTF_8) }

    /** Consumes stdout while the command runs, draining any unread output before checking its exit. */
    fun <T> read(vararg args: String, timeoutSeconds: Long = 60, consume: (InputStream) -> T): T {
        val command = listOf(adb, "-s", serial) + args
        val process = synchronized(this) {
            check(!cancelled) { "cancelled" }
            ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.PIPE).start().also { current = it }
        }
        process.outputStream.close()
        val stderr = StringBuilder()
        val stderrReader = Thread { stderr.append(process.errorStream.bufferedReader().readText()) }
            .apply { start() }
        val stdout: T
        try {
            stdout = process.inputStream.use { input ->
                val result = consume(input)
                input.transferTo(OutputStream.nullOutputStream())
                result
            }
            check(process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                "timed out after ${timeoutSeconds}s: ${command.joinToString(" ")}"
            }
        } finally {
            if (process.isAlive) process.destroyForcibly()
            stderrReader.join()
        }
        check(!cancelled) { "cancelled" }
        check(process.exitValue() == 0) {
            "`${command.joinToString(" ")}` exited with ${process.exitValue()}: $stderr${if (stdout is String) stdout else ""}".trim()
        }
        return stdout
    }

    /** Streams a capture directly from the running default ADB server, without a client process. */
    fun <T> screencap(png: Boolean = false, consume: (InputStream) -> T): T {
        val endpoint = server
        if (endpoint == null) {
            return read("exec-out", "screencap", *if (png) arrayOf("-p") else emptyArray(),
                timeoutSeconds = 10, consume = consume)
        }
        val socket = synchronized(this) {
            check(!cancelled) { "cancelled" }
            Socket().also { capture = it }
        }
        try {
            try {
                socket.connect(endpoint, 10_000)
            } catch (e: ConnectException) {
                // The CLI owns server startup/version handling. No capture has been sent yet.
                check(!cancelled) { "cancelled" }
                return read("exec-out", "screencap", *if (png) arrayOf("-p") else emptyArray(),
                    timeoutSeconds = 10, consume = consume)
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
            // Unlike legacy exec's raw-mode PTY, shell v2 raw uses pipes. It
            // also keeps diagnostics and exit status separate from image bytes.
            if (!request(if (png) "shell,v2,raw:screencap -p" else "shell,v2,raw:screencap", allowRejection = true)) {
                // Service rejection happens before execution (e.g. old adbd).
                // Never retry a command after the service has accepted it.
                socket.close()
                return read("exec-out", "screencap", *if (png) arrayOf("-p") else emptyArray(),
                    timeoutSeconds = 10, consume = consume)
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

    @Volatile private var cancelled = false
    private var current: Process? = null
    private var capture: Socket? = null

    /** Kills the command in progress and makes later ones fail, until [resume]. */
    @Synchronized fun cancel() {
        cancelled = true
        current?.destroyForcibly()
        capture?.close()
    }

    @Synchronized fun resume() {
        cancelled = false
    }

    /** Runs [command] in the device's shell, without a terminal, and returns its output. */
    fun shell(command: String, timeoutSeconds: Long = 60) = run("exec-out", command, timeoutSeconds = timeoutSeconds)

    /** Starts a long-running `adb -s <serial> <args>` process; caller owns its lifecycle. */
    fun startProcess(vararg args: String, mergeError: Boolean = false): Process {
        check(!cancelled) { "cancelled" }
        val command = listOf(adb, "-s", serial) + args
        return ProcessBuilder(command)
            .redirectErrorStream(mergeError)
            .start()
    }

    companion object {
        /**
         * Claims the first of [serials] that no other process on this host
         * has claimed, so parallel drivers each get their own device. The
         * claim lasts until this process exits.
         */
        fun claim(serials: List<String>): Adb {
            val directory = File(System.getProperty("java.io.tmpdir"), "bombadil-adb-locks").apply { mkdirs() }
            for (serial in serials) {
                val channel = FileChannel.open(
                    File(directory, serial).toPath(),
                    StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE,
                )
                val lock: FileLock? = channel.tryLock()
                if (lock != null) {
                    heldLocks += lock
                    return Adb(serial)
                }
                channel.close()
            }
            error("all devices are in use by other drivers: ${serials.joinToString()}")
        }

        private val heldLocks = mutableListOf<FileLock>()
    }
}

/** ADB shell-v2 packets: expose only stdout, and require a successful exit. */
private class ShellOutput(private val input: InputStream) : InputStream() {
    private var remaining = 0
    private var exited = false
    private val stderr = java.io.ByteArrayOutputStream()

    override fun read(): Int {
        val byte = ByteArray(1)
        return if (read(byte, 0, 1) == -1) -1 else byte[0].toInt() and 255
    }

    override fun read(bytes: ByteArray, offset: Int, length: Int): Int {
        java.util.Objects.checkFromIndexSize(offset, length, bytes.size)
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
                1 -> Unit // stdout, streamed without allocating the packet
                2 -> {
                    val buffer = ByteArray(8192)
                    while (remaining > 0) {
                        val count = input.read(buffer, 0, minOf(buffer.size, remaining))
                        check(count > 0) { "truncated ADB shell stderr" }
                        stderr.write(buffer, 0, minOf(count, 65536 - stderr.size()))
                        remaining -= count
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
        val count = input.read(bytes, offset, minOf(length, remaining))
        check(count > 0) { "truncated ADB shell stdout" }
        remaining -= count
        return count
    }
}
