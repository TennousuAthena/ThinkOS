import 'dart:async';
import 'dart:convert';
import 'dart:io';
import 'dart:math' as math;
import 'dart:typed_data';

import 'package:file_selector/file_selector.dart';
import 'package:flutter/material.dart';
import 'package:flutter_secure_storage/flutter_secure_storage.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:integration_test/integration_test.dart';
import 'package:thinkos_companion/backup_panel.dart';
import 'package:thinkos_companion/detail.dart';
import 'package:thinkos_companion/devices.dart';
import 'package:thinkos_companion/home.dart';
import 'package:thinkos_companion/management_files.dart';
import 'package:thinkos_companion/management_page.dart';
import 'package:thinkos_companion/media_page.dart' show formatBytes;
import 'package:thinkos_companion/plugin_consent.dart' show pluginLanguage;
import 'package:thinkos_link/thinkos_link.dart';

typedef _Peer = ({ThinkosLink link, LinkDevice info});
const _screen = Size(800, 600);
Finder _key(String key) => find.byKey(ValueKey(key));
bool _present(Finder finder) => finder.evaluate().isNotEmpty;
bool _same(Object? left, Object? right) => equals(left).matches(right, {});

IOSink _output = stdout;

Future<void> _report(String event) async {
  _output.writeln('\nP4 $event');
  await _output.flush();
}

class _Fault implements Exception {
  _Fault(this.type, this.location, this.testLine);
  final String type, location, testLine;

  static const _dartFile = r'([a-z][a-z0-9_]{0,63}\.dart)';
  static const _line = r'([1-9]\d{0,5})(?=[:)\s]|$)';
  static const _package =
      r'package:(?:flutter|flutter_test|integration_test|thinkos_companion|thinkos_link)/(?:[a-z0-9_]+/)*';
  static final _source = RegExp(
    '$_package$_dartFile'
    r'(?::|\s+)'
    '$_line',
  );
  static final _test = RegExp(
    r'(?:^|[/\\])(management_devices_test\.dart)(?::|\s+)'
    '$_line',
  );
  static final _assertion = RegExp(
    "^'$_package$_dartFile': Failed assertion: line $_line",
  );

  static _Fault record(String origin, Object error, StackTrace? stack) {
    final frames = <String>{};
    var testLine = '0';
    for (final line in const LineSplitter().convert(stack?.toString() ?? '')) {
      final caller = _test.firstMatch(line);
      if (caller != null && testLine == '0') testLine = caller[2]!;
      final frame = caller ?? _source.firstMatch(line);
      if (frame != null && frames.length < 5) {
        frames.add('${frame[1]}:${frame[2]}');
      }
    }
    final assertion = error is AssertionError && error is! FlutterError
        ? _assertion.firstMatch(error.toString())
        : null;
    final fault = error is _Fault
        ? error
        : _Fault(
            switch (error) {
              FlutterError() => 'FlutterError',
              AssertionError() => 'AssertionError',
              TestFailure() => 'TestFailure',
              TimeoutException() => 'TimeoutException',
              LinkProblem() => 'LinkProblem',
              SocketException() => 'SocketException',
              FormatException() => 'FormatException',
              StateError() => 'StateError',
              TypeError() => 'TypeError',
              _ => 'Exception',
            },
            assertion == null
                ? frames.firstOrNull ?? 'unavailable:0'
                : '${assertion[1]}:${assertion[2]}',
            testLine,
          );
    _output.writeln('\nP4 fault $origin $fault');
    for (final (index, location) in frames.indexed) {
      _output.writeln('P4 frame ${index + 1} $location');
    }
    return fault;
  }

  @override
  String toString() => '$type $location $testLine';
}

Future<Map<String, Object?>> _request(
  StreamIterator<String> input,
  String action,
) async {
  await _report(action);
  if (!await input.moveNext().timeout(const Duration(seconds: 75)) ||
      input.current.length > 8192) {
    throw StateError('Invalid host reply');
  }
  return jsonDecode(input.current) as Map<String, Object?>;
}

class _BackupFiles extends ManagementFiles {
  Uint8List? exported;
  late Uint8List selected;

  @override
  Future<bool> save(String name, Map<String, Object?> document) async {
    if (name != 'thinkos-backup.json') throw StateError('Unexpected export');
    selected = exported = utf8.encode(jsonEncode(document));
    return true;
  }

  @override
  Future<Map<String, Object?>?> openBackup() {
    return ManagementFiles.readBackup(
      XFile.fromData(selected, mimeType: 'application/json'),
    );
  }
}

class _Ui {
  _Ui(this.tester);
  final WidgetTester tester;
  final clock = Stopwatch()..start();

  Future<void> frame() => tester.pump(const Duration(milliseconds: 40));

  Future<void> until(
    FutureOr<bool> Function() ready,
    String description,
  ) async {
    final end = clock.elapsed + const Duration(seconds: 50);
    while (!await ready()) {
      if (clock.elapsed >= end) {
        throw TestFailure('Timed out waiting for $description');
      }
      await frame();
    }
  }

  Future<void> show(Finder target, {Finder? panel}) async {
    if (panel != null && !_present(target)) {
      final scroll = find.descendant(
        of: panel,
        matching: find.byWidgetPredicate(
          (widget) =>
              widget is Scrollable &&
              widget.axisDirection == AxisDirection.down,
        ),
      );
      await until(() => _present(scroll), 'the scrollable panel');
      final state = tester.state<ScrollableState>(scroll.first);
      final end = clock.elapsed + const Duration(seconds: 20);
      state.position.jumpTo(state.position.minScrollExtent);
      while (!_present(target) && clock.elapsed < end) {
        await frame();
        if (_present(target)) break;
        final pos = state.position;
        pos.jumpTo(
          pos.extentAfter < 1
              ? pos.minScrollExtent
              : math.min(
                  pos.maxScrollExtent,
                  pos.pixels + pos.viewportDimension * .65,
                ),
        );
      }
    }
    await until(() => target.evaluate().length == 1, 'the requested control');
    await tester.ensureVisible(target);
    await frame();
  }

  Future<void> tap(Finder target, {Finder? panel}) async {
    await show(target, panel: panel);
    await until(
      () => _present(target.hitTestable()),
      'an accessible tap target',
    );
    await tester.tap(target);
    await frame();
  }

  Future<void> back() async {
    await tap(find.byType(BackButton));
    await until(
      () => !_present(find.byType(ManagementPage)),
      'the device list',
    );
  }

  Finder badge(_Peer peer) => _key('update-badge-${peer.info.deviceId}');

  Finder row(_Peer peer) =>
      find.ancestor(of: badge(peer), matching: find.byType(ListTile));

  Finder updatePage(_Peer peer) => find.byWidgetPredicate(
    (widget) =>
        widget is ManagementPage &&
        widget.section == ManagementSection.update &&
        widget.id == peer.info.deviceId,
  );

  Future<void> overview(List<_Peer> peers) async {
    final statuses = await Future.wait(
      peers.map((peer) => peer.link.updateStatus()),
    );
    bool allVisible() {
      for (final (index, peer) in peers.indexed) {
        final tile = row(peer), chip = badge(peer);
        final version = find.descendant(
          of: tile,
          matching: find.byWidgetPredicate(
            (widget) =>
                widget is Text &&
                (widget.data ?? '')
                    .split(' · ')
                    .contains(peer.info.apk.version),
          ),
        );
        final phase = find.descendant(
          of: chip,
          matching: find.text(updatePhase(statuses[index]['phase'])),
        );
        final name = find.descendant(
          of: tile,
          matching: find.text(peer.info.name),
        );
        if (!_present(version) ||
            !_present(phase) ||
            !_present(name) ||
            !_present(chip.hitTestable())) {
          return false;
        }
        final bounds = tester.getRect(tile);
        if (bounds.top < 0 ||
            bounds.bottom > _screen.height ||
            bounds.left < 0 ||
            bounds.right > _screen.width) {
          return false;
        }
      }
      return true;
    }

    await until(
      allVisible,
      'all three live versions and update states in one viewport',
    );
  }

  Future<void> backupPage(_Peer peer) async {
    await tap(
      find.descendant(of: row(peer), matching: find.text(peer.info.name)),
    );
    final detail = find.byWidgetPredicate(
      (widget) => widget is DevicePage && widget.id == peer.info.deviceId,
    );
    final entry = _key('management-backup');
    await show(entry, panel: detail);
    await until(
      () => tester.widget<ListTile>(entry).onTap != null,
      'the connected device',
    );
    await tap(entry);
    await until(() => _present(find.byType(BackupPanel)), 'the backup page');
    expect(
      tester.widget<ManagementPage>(find.byType(ManagementPage)).id,
      peer.info.deviceId,
    );
  }
}

Future<_Peer> _pair(
  Map<String, Object?> reply,
  Devices devices,
  String label,
  List<ThinkosLink> owned, {
  required bool simulator,
}) async {
  final qr = LinkQr.parse(reply['qr'] as String);
  if (simulator) {
    expect(
      qr.deviceId == reply['id'] &&
          qr.addresses.every(
            (address) =>
                InternetAddress.tryParse(address.host)?.isLoopback == true,
          ),
      isTrue,
    );
  }
  for (final address in qr.addresses) {
    final link = ThinkosLink(address, expectedFingerprint: qr.fingerprint);
    try {
      await link.hello(expectedId: qr.deviceId);
    } catch (_) {
      link.close();
      continue;
    }
    owned.add(link);
    final grant = await link.pairQr(qr, devices.clientId, label, 'macos');
    await devices.remember(link, grant);
    final info = await link.device();
    expect(info.deviceId == qr.deviceId && grant.role == 'owner', isTrue);
    expect(
      info.features.toSet().containsAll({'update', 'backup', 'plugins'}),
      isTrue,
    );
    return (link: link, info: info);
  }
  throw TestFailure('The pinned device could not be reached');
}

Future<Map<String, Object?>> _physicalWindow(
  StreamIterator<String> input,
  Map<String, Object?> first,
) async {
  final qr = LinkQr.parse(first['qr'] as String);
  final clock = Stopwatch()..start();
  var announced = false;
  while (clock.elapsed < const Duration(minutes: 10)) {
    for (final address in qr.addresses) {
      final probe = ThinkosLink(address, expectedFingerprint: qr.fingerprint);
      try {
        final hello = await probe.hello(expectedId: qr.deviceId);
        if (hello.pairing.open) return first;
        final fresh = await _request(input, 'renew-physical');
        final renewed = LinkQr.parse(fresh['qr'] as String);
        expect(
          renewed.deviceId == qr.deviceId &&
              renewed.fingerprint == qr.fingerprint,
          isTrue,
        );
        return fresh;
      } on SocketException {
        continue;
      } on TimeoutException {
        continue;
      } finally {
        probe.close();
      }
    }
    if (!announced) {
      await _report('waiting-local-network');
      announced = true;
    }
    await Future<void>.delayed(const Duration(seconds: 2));
  }
  throw TestFailure('Local network access timed out');
}

Future<void> _updates(_Ui ui, List<_Peer> peers) async {
  await _report('overview');
  await ui.overview(peers);
  final phases = <String, String>{};
  await _report('check');
  for (final (index, peer) in peers.indexed) {
    final others = peers.skip(1).where((item) => item != peer).toList();
    final untouched = await Future.wait(
      others.map((item) => item.link.updateStatus()),
    );
    await ui.tap(ui.badge(peer));
    final panel = ui.updatePage(peer);
    Finder inPage(Finder control) =>
        find.descendant(of: panel, matching: control);
    final check = inPage(_key('update-check'));
    final download = inPage(_key('update-download'));
    await ui.until(() => _present(panel), 'the selected update page');
    final status = await peer.link.updateStatus();
    await ui.show(
      inPage(
        find.text(
          '当前版本 ${status['current_version']} (${status['current_code']}) · 通道 ${status['channel']}',
        ),
      ),
      panel: panel,
    );
    await ui.show(check, panel: panel);
    bool enabled(Finder button) =>
        ui.tester.widget<FilledButton>(button).onPressed != null;
    expect(enabled(check), status['can_check']);
    expect(enabled(download), status['can_download']);
    if (index != 0) {
      expect(status['phase'], 'idle');
      expect(enabled(check), isTrue);
      await ui.tap(check, panel: panel);
      late Map<String, Object?> result;
      await ui.until(() async {
        result = await peer.link.updateStatus();
        return result['phase'] == 'up_to_date' ||
            result['phase'] == 'available';
      }, 'the selected simulator to finish checking');
      final phase = result['phase'] as String;
      expect(result['can_download'], phase == 'available');
      phases[peer.info.deviceId] = phase;
      await _report('sim${index - 1} $phase');
      await ui.show(
        inPage(find.text(updatePhase(result['phase']))),
        panel: panel,
      );
      await ui.show(download, panel: panel);
      await ui.until(
        () => enabled(download) == result['can_download'],
        'the device download action',
      );
    }
    for (final (otherIndex, other) in others.indexed) {
      expect(
        _same(untouched[otherIndex], await other.link.updateStatus()),
        isTrue,
      );
    }
    await ui.back();
    await ui.overview(peers);
  }

  await _report('download');
  expect(phases.values, unorderedEquals(['available', 'up_to_date']));
  final simulators = peers.skip(1);
  final target = simulators.singleWhere(
    (peer) => phases[peer.info.deviceId] == 'available',
  );
  final other = simulators.singleWhere(
    (peer) => phases[peer.info.deviceId] == 'up_to_date',
  );
  final untouched = await other.link.updateStatus();
  expect(untouched['phase'], 'up_to_date');
  await ui.tap(ui.badge(target));
  final panel = ui.updatePage(target);
  Finder inPage(Finder control) =>
      find.descendant(of: panel, matching: control);
  final download = inPage(_key('update-download'));
  await ui.show(download, panel: panel);
  final pending = await target.link.updateStatus();
  final size = pending['size'] as int;
  expect((pending['phase'], pending['can_download']), ('available', true));
  expect(size, greaterThan(0));
  await ui.show(
    inPage(find.text('${formatBytes(0)} / ${formatBytes(size)}')),
    panel: panel,
  );
  await ui.tap(download, panel: panel);
  await ui.show(inPage(find.text('新版已下载，请在设备上安装，或等安静时段自动安装。')), panel: panel);
  final ready = await target.link.updateStatus();
  expect(
    (ready['phase'], ready['downloaded'], ready['size']),
    ('ready', size, size),
  );
  await ui.show(
    inPage(find.text('${formatBytes(size)} / ${formatBytes(size)}')),
    panel: panel,
  );
  expect(
    ui.tester
        .widget<LinearProgressIndicator>(
          inPage(find.byType(LinearProgressIndicator)),
        )
        .value,
    1,
  );
  await ui.show(download, panel: panel);
  expect(ui.tester.widget<FilledButton>(download).onPressed, isNull);
  expect(_same(untouched, await other.link.updateStatus()), isTrue);
  await ui.back();
  await ui.overview(peers);
}

Map<String, Object?>? _portableDeck(
  LinkDeckConfig? source,
  LinkDeckDescription target,
) {
  if (source == null) return null;
  final pages = {for (final page in target.pages) page.key: page};
  final sourceRoles = source.roles?.toJson() ?? const <String, Object?>{};
  final roles = {
    for (final role in sourceRoles.entries)
      if (pages[role.value]?.roles.contains(role.key) == true)
        role.key: role.value,
  };
  final home = roles['home'] ?? target.defaults.roles.home;
  final hidden = (source.hidden ?? <String>[])
      .where((key) => key != home && pages.containsKey(key))
      .toSet();
  return {
    if (source.order case final order?)
      'order': order
          .where((key) => pages.containsKey(key) && !hidden.contains(key))
          .toSet()
          .toList(),
    if (source.hidden != null) 'hidden': hidden.toList(),
    if (source.roles != null) 'roles': roles,
  };
}

Map<String, Map<String, Object?>> _scopes(LinkBackup backup) => {
  'system': Map.of(backup.settings.system),
  for (final entry in backup.settings.plugins.entries)
    entry.key: Map.of(entry.value as Map<String, Object?>),
};

Map<String, Object?> _untouched(
  Map<String, Object?> snapshot,
  LinkRestorePlan plan,
) {
  final scopes = _scopes(LinkBackup.fromJson(snapshot));
  for (final change in plan.settings.changes) {
    scopes[change.scope]?.remove(change.key);
  }
  scopes.removeWhere((_, values) => values.isEmpty);
  return {...snapshot, 'settings': scopes, if (plan.deck.change) 'deck': null};
}

Future<void> _seedTarget(
  ThinkosLink link,
  Object? units,
  Object? layout,
) async {
  final system = await link.settingsPage('system');
  final seeded = await link.changeSettings('system', system.rev, {
    'units.system': units == 'metric' ? 'imperial' : 'metric',
    'units.wind': 'kn',
  });
  await link.selectPlace(
    seeded.rev,
    const LinkPlaceSelection(
      manual: {
        'name': 'P4 synthetic target',
        'latitude': 0.25,
        'longitude': -0.25,
        'timezone': '',
      },
    ),
  );
  if (_same((await link.backup())['deck'], layout)) {
    final deck = await link.deck();
    if (layout == null) {
      final hidden = deck.order.firstWhere((key) => key != deck.roles.home);
      await link.putDeck(deck.rev, LinkDeckConfig(hidden: [hidden]));
    } else {
      await link.resetDeck(deck.rev);
    }
  }
}

Future<void> _restoreOriginal(
  _Ui ui,
  _Peer target,
  Map<String, Object?> document,
) async {
  await _report('original-preview');
  final supplied = _scopes(LinkBackup.fromJson(document));
  final link = target.link;
  final before = await link.backup(location: true);
  expect(
    _scopes(LinkBackup.fromJson(before))['system']!['location.name'] ==
        'P4 synthetic target',
    isTrue,
  );
  final plan = await link.previewRestore(document);
  final changes = plan.settings.changes, rejected = plan.settings.rejected;
  final written = changes.map((change) => change.scope).toSet();
  final refused = rejected.map((issue) => issue.scope).toSet();
  expect(written.intersection(refused).isEmpty, isTrue);
  expect(refused.every(supplied.containsKey), isTrue);
  for (final change in changes) {
    expect(supplied[change.scope]?.containsKey(change.key), isTrue);
  }
  expect(
    plan.deck.change,
    plan.deck.problems.isEmpty && !_same(before['deck'], document['deck']),
  );

  final panel = find.byType(BackupPanel);
  await ui.tap(_key('restore-preview'), panel: panel);
  await ui.show(find.text('恢复预览'), panel: panel);
  await ui.show(
    find.text('来源型号 ${document['model']} · 保留设备当前地点'),
    panel: panel,
  );
  for (final change in changes) {
    await ui.show(find.text('${change.scope} · ${change.key}'), panel: panel);
  }
  for (final issue in rejected) {
    await ui.show(find.text('${issue.scope} · ${issue.key}'), panel: panel);
  }
  await ui.show(
    !plan.deck.change
        ? find.text('保留设备当前布局')
        : document['deck'] == null
        ? find.text('恢复出厂布局')
        : find.textContaining('采用备份布局'),
    panel: panel,
  );
  expect(_same(before, await link.backup(location: true)), isTrue);

  await _report('original-restore');
  final apply = _key('restore-apply');
  await ui.show(apply, panel: panel);
  expect(ui.tester.widget<FilledButton>(apply).onPressed, isNotNull);
  await ui.tap(apply, panel: panel);
  await ui.show(find.text('恢复结果'), panel: panel);
  final receipt = [
    '恢复完成',
    '已写入的设置范围：${written.isEmpty ? '无' : written.join('、')}',
    if (plan.deck.change) '已写入布局',
  ].join('\n');
  await ui.show(find.text(receipt), panel: panel);
  final after = await link.backup(location: true);
  expect(_same(_untouched(before, plan), _untouched(after, plan)), isTrue);
  expect(
    _same(after['deck'], plan.deck.change ? document['deck'] : before['deck']),
    isTrue,
  );
  final actual = _scopes(LinkBackup.fromJson(after));
  for (final scope in supplied.entries) {
    if (refused.contains(scope.key) || scope.value.isEmpty) continue;
    final page = await link.settingsPage(scope.key);
    final values = {
      for (final field in page.fields)
        if ((field['scope'] ?? scope.key) == scope.key)
          field['key']: field['value'],
      ...?actual[scope.key],
    };
    for (final field in scope.value.entries) {
      expect(
        values.containsKey(field.key) && _same(values[field.key], field.value),
        isTrue,
      );
    }
  }
  final again = await link.previewRestore(document);
  expect(again.settings.changes.isEmpty && !again.deck.change, isTrue);
  expect(
    _same(
      rejected.map((issue) => issue.toJson()).toList(),
      again.settings.rejected.map((issue) => issue.toJson()).toList(),
    ),
    isTrue,
  );
  final refusedKeys = refused.fold(
    0,
    (count, scope) => count + supplied[scope]!.length,
  );
  await _report(
    'original scopes ${written.length}/${refused.length} keys ${changes.length}/$refusedKeys layout ${plan.deck.change ? 1 : 0}/${plan.deck.problems.isEmpty ? 0 : 1}',
  );
}

Future<void> _backup(_Ui ui, _BackupFiles files, List<_Peer> peers) async {
  await _report('export');
  final source = peers.first;
  final target = peers
      .skip(1)
      .firstWhere((peer) => peer.info.model != source.info.model);
  final other = peers.skip(1).singleWhere((peer) => peer != target);
  final otherBefore = await other.link.backup();
  await ui.backupPage(source);
  final panelRoute = ModalRoute.of(
    ui.tester.element(find.byType(BackupPanel)),
  )!;
  await ui.until(
    () => panelRoute.isCurrent && panelRoute.animation!.isCompleted,
    'the export route to finish opening',
  );
  expect(
    ui.tester.widget<SwitchListTile>(_key('backup-location')).value,
    isFalse,
  );
  await ui.tap(_key('backup-export'));
  await ui.until(() => files.exported != null, 'the default physical export');
  await ui.until(
    () => _present(
      find.descendant(
        of: find.byType(SnackBar),
        matching: find.text('备份已导出（不含地点，未加密）'),
      ),
    ),
    'the export receipt',
  );
  final bytes = files.exported!.length;
  expect(bytes, inInclusiveRange(1, LinkLimits.backupBytes));
  await _report('backup-bytes $bytes');
  final encoded = utf8.decode(files.exported!);
  final exported = jsonDecode(encoded) as Map<String, Object?>;
  expect(peers.any((peer) => encoded.contains(peer.link.token!)), isFalse);
  expect(exported.keys.toSet(), {
    'format',
    'version',
    'model',
    'api',
    'settings',
    'deck',
    'plugins',
  });
  final backup = LinkBackup.fromJson(exported);
  expect(backup.model, source.info.model);
  expect(
    backup.settings.system.keys.any(
      (key) =>
          key.startsWith('location.') ||
          key.startsWith('link.') ||
          key.startsWith('onboarding.'),
    ),
    isFalse,
  );
  final sensitive = RegExp(
    r'(^|[._-])(secret|token|password|access[_-]?key|api[_-]?key)($|[._-])',
    caseSensitive: false,
  );
  expect(
    [
      backup.settings.system,
      ...backup.settings.plugins.values.cast<Map<String, Object?>>(),
    ].any((scope) => scope.keys.any(sensitive.hasMatch)),
    isFalse,
  );
  await ui.back();

  final units = backup.settings.system['units.system'] ?? 'metric';
  await _seedTarget(target.link, units, exported['deck']);
  await ui.backupPage(target);
  expect(identical(files.selected, files.exported), isTrue);
  await _restoreOriginal(ui, target, exported);
  expect(_same(otherBefore, await other.link.backup()), isTrue);
  files.exported = null;

  final installed = (await target.link.plugins()).items
      .map((item) => item.id)
      .toSet();
  final catalog = await target.link.pluginCatalog(language: pluginLanguage);
  final offer = catalog.items.firstWhere(
    (item) =>
        item['revoked'] == false &&
        !installed.contains(item['id']) &&
        (item['permissions'] as List).isNotEmpty,
  );
  final plugin = LinkBackupPlugin.fromJson(offer);
  expect({'metric', 'imperial'}.contains(units), isTrue);
  final targetDeck = await target.link.deck();
  final layout = _portableDeck(backup.deck, targetDeck);
  final synthetic = utf8.encode(
    jsonEncode({
      'format': backup.format,
      'version': backup.version,
      'model': backup.model,
      'api': backup.api,
      'settings': {
        'system': {'units.system': units},
        'plugins': <String, Object?>{},
      },
      'deck': layout,
      'plugins': [plugin.toJson()],
    }),
  );
  final oldUnits = units == 'metric' ? 'imperial' : 'metric';
  await _seedTarget(target.link, units, layout);
  final before = await target.link.backup(location: true);
  final beforeSystem = LinkBackup.fromJson(before).settings.system;
  expect(beforeSystem['location.name'], 'P4 synthetic target');

  await _report('preview');
  final panel = find.byType(BackupPanel);
  final choose = _key('restore-preview'), apply = _key('restore-apply');
  files.selected = Uint8List(LinkLimits.backupBytes + 1);
  await ui.tap(choose);
  await ui.show(find.text('备份超过 1 MiB。'), panel: panel);
  expect(_present(apply), isFalse);
  files.selected = synthetic;
  await ui.tap(choose);
  await ui.show(find.text('恢复预览'), panel: panel);
  await ui.show(find.text('来源型号 ${backup.model} · 保留设备当前地点'), panel: panel);
  await ui.show(find.text('system · units.system'), panel: panel);
  await ui.show(
    find.text('${jsonEncode(oldUnits)} → ${jsonEncode(units)}'),
    panel: panel,
  );
  await ui.show(
    layout == null ? find.text('恢复出厂布局') : find.textContaining('采用备份布局'),
    panel: panel,
  );
  final install = _key('restore-install-${plugin.id}');
  await ui.show(install, panel: panel);
  expect(_same(before, await target.link.backup(location: true)), isTrue);

  await _report('restore');
  await ui.tap(apply, panel: panel);
  await ui.show(find.text('恢复结果'), panel: panel);
  await ui.show(find.textContaining('已写入布局'), panel: panel);
  final after = await target.link.backup(location: true);
  final remaining = Map.of(beforeSystem)..remove('units.system');
  final restored = Map.of(LinkBackup.fromJson(after).settings.system)
    ..remove('units.system');
  expect(_same(restored, remaining), isTrue);
  expect(_same(after['deck'], layout), isTrue);
  final live = await target.link.settingsPage('system');
  expect(
    live.fields.firstWhere((field) => field['key'] == 'units.system')['value'],
    units,
  );
  Future<bool> installedOnTarget() async =>
      (await target.link.plugins()).items.any(
        (item) =>
            item.id == plugin.id &&
            item.source == 'registry' &&
            item.version == plugin.version,
      );
  expect(await installedOnTarget(), isFalse);

  await _report('consent');
  await ui.tap(install, panel: panel);
  final dialog = find.byType(AlertDialog);
  await ui.show(dialog);
  for (final text in [
    '插件 ID：${plugin.id}',
    '来源仓库：${plugin.repo}',
    '层级：${offer['tier']}',
    '提交：${plugin.commit}',
  ]) {
    await ui.show(
      find.byWidgetPredicate(
        (widget) => widget is SelectableText && widget.data == text,
      ),
      panel: dialog,
    );
  }
  await ui.show(find.text('大小：${offer['size']} B'), panel: dialog);
  for (final permission in offer['permissions'] as List) {
    final why = (offer['why'] as Map)[permission] as String;
    await ui.show(find.text(permission as String), panel: dialog);
    await ui.show(find.text(why), panel: dialog);
  }
  await ui.tap(find.widgetWithText(TextButton, '取消'));
  await ui.until(() => !_present(dialog), 'cancelled consent');
  expect(await installedOnTarget(), isFalse);
  await ui.tap(install, panel: panel);
  await ui.tap(_key('plugin-confirm'));
  await ui.until(
    () => _present(find.text('${plugin.id} · 正在安装')),
    'plugin installation progress',
  );
  await ui.until(
    () => _present(find.text('${plugin.id} · 安装完成')),
    'the plugin installed event',
  );
  expect(await installedOnTarget(), isTrue);
  expect(_same(otherBefore, await other.link.backup()), isTrue);
  await _report('synthetic-missing 1');
}

void main() => managementDevicesTest();

void managementDevicesTest({Future<void> Function(ThinkosLink)? seedLoopback}) {
  final loopback = seedLoopback != null;
  final name = loopback
      ? 'Manage three loopback Link simulators'
      : 'Manage HUA0BWUT and two independent Link simulators';
  final env = Platform.environment;
  if (!Platform.isMacOS ||
      env[loopback ? 'LINK_MANAGEMENT_LOOPBACK' : 'LINK_MANAGEMENT_RUN'] !=
          '1') {
    test(name, () {}, skip: true);
    return;
  }
  final binding = IntegrationTestWidgetsFlutterBinding.ensureInitialized();
  binding.framePolicy = LiveTestWidgetsFlutterBindingFramePolicy.fullyLive;
  final directory = env['LINK_MANAGEMENT_PIPES'];
  if (loopback) _output = File('$directory/from-app').openWrite();
  final previousReporter = reportTestException;
  reportTestException = (details, description) {
    final fault = _Fault.record('reported', details.exception, details.stack);
    previousReporter(FlutterErrorDetails(exception: fault), description);
  };
  var finished = false;
  unawaited(
    binding.allTestsPassed.future.then((passed) async {
      await _report(passed && finished ? 'PASS' : 'FAIL');
      reportTestException = previousReporter;
      if (loopback) {
        await _output.close();
      } else {
        exit(passed && finished ? 0 : 1);
      }
    }),
  );
  testWidgets(name, (tester) async {
    await _report('pid $pid');
    final Stream<List<int>> replies = loopback
        ? File('$directory/to-app').openRead()
        : stdin;
    final input = StreamIterator(
      replies.transform(utf8.decoder).transform(const LineSplitter()),
    );
    final files = _BackupFiles();
    final devices = Devices(managementFiles: files);
    final owned = <ThinkosLink>[];
    _Fault? failure;
    final frameworkHandler = FlutterError.onError!;
    FlutterError.onError = (details) {
      final fault = _Fault.record(
        'framework',
        details.exception,
        details.stack,
      );
      frameworkHandler(FlutterErrorDetails(exception: fault));
    };
    Future<void> clean(String step, FutureOr<void> Function() action) async {
      await _report('teardown $step start');
      try {
        await Future<void>.sync(action).timeout(const Duration(seconds: 12));
        await _report('teardown $step ok');
      } catch (error, stack) {
        final fault = _Fault.record('teardown', error, stack);
        failure ??= fault;
        await _report('teardown $step fail');
      }
    }

    try {
      final physical = await _request(input, 'physical');
      FlutterSecureStorage.setMockInitialValues({
        'link.clientId': physical['client'] as String,
      });
      await binding.setSurfaceSize(_screen);
      await tester.pumpWidget(
        MaterialApp(home: CompanionHome(devices: devices)),
      );
      final ui = _Ui(tester);
      await ui.until(
        () => devices.ready && devices.saved.isEmpty,
        'empty in-memory credentials',
      );
      expect(devices.clientId == physical['client'], isTrue);
      expect(tester.getSize(find.byType(CompanionHome)), _screen);
      final label = physical['label'] as String;
      final window = loopback
          ? physical
          : await _physicalWindow(input, physical);
      final source = await _pair(
        window,
        devices,
        label,
        owned,
        simulator: loopback,
      );
      await _request(input, 'physical-paired');
      if (seedLoopback != null) await seedLoopback(source.link);
      final peers = [source];
      for (final action in ['sim0', 'sim1']) {
        final reply = await _request(input, action);
        peers.add(await _pair(reply, devices, label, owned, simulator: true));
      }
      expect(peers.map((peer) => peer.info.deviceId).toSet().length, 3);
      expect(peers[1].info.apk.version != peers[2].info.apk.version, isTrue);
      await ui.tap(find.byTooltip('刷新'));
      await _updates(ui, peers);
      await _backup(ui, files, peers);
    } catch (error, stack) {
      failure = _Fault.record('test', error, stack);
    } finally {
      try {
        await _report('cleanup');
        await clean(
          'unmount',
          () => tester.pumpWidget(const SizedBox.shrink()),
        );
        await clean('devices', devices.dispose);
        for (final (index, role) in ['physical', 'sim0', 'sim1'].indexed) {
          final link = owned.elementAtOrNull(index);
          if (link?.token != null) {
            await clean('$role-revoke', () => link!.remove('self'));
          } else {
            await _report('teardown $role-revoke skip');
          }
          if (link != null) {
            await clean('$role-close', link.close);
          } else {
            await _report('teardown $role-close skip');
          }
        }
        await clean(
          'credentials',
          () => FlutterSecureStorage.setMockInitialValues({}),
        );
        await clean('input', input.cancel);
        await clean('surface', () => binding.setSurfaceSize(null));
      } finally {
        FlutterError.onError = frameworkHandler;
      }
    }
    if (failure != null) throw failure!;
    finished = true;
  }, timeout: const Timeout(Duration(minutes: 17)));
}
