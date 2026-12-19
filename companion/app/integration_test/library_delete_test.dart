import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'package:crypto/crypto.dart';
import 'package:file_selector/file_selector.dart';

import 'package:flutter/material.dart';
import 'package:flutter_secure_storage/flutter_secure_storage.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:integration_test/integration_test.dart';
import 'package:thinkos_companion/devices.dart';
import 'package:thinkos_companion/media_page.dart';
import 'package:thinkos_companion/media_tasks.dart';

class _TestDevices extends Devices {
  _TestDevices(this.directory);
  final Directory directory;
  late final _queue = DeviceUploads(
    saved.keys.single,
    () => connect(saved.values.single),
    supportDirectory: () async => directory,
  );
  @override
  DeviceUploads uploads(String id) => _queue;
}

void main() {
  if (Platform.environment['LINK_FIX_UI'] != '1') {
    test('Reference device file deletion', () {}, skip: true);
    return;
  }
  final binding = IntegrationTestWidgetsFlutterBinding.ensureInitialized();
  binding.framePolicy = LiveTestWidgetsFlutterBindingFramePolicy.fullyLive;
  testWidgets('Delete the supplied test file from the device library', (
    tester,
  ) async {
    FlutterSecureStorage.setMockInitialValues({});
    final sandbox = await Directory.systemTemp.createTemp('link-fix-ui-');
    final devices = _TestDevices(sandbox);
    final input = StreamIterator(
      stdin.transform(utf8.decoder).transform(const LineSplitter()),
    );
    Future<void> emit(String message) async {
      stdout.writeln('FIX $message');
      await stdout.flush();
    }

    Future<void> until(bool Function() predicate) async {
      final end = DateTime.now().add(const Duration(seconds: 18));
      while (!predicate()) {
        if (DateTime.now().isAfter(end)) {
          throw StateError('Timed out waiting for device UI');
        }
        await tester.pump(const Duration(milliseconds: 100));
      }
    }

    try {
      await emit('ready $pid');
      if (!await input.moveNext()) return;
      final config = jsonDecode(input.current) as Map<String, dynamic>;
      if (config['phase'] == 'encoding') {
        final record = SavedDevice.read(config);
        devices.saved[record.id] = record;
        devices.clientId = config['client'] as String;
        final tag = config['tag'] as String;
        expect(tag, matches(r'^LF[0-9a-f]{8}$'));
        final saved = File('${sandbox.path}/download.bin');
        String? expectedName;
        await binding.setSurfaceSize(const Size(800, 1100));
        await tester.pumpWidget(
          MaterialApp(
            home: MediaPage(
              devices,
              record.id,
              chooseSaveLocation: ({String? suggestedName}) async {
                expect(suggestedName, expectedName);
                return FileSaveLocation(saved.path);
              },
            ),
          ),
        );
        await until(
          () =>
              find.byType(ChoiceChip).evaluate().isNotEmpty &&
              find.byType(LinearProgressIndicator).evaluate().isEmpty,
        );
        await emit('next');
        while (await input.moveNext()) {
          final fixture = jsonDecode(input.current) as Map<String, dynamic>;
          if (fixture['done'] == true) break;
          final name = fixture['name'] as String,
              folder = fixture['folder'] as String;
          expect(name, startsWith('$tag '));
          if (folder.isNotEmpty) expect(folder, startsWith('$tag '));
          expectedName = name;
          final root = {
            'music': '音乐',
            'movies': '视频',
            'pictures': '照片',
          }[fixture['root']]!;
          final chip = find.widgetWithText(ChoiceChip, root);
          await tester.ensureVisible(chip);
          await tester.tap(chip);
          if (folder.isNotEmpty) {
            final directory = find.widgetWithText(ListTile, folder);
            await until(() => directory.evaluate().isNotEmpty);
            await tester.ensureVisible(directory);
            await tester.tap(directory);
          }
          final row = find.widgetWithText(ListTile, name);
          await until(() => row.evaluate().isNotEmpty);
          Future<void> menu(String action) async {
            await tester.ensureVisible(row);
            await tester.tap(
              find.descendant(
                of: row,
                matching: find.byType(PopupMenuButton<String>),
              ),
            );
            await until(() => find.text(action).evaluate().isNotEmpty);
            await tester.pump(const Duration(milliseconds: 350));
            await tester.tap(find.text(action));
          }

          await menu('取回文件');
          await until(
            () =>
                saved.existsSync() &&
                find.byType(LinearProgressIndicator).evaluate().isEmpty,
          );
          final digest = (await sha256.bind(saved.openRead()).first).toString();
          expect(digest, fixture['sha256']);
          await saved.delete();
          await menu('从设备删除');
          final confirm = find.widgetWithText(TextButton, '删除');
          await until(() => confirm.evaluate().isNotEmpty);
          await tester.pump(const Duration(milliseconds: 350));
          await tester.tap(confirm);
          await until(
            () =>
                row.evaluate().isEmpty &&
                find.byType(LinearProgressIndicator).evaluate().isEmpty,
          );
          expect(find.byIcon(Icons.refresh), findsNothing);
          await emit('verified $digest');
        }
        await tester.pumpWidget(const SizedBox());
        await emit('done');
        return;
      }
      final name = config['fixture'] as String;
      if (!RegExp(r'^LF[0-9a-f]{8} ui-(before|after|missing) adb UI ')
          .hasMatch(name)) {
        throw StateError('Invalid fixture');
      }
      final record = SavedDevice.read(config);
      devices.saved[record.id] = record;
      devices.clientId = config['client'] as String;
      await binding.setSurfaceSize(const Size(800, 850));
      await tester.pumpWidget(MaterialApp(home: MediaPage(devices, record.id)));
      final music = find.widgetWithText(ChoiceChip, '音乐');
      await until(
        () =>
            music.evaluate().isNotEmpty &&
            find.byType(LinearProgressIndicator).evaluate().isEmpty,
      );
      await tester.tap(music);
      await emit('stage music');
      final row = find.widgetWithText(ListTile, name);
      await until(() => row.evaluate().isNotEmpty);
      await tester.ensureVisible(row);
      await tester.tap(
        find.descendant(
          of: row,
          matching: find.byType(PopupMenuButton<String>),
        ),
      );
      await until(() => find.text('从设备删除').evaluate().isNotEmpty);
      await tester.pump(const Duration(milliseconds: 350));
      await tester.tap(find.text('从设备删除'));
      final confirm = find.widgetWithText(TextButton, '删除');
      await until(() => confirm.evaluate().isNotEmpty);
      await tester.pump(const Duration(milliseconds: 350));
      await emit('stage confirmation');
      if (config['phase'] == 'ui-missing') {
        await emit('stale fixture');
        if (!await input.moveNext() || input.current != 'go') {
          throw StateError('Stale fixture missing');
        }
      }
      await tester.tap(confirm);
      await until(
        () =>
            find.byType(AlertDialog).evaluate().isEmpty &&
            find.byType(LinearProgressIndicator).evaluate().isEmpty,
      );
      final banner = find.ancestor(
        of: find.byIcon(Icons.refresh),
        matching: find.byType(ListTile),
      );
      if (config['phase'] == 'ui-missing') {
        await until(
          () => row.evaluate().isEmpty && banner.evaluate().isNotEmpty,
        );
      }
      final issue = banner.evaluate().isEmpty
          ? null
          : (tester.widget<ListTile>(banner).title as Text).data;
      final result = {
        'visibleAfter': row.evaluate().isNotEmpty,
        'message': issue,
      };
      switch (config['phase']) {
        case 'ui-before':
          expect(result['visibleAfter'], isTrue);
          expect(issue, '连接失败，请检查设备与局域网。');
        case 'ui-after':
          expect(result['visibleAfter'], isFalse);
          expect(issue, isNull);
        case 'ui-missing':
          expect(issue, '文件已不存在。');
      }
      await tester.pumpWidget(const SizedBox());
      await tester.pump(const Duration(milliseconds: 250));
      await emit('result ${jsonEncode(result)}');
    } catch (error) {
      await emit('failed ${error.runtimeType}');
      rethrow;
    } finally {
      devices.dispose();
      await sandbox.delete(recursive: true);
      FlutterSecureStorage.setMockInitialValues({});
    }
  });
}
