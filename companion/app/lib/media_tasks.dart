import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'package:crypto/crypto.dart';
import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart';
import 'package:path_provider/path_provider.dart';
import 'package:thinkos_link/thinkos_link.dart';

import 'photos.dart';

String fileName(String path) => path.replaceAll('\\', '/').split('/').last;
String? mediaRoot(String path) {
  final ext = path.split('.').last.toLowerCase();
  if (const {
    'jpg',
    'jpeg',
    'png',
    'gif',
    'bmp',
    'webp',
    'heic',
    'heif',
    'tif',
    'tiff',
  }.contains(ext)) {
    return 'pictures';
  }
  if (const {
    'mp3',
    'm4a',
    'aac',
    'wav',
    'flac',
    'ogg',
    'oga',
    'opus',
    'ac3',
    'eac3',
    'mka',
  }.contains(ext)) {
    return 'music';
  }
  if (const {
    'mp4',
    'm4v',
    'mkv',
    'mov',
    'webm',
    'avi',
    'flv',
    'mpg',
    'mpeg',
    'ts',
    'vob',
    '3gp',
  }.contains(ext)) {
    return 'movies';
  }
  return null;
}

final class DeviceUploads extends ChangeNotifier {
  DeviceUploads(
    this.deviceId,
    this.connect, {
    this.supportDirectory = getApplicationSupportDirectory,
  }) {
    queue = LinkUploadQueue(connect, _changed);
  }
  final String deviceId;
  final Future<Directory> Function() supportDirectory;
  final Future<ThinkosLink> Function() connect;
  late final LinkUploadQueue queue;
  final jobs = <LinkUpload, File>{};
  final _known = <LinkUpload, (String?, bool)>{};
  static const _sourceAccess = MethodChannel('thinkos/transfer-source');
  final _bookmarks = <LinkUpload, String>{};
  Future<void>? _init;
  Future<void> _writes = Future.value();
  late Directory _support;
  late File _journal;
  Future<void> open() => _init ??= _open();
  Future<void> _open() async {
    _support = await Directory(
      '${(await supportDirectory()).path}/media/$deviceId',
    ).create(recursive: true);
    _journal = File('${_support.path}/queue.json');
    if (!await _journal.exists()) return;
    for (final record in (jsonDecode(await _journal.readAsString()) as List)) {
      final file = File(record['source'] as String);
      final request = LinkTransferRequest.fromJson(
        Map<String, Object?>.from(record['request'] as Map),
      );
      final job = _job(
        file,
        request,
        record['id'] as String?,
        bookmark: record['bookmark'] as String?,
        restore: true,
        cancelling: record['cancelling'] == true,
      );
      _known[job] = (job.transferId, job.cancellationRequested);
      queue.add(job);
    }
  }

  LinkUpload _job(
    File file,
    LinkTransferRequest req,
    String? id, {
    String? bookmark,
    bool restore = false,
    bool cancelling = false,
  }) {
    String? handle;
    late final LinkUpload job;
    job = LinkUpload(
      req,
      (offset, count) async {
        if (restore && bookmark != null && handle == null && Platform.isMacOS) {
          final access = await _sourceAccess.invokeMapMethod<String, String>(
            'open',
            bookmark,
          );
          if (access == null) throw const LinkProblem('source_unavailable');
          handle = access['handle']!;
          file = File(access['path']!);
          jobs[job] = file;
          _bookmarks[job] = access['bookmark']!;
          await _persist();
        }
        final RandomAccessFile stream;
        try {
          stream = await file.open();
        } on FileSystemException {
          if (!restore) rethrow;
          throw const LinkProblem('source_unavailable');
        }
        try {
          if (await stream.length() != req.size) {
            throw const LinkProblem('source_changed');
          }
          await stream.setPosition(offset);
          return await stream.read(count);
        } finally {
          await stream.close();
        }
      },
      transferId: id,
      cancelling: cancelling,
    );
    jobs[job] = file;
    if (bookmark != null) _bookmarks[job] = bookmark;
    unawaited(
      job.result
          .then<void>((_) {}, onError: (Object _, StackTrace _) {})
          .whenComplete(() async {
            _bookmarks.remove(job);
            if (handle != null) {
              await _sourceAccess.invokeMethod<void>('close', handle);
            }
          }),
    );
    return job;
  }

  Future<void> _persist() {
    final snapshot = jsonEncode([
      for (final entry in jobs.entries)
        if (!{'done', 'cancelled', 'error'}.contains(entry.key.state))
          {
            'source': entry.value.path,
            'request': entry.key.request.toJson(),
            'id': entry.key.transferId,
            if (entry.key.cancellationRequested) 'cancelling': true,
            if (_bookmarks[entry.key] != null)
              'bookmark': _bookmarks[entry.key],
          },
    ]);
    final next = _writes.catchError((_) {}).then((_) async {
      final temp = File('${_journal.path}.new');
      await temp.writeAsString(snapshot, flush: true);
      await temp.rename(_journal.path);
    });
    _writes = next;
    return next;
  }

  Future<void> _changed(LinkUpload job) async {
    notifyListeners();
    final current = (job.transferId, job.cancellationRequested);
    if (_known[job] != current ||
        {'done', 'cancelled', 'error'}.contains(job.state)) {
      _known[job] = current;
      await _persist();
    }
  }

  Future<LinkUpload> enqueue(
    File file,
    String root, {
    String dir = '',
    String? name,
    String? digest,
    String? albumId,
    String priority = 'user',
  }) async {
    await open();
    final size = await file.length();
    final hash =
        digest ?? (await sha256.bind(file.openRead()).single).toString();
    final req = LinkTransferRequest(
      root: root,
      dir: dir,
      name: name ?? fileName(file.path),
      size: size,
      sha256: hash,
      priority: priority,
      albumId: albumId,
    );
    String? bookmark;
    if (Platform.isMacOS &&
        !file.absolute.path.startsWith('${_support.path}/')) {
      try {
        bookmark = await _sourceAccess.invokeMethod<String>(
          'bookmark',
          file.absolute.path,
        );
      } catch (_) {
        bookmark = null;
      }
    }
    final job = _job(file, req, null, bookmark: bookmark);
    await _persist();
    queue.add(job);
    notifyListeners();
    return job;
  }

  Future<File> _converted(File original) async {
    final cache = await Directory('${_support.path}/photos')
        .create(recursive: true);
    final temp = File('${cache.path}/${newClientId()}.new');
    try {
      await prepareAlbumPhoto(original, temp);
      final hash = (await sha256.bind(temp.openRead()).single).toString();
      final result = File('${cache.path}/$hash.jpg');
      if (await result.exists()) return result;
      return await temp.rename(result.path);
    } finally {
      if (await temp.exists()) await temp.delete();
    }
  }

  Future<void> send(File file, {String dir = ''}) async {
    final root = mediaRoot(file.path);
    if (root == null) throw const LinkProblem('unsupported_type');
    await open();
    if (root == 'pictures') {
      final target = await _converted(file);
      await enqueue(
        target,
        root,
        dir: dir,
        name: fileName(file.path).replaceFirst(RegExp(r'\.[^.]+$'), '.jpg'),
      );
    } else {
      await enqueue(file, root, dir: dir);
    }
  }

  Future<void> album(
    ThinkosLink peer,
    String clientId,
    String sourceId,
    String name,
    List<File> originals,
    int limit, {
    required Future<bool> Function(int bytes) confirmSize,
  }) async {
    await open();
    if (limit < 1 || limit > 300) throw const FormatException('相册张数为 1 到 300');
    final id = sha256
        .convert(utf8.encode('$clientId\u0000$sourceId'))
        .toString()
        .substring(0, 32);
    final sources = <String, File>{};
    final photos = <LinkAlbumPhoto>[];
    for (final file in originals.take(limit)) {
      final target = await _converted(file);
      final hash = fileName(target.path).split('.').first;
      if (sources.containsKey(hash)) continue;
      sources[hash] = target;
      photos.add(
        LinkAlbumPhoto(
          sha256: hash,
          name: '${hash.substring(0, 16)}.jpg',
          size: await target.length(),
        ),
      );
    }
    if (!await confirmSize(
      photos.fold<int>(0, (total, photo) => total + photo.size),
    )) {
      return;
    }
    final previous = (await peer.albums())
        .where((e) => e.albumId == id)
        .firstOrNull;
    final diff = await peer.syncAlbum(
      id,
      LinkAlbumUpdate(name: name, items: photos, rev: previous?.rev ?? 0),
    );
    final pending = <Future<LinkLibraryItem?>>[];
    for (final hash in diff.missing) {
      final file = sources[hash];
      if (file == null) throw const LinkProblem('bad_response');
      final job = await enqueue(
        file,
        'pictures',
        albumId: id,
        digest: hash,
        name: '${hash.substring(0, 16)}.jpg',
      );
      pending.add(job.result);
    }
    await Future.wait(pending);
  }
}
