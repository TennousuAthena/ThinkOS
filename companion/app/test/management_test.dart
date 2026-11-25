import 'dart:async';
import 'dart:convert';

import 'package:file_selector/file_selector.dart';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:thinkos_companion/home.dart';
import 'package:thinkos_companion/detail.dart';
import 'package:thinkos_companion/management_files.dart';
import 'package:thinkos_companion/management_page.dart';
import 'package:thinkos_link/thinkos_link.dart';

import 'management_fixture.dart';

Finder key(String id) => find.byKey(ValueKey(id));

Future<void> tap(WidgetTester tester, Finder target) async {
  await tester.ensureVisible(target);
  await tester.tap(target);
  await tester.pumpAndSettle();
}

Future<void> open(
  WidgetTester tester,
  MemoryDevices devices,
  ManagementSection section,
) async {
  tester.view.devicePixelRatio = 1;
  tester.view.physicalSize = const Size(360, 1000);
  addTearDown(tester.view.resetDevicePixelRatio);
  addTearDown(tester.view.resetPhysicalSize);
  final item = devices.device('a', '客厅');
  await tester.pumpWidget(
    MaterialApp(home: ManagementPage(devices, item.id, section)),
  );
  await tester.pumpAndSettle();
}

Future<void> close(WidgetTester tester, MemoryDevices devices) async {
  await tester.pumpWidget(const SizedBox());
  await tester.pump(const Duration(milliseconds: 400));
  devices.dispose();
}

Document offer(
  String id, {
  String repo = 'thinkos/radio',
  bool update = false,
}) => {
  'id': id,
  'name': id,
  'version': '2.0',
  'repo': repo,
  'tier': 'community',
  'commit': 'd' * 40,
  'permissions': ['network.read', 'media.play'],
  'why': {'media.play': '播放用户所选电台', 'network.read': '读取电台列表'},
  'size': 120,
  'tags': ['audio'],
  'installed': update,
  'update': update,
  'revoked': false,
};

Reply catalog(
  List<Document> items, {
  int? total,
  int offset = 0,
  bool expired = false,
}) => (
  200,
  {
    'items': items,
    'total': total ?? items.length,
    'offset': offset,
    'configured': true,
    'refreshing': false,
    'expired': expired,
    'error': null,
  },
);

Document consent(Document row) => {
  for (final name in ['repo', 'tier', 'commit', 'permissions']) name: row[name],
};

Reply conflict(String code, {Document? current}) => (
  code == 'consent_required' ? 428 : 409,
  {
    'error': {'code': code, 'message': '', 'offer': ?current},
  },
);

Document plugin(String id, String source, {bool auto = false}) => {
  'id': id,
  'name': id,
  'version': '1.0',
  'source': source,
  'removable': source == 'registry',
  'pages': ['$id.main'],
  'permissions': ['media.play'],
  if (source == 'registry') ...{
    'autoUpdate': auto,
    'update': {'version': '2.0'},
  },
};

void main() {
  testWidgets(
    'export receipt survives immediate return to the two-pane device screen',
    (tester) async {
      tester.view.devicePixelRatio = 1;
      tester.view.physicalSize = const Size(800, 600);
      addTearDown(tester.view.resetDevicePixelRatio);
      addTearDown(tester.view.resetPhysicalSize);
      final files = MemoryFiles();
      final devices = MemoryDevices((request) {
        expect(request.route, 'backup');
        return (
          200,
          {
            'format': 'thinkos-backup',
            'version': 1,
            'model': 'fixture',
            'api': 15,
            'settings': {'system': {}, 'plugins': {}},
            'deck': null,
            'plugins': [],
          },
        );
      }, files: files);
      final peer = devices.device('a', '书房', features: ['backup']);
      await tester.pumpWidget(
        MaterialApp(home: CompanionHome(devices: devices)),
      );
      await tap(tester, find.text(peer.name));
      await tap(tester, key('management-backup'));
      await tap(tester, key('backup-export'));
      final receipt = find.text('备份已导出（不含地点，未加密）');
      expect(files.exports, contains('thinkos-backup.json'));
      expect(receipt, findsOneWidget);
      await tap(tester, find.byType(BackButton));
      expect(find.byType(ManagementPage), findsNothing);
      expect(find.text('已配对'), findsOneWidget);
      expect(
        find.descendant(of: find.byType(DevicePage), matching: receipt),
        findsOneWidget,
      );
      expect(receipt, findsOneWidget);
      await close(tester, devices);
    },
  );

  testWidgets(
    'detail exposes only the management features granted to this owner',
    (tester) async {
      final devices = MemoryDevices(
        (req) => throw StateError(req.route),
        files: MemoryFiles(),
      );
      final owner = devices.device('a', '客厅');
      final limited = devices.device('b', '旧设备', features: ['diagnostics']);
      final control = devices.device('c', '遥控', role: 'control');
      for (final item in [owner, limited, control]) {
        await tester.pumpWidget(
          MaterialApp(
            home: DevicePage(
              devices,
              item.id,
              key: ValueKey(item.id),
              onRemoved: () {},
              onRepair: () {},
            ),
          ),
        );
        await tester.pumpAndSettle();
        for (final section in ManagementSection.values) {
          final enabled =
              item.role == 'owner' &&
              devices.descriptions[item.id]!.features.contains(section.name);
          expect(
            key('management-${section.name}'),
            enabled ? findsOneWidget : findsNothing,
          );
        }
      }
      await close(tester, devices);
    },
  );

  testWidgets(
    'fleet badges open the selected owner and reflect device update events',
    (tester) async {
      final phases = {'a': 'up_to_date', 'b': 'available', 'c': 'checking'};
      final devices = MemoryDevices((req) {
        final id = req.device.id[0];
        if (req.route == 'update') {
          return (
            200,
            {
              'phase': phases[id],
              'current_version': '1.0.$id',
              'current_code': 1,
              'channel': 'stable',
              'can_check': id == 'b',
              'can_download': phases[id] == 'available',
              'can_install': phases[id] == 'ready',
              'components': [],
            },
          );
        }
        if (req.route == 'update/check' || req.route == 'update/download') {
          expect(req.method, 'POST');
          expect(id, 'b');
          if (req.route == 'update/download') phases[id] = 'downloading';
          return (202, <String, Object?>{});
        }
        throw StateError(req.route);
      }, files: MemoryFiles());
      devices.device('a', '厨房');
      final desk = devices.device('b', '书房');
      devices.device('c', '客厅');
      devices.device('d', '遥控', role: 'control');
      devices.device('e', '旧设备', features: []);
      await devices.refreshSummaries();
      expect(
        devices.requests
            .where((req) => req.route == 'update')
            .map((req) => req.device.id[0]),
        ['a', 'b', 'c'],
      );
      await tester.pumpWidget(
        MaterialApp(home: CompanionHome(devices: devices)),
      );
      for (final label in ['已是最新', '有可用更新', '正在检查']) {
        expect(find.text(label), findsOneWidget);
      }
      expect(find.textContaining('1.0.b'), findsOneWidget);
      await tap(tester, key('update-badge-${desk.id}'));
      await tap(tester, key('update-check'));
      await tap(tester, key('update-download'));
      expect(find.text('正在下载'), findsOneWidget);
      phases['b'] = 'ready';
      devices.event({'type': 'update'});
      await tester.pumpAndSettle();
      expect(find.textContaining('请在设备上安装'), findsOneWidget);
      expect(
        tester.widget<FilledButton>(key('update-download')).onPressed,
        isNull,
      );
      expect(devices.updateBadges[desk.id], '已下载');
      expect(
        devices.requests.where((req) => req.route == 'update/install'),
        isEmpty,
      );
      await close(tester, devices);
    },
  );

  for (final mismatch in ['consent_mismatch', 'consent_required']) {
    testWidgets(
      '$mismatch requires another decision on the current signed offer',
      (tester) async {
        final original = offer('radio');
        final current = offer('radio', repo: 'new-owner/radio');
        final writes = <Document>[];
        final accepted = Completer<Reply>();
        final devices = MemoryDevices((req) {
          if (req.route == 'plugins') {
            return (200, {'rev': 'first', 'items': []});
          }
          if (req.route == 'plugins/catalog') {
            expect(req.headers.value('accept-language'), isNotEmpty);
            return catalog([writes.isEmpty ? original : current]);
          }
          if (req.route == 'plugins/radio/install') {
            writes.add(req.body);
            if (writes.length == 1) {
              return conflict(
                mismatch,
                current: mismatch == 'consent_required'
                    ? consent(current)
                    : current,
              );
            }
            return accepted.future;
          }
          throw StateError(req.route);
        }, files: MemoryFiles());
        await open(tester, devices, ManagementSection.plugins);
        await tap(tester, find.text('签名目录'));
        await tap(tester, key('plugin-install-radio'));
        expect(writes, isEmpty);
        expect(find.text('来源仓库：thinkos/radio'), findsOneWidget);
        expect(find.text('层级：community'), findsOneWidget);
        expect(find.text('提交：${'d' * 40}'), findsOneWidget);
        expect(
          tester.getTopLeft(find.text('network.read')).dy,
          lessThan(tester.getTopLeft(find.text('media.play')).dy),
        );
        expect(find.text('读取电台列表'), findsOneWidget);
        expect(find.text('播放用户所选电台'), findsOneWidget);
        await tap(tester, key('plugin-confirm'));
        expect(writes, [
          {'consent': consent(original)},
        ]);
        expect(find.text('重新确认插件安装'), findsOneWidget);
        expect(find.text('来源仓库：new-owner/radio'), findsOneWidget);
        if (mismatch == 'consent_required') {
          await tap(tester, find.text('取消'));
          expect(writes, hasLength(1));
        } else {
          await tap(tester, key('plugin-confirm'));
          expect(writes.last, {'consent': consent(current)});
          devices.event({
            'type': 'plugin',
            'state': 'installing',
            'id': 'radio',
          });
          await tester.pumpAndSettle();
          expect(find.text('radio · 正在安装'), findsOneWidget);
          devices.event({
            'type': 'plugin',
            'state': 'failed',
            'error': 'activation',
            'id': 'radio',
          });
          await tester.pumpAndSettle();
          accepted.complete((202, {'state': 'installing'}));
          await tester.pumpAndSettle();
          expect(find.text('radio · 安装失败：activation'), findsOneWidget);
          final reads = devices.requests
              .where((req) => req.route == 'plugins')
              .length;
          devices.event({'type': 'plugins', 'rev': 'second'});
          await tester.pumpAndSettle();
          expect(
            devices.requests.where((req) => req.route == 'plugins').length,
            greaterThan(reads),
          );
        }
        await close(tester, devices);
      },
    );
  }

  testWidgets(
    'a partial mismatch offer cannot borrow reasons from a different catalog snapshot',
    (tester) async {
      final original = offer('radio');
      final changed = {
        ...consent(original),
        'tier': 'official',
        'permissions': ['media.play', 'network.read'],
      };
      final devices = MemoryDevices((req) {
        if (req.route == 'plugins') return (200, {'rev': 'r', 'items': []});
        if (req.route == 'plugins/catalog') return catalog([original]);
        return conflict('consent_mismatch', current: changed);
      }, files: MemoryFiles());
      await open(tester, devices, ManagementSection.plugins);
      await tap(tester, find.text('签名目录'));
      await tap(tester, key('plugin-install-radio'));
      await tap(tester, key('plugin-confirm'));
      expect(find.textContaining('请刷新目录后重试'), findsOneWidget);
      expect(key('plugin-confirm'), findsNothing);
      expect(
        devices.requests.where((req) => req.route.endsWith('/install')),
        hasLength(1),
      );
      await close(tester, devices);
    },
  );

  testWidgets('installed plugin sources gate auto, update and removal', (
    tester,
  ) async {
    var auto = false, installed = true;
    final devices = MemoryDevices((req) {
      if (req.route == 'plugins') {
        return (
          200,
          {
            'rev': 'v',
            'items': [
              plugin('clock', 'builtin'),
              plugin('localapp', 'local'),
              if (installed) plugin('radio', 'registry', auto: auto),
            ],
          },
        );
      }
      if (req.route == 'plugins/radio/auto') {
        expect(req.method, 'PUT');
        auto = req.body['on'] == true;
        return (200, <String, Object?>{});
      }
      if (req.route == 'plugins/radio') {
        expect(req.method, 'DELETE');
        installed = false;
        return (200, <String, Object?>{});
      }
      if (req.route == 'plugins/catalog') {
        expect(req.uri.queryParameters['query'], 'radio');
        return catalog([offer('radio', update: true)]);
      }
      if (req.route == 'plugins/radio/update') {
        expect(req.body, {'consent': consent(offer('radio'))});
        return (202, <String, Object?>{});
      }
      throw StateError(req.route);
    }, files: MemoryFiles());
    await open(tester, devices, ManagementSection.plugins);
    for (final id in ['clock', 'localapp']) {
      await tap(tester, find.text(id));
      expect(find.text('自动更新'), findsNothing);
      expect(find.text('卸载'), findsNothing);
      expect(find.textContaining('$id.main'), findsOneWidget);
      await tap(tester, find.byKey(PageStorageKey('installed-$id')));
    }
    await tap(tester, find.text('radio'));
    await tap(tester, find.text('自动更新'));
    expect(auto, isTrue);
    await tap(tester, key('plugin-update-radio'));
    await tap(tester, key('plugin-confirm'));
    devices.event({'type': 'plugin', 'id': 'radio', 'state': 'installed'});
    await tester.pumpAndSettle();
    await tap(tester, find.text('卸载'));
    await tap(tester, find.text('取消'));
    expect(installed, isTrue);
    await tap(tester, find.text('卸载'));
    await tap(tester, find.text('确认卸载'));
    expect(installed, isFalse);
    await close(tester, devices);
  });

  testWidgets(
    'catalog search, tag, paging and expired snapshot use the device response',
    (tester) async {
      final devices = MemoryDevices((req) {
        if (req.route == 'plugins') return (200, {'rev': 'r', 'items': []});
        final params = req.uri.queryParameters;
        if (params['refresh'] == '1') {
          return catalog([offer('radio')], expired: true);
        }
        if (params['offset'] == '1') {
          return catalog([offer('second')], offset: 1, total: 2);
        }
        return catalog([offer('radio')], total: 2);
      }, files: MemoryFiles());
      await open(tester, devices, ManagementSection.plugins);
      await tap(tester, find.text('签名目录'));
      await tap(tester, find.text('更多插件'));
      expect(key('plugin-install-second'), findsOneWidget);
      await tester.enterText(find.byType(TextField), 'radio');
      await tap(tester, find.byTooltip('搜索'));
      await tap(tester, find.text('audio'));
      expect(
        devices.requests.last.uri.queryParameters,
        containsPair('tag', 'audio'),
      );
      expect(
        devices.requests.last.uri.queryParameters,
        containsPair('query', 'radio'),
      );
      await tap(tester, find.text('刷新签名目录'));
      expect(find.text('签名目录已过期'), findsOneWidget);
      expect(
        tester.widget<TextButton>(key('plugin-install-radio')).onPressed,
        isNull,
      );
      await close(tester, devices);
    },
  );

  testWidgets(
    'diagnostics export uses the displayed snapshot and drops obsolete log reads',
    (tester) async {
      final files = MemoryFiles();
      final withLogs = Completer<Reply>();
      final report = {
        'generatedAt': 1000,
        'app': {'version': '1.0'},
        'overrides': {
          'system': ['units.system'],
        },
        'update': {'phase': 'idle'},
      };
      final devices = MemoryDevices((req) {
        expect(req.route, 'diagnostics');
        return req.uri.queryParameters['logs'] == '1'
            ? withLogs.future
            : (200, report);
      }, files: files);
      await open(tester, devices, ManagementSection.diagnostics);
      await tap(tester, find.text('改过的设置键'));
      expect(find.textContaining('units.system'), findsOneWidget);
      await tester.tap(key('diagnostics-logs'));
      await tester.pump();
      expect(
        tester.widget<FilledButton>(key('diagnostics-export')).onPressed,
        isNull,
      );
      await tester.tap(key('diagnostics-logs'));
      await tester.pumpAndSettle();
      withLogs.complete((
        200,
        {
          ...report,
          'logs': [
            {'message': 'only with consent'},
          ],
        },
      ));
      await tester.pumpAndSettle();
      await tap(tester, key('diagnostics-export'));
      expect(files.exports['thinkos-diagnostics.json'], report);
      await tap(tester, key('diagnostics-logs'));
      await tap(tester, key('diagnostics-export'));
      expect(files.exports['thinkos-diagnostics.json']!['logs'], isNotEmpty);
      await close(tester, devices);
    },
  );

  testWidgets(
    'backup is opt-in for location and a conflicting restore needs a fresh explicit apply',
    (tester) async {
      final files = MemoryFiles();
      final backup = {
        'format': 'thinkos-backup',
        'version': 1,
        'model': 'another-model',
        'settings': {
          'system': {'units.system': 'metric'},
        },
        'deck': null,
      };
      files.selected = backup;
      final submissions = <Document>[];
      var previews = 0;
      Document changes() => {
        'changes': [
          {
            'scope': 'system',
            'key': 'units.system',
            'from': previews == 1 ? 'imperial' : 'changed-at-device',
            'to': 'metric',
          },
        ],
        'rejected': [
          {'scope': 'weather', 'key': 'unknown-key', 'reason': 'unknown'},
        ],
      };
      final devices = MemoryDevices((req) {
        if (req.route == 'backup') {
          return (
            200,
            {
              ...backup,
              if (req.uri.queryParameters['location'] == '1')
                'settings': {
                  'system': {'location.name': '测试地点'},
                },
            },
          );
        }
        if (req.route == 'restore/preview') {
          expect(req.body, backup);
          previews++;
          return (
            200,
            {
              'planId': (previews == 1 ? 'a' : 'b') * 64,
              'settings': changes(),
              'deck': {'change': true, 'problems': []},
              'plugins': {
                'missing': [],
                'installed': ['clock'],
              },
            },
          );
        }
        if (req.route == 'restore') {
          submissions.add(req.body);
          if (submissions.length == 1) return conflict('plan_changed');
          return (
            200,
            {
              'settings': changes(),
              'deck': {'change': true, 'problems': []},
              'applied': {
                'scopes': ['system'],
                'deck': true,
              },
            },
          );
        }
        throw StateError(req.route);
      }, files: files);
      await open(tester, devices, ManagementSection.backup);
      expect(
        tester.widget<SwitchListTile>(key('backup-location')).value,
        isFalse,
      );
      expect(find.textContaining('不含地点，未加密'), findsOneWidget);
      await tap(tester, key('backup-export'));
      expect(
        devices.requests.last.uri.queryParameters.containsKey('location'),
        isFalse,
      );
      expect(files.exports['thinkos-backup.json'], backup);
      await tap(tester, key('backup-location'));
      await tap(tester, key('backup-export'));
      expect(devices.requests.last.uri.queryParameters, {'location': '1'});
      expect(jsonEncode(files.exports), contains('测试地点'));
      final mergeSummary = find.text('只会改列出的项，其余保持不变');
      expect(mergeSummary, findsNothing);
      await tap(tester, key('restore-preview'));
      expect(submissions, isEmpty);
      expect(mergeSummary, findsOneWidget);
      expect(find.textContaining('保留设备当前地点'), findsOneWidget);
      expect(find.text('恢复出厂布局'), findsOneWidget);
      expect(find.textContaining('imperial'), findsOneWidget);
      expect(find.textContaining('该范围未写入：unknown'), findsOneWidget);
      await tap(tester, key('restore-apply'));
      expect(submissions, [
        {'planId': 'a' * 64, 'backup': backup},
      ]);
      expect(previews, 2);
      expect(mergeSummary, findsOneWidget);
      expect(find.textContaining('核对新的预览'), findsOneWidget);
      expect(find.textContaining('changed-at-device'), findsOneWidget);
      await tap(tester, key('restore-apply'));
      expect(submissions.last, {'planId': 'b' * 64, 'backup': backup});
      expect(find.textContaining('已写入的设置范围：system'), findsOneWidget);
      expect(mergeSummary, findsNothing);
      expect(key('restore-apply'), findsNothing);
      await close(tester, devices);
    },
  );

  testWidgets(
    'missing plugins install one at a time with current catalog consent, independently of restore',
    (tester) async {
      final files = MemoryFiles()
        ..selected = {'format': 'thinkos-backup', 'version': 1};
      var installed = false;
      final installs = <MemoryRequest>[];
      final devices = MemoryDevices((req) {
        if (req.route == 'restore/preview') {
          return (
            200,
            {
              'planId': 'f' * 64,
              'settings': {'changes': [], 'rejected': []},
              'deck': {'change': false, 'problems': []},
              'plugins': {
                'missing': [
                  if (!installed)
                    {'id': 'radio', 'version': '0.9', 'offer': true},
                  {'id': 'news', 'version': '1.1', 'offer': true},
                  {'id': 'gone', 'version': '0.1', 'offer': false},
                ],
                'installed': [if (installed) 'radio'],
              },
            },
          );
        }
        if (req.route == 'plugins/catalog') {
          expect(req.uri.queryParameters['query'], 'radio');
          return catalog([offer('radio-extra'), offer('radio')]);
        }
        if (req.route == 'plugins/radio/install') {
          installs.add(req);
          return (202, {'state': 'installing'});
        }
        throw StateError(req.route);
      }, files: files);
      await open(tester, devices, ManagementSection.backup);
      await tap(tester, key('restore-preview'));
      expect(find.text('保留设备当前布局'), findsOneWidget);
      expect(key('restore-install-gone'), findsNothing);
      expect(
        tester.widget<FilledButton>(key('restore-apply')).onPressed,
        isNull,
      );
      await tap(tester, key('restore-install-radio'));
      expect(find.text('radio · 2.0'), findsOneWidget);
      expect(find.text('来源仓库：thinkos/radio'), findsOneWidget);
      await tap(tester, find.text('取消'));
      expect(installs, isEmpty);
      await tap(tester, key('restore-install-radio'));
      await tap(tester, key('plugin-confirm'));
      expect(installs.single.body, {'consent': consent(offer('radio'))});
      expect(
        tester.widget<TextButton>(key('restore-install-news')).onPressed,
        isNull,
      );
      installed = true;
      devices.event({'type': 'plugin', 'id': 'radio', 'state': 'installed'});
      await tester.pumpAndSettle();
      expect(key('restore-install-radio'), findsNothing);
      expect(
        tester.widget<TextButton>(key('restore-install-news')).onPressed,
        isNotNull,
      );
      expect(devices.requests.where((req) => req.route == 'restore'), isEmpty);
      await close(tester, devices);
    },
  );

  testWidgets(
    'mobile export hands UTF-8 JSON to the native document picker and propagates cancellation',
    (tester) async {
      const channel = MethodChannel('thinkos/management-files');
      final messenger = tester.binding.defaultBinaryMessenger;
      bool? result = true;
      messenger.setMockMethodCallHandler(channel, (call) async {
        expect(call.method, 'saveJson');
        expect(call.arguments['name'], 'thinkos-backup.json');
        expect(jsonDecode(utf8.decode(call.arguments['bytes'] as Uint8List)), {
          'model': '测试',
        });
        return result;
      });
      addTearDown(() => messenger.setMockMethodCallHandler(channel, null));
      for (final answer in [true, false, null]) {
        result = answer;
        expect(
          await const ManagementFiles().save('thinkos-backup.json', {
            'model': '测试',
          }),
          answer == true,
        );
      }
    },
    variant: TargetPlatformVariant({
      TargetPlatform.iOS,
      TargetPlatform.android,
    }),
  );

  test(
    'backup JSON is bounded and malformed input cannot reach preview',
    () async {
      XFile file(List<int> bytes) =>
          XFile.fromData(Uint8List.fromList(bytes), name: 'backup.json');
      expect(
        await ManagementFiles.readBackup(file(utf8.encode('{"deck":null}'))),
        {'deck': null},
      );
      for (final bytes in [
        <int>[255],
        utf8.encode('[]'),
        Uint8List(LinkLimits.backupBytes + 1),
      ]) {
        await expectLater(
          ManagementFiles.readBackup(file(bytes)),
          throwsFormatException,
        );
      }
    },
  );
}
