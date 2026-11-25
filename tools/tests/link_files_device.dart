import 'dart:async';
import 'dart:convert';
import 'dart:io';
import 'dart:typed_data';

import 'package:crypto/crypto.dart';
import 'package:thinkos_link/thinkos_link.dart';

import 'link_album_burst.dart';

void require(bool value, String label) {
  if (!value) throw StateError(label);
  stdout.writeln('PASS $label');
}

Future<void> checkGalleryAlbum(
  ThinkosLink client,
  LinkUploadQueue queue,
  List<String> paths,
  Future<String> Function(String) local,
) async {
  require(
    (await client.library('pictures')).items.isEmpty,
    'picture library starts empty',
  );
  final content = <String, Uint8List>{};
  for (final path in paths) {
    final bytes = await File(path).readAsBytes();
    content[sha256.convert(bytes).toString()] = bytes;
  }
  require(content.length == 2, 'two different test pictures');
  final photos = [
    for (final file in content.entries)
      LinkAlbumPhoto(
        sha256: file.key,
        name: file.key.substring(0, 16) + '.jpg',
        size: file.value.length,
      ),
  ];
  await local('galleryBefore');
  final id = newClientId();
  final diff = await client.syncAlbum(
    id,
    LinkAlbumUpdate(name: 'LINK2 待机相册', items: photos, rev: 0),
  );
  try {
    require(
      diff.missing.length == 2 && content.keys.every(diff.missing.contains),
      'new album requests both SHA-256 digests',
    );
    await Future.wait(
      photos.map((photo) async {
        final bytes = content[photo.sha256]!;
        final job = LinkUpload(
          LinkTransferRequest(
            root: 'pictures',
            dir: '',
            name: photo.name,
            size: photo.size,
            sha256: photo.sha256,
            albumId: id,
          ),
          (offset, count) async =>
              Uint8List.sublistView(bytes, offset, offset + count),
        );
        queue.add(job);
        final item = await job.result;
        require(
          item?.sha256 == photo.sha256 && item?.size == photo.size,
          'committed ' + photo.sha256,
        );
      }),
    );
    final published = (await client.library('pictures', dir: id)).items;
    require(
      published.length == 2 &&
          published.every((item) => content.containsKey(item.sha256)),
      'both pictures visible in the new album',
    );
    await local('gallerySynced ' + id);
  } finally {
    await client.deleteAlbum(id);
  }
  require(
    (await client.library('pictures')).items.isEmpty,
    'test album removed and picture library empty',
  );
}

Future<void> main(List<String> args) async {
  final io = StreamIterator(
    stdin.transform(utf8.decoder).transform(const LineSplitter()),
  );
  Future<String> local(String action) async {
    stdout.writeln('LOCAL $action');
    if (!await io.moveNext().timeout(
      Duration(
        seconds: action == 'albumStop'
            ? 2400
            : action == 'albumStart'
            ? 90
            : action.startsWith('gallerySynced ')
            ? 1515
            : action == 'outageControl'
            ? 125
            : 60,
      ),
    ))
      throw StateError('device fixture stopped');
    return io.current;
  }

  final dir = Directory(args.first), evidence = dir.parent;
  final qr = LinkQr.parse(await local('qr'));
  final name = 'LINK2-' + DateTime.now().millisecondsSinceEpoch.toString();
  var client = ThinkosLink(
    qr.addresses.first,
    expectedFingerprint: qr.fingerprint,
  );
  String? token;
  final created = <(String, String)>[];
  final active = <String>[];
  Future<void> reconnect() async {
    client.close();
    client = ThinkosLink(
      qr.addresses.first,
      expectedFingerprint: qr.fingerprint,
      token: token,
    );
    await client.hello(expectedId: qr.deviceId);
  }

  Future<void> capture(String page) async {
    await local(page);
    final response = await client.transport.request(
      'GET',
      'screenshot',
      token: token,
      maximum: 8 << 20,
    );
    require(
      response.status == 200 &&
          response.bytes.length > 300 &&
          response.bytes[0] == 137,
      '$page returns a ThinkOS PNG',
    );
    await File(evidence.path + '/$page.png').writeAsBytes(response.bytes);
  }

  try {
    await client.hello(expectedId: qr.deviceId);
    token = (await client.pairQr(qr, newClientId(), 'LINK2 验收', 'macos')).token;
    final device = await client.device();
    require(
      device.features.contains('transfer') &&
          device.features.contains('albums'),
      'P2 capabilities on paired device',
    );
    final storage = await client.storageInfo();
    require(storage.reserveBytes > 0, 'positive storage reserve');
    if (args.contains('--gallery-sync') || args.contains('--album-burst')) {
      ThinkosLink connected() => ThinkosLink(
        qr.addresses.first,
        expectedFingerprint: qr.fingerprint,
        token: token,
      );
      final queue = LinkUploadQueue(() async => connected(), (_) {});
      if (args.contains('--album-burst')) {
        await checkAlbumBurst(client, connected(), queue, dir, local);
      } else {
        await checkGalleryAlbum(client, queue, args.sublist(2), local);
      }
      return;
    }
    if (args.contains('--wifi-control')) {
      await local('outageControl');
      await reconnect();
      require(
        (await client.device()).deviceId == qr.deviceId,
        'paired device recovered after matched Wi-Fi outage',
      );
      return;
    }
    if (args.contains('--library-policy')) {
      final requiredBytes =
          storage.freeBytes - storage.reserveBytes + (32 << 20);
      if (requiredBytes < 1 || requiredBytes > (4 << 30))
        throw StateError(
          'Reference capacity cannot exercise the reserve without writing data',
        );
      try {
        final created = await client.createTransfer(
          LinkTransferRequest(
            root: 'movies',
            dir: '',
            name: '$name-reserve.mp4',
            size: requiredBytes,
            sha256: '0' * 64,
          ),
        );
        if (created.transfer != null)
          await client.cancelTransfer(created.transfer!.id);
        throw StateError('Expected admission to refuse the file before upload');
      } on LinkProblem catch (error) {
        require(
          error.status == 507 && error.code == 'no_space',
          '507 before sending any bytes; free=${storage.freeBytes} reserve=${storage.reserveBytes} requested=$requiredBytes',
        );
      }
      final otherQr = LinkQr.parse(await local('qr'));
      final other = ThinkosLink(
        otherQr.addresses.first,
        expectedFingerprint: otherQr.fingerprint,
      );
      final albums = <(ThinkosLink, String)>[];
      try {
        await other.pairQr(otherQr, newClientId(), 'LINK2 第二个相册来源', 'macos');
        final bytes = await File('${dir.path}/sample.jpg').readAsBytes();
        final hash = sha256.convert(bytes).toString();
        final photo = LinkAlbumPhoto(
          name: '${hash.substring(0, 16)}.jpg',
          sha256: hash,
          size: bytes.length,
        );
        final albumId = newClientId(), otherId = newClientId();
        final change = LinkAlbumUpdate(
          name: 'LINK2 验收相册',
          items: [photo],
          rev: 0,
        );
        for (final (peer, id) in [(client, albumId), (other, otherId)]) {
          final diff = await peer.syncAlbum(id, change);
          albums.add((peer, id));
          require(
            diff.missing.length == 1 && diff.missing.single == hash,
            'album requests the missing content',
          );
          final opened = await peer.createTransfer(
            LinkTransferRequest(
              root: 'pictures',
              dir: '',
              name: photo.name,
              size: bytes.length,
              sha256: hash,
              albumId: id,
            ),
          );
          final transfer = opened.transfer!;
          try {
            await peer.putChunk(transfer.id, 0, bytes.length, bytes);
            await peer.finishTransfer(transfer.id);
          } catch (_) {
            await peer.cancelTransfer(transfer.id);
            rethrow;
          }
        }
        final current = (await client.albums()).firstWhere(
          (row) => row.albumId == albumId,
        );
        final empty = LinkAlbumUpdate(
          name: change.name,
          items: [],
          rev: current.rev,
        );
        try {
          await other.syncAlbum(albumId, empty);
          throw StateError('Foreign album updated');
        } on LinkProblem catch (error) {
          require(
            error.status == 409 && error.code == 'album_owned_by_other',
            'other identity cannot update this album',
          );
        }
        await client.syncAlbum(albumId, empty);
        require(
          (await client.library('pictures', dir: albumId)).items.isEmpty,
          'removed photo disappears from the synchronized album',
        );
        final kept = (await other.library(
          'pictures',
          dir: otherId,
        )).items.single;
        require(
          sha256
                  .convert(
                    await other.readRange(
                      'pictures',
                      kept.path,
                      0,
                      bytes.length,
                    ),
                  )
                  .toString() ==
              hash,
          'other album retains a byte-identical photo',
        );
      } finally {
        for (final (peer, id) in albums.reversed) {
          await peer.deleteAlbum(id);
        }
        if (other.token != null) await other.remove('self');
        other.close();
      }
      return;
    }
    for (final (root, ext) in [
      ('pictures', 'jpg'),
      ('music', 'mp3'),
      ('movies', 'mp4'),
    ]) {
      final bytes = await File(dir.path + '/sample.$ext').readAsBytes();
      final digest = sha256.convert(bytes).toString();
      final req = LinkTransferRequest(
        root: root,
        dir: '',
        name: root == 'movies' ? 'LINK2-视频-$name.$ext' : '$name.$ext',
        size: bytes.length,
        sha256: digest,
      );
      final opened = await client.createTransfer(req);
      final transfer = opened.transfer;
      if (transfer == null)
        throw StateError(
          'Fixture already present; cannot attest a new transfer',
        );
      active.add(transfer.id);
      final half = bytes.length ~/ 2;
      await client.putChunk(
        transfer.id,
        0,
        bytes.length,
        Uint8List.sublistView(bytes, 0, half),
      );
      if (root == 'music') {
        await local('restart');
        await reconnect();
      }
      require(
        (await client.transferStatus(transfer.id)).received == half,
        '$root retains exact offset',
      );
      await client.putChunk(
        transfer.id,
        half,
        bytes.length,
        Uint8List.sublistView(bytes, half),
      );
      if (args.contains('--commit-crash') && root != 'pictures') {
        final before = root == 'music';
        await local(before ? 'arm-before' : 'arm-after');
        final interrupted = client
            .finishTransfer(transfer.id)
            .then<bool>(
              (_) => false,
              onError: (Object _, StackTrace _) => true,
            );
        await local('interrupt');
        require(
          await interrupted,
          '$root commit connection closed at breakpoint',
        );
        await reconnect();
        final status = await client.transferStatus(transfer.id);
        final visible = (await client.library(
          root,
          limit: 200,
        )).items.where((entry) => entry.path == req.name).toList();
        require(
          before
              ? visible.isEmpty
              : visible.length == 1 &&
                    visible.single.size == bytes.length &&
                    visible.single.sha256 == digest,
          '$root atomic publication after process death: ' +
              (before ? 'absent' : 'complete'),
        );
        require(
          status.state == (before ? 'receiving' : 'done') &&
              status.received == bytes.length,
          '$root durable transfer state after commit interruption',
        );
      }
      final item = await client.finishTransfer(transfer.id);
      active.remove(transfer.id);
      created.add((root, item.path));
      require(
        item.sha256 == digest && item.size == bytes.length,
        '$root committed digest and size',
      );
      final downloaded = await client.readRange(
        root,
        item.path,
        0,
        bytes.length,
      );
      require(
        sha256.convert(downloaded).toString() == digest,
        '$root Range download hash',
      );
      require(
        (await client.createTransfer(req)).item?.path == item.path,
        '$root duplicate uses existing item',
      );
      if (root == 'pictures') await capture('gallery');
    }
    await capture('player');
    await capture('video');
    if (args.contains('--verify-library')) await local('verify-tabs');
    for (final entry in created.where((entry) => entry.$1 != 'pictures')) {
      await client.playQueue(entry.$1, [entry.$2]);
      for (var attempt = 0; attempt < 12; attempt++) {
        if ((await client.state()).media?.state == 'playing') break;
        await Future<void>.delayed(const Duration(milliseconds: 250));
      }
      require(
        (await client.state()).media?.state == 'playing',
        'muted playback of ' + entry.$1,
      );
      await local('stopMedia');
    }
    await client.command('alert.show', {
      'title': '验收',
      'body': '局域网文件传输',
      'level': 'info',
    });
    final logs = await client.transport.request('GET', 'logs', token: token);
    require(
      logs.status == 200 && utf8.decode(logs.bytes).contains('alert.info'),
      'in-app activity log',
    );
  } finally {
    for (final id in active) {
      try {
        await client.cancelTransfer(id);
      } catch (_) {}
    }
    for (final entry in created) {
      await client.deleteFile(entry.$1, entry.$2);
    }
    if (token != null) await client.remove('self');
    client.close();
    await io.cancel();
  }
}
