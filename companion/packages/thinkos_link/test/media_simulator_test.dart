import 'dart:async';
import 'dart:convert';
import 'dart:io';
import 'dart:typed_data';

import 'package:crypto/crypto.dart';
import 'package:test/test.dart';
import 'package:thinkos_link/thinkos_link.dart';

void main() {
  late Process simulator;
  late StreamIterator<String> output;
  late Future<String> errors;
  late ThinkosLink owner;
  late ThinkosLink other;
  final peers = <ThinkosLink>[];

  Future<Map<String, dynamic>> read() async {
    if (!await output.moveNext().timeout(const Duration(seconds: 8))) {
      throw StateError('模拟器已退出');
    }
    return jsonDecode(output.current) as Map<String, dynamic>;
  }

  Future<ThinkosLink> pair() async {
    simulator.stdin.writeln('0 open');
    final qr = LinkQr.parse((await read())['qr']);
    final peer = ThinkosLink(
      qr.addresses.first,
      expectedFingerprint: qr.fingerprint,
    );
    peers.add(peer);
    await peer.pairQr(qr, newClientId(), '测试电脑', 'macos');
    return peer;
  }

  Future<ThinkosLink> connect() async => ThinkosLink(
    owner.address,
    expectedFingerprint: owner.fingerprint,
    token: owner.token,
  );

  setUp(() async {
    simulator = await Process.start('python3', [
      '-m',
      'simulator',
      'link',
    ], workingDirectory: '../../..');
    output = StreamIterator(
      simulator.stdout.transform(utf8.decoder).transform(const LineSplitter()),
    );
    errors = simulator.stderr.transform(utf8.decoder).join();
    await read();
    owner = await pair();
    other = await pair();
  });

  tearDown(() async {
    for (final peer in peers) {
      peer.close();
    }
    peers.clear();
    simulator.stdin.writeln('quit');
    await simulator.stdin.close();
    await simulator.exitCode.timeout(
      const Duration(seconds: 5),
      onTimeout: () {
        simulator.kill();
        return -1;
      },
    );
    await output.cancel();
    expect(await errors, isEmpty);
  });

  Matcher problem(String code) =>
      throwsA(isA<LinkProblem>().having((e) => e.code, 'code', code));

  test('portable names and cursor round trip through the simulator', () async {
    const directory = "目录 +%2B &#='＂🎵 Ａ";
    const first = "(1) +%&#='“引号”［Ａ］🎵 Cafe\u0301.flac";
    const second = '第二首.flac';
    final payloads = <String, Uint8List>{};
    for (final name in [first, second]) {
      final bytes = Uint8List.fromList([
        0x66,
        0x4c,
        0x61,
        0x43,
        payloads.length,
      ]);
      final transfer = (await owner.createTransfer(
        LinkTransferRequest(
          root: 'music',
          dir: directory,
          name: name,
          size: bytes.length,
          sha256: sha256.convert(bytes).toString(),
        ),
      )).transfer!;
      await owner.putChunk(transfer.id, 0, bytes.length, bytes);
      final installed = await owner.finishTransfer(transfer.id);
      expect(installed.name, name.replaceAll('e\u0301', 'é'));
      payloads[installed.path] = bytes;
    }
    final firstPage = await owner.library('music', dir: directory, limit: 1);
    final next = await owner.library(
      'music',
      dir: directory,
      cursor: firstPage.nextCursor,
      limit: 1,
    );
    expect(firstPage.nextCursor, firstPage.items.single.name);
    for (final item in [firstPage.items.single, next.items.single]) {
      final download = await owner.readRange('music', item.path, 0, item.size);
      expect(sha256.convert(download), sha256.convert(payloads[item.path]!));
      await owner.deleteFile('music', item.path);
      await expectLater(
        owner.readRange('music', item.path, 0, 1),
        problem('not_found'),
      );
    }
    expect((await owner.library('music', dir: directory)).items, isEmpty);
  });

  test(
    'device settings replay unrelated edits and ask about competing writes',
    () async {
      expect(
        (await owner.device()).features,
        containsAll(['location', 'settings']),
      );
      expect(
        (await owner.settingsScopes()).map((s) => s.scope),
        containsAll(['system', 'gallery']),
      );
      final original = await owner.settingsPage('gallery', language: 'zh-Hans');
      final english = await owner.settingsPage('gallery', language: 'en');
      expect(english.name, isNot(original.name));
      await other.changeSettings('gallery', original.rev, {'source': 'bing'});
      Future<LinkSettingsPage> write(String rev) =>
          owner.changeSettings('gallery', rev, {'interval': 45});
      final replayed = await owner.editSettings(
        original,
        ['interval'],
        write,
        (_, _) => fail('unrelated edit prompted'),
      );
      expect(
        replayed.fields.singleWhere((f) => f['key'] == 'interval')['value'],
        45,
      );
      await other.changeSettings('gallery', replayed.rev, {'interval': 55});
      var confirmed = false;
      final kept = await owner.editSettings(replayed, ['interval'], write, (
        current,
        keys,
      ) async {
        confirmed = true;
        expect(keys, ['interval']);
        return false;
      });
      expect(confirmed, isTrue);
      expect(
        kept.fields.singleWhere((f) => f['key'] == 'interval')['value'],
        55,
      );
      final restored = await owner.resetSettings('gallery', kept.rev);
      expect(
        restored.fields.singleWhere((f) => f['key'] == 'interval')['value'],
        30,
      );
      expect(
        owner.changeSettings('gallery', restored.rev, {'interval': 5000}),
        problem('invalid_settings'),
      );
    },
  );

  test(
    'settings events end at the latest revision and offline selections stay with their owner',
    () async {
      final first = Completer<void>();
      final states = owner.watch().listen((_) {
        if (!first.isCompleted) first.complete();
      });
      await first.future.timeout(const Duration(seconds: 5));
      final changes = <LinkSettingsEvent>[];
      final sub = owner.settingsChanges.listen(changes.add);
      try {
        var gallery = await owner.settingsPage('gallery');
        for (var index = 1; index <= 6; index++) {
          gallery = await owner.changeSettings('gallery', gallery.rev, {
            'interval': 30 + index,
          });
        }
        await Future<void>.delayed(const Duration(milliseconds: 1450));
        expect(changes.where((e) => e.scope == 'gallery').map((e) => e.rev), [
          gallery.rev,
        ]);
        final before = await owner.settingsPage('system');
        final results = await owner.searchPlaces('Tokyo');
        expect(results.offline, isTrue);
        final selected = LinkPlaceSelection(placeId: results.items.first.id);
        await expectLater(
          other.selectPlace(before.rev, selected),
          problem('not_found'),
        );
        final chosen = await owner.selectPlace(before.rev, selected);
        final manual = await owner.selectPlace(
          chosen.rev,
          const LinkPlaceSelection(
            manual: {
              'name': 'Sample',
              'latitude': 22.31,
              'longitude': 114.16,
              'timezone': 'Asia/Hong_Kong',
            },
          ),
        );
        await expectLater(
          owner.changeSettings('system', manual.rev, {'link.port': 8770}),
          problem('device_only'),
        );
        await expectLater(
          owner.changeSettings('system', manual.rev, {'location.mode': 'auto'}),
          problem('not_found'),
        );
        expect(
          (await owner.settingChoices('region')).map((o) => o.value),
          contains('HK'),
        );
        expect(
          (await owner.settingChoices('timezone')).map((o) => o.value),
          contains('Asia/Tokyo'),
        );
        final reset = await owner.resetSettings(
          'system',
          manual.rev,
          keys: ['location.name'],
        );
        expect(
          reset.fields.singleWhere(
            (f) => f['key'] == 'location.name',
          )['overridden'],
          false,
        );
      } finally {
        await sub.cancel();
        owner.close();
        await states.cancel();
      }
    },
  );

  test(
    'album reconciliation preserves the other owner and fingerprinted photos',
    () async {
      final bytes = Uint8List.fromList([255, 216, 255, 224, 1, 2, 3]);
      final hash = sha256.convert(bytes).toString();
      final photo = LinkAlbumPhoto(
        name: '${hash.substring(0, 16)}.jpg',
        size: bytes.length,
        sha256: hash,
      );
      final manifest = LinkAlbumUpdate(name: '家庭', items: [photo], rev: 0);
      final diff = await owner.syncAlbum('album-a', manifest);
      expect(diff.missing, [hash]);
      final req = LinkTransferRequest(
        root: 'pictures',
        dir: '',
        name: photo.name,
        size: bytes.length,
        sha256: hash,
        albumId: 'album-a',
      );
      final transfer = (await owner.createTransfer(req)).transfer!;
      await expectLater(
        other.transferStatus(transfer.id),
        problem('not_found'),
      );
      await owner.putChunk(transfer.id, 0, bytes.length, bytes);
      final item = await owner.finishTransfer(transfer.id);
      expect(
        await owner.readRange('pictures', item.path, 1, 3),
        bytes.sublist(1, 4),
      );
      expect((await owner.syncAlbum('album-a', manifest)).missing, isEmpty);
      await other.syncAlbum(
        'album-b',
        const LinkAlbumUpdate(name: '其他', items: [], rev: 0),
      );
      await expectLater(
        other.syncAlbum('album-a', manifest),
        problem('album_owned_by_other'),
      );
      await owner.syncAlbum(
        'album-a',
        LinkAlbumUpdate(name: '家庭', items: [], rev: diff.rev),
      );
      expect((await owner.library('pictures', dir: 'album-a')).items, isEmpty);
      expect(
        (await other.albums()).map((album) => album.albumId),
        contains('album-b'),
      );
    },
  );

  test(
    'transfers finish and each batch of changes publishes the final usage',
    () async {
      final ready = Completer<void>();
      var notified = Completer<void>();
      final libraryEvents = <Duration>[], finished = <String>{};
      final clock = Stopwatch();
      final media = owner.mediaChanges.listen((event) {
        if (event['type'] == 'transfer' && event['state'] == 'done')
          finished.add(event['id'] as String);
        if (event['type'] == 'library' && event['root'] == 'music') {
          libraryEvents.add(clock.elapsed);
          if (!notified.isCompleted) notified.complete();
        }
      });
      final states = owner.watch(reconnect: false).listen((_) {
        if (!ready.isCompleted) ready.complete();
      });
      try {
        await ready.future.timeout(const Duration(seconds: 4));
        clock.start();
        final ids = <String>{};
        for (final index in [1, 2]) {
          final bytes = Uint8List.fromList([...ascii.encode('ID3'), index]);
          final request = LinkTransferRequest(
            root: 'music',
            dir: '',
            name: '事件$index.mp3',
            size: bytes.length,
            sha256: sha256.convert(bytes).toString(),
          );
          final id = (await owner.createTransfer(request)).transfer!.id;
          ids.add(id);
          await owner.putChunk(id, 0, bytes.length, bytes);
          await owner.finishTransfer(id);
        }
        final pending = (await owner.storageInfo()).roots;
        expect(pending.music, isNull);
        expect(pending.pictures?.files, 0);
        await notified.future.timeout(const Duration(seconds: 5));
        await Future<void>.delayed(const Duration(milliseconds: 300));
        expect(finished, ids);
        expect(libraryEvents, hasLength(1));
        final published = (await owner.storageInfo()).roots.music;
        expect(published?.files, 2);
        expect(published?.bytes, 8);
        expect(
          libraryEvents.single,
          greaterThanOrEqualTo(const Duration(milliseconds: 1900)),
        );
        notified = Completer<void>();
        for (final item in (await owner.library('music')).items) {
          await owner.deleteFile('music', item.path);
        }
        expect((await owner.storageInfo()).roots.music, isNull);
        await notified.future.timeout(const Duration(seconds: 5));
        expect(libraryEvents, hasLength(2));
        final empty = (await owner.storageInfo()).roots.music;
        expect(empty?.files, 0);
        expect(empty?.bytes, 0);
      } finally {
        owner.close();
        await states.cancel();
        await media.cancel();
      }
    },
  );

  test(
    'a new TLS connection resumes the queue from the confirmed chunk',
    () async {
      final bytes = Uint8List(LinkLimits.chunkBytes + 128)
        ..setAll(0, ascii.encode('ID3'));
      final hash = sha256.convert(bytes).toString();
      final request = LinkTransferRequest(
        root: 'music',
        dir: '',
        name: '恢复.mp3',
        size: bytes.length,
        sha256: hash,
      );
      final offsets = <int>[], states = <String>[];
      var dropped = false, connections = 0;
      final job = LinkUpload(request, (offset, count) async {
        offsets.add(offset);
        return Uint8List.sublistView(bytes, offset, offset + count);
      });
      final queue = LinkUploadQueue(
        () {
          connections++;
          return connect();
        },
        (update) {
          states.add(update.state);
          if (!dropped && update.received == LinkLimits.chunkBytes) {
            dropped = true;
            throw const SocketException('test disconnect');
          }
        },
      );
      queue.add(job);
      final item = (await job.result)!;
      expect(connections, 2);
      expect(offsets, [0, LinkLimits.chunkBytes]);
      expect(states, contains('waiting'));
      expect(item.sha256, hash);
      expect((await owner.createTransfer(request)).item?.path, item.path);
      expect((await owner.library('music')).items.single.sha256, hash);
      await owner.playQueue('music', [item.path]);
      expect((await owner.state()).media?.state, 'playing');
      await owner.command('display.brightness', {'level': 35});
      await owner.command('page.go', {'page': 'clock.face'});
      await owner.command('mode.set', {'mode': 'sleep'});
      final before = await owner.state();
      await owner.command('alert.show', {
        'title': '夜间',
        'body': '合成测试',
        'level': 'urgent',
      });
      expect((await owner.state()).attention, before.attention);
      await expectLater(
        owner.command('display.wake', {}),
        problem('not_applicable'),
      );
      await owner.deleteFile('music', item.path);
      expect((await owner.library('music')).items, isEmpty);
    },
  );

  test(
    'two active transfers and cancellation of staged and queued files',
    () async {
      final gate = Completer<void>(), twoOpened = Completer<void>();
      final active = <String>{};
      final queue = LinkUploadQueue(connect, (job) {
        if (job.transferId != null) active.add(job.transferId!);
        if (active.length == 2 && !twoOpened.isCompleted) twoOpened.complete();
      });
      final jobs = List.generate(3, (index) {
        final bytes = Uint8List.fromList([...ascii.encode('ID3'), index]);
        final request = LinkTransferRequest(
          root: 'music',
          dir: '',
          name: '文件$index.mp3',
          size: bytes.length,
          sha256: sha256.convert(bytes).toString(),
        );
        return LinkUpload(request, (offset, count) async {
          await gate.future;
          return bytes;
        });
      });
      for (final job in jobs) {
        queue.add(job);
      }
      await twoOpened.future;
      try {
        await expectLater(
          owner.createTransfer(jobs.last.request),
          problem('too_many_transfers'),
        );
        for (final job in jobs) {
          queue.cancel(job);
        }
      } finally {
        gate.complete();
      }
      expect(await Future.wait(jobs.map((job) => job.result)), [
        null,
        null,
        null,
      ]);
      for (final id in active) {
        await expectLater(owner.transferStatus(id), problem('not_found'));
      }
      expect((await owner.library('music')).items, isEmpty);
    },
  );
}
