import 'dart:io';

import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:thinkos_companion/devices.dart';
import 'package:thinkos_companion/home.dart';
import 'package:thinkos_companion/mac_discovery.dart';

class _BrowsingDevices extends Devices {
  @override
  Future<void> start() async {
    ready = true;
    await refresh();
  }
}

void main() {
  testWidgets('本地网络权限受限与附近没有设备分别显示，重新允许后继续发现', (tester) async {
    final messenger = tester.binding.defaultBinaryMessenger;
    late MockStreamHandlerEventSink events;
    messenger.setMockStreamHandler(
      MacLinkDiscovery.channel,
      MockStreamHandler.inline(
        onListen: (_, sink) {
          events = sink;
        },
      ),
    );
    final devices = _BrowsingDevices();
    await tester.pumpWidget(MaterialApp(home: CompanionHome(devices: devices)));
    await tester.pump();
    events.success({'state': 'denied'});
    await tester.pump();
    expect(find.text(MacLinkDiscovery.denied), findsOneWidget);
    expect(find.text('尚未发现可添加的设备'), findsNothing);
    events.success({'state': 'ready', 'services': []});
    await tester.pump();
    expect(find.text(MacLinkDiscovery.denied), findsNothing);
    expect(find.text('尚未发现可添加的设备'), findsOneWidget);
    await tester.pumpWidget(const SizedBox());
    devices.dispose();
    await tester.pump();
    messenger.setMockStreamHandler(MacLinkDiscovery.channel, null);
  }, skip: !Platform.isMacOS);
}
