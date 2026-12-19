import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:thinkos_companion/devices.dart';
import 'package:thinkos_companion/home.dart';
import 'package:thinkos_companion/web_home.dart' as web;
import 'package:thinkos_link/thinkos_link.dart';

class FixtureDevices extends Devices {
  static const address = LinkAddress('127.0.0.1', 8766);
  static final device = SavedDevice(
    'a' * 32,
    '客厅',
    'b' * 64,
    'fixture',
    address,
  );
  int searches = 0;

  @override
  Future<void> start() async {
    ready = true;
    saved[device.id] = device;
    summaries[device.id] = '离线';
    nearby = [
      Nearby('客厅', 'a' * 16, address),
      Nearby('书房', 'c' * 16, const LinkAddress('127.0.0.1', 8767)),
      Nearby('书房', 'c' * 16, const LinkAddress('::1', 8767)),
    ];
  }

  @override
  Future<void> refresh() async {
    searches++;
    notifyListeners();
  }

  @override
  Future<ThinkosLink> connect(SavedDevice item) async =>
      throw const LinkProblem('certificate_changed');
}

void main() {
  for (final width in [360.0, 960.0]) {
    testWidgets(
      'device list, discovery, trust failure and re-pair at width $width',
      (tester) async {
        tester.view.devicePixelRatio = 1;
        tester.view.physicalSize = Size(width, 760);
        addTearDown(tester.view.resetPhysicalSize);
        addTearDown(tester.view.resetDevicePixelRatio);
        final devices = FixtureDevices();
        await tester.pumpWidget(
          MaterialApp(home: CompanionHome(devices: devices)),
        );
        expect(find.text('客厅'), findsOneWidget);
        expect(find.text('书房'), findsOneWidget);
        await tester.tap(find.byTooltip('刷新'));
        await tester.pump();
        expect(devices.searches, 1);
        await tester.tap(find.text('客厅'));
        await tester.pumpAndSettle();
        expect(find.text('设备身份已变更，请在设备旁重新配对。'), findsOneWidget);
        await tester.tap(find.text('重新配对'));
        await tester.pumpAndSettle();
        expect(find.text('127.0.0.1:8766'), findsOneWidget);
        for (final option in ['二维码', '输入地址', '核对六位码']) {
          await tester.tap(find.text(option));
          await tester.pumpAndSettle();
          expect(find.text(option == '二维码' ? '二维码内容' : '设备地址'), findsOneWidget);
        }
        await tester.pageBack();
        await tester.pumpAndSettle();
        if (width < 760) {
          await tester.tap(find.byType(BackButton));
          await tester.pumpAndSettle();
        }
        expect(find.text('书房'), findsOneWidget);
        await tester.pumpWidget(const SizedBox());
        devices.dispose();
      },
    );
  }

  testWidgets('web entry directs pairing to the native apps', (tester) async {
    await tester.pumpWidget(const MaterialApp(home: web.CompanionHome()));
    expect(find.textContaining('手机或电脑'), findsOneWidget);
    expect(find.byType(TextField), findsNothing);
  });
}
