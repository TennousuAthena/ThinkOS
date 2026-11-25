import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'package:crypto/crypto.dart';
import 'package:file_selector/file_selector.dart';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_secure_storage/flutter_secure_storage.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:integration_test/integration_test.dart';
import 'package:thinkos_companion/devices.dart';
import 'package:thinkos_companion/media_page.dart';
import 'package:thinkos_companion/media_tasks.dart';
import 'package:thinkos_link/thinkos_link.dart';

class _UploadDevices extends Devices {
  _UploadDevices(this.directory);
  final Directory directory;
  late final queue = DeviceUploads(
    saved.keys.single,
    () => connect(saved.values.single),
    supportDirectory: () async => directory,
  );
  @override
  DeviceUploads uploads(String id) => queue;
}

Future<void> record(Map<String, Object?> fields) async {
  stdout.writeln('LINK-UP ${jsonEncode(fields)}');
  await stdout.flush();
}

void main() {
  final external = Platform.environment['LINK_UP_EXTERNAL_SOURCE'];
  if (!Platform.isMacOS || external == null) {
    test('Mac sandbox music upload', () {}, skip: true);
    return;
  }
  final binding = IntegrationTestWidgetsFlutterBinding.ensureInitialized();
  var finished = false;
  unawaited(
    binding.allTestsPassed.future.then((passed) async {
      await record({'passed': passed && finished});
      exit(passed && finished ? 0 : 1);
    }),
  );
  testWidgets('macOS source bookmark and four simulator music uploads', (
    tester,
  ) async {
    FlutterSecureStorage.setMockInitialValues({});
    const sourceChannel = MethodChannel('thinkos/transfer-source');
    final source = File(external);
    bool readable;
    try {
      readable = (await source.readAsBytes()).isNotEmpty;
    } on FileSystemException {
      readable = false;
    }
    String bookmark;
    try {
      final data = await sourceChannel.invokeMethod<String>(
        'bookmark',
        source.path,
      );
      expect(data, isNotEmpty);
      bookmark = 'created';
    } on PlatformException catch (error) {
      expect(error.code, 'source_unavailable');
      bookmark = error.code;
    }
    await record({
      'pid': pid,
      'externalSourceReadable': readable,
      'nativeBookmark': bookmark,
    });

    final input = await stdin
        .transform(utf8.decoder)
        .transform(const LineSplitter())
        .first;
    final qr = LinkQr.parse(input);
    expect(qr.addresses.single.host, '127.0.0.1');
    final peer = ThinkosLink(
      qr.addresses.single,
      expectedFingerprint: qr.fingerprint,
    );
    final folder = await Directory.systemTemp.createTemp(
      'thinkos-test-link-up-',
    );
    final devices = _UploadDevices(folder);
    final messenger =
        TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
    try {
      devices.clientId = newClientId();
      final grant = await peer.pairQr(qr, devices.clientId, '上传测试', 'macos');
      devices.saved[qr.deviceId] = SavedDevice(
        qr.deviceId,
        grant.name,
        qr.fingerprint,
        grant.token,
        qr.addresses.single,
      );
      final uploads = devices.queue;
      late File selection;
      await binding.setSurfaceSize(const Size(640, 850));
      await tester.pumpWidget(
        MaterialApp(
          home: MediaPage(
            devices,
            qr.deviceId,
            chooseUploadFiles: () async => [XFile(selection.path)],
          ),
        ),
      );
      binding.framePolicy = LiveTestWidgetsFlutterBindingFramePolicy.benchmark;
      final origin = binding.currentSystemFrameTimeStamp;
      final elapsed = Stopwatch()..start();
      Future<void> frame() async {
        await Future<void>.delayed(const Duration(milliseconds: 32));
        await tester.pumpBenchmark(origin + elapsed.elapsed);
      }

      Future<void> until(bool Function() ready, String step) async {
        final deadline = elapsed.elapsed + const Duration(seconds: 30);
        while (!ready()) {
          if (elapsed.elapsed > deadline) fail('Timeout: $step');
          await frame();
        }
      }

      await until(
        () =>
            find.byType(LinearProgressIndicator).evaluate().isEmpty &&
            find.text('这个目录还没有媒体').evaluate().isNotEmpty,
        'media library',
      );
      await tester.tap(find.text('传输与相册'));
      await until(
        () => find.text('发送文件').hitTestable().evaluate().isNotEmpty,
        'upload tab',
      );

      const small = '测试 - 歌曲 [123456789].flac';
      final expected = <String, String>{};
      for (final (scenario, name, size, storedName) in [
        ('1 MiB', small, 1 << 20, small),
        (
          '54 MiB',
          '测试 - 长曲 [234567890].flac',
          54 << 20,
          '测试 - 长曲 [234567890].flac',
        ),
        ('same name', small, 1 << 20, '测试 - 歌曲 [123456789] (2).flac'),
        ('over limit', '测试 - 超限 [345678901].flac', (54 << 20) + 1, null),
      ]) {
        final count = uploads.jobs.length;
        selection = File('${folder.path}/$name');
        final file = await selection.open(mode: FileMode.write);
        try {
          await file.writeString('fLaC$scenario');
          await file.truncate(size);
        } finally {
          await file.close();
        }
        var bookmarkCalls = 0;
        if (count == 0) {
          messenger.setMockMethodCallHandler(sourceChannel, (call) async {
            expect(call.method, 'bookmark');
            bookmarkCalls++;
            throw PlatformException(code: 'source_unavailable');
          });
        }
        await tester.tap(find.text('发送文件').hitTestable());
        await until(() => uploads.jobs.length > count, 'enqueue $scenario');
        final job = uploads.jobs.keys.last;
        await until(
          () => ['done', 'error'].contains(job.state),
          'upload $scenario',
        );
        if (count == 0) {
          expect(bookmarkCalls, 1);
          messenger.setMockMethodCallHandler(sourceChannel, null);
        }
        if (storedName == null) {
          await expectLater(job.result, throwsA(isA<LinkProblem>()));
          expect(job.error, 'too_large');
          expect(job.errorStatus, 413);
          expect(job.received, 0);
          expect(job.transferId, isNull);
        } else {
          final item = await job.result;
          expect(item?.name, storedName);
          expect(item?.size, size);
          expected[storedName] =
              (await sha256.bind(selection.openRead()).single).toString();
        }
        final items = (await peer.library('music')).items;
        expect({for (final item in items) item.name: item.sha256}, expected);
        final row = find.widgetWithText(ListTile, name).first;
        final label = storedName == null ? '文件太大，超过了设备允许的大小。' : '已完成';
        final message = find.descendant(of: row, matching: find.text(label));
        await until(
          () => message.evaluate().isNotEmpty,
          'queue label $scenario',
        );
        await tester.ensureVisible(message);
        await until(
          () => message.hitTestable().evaluate().isNotEmpty,
          'visible label',
        );
        final actual = tester.widget<Text>(message).data;
        await record({
          'case': scenario,
          'selected': name,
          'bytes': size,
          'display': actual,
          'stored': storedName,
          'received': job.received,
          'status': job.errorStatus,
        });
        final send = find.text('发送文件');
        await tester.ensureVisible(send);
        await until(
          () => send.hitTestable().evaluate().isNotEmpty,
          'send button',
        );
      }
      finished = true;
    } finally {
      messenger.setMockMethodCallHandler(sourceChannel, null);
      binding.framePolicy = LiveTestWidgetsFlutterBindingFramePolicy.fullyLive;
      await tester.pumpWidget(const SizedBox.shrink());
      devices.dispose();
      peer.close();
      await folder.delete(recursive: true);
    }
  }, timeout: const Timeout(Duration(minutes: 5)));
}
