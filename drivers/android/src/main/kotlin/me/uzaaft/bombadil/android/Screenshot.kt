package me.uzaaft.bombadil.android

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import java.util.zip.Deflater

/** Returns null when native screencap must handle the format or color/alpha conversion. */
internal fun screencapPng(input: InputStream): ByteArray? {
    // AOSP cmds/screencap/screencap.cpp writes four native-endian uint32s,
    // then width * bytesPerPixel bytes per row (without GraphicBuffer stride padding).
    // Android targets are little-endian. Colorspace is screencap's enum, not Dataspace:
    // 1 = sRGB, 2 = Display P3, 0 = unknown. Pixel format 1 is RGBA_8888.
    val headerBytes = input.readNBytes(16)
    if (headerBytes.size != 16) return null
    val header = ByteBuffer.wrap(headerBytes).order(ByteOrder.LITTLE_ENDIAN)
    val width = header.int
    val height = header.int
    if (width <= 0 || height <= 0 || header.int != 1 || header.int != 1) return null
    val pixels = width.toLong() * height
    if (pixels > (Int.MAX_VALUE - 16L) / 4 || pixels * 4 + height > Int.MAX_VALUE) return null

    val stride = width * 4
    // readNBytes allocates as bytes arrive, not from an unverified header's width.
    var row = input.readNBytes(stride)
    if (row.size != stride) return null
    var previous = byteArrayOf()
    val scanline = ByteArray(stride + 1)
    scanline[0] = 2 // PNG Up filter; the preceding row is zero for the first row.
    val compressed = ByteArrayOutputStream()
    val deflater = Deflater(1)
    try {
        val buffer = ByteArray(65536)
        for (y in 0 until height) {
            if (y > 0) row = input.readNBytes(stride)
            if (row.size != stride) return null
            // Native PNG treats pixels as premultiplied; only opaque pixels
            // can be copied without an unpremultiplication conversion.
            for (x in 3 until stride step 4) if (row[x] != (-1).toByte()) return null
            for (x in 0 until stride) {
                val up = if (y == 0) 0 else previous[x].toInt()
                scanline[x + 1] = (row[x].toInt() - up).toByte()
            }
            previous = row
            deflater.setInput(scanline)
            // No flush between rows: preserve the compressor's history and
            // overlap host work with ADB delivering the next captured rows.
            while (!deflater.needsInput()) compressed.write(buffer, 0, deflater.deflate(buffer))
        }
        if (input.read() != -1) return null
        deflater.finish()
        while (!deflater.finished()) compressed.write(buffer, 0, deflater.deflate(buffer))
    } finally {
        deflater.end()
    }

    val png = ByteArrayOutputStream()
    val out = DataOutputStream(png)
    out.write(byteArrayOf(137.toByte(), 80, 78, 71, 13, 10, 26, 10))
    out.pngChunk("IHDR", ByteBuffer.allocate(13).putInt(width).putInt(height).put(8).put(6).put(0).put(0).put(0).array())
    out.pngChunk("sRGB", byteArrayOf(0)) // Perceptual rendering intent, as in Android's sRGB PNG.
    out.pngChunk("IDAT", compressed.toByteArray())
    out.pngChunk("IEND", byteArrayOf())
    return png.toByteArray()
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
