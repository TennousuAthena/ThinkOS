import 'dart:async';
import 'dart:convert';
import 'dart:io';
import 'package:test/test.dart';
import 'package:thinkos_link/thinkos_link.dart';

void main() {
  test(
    'two local TLS devices, QR, mutual SAS, streaming controls and individual revocation',
    () async {
      final process = await Process.start('python3', [
        '-m',
        'simulator',
        'link',
        '--instances',
        '2',
      ], workingDirectory: '../../..');
      final lines = StreamIterator(
        process.stdout.transform(utf8.decoder).transform(const LineSplitter()),
      );
      final errors = process.stderr.transform(utf8.decoder).join();
      final clients = <ThinkosLink>[];
      Future<Map<String, dynamic>> read() async {
        if (!await lines.moveNext().timeout(const Duration(seconds: 8)))
          throw StateError('模拟器已退出');
        return jsonDecode(lines.current) as Map<String, dynamic>;
      }

      Future<Map<String, dynamic>> local(int index, String action) async {
        process.stdin.writeln('$index $action');
        return read();
      }

      try {
        final devices = (await read())['devices'] as List;
        expect(devices.length, 2);
        ThinkosLink connection(int index, {String? pin, String? token}) {
          final client = ThinkosLink(
            LinkAddress('127.0.0.1', devices[index]['port']),
            expectedFingerprint: pin,
            token: token,
          );
          clients.add(client);
          return client;
        }

        final first = connection(0, pin: devices[0]['fp']);
        const requestCount = 6;
        for (var request = 0; request < requestCount; request++) {
          expect((await first.hello()).pairing.open, false);
        }
        final handshakes = (await local(0, 'handshakes'))['count'];
        expect(
          handshakes,
          inInclusiveRange(1, requestCount - 1),
          reason: 'The HTTP pool reuses pinned TLS connections',
        );
        print('keep_alive_requests=$requestCount tls_handshakes=$handshakes');
        final cid = newClientId();
        await expectLater(
          first.startSas(cid, 'Mac', 'macos'),
          throwsA(
            isA<LinkProblem>().having((e) => e.code, 'code', 'pairing_closed'),
          ),
        );
        final qr = LinkQr.parse((await local(0, 'open'))['qr']);
        final grant = await first.pairQr(qr, cid, 'Mac', 'macos');
        expect((await first.device()).deviceId, grant.deviceId);
        final wrong = connection(1, pin: devices[0]['fp'], token: grant.token);
        await expectLater(
          wrong.hello(),
          throwsA(
            isA<LinkProblem>().having(
              (e) => e.code,
              'code',
              'certificate_changed',
            ),
          ),
        );
        final second = connection(1);
        await local(1, 'open');
        final sas = await second.startSas(cid, 'Mac', 'macos');
        expect(sas.code, (await local(1, 'display'))['code']);
        final waiting = sas.confirm();
        await local(1, 'approve');
        expect((await waiting).deviceId, devices[1]['deviceId']);
        final other = connection(0, pin: qr.fingerprint);
        final qr2 = LinkQr.parse((await local(0, 'open'))['qr']);
        await other.pairQr(qr2, newClientId(), '另一台', 'android');
        expect((await first.clients()).length, 2);
        final deck = await first.deck(language: 'zh-Hans');
        expect(deck.order, deck.defaults.order);
        expect(
          deck.pages.singleWhere((p) => p.key == 'clock.face').roles,
          containsAll(['ambient', 'sleep']),
        );
        final otherDevice = await second.deck();
        final revised = await other.putDeck(
          deck.rev,
          const LinkDeckConfig(roles: LinkDeckRoles(home: 'aero.main')),
        );
        expect(revised.roles.home, 'aero.main');
        final merged = await first.editDeck(
          deck,
          const LinkDeckConfig(
            roles: LinkDeckRoles(ambient: 'gallery.slideshow'),
          ),
          resolve: (_) => throw StateError('unrelated edit conflicted'),
        );
        expect(merged.roles.home, 'aero.main');
        expect(merged.roles.ambient, 'gallery.slideshow');
        var prompted = false;
        final kept = await first.editDeck(
          deck,
          const LinkDeckConfig(roles: LinkDeckRoles(home: 'tiles.main')),
          resolve: (fields) async {
            prompted = true;
            expect(fields, ['home']);
            return false;
          },
        );
        expect(prompted, true);
        expect(kept.roles.home, 'aero.main');
        await expectLater(
          first.putDeck(
            kept.rev,
            const LinkDeckConfig(hidden: ['settings.form']),
          ),
          throwsA(
            isA<LinkProblem>().having(
              (e) => e.problems.single.reason,
              'reason',
              'not_navigable',
            ),
          ),
        );
        expect((await second.deck()).rev, otherDevice.rev);
        final snapshots = StreamIterator(first.watch(reconnect: false));
        try {
          expect(
            await snapshots.moveNext().timeout(const Duration(seconds: 3)),
            true,
          );
          expect(snapshots.current.media!.queueIndex, 1);
          final nextState = snapshots.moveNext();
          final event = first.deckChanges.first.timeout(
            const Duration(seconds: 3),
          );
          final reset = await other.resetDeck(kept.rev);
          expect((await event).rev, reset.rev);
          expect(reset.order, deck.order);
          expect(reset.roles.home, deck.roles.home);
          final timer = Stopwatch()..start();
          await first.command('media.next');
          expect(await nextState.timeout(const Duration(seconds: 3)), true);
          expect(snapshots.current.media!.queueIndex, 2);
          print('simulated_next_event_ms=${timer.elapsedMicroseconds / 1000}');
          await other.remove(cid);
          await expectLater(
            snapshots.moveNext().timeout(const Duration(seconds: 3)),
            throwsA(isA<LinkProblem>().having((e) => e.status, 'status', 401)),
          );
        } finally {
          await snapshots.cancel();
        }
        await expectLater(
          first.state(),
          throwsA(isA<LinkProblem>().having((e) => e.status, 'status', 401)),
        );
        expect((await other.clients()).single.self, true);
        expect((await second.state()).media!.queueIndex, 1);
        await other.remove('self');
        final transitions = <bool>[];
        final recovery = StreamIterator(second.watch(online: transitions.add));
        try {
          expect(
            await recovery.moveNext().timeout(const Duration(seconds: 4)),
            isTrue,
          );
          await local(1, 'disconnect');
          do {
            expect(
              await recovery.moveNext().timeout(const Duration(seconds: 4)),
              isTrue,
            );
          } while (!transitions.contains(false));
          expect(transitions, containsAllInOrder([true, false, true]));
        } finally {
          second.close();
          await recovery.cancel();
        }
        final moved = await local(1, 'move');
        final recovered = await ThinkosLink.reconnect(
          deviceId: devices[1]['deviceId'],
          fingerprint: devices[1]['fp'],
          token: second.token!,
          lastAddress: second.address,
          discovered: [LinkAddress(moved['host'], moved['port'])],
        );
        clients.add(recovered.client);
        expect(recovered.client.address.host, '::1');
        expect(recovered.device.deviceId, devices[1]['deviceId']);
        expect((await recovered.client.state()).media!.queueIndex, 1);
        final changed = await local(1, 'rotate');
        expect(changed['deviceId'], recovered.device.deviceId);
        expect(changed['port'], recovered.client.address.port);
        expect(changed['fp'], isNot(devices[1]['fp']));
        await expectLater(
          ThinkosLink.reconnect(
            deviceId: recovered.device.deviceId,
            fingerprint: devices[1]['fp'],
            token: second.token!,
            lastAddress: recovered.client.address,
            discovered: [],
          ),
          throwsA(
            isA<LinkProblem>().having(
              (e) => e.code,
              'code',
              'certificate_changed',
            ),
          ),
        );
        final newQr = LinkQr.parse((await local(1, 'open'))['qr']);
        final repaired = ThinkosLink(
          newQr.addresses.first,
          expectedFingerprint: newQr.fingerprint,
        );
        clients.add(repaired);
        await repaired.pairQr(newQr, cid, 'Mac', 'macos');
        await repaired.remove('self');
        await local(1, 'display');
        await expectLater(
          Socket.connect(
            moved['host'],
            moved['port'],
            timeout: const Duration(seconds: 2),
          ).then((s) => s.close()),
          throwsA(isA<SocketException>()),
        );
      } finally {
        for (final client in clients) {
          client.close();
        }
        process.stdin.writeln('quit');
        await process.stdin.close();
        await process.exitCode.timeout(
          const Duration(seconds: 5),
          onTimeout: () {
            process.kill();
            return -1;
          },
        );
        await lines.cancel();
        expect(await errors, isEmpty);
      }
    },
    timeout: const Timeout(Duration(seconds: 45)),
  );
}
