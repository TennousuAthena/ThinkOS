import 'dart:io';
import 'dart:isolate';
import 'dart:ui' as ui;

import 'package:flutter/services.dart';
import 'package:image/image.dart' as img;

Future<void> prepareAlbumPhoto(File source, File target) async {
  if (Platform.isMacOS || Platform.isIOS) {
    await const MethodChannel('thinkos/album-photo').invokeMethod<bool>(
      'jpeg',
      {'source': source.path, 'destination': target.path},
    );
    return;
  }
  final buffer = await ui.ImmutableBuffer.fromFilePath(source.path);
  try {
    final descriptor = await ui.ImageDescriptor.encoded(buffer);
    try {
      final ratio =
          (1600 /
                  (descriptor.width > descriptor.height
                      ? descriptor.width
                      : descriptor.height))
              .clamp(0, 1);
      final codec = await descriptor.instantiateCodec(
        targetWidth: (descriptor.width * ratio).round().clamp(1, 1600),
        targetHeight: (descriptor.height * ratio).round().clamp(1, 1600),
      );
      try {
        final frame = await codec.getNextFrame();
        final pixels = frame.image;
        try {
          final raw = await pixels.toByteData(
            format: ui.ImageByteFormat.rawStraightRgba,
          );
          if (raw == null) throw const FormatException('无法读取照片');
          final width = pixels.width,
              height = pixels.height,
              rgba = raw.buffer.asUint8List(
                raw.offsetInBytes,
                raw.lengthInBytes,
              );
          final encoded = await Isolate.run(
            () => img.encodeJpg(
              img.Image.fromBytes(
                width: width,
                height: height,
                bytes: rgba.buffer,
                bytesOffset: rgba.offsetInBytes,
                numChannels: 4,
              ),
              quality: 85,
            ),
          );
          await target.writeAsBytes(encoded, flush: true);
        } finally {
          pixels.dispose();
        }
      } finally {
        codec.dispose();
      }
    } finally {
      descriptor.dispose();
    }
  } finally {
    buffer.dispose();
  }
}
