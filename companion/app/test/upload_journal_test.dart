import 'dart:async';
import 'dart:convert';
import 'dart:io';
import 'dart:typed_data';

import 'package:crypto/crypto.dart';
import 'package:flutter/services.dart' show MethodChannel, PlatformException;
import 'package:flutter_test/flutter_test.dart';
import 'package:thinkos_companion/media_tasks.dart';
import 'package:thinkos_link/thinkos_link.dart';

class _LoopbackBinding extends AutomatedTestWidgetsFlutterBinding {
  @override
  bool get overrideHttpClient => false;
}

void main() {
  _LoopbackBinding();
  late Directory dir;
  late ThinkosLink peer;
  late LinkQr qr;
  late Process simulator;
  late StreamIterator<String> lines;
  Future<ThinkosLink> connect() async => ThinkosLink(
    qr.addresses.first,
    expectedFingerprint: qr.fingerprint,
    token: peer.token,
  );

  setUp(() async {
    dir = await Directory.systemTemp.createTemp('link-upload-journal-');
    simulator = await Process.start('python3', [
      '-m',
      'simulator',
      'link',
    ], workingDirectory: '../..');
    lines = StreamIterator(
      simulator.stdout.transform(utf8.decoder).transform(const LineSplitter()),
    );
    await lines.moveNext();
    simulator.stdin.writeln('0 open');
    await lines.moveNext();
    qr = LinkQr.parse(jsonDecode(lines.current)['qr']);
    peer = ThinkosLink(qr.addresses.first, expectedFingerprint: qr.fingerprint);
    await peer.pairQr(qr, newClientId(), '队列测试', 'macos');
  });
  tearDown(() async {
    peer.close();
    simulator.stdin.writeln('quit');
    await simulator.stdin.close();
    await simulator.exitCode.timeout(
      const Duration(seconds: 5),
      onTimeout: () {
        simulator.kill();
        return -1;
      },
    );
    await lines.cancel();
    await dir.delete(recursive: true);
  });

  test('reopening a journal resumes the existing transfer and preserves cancellation', () async {
    final data = Uint8List.fromList([
      ...ascii.encode('ID3'),
      1,
      2,
      3,
      4,
      5,
      6,
      7,
      8,
    ]);
    final req = LinkTransferRequest(
      root: 'music',
      dir: '',
      name: '暂停后.mp3',
      size: data.length,
      sha256: sha256.convert(data).toString(),
    );
    final id = (await peer.createTransfer(req)).transfer!.id;
    await peer.putChunk(id, 0, data.length, Uint8List.sublistView(data, 0, 4));
    final folder = await Directory('${dir.path}/media/${qr.deviceId}')
        .create(recursive: true);
    final source = await File('${folder.path}/source.mp3').writeAsBytes(data);
    final journal = File('${folder.path}/queue.json');
    await journal.writeAsString(
      jsonEncode([
        {'source': source.path, 'request': req.toJson(), 'id': id},
        {
          'source': source.path,
          'request': req.toJson(),
          'id': null,
          'cancelling': true,
        },
      ]),
    );
    final queues = DeviceUploads(
      qr.deviceId,
      connect,
      supportDirectory: () async => dir,
    );
    await queues.open();
    final jobs = queues.jobs.keys.toList();
    expect(jobs.length, 2);
    expect(await jobs.last.result, isNull);
    expect((await jobs.first.result)?.sha256, req.sha256);
    expect(jobs.first.transferId, id);
    expect(await peer.readRange('music', req.name, 0, data.length), data);
    expect(jsonDecode(await journal.readAsString()), isEmpty);
    queues.dispose();
  });

  for (final available in [false, true]) {
    test('upload and restart with bookmark available=$available', () async {
      const channel = MethodChannel('thinkos/transfer-source');
      final messenger =
          TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
      final bytes = utf8.encode('fLaC generated test data');
      final source = await File('${dir.path}/选中的歌曲.flac').writeAsBytes(bytes);
      final moved = File('${dir.path}/moved.flac');
      final calls = <String>[];
      final closed = Completer<void>();
      messenger.setMockMethodCallHandler(channel, (call) async {
        calls.add(call.method);
        switch (call.method) {
          case 'bookmark':
            expect(call.arguments, source.absolute.path);
            if (!available) throw PlatformException(code: 'source_unavailable');
            return 'test-bookmark';
          case 'open':
            expect(call.arguments, 'test-bookmark');
            return {
              'handle': 'test-handle',
              'path': moved.path,
              'bookmark': 'renewed',
            };
          case 'close':
            expect(call.arguments, 'test-handle');
            closed.complete();
            return null;
          default:
            fail('Unexpected bookmark operation');
        }
      });
      addTearDown(() => messenger.setMockMethodCallHandler(channel, null));
      final gate = Completer<void>();
      final uploads = DeviceUploads(qr.deviceId, () async {
        await gate.future;
        return connect();
      }, supportDirectory: () async => dir);
      addTearDown(uploads.dispose);
      final states = <String>[];
      uploads.addListener(() => states.add(uploads.jobs.keys.single.state));
      final job = await uploads.enqueue(source, 'music');
      final journal = File('${dir.path}/media/${qr.deviceId}/queue.json');
      final snapshot = await journal.readAsString();
      final record = (jsonDecode(snapshot) as List).single as Map;
      expect(record.containsKey('bookmark'), available);
      if (available) expect(record['bookmark'], 'test-bookmark');
      expect(job.state, 'queued');
      gate.complete();
      expect((await job.result)?.sha256, sha256.convert(bytes).toString());
      expect(job.state, 'done');
      expect(job.failure, isNull);
      expect(states, isNot(contains('error')));
      expect(
        await peer.readRange('music', job.request.name, 0, bytes.length),
        bytes,
      );
      expect(calls, ['bookmark']);

      await peer.deleteFile('music', job.request.name);
      await source.rename(moved.path);
      await journal.writeAsString(snapshot);
      final restored = DeviceUploads(
        qr.deviceId,
        connect,
        supportDirectory: () async => dir,
      );
      addTearDown(restored.dispose);
      await restored.open();
      final resumed = restored.jobs.keys.single;
      if (available) {
        expect((await resumed.result)?.sha256, job.request.sha256);
        await closed.future.timeout(const Duration(seconds: 3));
        expect(calls, ['bookmark', 'open', 'close']);
      } else {
        await expectLater(
          resumed.result,
          throwsA(
            isA<LinkProblem>().having(
              (e) => e.code,
              'code',
              'source_unavailable',
            ),
          ),
        );
        expect(calls, ['bookmark']);
      }
    }, skip: !Platform.isMacOS);
  }
}
