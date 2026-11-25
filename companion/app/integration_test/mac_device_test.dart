import 'dart:convert';
import 'dart:io';

import 'package:desktop_drop/desktop_drop.dart';
import 'package:flutter/material.dart';
import 'package:flutter_secure_storage/flutter_secure_storage.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:image/image.dart' as img;
import 'package:integration_test/integration_test.dart';
import 'package:thinkos_companion/detail.dart';
import 'package:thinkos_companion/main.dart' as app;

void main() {
  final binding = IntegrationTestWidgetsFlutterBinding.ensureInitialized();
  binding.framePolicy = LiveTestWidgetsFlutterBindingFramePolicy.fullyLive;
  final folder =
      Platform.environment['LINK_MAC_FIXTURES'] ??
      const String.fromEnvironment('LINK_MAC_FIXTURES');
  testWidgets(
    'Mac 伙伴通过 Wi-Fi 操作参考机',
    (tester) async {
      FlutterSecureStorage.setMockInitialValues({});
      await tester.pumpWidget(const app.MainApp());
      binding.framePolicy = LiveTestWidgetsFlutterBindingFramePolicy.benchmark;
      addTearDown(() {
        binding.framePolicy =
            LiveTestWidgetsFlutterBindingFramePolicy.fullyLive;
      });
      final frameOrigin = binding.currentSystemFrameTimeStamp;
      final clock = Stopwatch()..start();
      Future<void> frame([Duration delay = Duration.zero]) async {
        await tester.pumpBenchmark(frameOrigin + clock.elapsed);
        final end = clock.elapsed + delay;
        while (clock.elapsed < end) {
          await Future<void>.delayed(const Duration(milliseconds: 24));
          await tester.pumpBenchmark(frameOrigin + clock.elapsed);
        }
      }

      final run = Directory(folder);
      final label = 'LINK-MAC 真机验收';
      var seq = 0;
      Future<Map<String, dynamic>> device(
        String action, [
        String? value,
      ]) async {
        seq++;
        final file = File('${run.path}/$seq.request');
        final temp = File('${file.path}.new');
        await temp.writeAsString(
          jsonEncode({
            'action': action,
            'value': value,
            'at': DateTime.now().toUtc().toIso8601String(),
          }),
        );
        await temp.rename(file.path);
        final reply = File('${run.path}/$seq.reply');
        final end = DateTime.now().add(const Duration(seconds: 50));
        while (!await reply.exists()) {
          if (DateTime.now().isAfter(end)) fail('设备未完成 $action');
          await Future<void>.delayed(const Duration(milliseconds: 150));
        }
        final answer =
            jsonDecode(await reply.readAsString()) as Map<String, dynamic>;
        await reply.delete();
        expect(answer['ok'], true, reason: action);
        return answer;
      }

      Future<void> waitFor(Finder finder, {int seconds = 30}) async {
        await frame();
        final end = DateTime.now().add(Duration(seconds: seconds));
        while (finder.evaluate().isEmpty) {
          if (DateTime.now().isAfter(end)) fail('等待控件超时 $finder');
          await frame(const Duration(milliseconds: 150));
        }
      }

      Future<void> tap(Finder finder, {bool scroll = false}) async {
        if (scroll && finder.evaluate().isEmpty) {
          final vertical = find.byWidgetPredicate(
            (w) => w is Scrollable && w.axisDirection == AxisDirection.down,
          );
          for (var step = 0; step < 20 && finder.evaluate().isEmpty; step++) {
            await tester.drag(vertical.last, const Offset(0, -180));
            await frame(const Duration(milliseconds: 150));
          }
        }
        await waitFor(finder);
        await tester.ensureVisible(finder.first);
        await frame(const Duration(milliseconds: 250));
        await waitFor(finder.hitTestable());
        await tester.tap(finder.hitTestable().first);
        await frame(const Duration(milliseconds: 400));
      }

      Future<void> back() => tap(find.byType(BackButton).hitTestable().last);
      Finder nameField(String name) => find.byWidgetPredicate(
        (w) => w is TextField && w.decoration?.labelText == name,
      );
      Future<void> enter(Finder field, String value) async {
        await tap(field);
        tester.testTextInput.enterText(value);
        await frame();
      }

      Future<void> setName() => enter(nameField('伙伴名称'), label);
      tester.testTextInput.register();
      await frame();
      await device('ready');
      await waitFor(
        find.byWidgetPredicate(
          (w) => w is IconButton && w.tooltip == '添加设备' && w.onPressed != null,
        ),
        seconds: 20,
      );
      final opened = await device('openSas');
      await tap(find.text(opened['name'] as String));
      await setName();
      await tap(find.text('获取核对码'));
      final code = find.byWidgetPredicate(
        (w) =>
            w is SelectableText && RegExp(r'^[0-9]{6}$').hasMatch(w.data ?? ''),
      );
      await waitFor(code);
      await device('checkCode', tester.widget<SelectableText>(code).data);
      await tap(find.text('一致'));
      await device('approve');
      await waitFor(find.text('已连接'));
      await device('sasPaired');
      await tap(find.byTooltip('解除配对'));
      await tap(find.widgetWithText(TextButton, '解除配对'));
      await waitFor(find.byTooltip('添加设备'));
      final pairing = await device('openQr');
      await tap(find.byTooltip('添加设备'));
      await tap(find.text('二维码'));
      await enter(nameField('二维码内容'), pairing['uri'] as String);
      await setName();
      await tap(find.widgetWithText(FilledButton, '配对'));
      await waitFor(find.text('已连接'));
      await device('qrPaired');

      await device('startMedia');
      await tap(find.byTooltip('暂停'), scroll: true);
      await waitFor(find.byTooltip('播放'));
      await device('paused');
      await tap(find.byTooltip('播放'));
      await waitFor(find.byTooltip('暂停'));
      await device('stopMedia');

      await tap(find.text('设置'));
      await tap(find.text('系统设置'));
      await tap(find.text('位置与单位'), scroll: true);
      await tap(find.text('单位制'), scroll: true);
      await tap(find.text('英制（°F）'));
      await waitFor(find.text('英制（°F）'));
      await device('unitsChanged');
      final unit = find.widgetWithText(ListTile, '单位制');
      await tap(find.descendant(of: unit, matching: find.byTooltip('恢复默认')));
      await waitFor(find.text('公制（°C）'));
      await device('unitsRestored');
      await back();
      await back();

      await tap(find.text('布局'));
      await waitFor(find.text('翻页顺序'));
      final tile = find.byKey(const ValueKey('tiles.apps'));
      await tap(
        find.descendant(of: tile, matching: find.byTooltip('移出翻页')),
        scroll: true,
      );
      await device('layoutChanged');
      await tap(find.text('恢复默认布局'), scroll: true);
      await tap(find.widgetWithText(FilledButton, '恢复'));
      await device('layoutRestored');
      await back();

      await tap(find.text('媒体库、传输与相册'));
      await tap(find.text('传输与相册'));
      final name = 'link-mac-${DateTime.now().microsecondsSinceEpoch}.jpg';
      final fixture = File('${run.path}/$name');
      await fixture.writeAsBytes(
        img.encodeJpg(img.Image(width: 64, height: 48)),
      );
      await device('photoStart', name);
      final drop = tester.widget<DropTarget>(find.byType(DropTarget));
      drop.onDragDone!(
        DropDoneDetails(
          files: [DropItemFile(fixture.path)],
          localPosition: Offset.zero,
          globalPosition: Offset.zero,
        ),
      );
      await waitFor(find.text('已完成'), seconds: 45);
      await tap(find.text('媒体库'));
      final photo = find.widgetWithText(ListTile, name);
      await waitFor(photo);
      await device('photoPresent', name);
      await tap(
        find.descendant(
          of: photo,
          matching: find.byType(PopupMenuButton<String>),
        ),
      );
      await tap(find.text('从设备删除'));
      await tap(find.widgetWithText(TextButton, '删除'));
      await device('photoRemoved', name);
      await back();

      final detail = tester.widget<DevicePage>(find.byType(DevicePage));
      bool advertised() => detail.devices.nearby.any(
        (record) =>
            record.idPrefix.isNotEmpty && detail.id.startsWith(record.idPrefix),
      );
      expect(advertised(), isTrue);
      DateTime? withdrawn;
      void observed() {
        if (!advertised()) withdrawn ??= DateTime.now().toUtc();
      }

      detail.devices.addListener(observed);
      addTearDown(() => detail.devices.removeListener(observed));
      await device('remove');
      await waitFor(find.text('重新配对'));
      await device('repairVisible');
      expect(detail.devices.saved[detail.id]?.revoked, isTrue);
      final deadline = clock.elapsed + const Duration(seconds: 40);
      while (withdrawn == null && clock.elapsed < deadline) {
        await frame(const Duration(milliseconds: 100));
      }
      expect(withdrawn, isNotNull);
      await device('withdrawn', withdrawn!.toIso8601String());
      final savedRow = find.widgetWithText(ListTile, '此伙伴的配对已失效，请重新配对。');
      if (savedRow.evaluate().isEmpty) {
        await back();
        await waitFor(savedRow);
        await tap(savedRow);
        await waitFor(find.text('重新配对'));
      } else {
        expect(savedRow, findsOneWidget);
      }
      await tap(find.byTooltip('解除配对'));
      await tap(find.widgetWithText(TextButton, '解除配对'));
      await waitFor(find.text('尚未发现可添加的设备'));
      expect(find.text('已配对'), findsNothing);
      await device('done');
    },
    skip: folder.isEmpty,
    timeout: const Timeout(Duration(minutes: 17)),
  );
}
