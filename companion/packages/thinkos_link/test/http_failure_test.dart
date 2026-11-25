import 'dart:convert';
import 'dart:io';

import 'package:crypto/crypto.dart';
import 'package:test/test.dart';
import 'package:thinkos_link/thinkos_link.dart';

void main() {
  test(
    'file query encoding and HTTP failures survive the native transport',
    () async {
      final dir = await Directory.systemTemp.createTemp('link-http-test-');
      addTearDown(() => dir.delete(recursive: true));
      final cert = File('${dir.path}/cert.pem');
      final key = File('${dir.path}/key.pem');
      final created = await Process.run('openssl', [
        'req',
        '-x509',
        '-newkey',
        'ec',
        '-pkeyopt',
        'ec_paramgen_curve:P-256',
        '-nodes',
        '-days',
        '1',
        '-subj',
        '/CN=loopback',
        '-keyout',
        key.path,
        '-out',
        cert.path,
      ]);
      expect(created.exitCode, 0);
      final der = base64Decode(
        (await cert.readAsLines())
            .where((line) => !line.startsWith('-----'))
            .join(),
      );
      final tls = SecurityContext()
        ..useCertificateChain(cert.path)
        ..usePrivateKey(key.path);
      final server = await HttpServer.bindSecure(
        InternetAddress.loopbackIPv4,
        0,
        tls,
      );
      addTearDown(() => server.close(force: true));
      final peer = ThinkosLink(
        LinkAddress('127.0.0.1', server.port),
        expectedFingerprint: sha256.convert(der).toString(),
        token: 'test',
      );
      addTearDown(peer.close);
      var status = 204;
      var body = '';
      const special = " +%&#='\"🎵Ａé/e\u0301";
      const encoded =
          '%20%2B%25%26%23%3D%27%22%F0%9F%8E%B5%EF%BC%A1%C3%A9%2Fe%CC%81';
      late Uri target;
      server.listen((request) async {
        target = request.uri;
        if (target.path.endsWith('/events/ticket')) {
          request.response.write(
            jsonEncode({'ticket': special, 'expiresInMs': 30000}),
          );
        } else {
          if (target.path.endsWith('/events'))
            request.response.persistentConnection = false;
          request.response.statusCode = status;
          request.response.add(utf8.encode(body));
        }
        await request.response.close();
      });
      Matcher fault(String code, int status) => throwsA(
        isA<LinkProblem>()
            .having((error) => error.code, 'code', code)
            .having((error) => error.status, 'HTTP status', status),
      );
      const path = '目录 A/中文 (24) [42]+A%2B.flac';
      await peer.deleteFile('music', path);
      expect(target.queryParameters['path'], path);
      expect(target.query, contains('%20'));
      expect(target.query, isNot(contains('+')));
      expect(target.query, contains('%2BA%252B'));

      status = 403;
      body = jsonEncode({
        'error': {'code': 'forbidden', 'message': 'denied'},
      });
      Future<void> address(Future<dynamic> call, String targetRoute) async {
        await expectLater(call, fault('forbidden', 403));
        expect(target.toString(), '/link/v1/$targetRoute');
      }

      await address(
        peer.library('music', dir: special, cursor: special),
        'library/music?dir=$encoded&limit=100&cursor=$encoded',
      );
      await address(
        peer.readRange('music', special, 0, 1),
        'library/music/file?path=$encoded',
      );
      await address(
        peer.deleteFile('music', special),
        'library/music/file?path=$encoded',
      );
      await address(peer.deleteAlbum(special), 'albums/$encoded');
      await address(peer.cancelTransfer(special), 'transfers/$encoded');
      await address(peer.pluginAuto(special, false), 'plugins/$encoded/auto');
      await address(peer.settingsPage(special), 'settings/$encoded');
      await address(peer.settingChoices(special), 'choices/$encoded');
      await address(
        peer.pluginCatalog(query: special, tag: special),
        'plugins/catalog?query=$encoded&tag=$encoded&offset=0&limit=50',
      );
      await address(peer.diagnostics(logs: true), 'diagnostics?logs=1');
      await address(peer.backup(location: true), 'backup?location=1');
      await address(peer.logs(since: 12, limit: 23), 'logs?since=12&limit=23');
      await address(peer.storageInfo(), 'storage');
      await peer.transport.request('GET', 'screenshot', token: peer.token);
      expect(target.toString(), '/link/v1/screenshot');
      await peer.transport.request(
        'GET',
        'logs',
        token: peer.token,
        query: {special: special},
      );
      expect(target.query, '$encoded=$encoded');
      await expectLater(
        peer.deleteFile('music', path),
        fault('forbidden', status),
      );
      await expectLater(
        peer.readRange('music', path, 0, 1),
        fault('forbidden', status),
      );
      await expectLater(peer.art(), fault('forbidden', status));
      await expectLater(
        peer.watch(reconnect: false).first,
        fault('forbidden', status),
      );
      expect(target.query, 'ticket=$encoded');
      status = 500;
      for (final malformed in ['', '<html>error</html>', '[]']) {
        body = malformed;
        await expectLater(
          peer.deleteFile('music', path),
          fault('http_error', status),
        );
        await expectLater(peer.device(), fault('http_error', status));
      }
      status = 404;
      body = '{"error":{"code":"not_found"}}';
      await expectLater(
        peer.deleteFile('music', path),
        fault('not_found', status),
      );
      status = 200;
      body = 'bad JSON';
      await expectLater(peer.device(), fault('bad_response', status));
      status = 502;
      body = '';
      final upload = LinkUpload(
        LinkTransferRequest(
          root: 'music',
          dir: '',
          name: 'test.flac',
          size: 8,
          sha256: '0' * 64,
        ),
        (_, _) => throw StateError('unexpected read'),
      );
      final queue = LinkUploadQueue(() async => peer, (_) {});
      queue.add(upload);
      await expectLater(upload.result, fault('http_error', status));
      expect(upload.errorStatus, status);
    },
  );
}
