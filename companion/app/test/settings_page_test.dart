import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:thinkos_companion/settings_page.dart';
import 'package:thinkos_link/thinkos_link.dart';

class _LoopbackHttp extends HttpOverrides {}

void main() {
  late ThinkosLink owner;
  late ThinkosLink other;
  late List<LinkSettingsEvent> events;
  late List<String> reads;

  setUp(() async {
    reads = [];
    events = [];
    final simulator = await Process.start('python3', [
      '-c',
      '''
import sys
from simulator.link import Handler, serve_link
def log_read(handler, *args):
    if handler.command == 'GET' and handler.path in ('/link/v1/settings/system', '/link/v1/settings/cast'):
        print('read ' + handler.path.rsplit('/', 1)[1], file=sys.stderr, flush=True)
Handler.log_message = log_read
serve_link(1, '127.0.0.1', 0, False)
''',
    ], workingDirectory: '../..');
    final output = StreamIterator(
      simulator.stdout.transform(utf8.decoder).transform(const LineSplitter()),
    );
    final log = simulator.stderr
        .transform(utf8.decoder)
        .transform(const LineSplitter())
        .listen(reads.add);
    final clients = <ThinkosLink>[];
    addTearDown(() async {
      for (final client in clients) {
        client.close();
      }
      simulator.stdin.writeln('quit');
      await simulator.stdin.close();
      await simulator.exitCode.timeout(
        const Duration(seconds: 6),
        onTimeout: () {
          simulator.kill();
          return -1;
        },
      );
      await output.cancel();
      await log.cancel();
    });
    Future<Map<String, dynamic>> read() async {
      if (!await output.moveNext().timeout(const Duration(seconds: 5))) {
        throw StateError('模拟器已退出');
      }
      return jsonDecode(output.current) as Map<String, dynamic>;
    }

    Future<ThinkosLink> pair() async {
      simulator.stdin.writeln('0 open');
      final qr = LinkQr.parse((await read())['qr']);
      final client = HttpOverrides.runWithHttpOverrides(
        () => ThinkosLink(
          qr.addresses.first,
          expectedFingerprint: qr.fingerprint,
        ),
        _LoopbackHttp(),
      );
      clients.add(client);
      await client.pairQr(qr, newClientId(), '设置测试', 'macos');
      return client;
    }

    await read();
    owner = await pair();
    other = await pair();
    final changes = owner.settingsChanges.listen(events.add);
    final ready = Completer<void>();
    final states = owner
        .watch(reconnect: false)
        .listen(
          (_) {
            if (!ready.isCompleted) ready.complete();
          },
          onError: (Object error) {
            if (!ready.isCompleted) ready.completeError(error);
          },
        );
    addTearDown(() async {
      owner.close();
      await changes.cancel();
      await states.cancel();
    });
    await ready.future.timeout(const Duration(seconds: 5));
  });

  testWidgets(
    'writes and resets redraw from the response, remote edits refresh, and Miracast explains local setup',
    (tester) async {
      tester.view.devicePixelRatio = 1;
      tester.view.physicalSize = const Size(880, 1400);
      addTearDown(tester.view.resetDevicePixelRatio);
      addTearDown(tester.view.resetPhysicalSize);
      Future<void> waitFor(bool Function() ready, String reason) async {
        for (var attempt = 0; attempt < 160 && !ready(); attempt++) {
          await tester.runAsync(
            () => Future<void>.delayed(const Duration(milliseconds: 20)),
          );
          await tester.pump(const Duration(milliseconds: 30));
        }
        expect(ready(), isTrue, reason: reason);
      }

      bool shown(String label) => find.text(label).evaluate().isNotEmpty;
      int readCount([String scope = 'system']) =>
          reads.where((line) => line == 'read $scope').length;
      Iterable<LinkSettingsEvent> changes(String scope) =>
          events.where((event) => event.scope == scope);
      await tester.pumpWidget(
        MaterialApp(
          home: ScopeSettings(
            owner,
            const LinkSettingsScope(scope: 'system', name: 'System', count: 0),
            'en',
            const Stream<void>.empty(),
          ),
        ),
      );
      await waitFor(
        () => shown('Media and casting'),
        'initial device description',
      );
      await tester.tap(find.text('Media and casting'));
      await tester.pumpAndSettle();
      const warning = 'Anyone on this network can cast';
      expect(shown(warning), isFalse);
      expect(shown('Screen mirroring'), isFalse);
      await tester.tap(find.text('AirPlay'));
      await waitFor(
        () =>
            shown(warning) &&
            shown('Screen mirroring') &&
            changes('system').length == 1,
        'PATCH response and event',
      );
      expect(find.byType(AlertDialog), findsNothing);
      expect(readCount(), 1);
      await tester.tap(find.byTooltip('恢复此范围默认值'));
      await waitFor(
        () =>
            !shown(warning) &&
            !shown('Screen mirroring') &&
            changes('system').length == 2,
        'reset response and event',
      );
      expect(readCount(), 1);
      await tester.runAsync(
        () => other.changeSettings('system', changes('system').last.rev, {
          'cast.airplay': true,
        }),
      );
      await waitFor(
        () => shown(warning) && shown('Screen mirroring') && readCount() == 2,
        'second owner refresh',
      );
      await tester.tap(find.text('Miracast'));
      await waitFor(
        () => shown('Miracast · 组件未就绪，请在 ThinkOS 设备上开启'),
        'module action',
      );
      final toggle = find.descendant(
        of: find.widgetWithText(ListTile, 'Miracast'),
        matching: find.byType(Switch),
      );
      expect(tester.widget<Switch>(toggle).value, isFalse);
      await tester.pumpWidget(
        MaterialApp(
          home: ScopeSettings(
            owner,
            const LinkSettingsScope(scope: 'cast', name: 'Casting', count: 0),
            'en',
            const Stream<void>.empty(),
            key: const ValueKey('cast'),
          ),
        ),
      );
      await waitFor(
        () => shown('Screen mirroring') && changes('cast').length == 3,
        'related fields',
      );
      final initialSystemReads = readCount();
      final initialCastReads = readCount('cast');
      await tester.tap(find.byTooltip('恢复此范围默认值'));
      await waitFor(() => changes('cast').length == 4, 'plugin reset');
      expect(shown(warning), isTrue);
      expect(readCount(), initialSystemReads);
      expect(readCount('cast'), initialCastReads);
      await tester.tap(
        find.descendant(
          of: find.widgetWithText(ListTile, 'AirPlay'),
          matching: find.byTooltip('恢复默认'),
        ),
      );
      await waitFor(
        () =>
            !shown(warning) &&
            !shown('Screen mirroring') &&
            changes('cast').length == 5,
        'reset the referenced field in system',
      );
      expect(readCount(), initialSystemReads);
      expect(readCount('cast'), initialCastReads + 1);
      await tester.pumpWidget(const SizedBox());
      await tester.pump(const Duration(seconds: 16));
    },
  );
}
