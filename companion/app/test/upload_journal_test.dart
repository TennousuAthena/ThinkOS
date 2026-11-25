import 'dart:async';
import 'dart:convert';
import 'dart:io';
import 'dart:typed_data';

import 'package:crypto/crypto.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:thinkos_companion/media_tasks.dart';
import 'package:thinkos_link/thinkos_link.dart';

void main() {
  test('reopening a journal resumes the existing transfer and preserves cancellation', () async {
    final dir = await Directory.systemTemp.createTemp('link-upload-journal-');
    final simulator = await Process.start('python3', [
      '-m',
      'simulator',
      'link',
    ], workingDirectory: '../..');
    final lines = StreamIterator(
      simulator.stdout.transform(utf8.decoder).transform(const LineSplitter()),
    );
    ThinkosLink? owner;
    try {
      await lines.moveNext();
      simulator.stdin.writeln('0 open');
      await lines.moveNext();
      final qr = LinkQr.parse(jsonDecode(lines.current)['qr']);
      final peer = ThinkosLink(
        qr.addresses.first,
        expectedFingerprint: qr.fingerprint,
      );
      owner = peer;
      final grant = await peer.pairQr(qr, newClientId(), '队列测试', 'macos');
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
      await peer.putChunk(
        id,
        0,
        data.length,
        Uint8List.sublistView(data, 0, 4),
      );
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
        () async => ThinkosLink(
          qr.addresses.first,
          expectedFingerprint: qr.fingerprint,
          token: grant.token,
        ),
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
    } finally {
      owner?.close();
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
    }
  });
}
