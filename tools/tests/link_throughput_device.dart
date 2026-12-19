import 'dart:async';
import 'dart:convert';
import 'dart:io';
import 'dart:typed_data';

import 'package:crypto/crypto.dart';
import 'package:thinkos_link/thinkos_link.dart';

Future<void> main(List<String> args) async {
  final fixtures = Directory(args.first), evidence = fixtures.parent;
  final repeatSong = args.contains('--repeat-song');
  final input = StreamIterator(
    stdin.transform(utf8.decoder).transform(const LineSplitter()),
  );
  Future<String> local(String op) async {
    stdout.writeln('LOCAL $op');
    if (!await input.moveNext().timeout(const Duration(minutes: 5)))
      throw StateError('USB driver stopped');
    return input.current;
  }

  final qr = LinkQr.parse(await local('qr'));
  final peer = ThinkosLink(
    qr.addresses.first,
    expectedFingerprint: qr.fingerprint,
  );
  await peer.hello(expectedId: qr.deviceId);
  final grant = await peer.pairQr(qr, newClientId(), 'LINK2 传输验收', 'macos');
  Future<ThinkosLink> connect() async {
    final client = ThinkosLink(
      qr.addresses.first,
      expectedFingerprint: qr.fingerprint,
      token: grant.token,
    );
    try {
      await client.hello(expectedId: qr.deviceId);
      return client;
    } catch (_) {
      client.close();
      rethrow;
    }
  }

  final temp = await fixtures.createTemp('throughput-');
  final records = <Map<String, Object?>>[];
  final uploaded = <(String, String)>[];
  final active = <String>{};
  final run = DateTime.now().millisecondsSinceEpoch.toString();
  Future<void> clear() async {
    for (final entry in uploaded.toList()) {
      await peer.deleteFile(entry.$1, entry.$2);
      uploaded.remove(entry);
    }
  }

  try {
    final sizes = repeatSong
        ? List.filled(3, 400000000)
        : [380000000, 400000000, 220000000, 1000000000];
    for (final (index, size) in sizes.indexed) {
      final video = !repeatSong && index == 3, root = video ? 'movies' : 'music';
      final name = 'LINK2-perf-$run-$index.' + (video ? 'mp4' : 'wav');
      final file = File(temp.path + '/' + name);
      final handle = await file.open(mode: FileMode.write);
      try {
        if (video) {
          final source = await File(fixtures.path + '/sample.mp4')
              .readAsBytes();
          await handle.writeFrom(source);
          final box = ByteData(8)..setUint32(0, size - source.length);
          box.buffer.asUint8List().setRange(4, 8, ascii.encode('free'));
          await handle.writeFrom(box.buffer.asUint8List());
        } else {
          final wav = ByteData(44)
            ..setUint32(4, size - 8, Endian.little)
            ..setUint32(16, 16, Endian.little)
            ..setUint16(20, 1, Endian.little)
            ..setUint16(22, 2, Endian.little)
            ..setUint32(24, 44100, Endian.little)
            ..setUint32(28, 176400, Endian.little)
            ..setUint16(32, 4, Endian.little)
            ..setUint16(34, 16, Endian.little)
            ..setUint32(40, size - 44, Endian.little);
          final bytes = wav.buffer.asUint8List();
          bytes.setRange(0, 4, ascii.encode('RIFF'));
          bytes.setRange(8, 16, ascii.encode('WAVEfmt '));
          bytes.setRange(36, 40, ascii.encode('data'));
          await handle.writeFrom(bytes);
        }
        await handle.truncate(size);
      } finally {
        await handle.close();
      }
      final hash = (await sha256.bind(file.openRead()).single).toString();
      final source = await file.open();
      final cutAt = video
          ? 500000000
          : repeatSong || index == 1
          ? 120000000
          : 0;
      int? cut, resumed;
      bool waiting = false;
      final record = <String, Object?>{
        'root': root,
        'size': size,
        'sha256': hash,
      };
      await local('measureStart');
      final watch = Stopwatch()..start();
      final job = LinkUpload(
        LinkTransferRequest(
          root: root,
          dir: '',
          name: name,
          size: size,
          sha256: hash,
        ),
        (offset, count) async {
          await source.setPosition(offset);
          return source.read(count);
        },
      );
      final queue = LinkUploadQueue(connect, (job) async {
        if (job.transferId != null) active.add(job.transferId!);
        if (job.state == 'waiting' && cut != null) waiting = true;
        if (job.state == 'sending' && waiting && resumed == null) {
          resumed = job.received;
          if (repeatSong) await local('resume');
        }
        if (repeatSong && job.state == 'committing') await local('commit');
        if (cutAt > 0 &&
            cut == null &&
            job.received >= cutAt &&
            job.state == 'sending') {
          cut = job.received;
          await local('wifiOff');
        }
      });
      try {
        queue.add(job);
        final item = await job.result.timeout(const Duration(minutes: 12));
        watch.stop();
        if (item == null) throw StateError('Transfer cancelled');
        uploaded.add((root, item.path));
        active.remove(job.transferId);
        record.addAll({
          'seconds': watch.elapsedMilliseconds / 1000,
          'MBps': size * 0.001 / watch.elapsedMilliseconds,
          'cut': cut,
          'resumed': resumed,
          'waitingObserved': waiting,
        });
        await local('measureStop');
        if (cutAt > 0 && (!waiting || resumed != cut))
          throw StateError('Offset across Wi-Fi outage failed');
        Stream<List<int>> download() async* {
          for (var offset = 0; offset < size; offset += LinkLimits.chunkBytes) {
            yield await peer.readRange(
              root,
              item.path,
              offset,
              (size - offset).clamp(1, LinkLimits.chunkBytes),
            );
          }
        }

        final downloaded = (await sha256.bind(download()).single).toString();
        record['readbackSha256'] = downloaded;
        if (downloaded != hash || item.sha256 != hash)
          throw StateError('Full-device readback differs');
        records.add(record);
        await File(evidence.path + '/throughput.json')
            .writeAsString(const JsonEncoder.withIndent('  ').convert(records));
        stdout.writeln(
          'PASS $root $size bytes, hash and offset; ' +
              watch.elapsed.toString(),
        );
      } finally {
        await source.close();
        await file.delete();
      }
      if (repeatSong || index == 2) await clear();
    }
  } finally {
    for (final id in active) {
      try {
        await peer.cancelTransfer(id);
      } catch (_) {}
    }
    await clear();
    await peer.remove('self');
    peer.close();
    await temp.delete(recursive: true);
    await input.cancel();
  }
}
