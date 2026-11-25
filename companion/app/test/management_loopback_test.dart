import 'dart:io';

import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:integration_test/integration_test.dart';
import 'package:thinkos_link/thinkos_link.dart';

import '../integration_test/management_devices_test.dart' as management;

void main() {
  if (Platform.environment['LINK_MANAGEMENT_LOOPBACK'] == '1') {
    IntegrationTestWidgetsFlutterBinding.ensureInitialized();
    TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger
        .setMockMethodCallHandler(
          const MethodChannel('thinkos/link-browse'),
          (_) async => null,
        );
  }
  management.managementDevicesTest(
    seedLoopback: (source) async {
      final system = await source.settingsPage('system');
      await source.changeSettings('system', system.rev, {
        'display.orientation': 'portrait',
        'units.system': 'imperial',
      });
      final clock = await source.settingsPage('clock');
      await source.changeSettings('clock', clock.rev, {'seconds': true});
    },
  );
}
