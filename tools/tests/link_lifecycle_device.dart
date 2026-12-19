import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'package:thinkos_link/thinkos_link.dart';

Future<void> main() async {
  final input = StreamIterator(
    stdin.transform(utf8.decoder).transform(const LineSplitter()),
  );
  Future<String> local(String action) async {
    stdout.writeln('LOCAL $action');
    if (!await input.moveNext().timeout(const Duration(minutes: 2)))
      throw StateError('USB driver stopped');
    return input.current;
  }

  late LinkQr identity;
  late LinkAddress address;
  String? saved;
  ThinkosLink connect() => ThinkosLink(
    address,
    expectedFingerprint: identity.fingerprint,
    token: saved,
  );
  Future<void> pair() async {
    identity = LinkQr.parse(await local('qr'));
    address = identity.addresses.first;
    final client = connect();
    try {
      await client.hello(expectedId: identity.deviceId);
      saved = (await client.pairQr(
        identity,
        newClientId(),
        'Link 生命周期验收',
        'macos',
      )).token;
      if ((await client.clients()).length != 1)
        throw StateError('Expected only the current test account');
    } finally {
      client.close();
    }
  }

  Future<void> reachable() async {
    final elapsed = Stopwatch()..start();
    while (true) {
      final client = connect();
      try {
        await client.hello(expectedId: identity.deviceId);
        return;
      } on SocketException {
        if (elapsed.elapsed.inSeconds >= 45) rethrow;
      } on TimeoutException {
        if (elapsed.elapsed.inSeconds >= 45) rethrow;
      } finally {
        client.close();
      }
      await Future<void>.delayed(const Duration(milliseconds: 450));
    }
  }

  final counts = jsonDecode(await local('counts')) as Map<String, dynamic>;
  Future<void> exercise(String action, int count) async {
    for (var index = (counts[action] as int) + 1; index <= count; index++) {
      if (saved == null) await pair();
      final client = connect();
      final ready = Completer<void>(), finished = Completer<void>();
      final watch = client
          .watch(reconnect: false)
          .listen(
            (_) {
              if (!ready.isCompleted) ready.complete();
            },
            onError: (Object error) {
              if (!ready.isCompleted) ready.completeError(error);
            },
            onDone: finished.complete,
          );
      try {
        await ready.future.timeout(const Duration(seconds: 15));
        if (action == 'remove') {
          await client.remove('self');
          saved = null;
          await finished.future.timeout(const Duration(seconds: 5));
        } else if (action == 'disable') {
          await local('switchOff');
          await finished.future.timeout(const Duration(seconds: 5));
          await local('switchOn');
        } else {
          address = LinkAddress(await local('wifiCycle'), address.port);
          await reachable();
        }
      } finally {
        client.close();
        await watch.cancel().timeout(const Duration(seconds: 5));
      }
      await local('completed $action $index');
    }
  }

  try {
    await exercise('remove', 50);
    await exercise('disable', 50);
    await exercise('network', 50);
    final restored = connect();
    try {
      await restored.device();
    } finally {
      restored.close();
    }
  } finally {
    if (saved != null) {
      final client = connect();
      try {
        await client.remove('self');
      } finally {
        client.close();
      }
    }
    await input.cancel();
  }
}
