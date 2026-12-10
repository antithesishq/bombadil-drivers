import 'dart:convert';
import 'dart:io';
import 'dart:typed_data';
import 'dart:ui' as ui;

final _zlib = ZLibEncoder(level: 1);
final _crcZlib = ZLibEncoder(gzip: true, level: 0);

Uint8List? _scanlines;
var _scanWidth = 0;
var _scanHeight = 0;

/// Encodes an sRGB scene screenshot without the engine's expensive adaptive
/// filtering and level-6 compression. Other color spaces and pixel depths keep
/// the engine's encoder rather than being reduced to sRGB RGBA8.
///
/// When [knownRgba8] is true and [image.colorSpace] is sRGB, skips the extra
/// `rawUnmodified` readback used to probe pixel depth.
Future<Uint8List> encodePng(ui.Image image, {bool knownRgba8 = false}) async {
  var rgba8 = false;
  if (image.colorSpace == ui.ColorSpace.sRGB) {
    if (knownRgba8) {
      rgba8 = true;
    } else {
      // The public Image API exposes color space but not pixel depth.
      final original = await image.toByteData(
        format: ui.ImageByteFormat.rawUnmodified,
      );
      rgba8 = original?.lengthInBytes == image.width * image.height * 4;
    }
  }
  if (!rgba8) {
    final data = await image.toByteData(format: ui.ImageByteFormat.png);
    if (data == null) throw StateError('PNG screenshot encoding failed');
    return data.buffer.asUint8List(data.offsetInBytes, data.lengthInBytes);
  }

  // Request premultiplied RGBA first: Skia skips unpremultiplication, and when
  // all pixels are opaque (the common case for full-window screenshots),
  // premultiplied RGBA is bit-identical to straight RGBA.
  final premul = await image.toByteData(format: ui.ImageByteFormat.rawRgba);
  if (premul == null) throw StateError('PNG screenshot encoding failed');
  final Uint8List bytes;
  if (_isOpaqueRgba(premul)) {
    bytes = premul.buffer.asUint8List(
      premul.offsetInBytes,
      premul.lengthInBytes,
    );
  } else {
    // Fall back to straight RGBA so translucent pixels retain their colors.
    final straight = await image.toByteData(
      format: ui.ImageByteFormat.rawStraightRgba,
    );
    if (straight == null) throw StateError('PNG screenshot encoding failed');
    bytes = straight.buffer.asUint8List(
      straight.offsetInBytes,
      straight.lengthInBytes,
    );
  }

  // Everything below is synchronous (no awaits), so reusing the scanline
  // buffer across calls is race-free on this isolate.
  final stride = image.width * 4;
  final scanlines = _scanlineBuffer(image.width, image.height);
  for (var y = 0; y < image.height; y++) {
    scanlines.setRange(
      y * (stride + 1) + 1,
      (y + 1) * (stride + 1),
      bytes,
      y * stride,
    );
  }
  final compressed = _zlib.convert(scanlines);
  final output = BytesBuilder(copy: false)
    ..add(const [137, 80, 78, 71, 13, 10, 26, 10]);
  void chunk(String name, List<int> payload) {
    final tag = ascii.encode(name);
    output.add(
      (ByteData(4)..setUint32(0, payload.length)).buffer.asUint8List(),
    );
    output.add(tag);
    output.add(payload);
    final crc = _crc32(tag, payload);
    output.add((ByteData(4)..setUint32(0, crc)).buffer.asUint8List());
  }

  final header = ByteData(13)
    ..setUint32(0, image.width)
    ..setUint32(4, image.height)
    ..setUint8(8, 8)
    ..setUint8(9, 6);
  chunk('IHDR', header.buffer.asUint8List());
  chunk('sRGB', const [0]);
  chunk('IDAT', compressed);
  chunk('IEND', const []);
  return output.takeBytes();
}

/// Returns whether [image] is an 8-bit sRGB image suitable for [encodePng]'s
/// `knownRgba8` fast path.
Future<bool> isSrgbRgba8(ui.Image image) async {
  if (image.colorSpace != ui.ColorSpace.sRGB) return false;
  final original = await image.toByteData(
    format: ui.ImageByteFormat.rawUnmodified,
  );
  return original?.lengthInBytes == image.width * image.height * 4;
}

Uint8List _scanlineBuffer(int width, int height) {
  if (_scanlines case final buf?
      when _scanWidth == width && _scanHeight == height) {
    return buf;
  }
  // Zero-initialized filter bytes at each row start select None (0).
  _scanWidth = width;
  _scanHeight = height;
  return _scanlines = Uint8List((width * 4 + 1) * height);
}

bool _isOpaqueRgba(ByteData data) {
  if ((data.offsetInBytes & 3) == 0 && (data.lengthInBytes & 3) == 0) {
    final words = data.buffer.asUint32List(
      data.offsetInBytes,
      data.lengthInBytes >> 2,
    );
    final alphaMask = Endian.host == Endian.little ? 0xff000000 : 0x000000ff;
    var mask = alphaMask;
    final len = words.length;
    var i = 0;
    for (; i + 3 < len; i += 4) {
      mask &= words[i] & words[i + 1] & words[i + 2] & words[i + 3];
    }
    for (; i < len; i++) {
      mask &= words[i];
    }
    return mask == alphaMask;
  }
  final bytes = data.buffer.asUint8List(data.offsetInBytes, data.lengthInBytes);
  for (var i = 3; i < bytes.length; i += 4) {
    if (bytes[i] != 255) return false;
  }
  return true;
}

int _crc32(List<int> tag, List<int> payload) {
  if (payload.length >= 1024) {
    // Delegate large chunks (IDAT) to zlib's native C crc32 via a stored
    // (level-0) gzip stream, reading the CRC32 from the 8-byte trailer.
    final chunks = <List<int>>[];
    final sink = _crcZlib.startChunkedConversion(
      ChunkedConversionSink<List<int>>.withCallback(chunks.addAll),
    );
    sink.add(tag);
    sink.add(payload);
    sink.close();
    final tail = Uint8List(8);
    var need = 8;
    for (var i = chunks.length - 1; i >= 0 && need > 0; i--) {
      final chunk = chunks[i];
      final take = chunk.length < need ? chunk.length : need;
      tail.setRange(need - take, need, chunk, chunk.length - take);
      need -= take;
    }
    return ByteData.sublistView(tail).getUint32(0, Endian.little);
  }
  var crc = 0xffffffff;
  for (var i = 0; i < tag.length; i++) {
    crc = (crc >>> 8) ^ _crcTable[(crc ^ tag[i]) & 255];
  }
  for (var i = 0; i < payload.length; i++) {
    crc = (crc >>> 8) ^ _crcTable[(crc ^ payload[i]) & 255];
  }
  return crc ^ 0xffffffff;
}

final _crcTable = Uint32List.fromList(
  List<int>.generate(256, (value) {
    for (var i = 0; i < 8; i++) {
      value = value & 1 != 0 ? 0xedb88320 ^ (value >> 1) : value >> 1;
    }
    return value;
  }),
);
