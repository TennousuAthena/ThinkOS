import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'package:thinkos_link/thinkos_link.dart';

Future<void> main(List<String> args) async {
  final input = StreamIterator(
    stdin.transform(utf8.decoder).transform(const LineSplitter()),
  );
  ThinkosLink? peer;
  final evidence = <String, Object?>{};
  final directory = Directory(args.single);
  Future<void> record() =>
      File('${directory.path}/device-api.json')
          .writeAsString(const JsonEncoder.withIndent('  ').convert(evidence));
  void expect(bool value, String point) {
    if (!value) throw StateError(point);
  }

  Future<void> fault(
    Future<dynamic> Function() run,
    int status,
    String code,
  ) async {
    try {
      await run();
    } on LinkProblem catch (error) {
      expect(error.status == status && error.code == code, '$status $code');
      return;
    }
    throw StateError('Expected $code');
  }

  try {
    stdout.writeln('LOCAL qr');
    if (!await input.moveNext().timeout(const Duration(seconds: 40)))
      throw StateError('Missing pairing window');
    final qr = LinkQr.parse(input.current);
    final link = ThinkosLink(
      qr.addresses.first,
      expectedFingerprint: qr.fingerprint,
    );
    peer = link;
    await link.hello(expectedId: qr.deviceId);
    final grant = await link.pairQr(qr, newClientId(), 'P4 验收', 'macos');
    final device = await link.device();
    expect(
      device.features.toSet().containsAll([
        'plugins',
        'update',
        'diagnostics',
        'backup',
      ]),
      'features',
    );
    final items = await link.plugins(language: 'zh-Hans');
    final catalog = await link.pluginCatalog(language: 'zh-Hans');
    evidence.addAll({
      'features': device.features,
      'plugins': items.items.length,
      'catalogConfigured': catalog.configured,
      'catalogTotal': catalog.total,
      'catalogError': catalog.error,
    });
    final rawUpdate = await link.updateStatus();
    evidence['update'] = {
      for (final key in [
        'phase',
        'current_version',
        'channel',
        'can_check',
        'can_download',
      ])
        key: rawUpdate[key],
    };
    for (final route in [
      'update/install',
      'power/reboot',
      'power/shutdown',
      'plugins/settings/disable',
      'plugins/settings/push',
    ]) {
      expect(
        (await link.transport.request(
              'POST',
              route,
              token: link.token,
            )).status ==
            404,
        route,
      );
    }
    if (rawUpdate['can_check'] == true) {
      await link.requestUpdate(download: false);
    } else {
      await fault(
        () => link.requestUpdate(download: false),
        409,
        'not_applicable',
      );
    }
    if (rawUpdate['can_download'] == false)
      await fault(
        () => link.requestUpdate(download: true),
        409,
        'not_applicable',
      );
    await fault(() => link.removePlugin('settings'), 409, 'not_removable');
    for (final key in ['repo', 'tier', 'commit', 'permissions']) {
      final partial = <String, Object?>{
        'repo': 'test/probe',
        'tier': 'reviewed',
        'commit': '0' * 40,
        'permissions': <String>[],
      }..remove(key);
      final response = await link.transport.request(
        'POST',
        'plugins/p4-test/install',
        token: link.token,
        body: {'consent': partial},
      );
      expect(
        response.status == 400 &&
            jsonDecode(utf8.decode(response.bytes))['error']['code'] ==
                'invalid_args',
        'missing consent $key',
      );
    }
    final diagnostics = await link.diagnostics(logs: true),
        text = jsonEncode(diagnostics);
    final original = jsonDecode(
      await File('${directory.path}/device-before.json').readAsString(),
    ) as Map;
    final system = Map<String, Object?>.from(
      original['settings']['system'] as Map,
    );
    for (final private in [
      grant.token,
      system['location.name'],
      system['location.search_url'],
      system['plugins.mirror'],
    ]) {
      if (private is String && private.isNotEmpty)
        expect(!text.contains(private), 'diagnostic privacy');
    }
    expect(
      utf8.encode(text).length <= LinkLimits.diagnosticsBytes,
      'diagnostic size',
    );
    evidence['diagnosticBytes'] = utf8.encode(text).length;
    final backup = await link.backup();
    final sys = (backup['settings'] as Map)['system'] as Map;
    expect(
      !sys.keys.any(
            (key) =>
                RegExp(r'^(location|link|onboarding).').hasMatch(key as String),
          ) &&
          !jsonEncode(backup).contains(grant.token),
      'backup privacy',
    );
    final devicePage = await link.settingsPage('system');
    final current = devicePage.fields.firstWhere(
      (field) => field['key'] == 'units.system',
    )['value'];
    Map<String, Object?> sample(Object? value) => {
      'format': 'thinkos-backup',
      'version': 1,
      'model': 'other-model',
      'api': 15,
      'settings': {
        'system': {'units.system': value},
        'plugins': <String, Object?>{},
      },
      'plugins': <Object?>[],
    };
    final restore = sample(current),
        change = sample(current == 'metric' ? 'imperial' : 'metric');
    final before = await link.previewRestore(change);
    expect(before.settings.changes.length == 1, 'one setting in plan');
    try {
      await link.applyRestore(before.planId, change);
      await fault(
        () => link.applyRestore(before.planId, change),
        409,
        'plan_changed',
      );
    } finally {
      final plan = await link.previewRestore(restore);
      await link.applyRestore(plan.planId, restore);
    }
    final invalid = sample(current)
      ..['settings'] = {
        'system': {
          'p4.unknown': true,
          'units.system': current == 'metric' ? 'imperial' : 'metric',
        },
        'plugins': {},
      };
    final refused = await link.previewRestore(invalid);
    expect(
      refused.settings.rejected.any((item) => item.key == 'p4.unknown'),
      'unknown key',
    );
    await link.applyRestore(refused.planId, invalid);
    final end = await link.settingsPage('system');
    expect(
      end.fields.firstWhere(
            (field) => field['key'] == 'units.system',
          )['value'] ==
          current,
      'scope atomicity',
    );
    evidence['passed'] = [
      'owner features',
      'signed catalog projection',
      'unimplemented routes 404',
      'optional update admission',
      'four incomplete consents 400',
      'credential and location redaction',
      'backup exclusions',
      'round trip',
      'stale plan 409',
      'scope atomicity',
    ];
    stdout.writeln('PASS management, diagnostics and restore');
  } finally {
    if (peer?.token != null) await peer!.remove('self');
    peer?.close();
    await input.cancel();
    await record();
  }
}
