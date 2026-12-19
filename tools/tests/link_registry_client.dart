import 'dart:async';
import 'dart:convert';
import 'dart:io';
import 'package:thinkos_link/thinkos_link.dart';

Future<void> main() async {
  ThinkosLink? lan, usb;
  final subscriptions = <StreamSubscription<dynamic>>[];
  final progress = <String>[];
  var deckEvents = 0, inventoryEvents = 0, streamEnded = false;
  String? plugin;
  final ready = Completer<void>();
  try {
    await for (final line in stdin.transform(utf8.decoder).transform(const LineSplitter())) {
      final command = jsonDecode(line) as Map<String, dynamic>;
      final action = command['action'];
      Object result;
      if (action == 'pair') {
        final qr = LinkQr.parse(command['qr'] as String);
        final address = qr.addresses.singleWhere((item) => item.host == command['host'] && item.port == command['port']);
        lan = ThinkosLink(address, expectedFingerprint: qr.fingerprint);
        await lan.hello(expectedId: qr.deviceId);
        final grant = await lan.pairQr(qr, newClientId(), 'P4 registry fixture', 'macos');
        if (grant.role != 'owner' || !(await lan.device()).features.contains('plugins')) {
          throw StateError('owner');
        }
        usb = ThinkosLink(LinkAddress('127.0.0.1', command['forward'] as int), expectedFingerprint: qr.fingerprint, token: lan.token);
        await usb.hello(expectedId: qr.deviceId);
        plugin = command['id'] as String;
        subscriptions.add(usb.deckChanges.listen((_) => deckEvents++));
        subscriptions.add(usb.managementChanges.listen((event) {
          if (event['type'] == 'plugins') inventoryEvents++;
          if (event['type'] == 'plugin' && event['id'] == plugin && progress.length < 80) {
            progress.add(event['state'] as String);
          }
        }));
        subscriptions.add(usb.watch(reconnect: false).listen((_) {
          if (!ready.isCompleted) ready.complete();
        }, onDone: () => streamEnded = true, onError: (Object _) => streamEnded = true));
        await ready.future.timeout(const Duration(seconds: 12));
        result = {'paired': true};
      } else if (action == 'events') {
        result = {'open': ready.isCompleted && !streamEnded, 'deck': deckEvents, 'inventory': inventoryEvents,
          'progress': List.of(progress)};
      } else if (action == 'request') {
        final peer = (command['offline'] == true ? usb : lan)!;
        final route = command['route'] as String;
        if (!{'deck', 'state', 'diagnostics', 'plugins', 'plugins/catalog', 'plugins/$plugin', 'plugins/$plugin/install',
          'plugins/$plugin/update', 'plugins/$plugin/auto'}.contains(route)) throw StateError('route');
        final reply = await peer.transport.request(command['method'] as String, route, token: peer.token,
          body: command['body'] as Map<String, dynamic>?, language: command['language'] as String,
          query: (command['query'] as Map<String, dynamic>?)?.cast<String, String>(),
          timeout: const Duration(seconds: 34), maximum: LinkLimits.backupBytes);
        result = {'status': reply.status, 'data': jsonDecode(utf8.decode(reply.bytes))};
      } else if (action == 'finish') {
        await lan!.remove('self');
        stdout.writeln(jsonEncode({'closed': true}));
        break;
      } else {
        throw StateError('unknown command');
      }
      stdout.writeln(jsonEncode(result));
    }
  } catch (error) {
    stdout.writeln(jsonEncode({'failure': error is LinkProblem ? error.code : error.runtimeType.toString()}));
    exitCode = 1;
  } finally {
    usb?.close();
    lan?.close();
    for (final subscription in subscriptions) {
      await subscription.cancel();
    }
  }
}
