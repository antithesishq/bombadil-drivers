import 'dart:convert';
import 'dart:io';
import 'dart:typed_data';
import 'dart:ui' as ui;

/// Encodes an sRGB scene screenshot without the engine's expensive adaptive
/// filtering and level-6 compression. Other color spaces and pixel depths keep
/// the engine's encoder rather than being reduced to sRGB RGBA8.
Future<Uint8List> encodePng(ui.Image image) async {
  var rgba8 = false;
  if (image.colorSpace == ui.ColorSpace.sRGB) {
    // The public Image API exposes color space but not pixel depth.
    final original = await image.toByteData(
      format: ui.ImageByteFormat.rawUnmodified,
    );
    rgba8 = original?.lengthInBytes == image.width * image.height * 4;
  }
  final data = await image.toByteData(
    format: rgba8 ? ui.ImageByteFormat.rawStraightRgba : ui.ImageByteFormat.png,
  );
  if (data == null) throw StateError('PNG screenshot encoding failed');
  final bytes = data.buffer.asUint8List(data.offsetInBytes, data.lengthInBytes);
  if (!rgba8) return bytes;

  final stride = image.width * 4;
  // Zero-initialized filter bytes select None for every row. Copy straight,
  // not premultiplied, RGBA so translucent pixels retain their colors.
  final scanlines = Uint8List((stride + 1) * image.height);
  for (var y = 0; y < image.height; y++) {
    scanlines.setRange(
      y * (stride + 1) + 1,
      (y + 1) * (stride + 1),
      bytes,
      y * stride,
    );
  }
  final compressed = ZLibEncoder(level: 1).convert(scanlines);
  final output = BytesBuilder(copy: false)
    ..add([137, 80, 78, 71, 13, 10, 26, 10]);
  void chunk(String name, List<int> payload) {
    final tag = ascii.encode(name);
    output.add(
      (ByteData(4)..setUint32(0, payload.length)).buffer.asUint8List(),
    );
    output.add(tag);
    output.add(payload);
    var crc = 0xffffffff;
    for (final byte in tag) {
      crc = (crc >> 8) ^ _crcTable[(crc ^ byte) & 255];
    }
    for (final byte in payload) {
      crc = (crc >> 8) ^ _crcTable[(crc ^ byte) & 255];
    }
    output.add(
      (ByteData(4)..setUint32(0, crc ^ 0xffffffff)).buffer.asUint8List(),
    );
  }

  final header = ByteData(13)
    ..setUint32(0, image.width)
    ..setUint32(4, image.height)
    ..setUint8(8, 8)
    ..setUint8(9, 6);
  chunk('IHDR', header.buffer.asUint8List());
  chunk('sRGB', [0]);
  chunk('IDAT', compressed);
  chunk('IEND', []);
  return output.takeBytes();
}

final _crcTable = List<int>.generate(256, (value) {
  for (var i = 0; i < 8; i++) {
    value = value & 1 != 0 ? 0xedb88320 ^ (value >> 1) : value >> 1;
  }
  return value;
});
