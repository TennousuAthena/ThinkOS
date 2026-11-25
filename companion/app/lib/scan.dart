import 'dart:async';
import 'dart:typed_data';

import 'package:camera/camera.dart';
import 'package:flutter/material.dart';
import 'package:zxing2/qrcode.dart';

class ScanPage extends StatefulWidget {
  const ScanPage({super.key});
  @override
  State<ScanPage> createState() => _ScanPageState();
}

class _ScanPageState extends State<ScanPage> with WidgetsBindingObserver {
  CameraController? camera;
  String? error;
  var last = DateTime.fromMillisecondsSinceEpoch(0);
  bool done = false;
  int generation = 0;
  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    start();
  }

  Future<void> start() async {
    final epoch = ++generation;
    try {
      final all = await availableCameras();
      if (!mounted || epoch != generation) return;
      if (all.isEmpty) throw StateError('camera');
      final selected = all.firstWhere(
        (v) => v.lensDirection == CameraLensDirection.back,
        orElse: () => all.first,
      );
      final controller = CameraController(
        selected,
        ResolutionPreset.medium,
        enableAudio: false,
        imageFormatGroup: Theme.of(context).platform == TargetPlatform.iOS
            ? ImageFormatGroup.bgra8888
            : ImageFormatGroup.yuv420,
      );
      camera = controller;
      await controller.initialize();
      if (!mounted || epoch != generation) return;
      await controller.startImageStream(readFrame);
      if (mounted) setState(() {});
    } catch (_) {
      if (mounted && epoch == generation) {
        setState(() => error = '无法使用相机，请检查相机权限。');
      }
    }
  }

  void readFrame(CameraImage frame) {
    if (done ||
        !mounted ||
        DateTime.now().difference(last).inMilliseconds < 350) {
      return;
    }
    last = DateTime.now();
    try {
      final plane = frame.planes.first;
      final bgra = frame.format.group == ImageFormatGroup.bgra8888;
      final step = frame.width > 800 ? 2 : 1;
      final width = frame.width ~/ step, height = frame.height ~/ step;
      final pixels = Int32List(width * height);
      for (var row = 0; row < height; row++) {
        for (var col = 0; col < width; col++) {
          final index =
              row * step * plane.bytesPerRow +
              col * step * (plane.bytesPerPixel ?? (bgra ? 4 : 1));
          final value = bgra
              ? (plane.bytes[index] +
                        2 * plane.bytes[index + 1] +
                        plane.bytes[index + 2]) ~/
                    4
              : plane.bytes[index];
          pixels[row * width + col] = value * 0x010101;
        }
      }
      final result = QRCodeReader().decode(
        BinaryBitmap(
          HybridBinarizer(RGBLuminanceSource(width, height, pixels)),
        ),
      );
      if (result.text.startsWith('thinkos-link://pair?')) {
        done = true;
        Navigator.pop(context, result.text);
      }
    } catch (_) {
      return;
    }
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.inactive) {
      generation++;
      final old = camera;
      camera = null;
      unawaited(old?.dispose());
    }
    if (state == AppLifecycleState.resumed && camera == null && !done) start();
  }

  @override
  void dispose() {
    generation++;
    WidgetsBinding.instance.removeObserver(this);
    unawaited(camera?.dispose());
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => Scaffold(
    appBar: AppBar(title: const Text('扫描设备二维码')),
    body: Center(
      child: error != null
          ? Text(error!)
          : camera?.value.isInitialized == true
          ? CameraPreview(camera!)
          : const CircularProgressIndicator(),
    ),
  );
}
