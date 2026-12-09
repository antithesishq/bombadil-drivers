package me.uzaaft.bombadil.android

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import java.util.zip.Deflater

/** Returns null when native screencap must handle the format or color/alpha conversion. */
internal fun screencapPng(input: InputStream): ByteArray? = PngEncoder().use { it.encode(input, expectEof = true) }

/** Reusable streaming PNG encoder for raw sRGB opaque RGBA_8888 screencap frames. */
internal class PngEncoder : AutoCloseable {
    private val deflater = Deflater(1)
    private val deflateBuffer = ByteArray(65536)
    private val compressed = ByteArrayOutputStream(256 * 1024)
    private val headerBytes = ByteArray(16)
    private var row = ByteArray(0)
    private var previous = ByteArray(0)
    private var scanline = ByteArray(0)

    fun encode(input: InputStream, expectEof: Boolean = true): ByteArray? {
        // AOSP cmds/screencap/screencap.cpp writes four native-endian uint32s,
        // then width * bytesPerPixel bytes per row (without GraphicBuffer stride padding).
        // Android targets are little-endian. Colorspace is screencap's enum, not Dataspace:
        // 1 = sRGB, 2 = Display P3, 0 = unknown. Pixel format 1 is RGBA_8888.
        if (!readFully(input, headerBytes, 16)) return null
        val header = ByteBuffer.wrap(headerBytes).order(ByteOrder.LITTLE_ENDIAN)
        val width = header.int
        val height = header.int
        if (width <= 0 || height <= 0 || header.int != 1 || header.int != 1) return null
        val pixels = width.toLong() * height
        if (pixels > (Int.MAX_VALUE - 16L) / 4 || pixels * 4 + height > Int.MAX_VALUE) return null

        val stride = width * 4
        // Cap preallocated row buffers so an unverified/truncated giant width header cannot OOM.
        val reusable = stride <= MAX_REUSABLE_STRIDE
        if (reusable) {
            if (row.size != stride) {
                row = ByteArray(stride)
                previous = ByteArray(stride)
                scanline = ByteArray(stride + 1)
                scanline[0] = 2 // PNG Up filter; the preceding row is zero for the first row.
            }
        }
        var currentRow: ByteArray
        var previousRow: ByteArray
        val activeScanline: ByteArray
        if (reusable) {
            currentRow = row
            previousRow = previous
            activeScanline = scanline
            if (!readFully(input, currentRow, stride)) return null
        } else {
            currentRow = input.readNBytes(stride)
            if (currentRow.size != stride) return null
            previousRow = ByteArray(0)
            activeScanline = ByteArray(stride + 1)
            activeScanline[0] = 2
        }

        compressed.reset()
        deflater.reset()
        val buffer = deflateBuffer
        for (y in 0 until height) {
            if (y > 0) {
                if (reusable) {
                    val tmp = previousRow
                    previousRow = currentRow
                    currentRow = tmp
                    if (!readFully(input, currentRow, stride)) return null
                } else {
                    previousRow = currentRow
                    currentRow = input.readNBytes(stride)
                    if (currentRow.size != stride) return null
                }
            }
            // Native PNG treats pixels as premultiplied; only opaque pixels can be
            // copied without unpremultiplication. Fuse alpha check with Up filter.
            if (y == 0) {
                var x = 0
                while (x < stride) {
                    if (currentRow[x + 3] != (-1).toByte()) return null
                    activeScanline[x + 1] = currentRow[x]
                    activeScanline[x + 2] = currentRow[x + 1]
                    activeScanline[x + 3] = currentRow[x + 2]
                    activeScanline[x + 4] = (-1).toByte()
                    x += 4
                }
            } else {
                var x = 0
                while (x < stride) {
                    if (currentRow[x + 3] != (-1).toByte()) return null
                    activeScanline[x + 1] = (currentRow[x].toInt() - previousRow[x].toInt()).toByte()
                    activeScanline[x + 2] = (currentRow[x + 1].toInt() - previousRow[x + 1].toInt()).toByte()
                    activeScanline[x + 3] = (currentRow[x + 2].toInt() - previousRow[x + 2].toInt()).toByte()
                    activeScanline[x + 4] = 0
                    x += 4
                }
            }
            deflater.setInput(activeScanline, 0, stride + 1)
            // No flush between rows: preserve the compressor's history and
            // overlap host work with ADB delivering the next captured rows.
            while (!deflater.needsInput()) compressed.write(buffer, 0, deflater.deflate(buffer))
        }
        if (reusable) {
            row = currentRow
            previous = previousRow
        }
        if (expectEof && input.read() != -1) return null
        deflater.finish()
        while (!deflater.finished()) compressed.write(buffer, 0, deflater.deflate(buffer))

        val idat = compressed.toByteArray()
        val png = ByteArrayOutputStream(idat.size + 64)
        val out = DataOutputStream(png)
        out.write(byteArrayOf(137.toByte(), 80, 78, 71, 13, 10, 26, 10))
        out.pngChunk("IHDR", ByteBuffer.allocate(13).putInt(width).putInt(height).put(8).put(6).put(0).put(0).put(0).array())
        out.pngChunk("sRGB", byteArrayOf(0)) // Perceptual rendering intent, as in Android's sRGB PNG.
        out.pngChunk("IDAT", idat)
        out.pngChunk("IEND", byteArrayOf())
        return png.toByteArray()
    }

    override fun close() {
        deflater.end()
    }

    private companion object {
        const val MAX_REUSABLE_STRIDE = 65536

        fun readFully(input: InputStream, dst: ByteArray, length: Int): Boolean {
            var offset = 0
            while (offset < length) {
                val n = input.read(dst, offset, length - offset)
                if (n <= 0) return false
                offset += n
            }
            return true
        }
    }
}

private fun DataOutputStream.pngChunk(name: String, data: ByteArray) {
    val tag = name.toByteArray(Charsets.US_ASCII)
    writeInt(data.size)
    write(tag)
    write(data)
    val crc = CRC32()
    crc.update(tag)
    crc.update(data)
    writeInt(crc.value.toInt())
}
