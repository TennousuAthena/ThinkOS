import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'package:crypto/crypto.dart';
import 'package:thinkos_link/thinkos_link.dart';

Future<void> checkAlbumBurst(
  ThinkosLink client,
  ThinkosLink monitor,
  LinkUploadQueue queue,
  Directory inputs,
  Future<String> Function(String) local,
) async {
  final photos = <LinkAlbumPhoto>[];
  final sources = <String, File>{};
  var total = 0;
  for (final file in inputs.listSync().whereType<File>()) {
    final digest = (await sha256.bind(file.openRead()).first).toString();
    final size = await file.length();
    photos.add(
      LinkAlbumPhoto(
        name: digest.substring(0, 16) + '.jpg',
        sha256: digest,
        size: size,
      ),
    );
    sources[digest] = file;
    total += size;
  }
  if (sources.length != 300 || photos.length != 300)
    throw StateError('Expected 300 distinct JPEGs');
  final initial = await client.library('pictures');
  if (initial.items.isNotEmpty || initial.dirs.isNotEmpty)
    throw StateError('Reference Pictures must start empty');
  final id = newClientId();
  final clock = Stopwatch();
  final pulses = <int>[];
  final ready = Completer<void>();
  final watch = monitor
      .watch(reconnect: false)
      .listen(
        (_) {
          if (!ready.isCompleted) ready.complete();
        },
        onError: (Object error) {
          if (!ready.isCompleted) ready.completeError(error);
        },
      );
  final events = monitor.mediaChanges.listen((entry) {
    if (entry['type'] == 'library' && entry['root'] == 'pictures')
      pulses.add(clock.elapsedMilliseconds);
  });
  try {
    await ready.future.timeout(const Duration(seconds: 15));
    await local('albumStart');
    clock.start();
    final diff = await client.syncAlbum(
      id,
      LinkAlbumUpdate(name: 'LINK2 300 张', items: photos, rev: 0),
    );
    try {
      if (diff.missing.length != 300 ||
          !sources.keys.every(diff.missing.toSet().contains))
        throw StateError('Missing-content manifest mismatch');
      var committed = 0;
      await Future.wait(
        photos.map((photo) async {
          final source = sources[photo.sha256]!;
          final job = LinkUpload(
            LinkTransferRequest(
              root: 'pictures',
              dir: '',
              name: photo.name,
              size: photo.size,
              sha256: photo.sha256,
              albumId: id,
            ),
            (offset, count) async {
              final input = await source.open();
              try {
                await input.setPosition(offset);
                return await input.read(count);
              } finally {
                await input.close();
              }
            },
          );
          queue.add(job);
          final result = await job.result;
          if (result?.sha256 != photo.sha256 || result?.size != photo.size)
            throw StateError('Committed file mismatch');
          if (++committed % 50 == 0)
            stdout.writeln('PASS $committed/300 committed');
        }),
      );
      final committedMs = clock.elapsedMilliseconds;
      final found = <String?>{};
      String? cursor;
      do {
        final page = await client.library(
          'pictures',
          dir: id,
          cursor: cursor,
          limit: 150,
        );
        found.addAll(page.items.map((item) => item.sha256));
        cursor = page.nextCursor;
      } while (cursor != null);
      if (found.length != 300 || !sources.keys.every(found.contains))
        throw StateError('Published album differs from manifest');
      LinkRootUsage? root;
      final deadline = clock.elapsedMilliseconds + 18000;
      do {
        await Future<void>.delayed(const Duration(milliseconds: 250));
        root = (await client.storageInfo()).roots.pictures;
      } while ((root?.files != 300 ||
              pulses.isEmpty ||
              pulses.last < committedMs) &&
          clock.elapsedMilliseconds < deadline);
      if (root?.files != 300 ||
          root?.bytes != total ||
          pulses.isEmpty ||
          pulses.length >= 300 ||
          pulses.last < committedMs) {
        throw StateError(
          'Final publication missing: files=${root?.files} bytes=${root?.bytes} pulses=${pulses.length} last=${pulses.lastOrNull} committed=$committedMs',
        );
      }
      final result = {
        'albumId': id,
        'files': found.length,
        'bytes': total,
        'lastCommitMs': committedMs,
        'pictureEventMs': pulses.toList(),
        'storageObservedMs': clock.elapsedMilliseconds,
        'finalUsage': root!.toJson(),
      };
      await File(inputs.parent.path + '/library-events.json').writeAsString(
        const JsonEncoder.withIndent('  ').convert(result) + '\n',
      );
      stdout.writeln(
        'PASS $committed records, ${pulses.length} library events, final storage $total bytes',
      );
      await local('albumStop');
    } finally {
      await client.deleteAlbum(id);
    }
    final cleared = await client.library('pictures');
    if (cleared.items.isNotEmpty || cleared.dirs.isNotEmpty)
      throw StateError('Test album still visible');
    stdout.writeln('PASS test album removed');
  } finally {
    monitor.close();
    await events.cancel();
    await watch.cancel();
  }
}
