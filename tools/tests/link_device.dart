import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'package:thinkos_link/thinkos_link.dart';

void check(bool passed, String name) {
  if (!passed) throw StateError(name);
  stdout.writeln('PASS $name');
}

Future<void> main(List<String> args) async {
  final input = StreamIterator(
    stdin.transform(utf8.decoder).transform(const LineSplitter()),
  );
  Future<String> ask(String action) async {
    stdout.writeln('LOCAL $action');
    if (!await input.moveNext().timeout(const Duration(seconds: 50)))
      throw StateError('device driver stopped');
    return input.current;
  }

  final peers = <ThinkosLink>[];
  final snapshots = <StreamIterator<LinkState>>[];
  try {
    final qr = LinkQr.parse(await ask('qr'));
    final first = ThinkosLink(
      qr.addresses.first,
      expectedFingerprint: qr.fingerprint,
    );
    peers.add(first);
    final hello = await first.hello(expectedId: qr.deviceId);
    check(
      hello.api == 27 && hello.pairing.open,
      'local QR and pinned TLS on API 27',
    );
    for (final (method, route) in [
      ('GET', 'device'),
      ('GET', 'state'),
      ('POST', 'events/ticket'),
      ('POST', 'commands'),
      ('GET', 'clients'),
      ('GET', 'media/art'),
    ]) {
      check(
        (await first.transport.request(method, route)).status == 401,
        'anonymous $route returns 401',
      );
    }
    for (final route in ['pair/qr', 'pair/sas/start']) {
      final result = await first.transport.request(
        'POST',
        route,
        body: {
          'platform': 'web',
          'clientId': newClientId(),
          'name': 'QA',
          if (route == 'pair/qr') 'secret': linkBase64(List<int>.filled(16, 0)),
          if (route == 'pair/sas/start') 'commit': sasCommit(linkRandom(32)),
        },
      );
      check(result.status == 400, 'P1 rejects web platform at $route');
      await Future<void>.delayed(const Duration(milliseconds: 550));
    }
    final grant = await first.pairQr(qr, newClientId(), 'Link 验收 A', 'macos');
    check(
      grant.deviceId == (await first.device()).deviceId,
      'QR pairing grants access to the same device',
    );
    check(
      !(await first.hello()).pairing.open,
      'QR completion closes the window',
    );
    final full = await first.state();
    check(full.rev >= 0, 'authenticated state');
    await first.command('device.identify');
    await first.art();
    if (args.contains('--media')) {
      await ask('queue');
      final stream = StreamIterator(first.watch(reconnect: false));
      snapshots.add(stream);
      Future<LinkState> next() async {
        if (!await stream.moveNext().timeout(const Duration(seconds: 8)))
          throw StateError('event stream ended');
        return stream.current;
      }

      var state = await next();
      while (state.media?.queueIndex != 1 || state.media?.queueLength != 2) {
        state = await next();
      }
      final clock = Stopwatch()..start();
      await first.command('media.next');
      do {
        state = await next();
      } while (state.media?.queueIndex != 2);
      stdout.writeln(
        'measured_next_queue_event_ms=' +
            (clock.elapsedMicroseconds / 1000).toString(),
      );
      await stream.cancel();
      snapshots.remove(stream);
      await ask('stopMedia');
    }
    await ask('openSas');
    final second = ThinkosLink(qr.addresses.first);
    peers.add(second);
    final clientId = newClientId();
    final session = await second.startSas(clientId, 'Link 验收 B', 'macos');
    check(
      session.code == await ask('displayedCode'),
      'SAS matches the six digits on the device',
    );
    final authorized = session.confirm();
    await ask('approve');
    await authorized;
    check(
      (await first.clients())
              .where((peer) => peer.name.startsWith('Link 验收 '))
              .length ==
          2,
      'independent paired clients',
    );
    final events = StreamIterator(second.watch(reconnect: false));
    snapshots.add(events);
    check(
      await events.moveNext().timeout(const Duration(seconds: 5)),
      'WebSocket receives initial state',
    );
    await first.remove(clientId);
    var revoked = false;
    try {
      while (await events.moveNext().timeout(const Duration(seconds: 5))) {}
    } on LinkProblem catch (error) {
      revoked = error.status == 401;
    }
    check(revoked, 'active revoked socket closes with 4001');
    check(
      (await second.transport.request(
            'GET',
            'state',
            token: second.token,
          )).status ==
          401,
      'revoked token returns 401',
    );
    second.token = null;
    final proof = LinkQrRequest(
      clientId: newClientId(),
      name: '验收夹具',
      platform: 'macos',
      secret: qr.secret,
    ).toJson();
    final outside = await first.transport.request(
      'POST',
      'pair/qr',
      body: proof,
    );
    check(
      outside.status == 409 &&
          LinkFailure.fromJson(jsonDecode(utf8.decode(outside.bytes)))
                  .error
                  .code ==
              'pairing_closed',
      'closed pairing window returns 409',
    );
    if (args.contains('--lockout')) {
      check(
        (await first.clients()).every((entry) => entry.self),
        'isolated reference device for lockout',
      );
      await ask('qr');
      for (var attempt = 1; attempt <= 5; attempt++) {
        await Future<void>.delayed(const Duration(milliseconds: 700));
        final rejected = await first.transport.request(
          'POST',
          'pair/qr',
          body: proof,
        );
        final failure = LinkFailure.fromJson(
          jsonDecode(utf8.decode(rejected.bytes)),
        ).error;
        if (attempt < 5) {
          check(
            rejected.status == 403 && failure.code == 'pairing_rejected',
            'expired QR rejected on attempt $attempt',
          );
        } else {
          check(
            rejected.status == 423 &&
                failure.code == 'locked' &&
                (failure.retryAfterMs ?? 0) > 599000,
            'fifth attempt locks pairing for ten minutes',
          );
          stdout.writeln(
            'lock_retry_after_ms=' + failure.retryAfterMs.toString(),
          );
        }
      }
      check(
        (await first.state()).rev >= 0,
        'existing client stays authorized during pairing lockout',
      );
    }
    await first.remove('self');
    check(first.token == null, 'last client removed');
  } finally {
    for (final client in peers.reversed) {
      if (client.token != null) {
        try {
          await client.remove('self');
        } catch (_) {}
      }
      client.close();
    }
    for (final stream in snapshots) {
      await stream.cancel();
    }
    await input.cancel();
  }
}
