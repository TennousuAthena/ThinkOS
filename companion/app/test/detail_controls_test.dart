import 'dart:async';
import 'dart:typed_data';

import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:thinkos_companion/detail.dart';
import 'package:thinkos_companion/remote_slider.dart';

import 'detail_fixture.dart';
import 'management_fixture.dart';

Finder remoteSlider(RemoteSetting setting) => find.byWidgetPredicate(
  (widget) => widget is RemoteSlider && widget.setting == setting,
);

Finder control(RemoteSetting setting) =>
    find.descendant(of: remoteSlider(setting), matching: find.byType(Slider));

double shown(WidgetTester tester, RemoteSetting setting) =>
    tester.widget<Slider>(control(setting)).value;

Future<void> open(WidgetTester tester, DetailFixture devices) async {
  tester.view.devicePixelRatio = 1;
  tester.view.physicalSize = const Size(600, 1700);
  addTearDown(tester.view.resetPhysicalSize);
  addTearDown(tester.view.resetDevicePixelRatio);
  await tester.pumpWidget(MaterialApp(home: devices.page()));
  await settleDetail(tester);
  expect(find.text('已连接'), findsOneWidget);
}

Future<int> release(
  WidgetTester tester,
  RemoteSetting setting, {
  double fraction = .64,
  int? target,
}) async {
  final finder = control(setting);
  final slider = tester.widget<Slider>(finder);
  final rect = slider.padding!
      .resolve(TextDirection.ltr)
      .deflateRect(tester.getRect(finder));
  final destination = target == null ? fraction : target / slider.max;
  final gesture = await tester.startGesture(
    Offset(rect.left + rect.width * .4, rect.center.dy),
  );
  await gesture.moveTo(
    Offset(rect.left + rect.width * destination, rect.center.dy),
  );
  await tester.pump();
  final value = shown(tester, setting).round();
  await gesture.up();
  await tester.pump();
  return value;
}

const frame = Duration(milliseconds: 16);
const accepted = (200, <String, Object?>{'ok': true});
const denied = (
  403,
  <String, Object?>{
    'error': {'code': 'forbidden', 'message': 'forbidden'},
  },
);

Future<void> expectFrames(
  WidgetTester tester,
  RemoteSetting setting,
  num value, {
  int milliseconds = 0,
  String? error,
}) async {
  final feedback = find.descendant(
    of: remoteSlider(setting),
    matching: find.byWidgetPredicate(
      (widget) => widget is Semantics && widget.properties.liveRegion == true,
    ),
  );
  var elapsed = 0;
  while (true) {
    expect(
      shown(tester, setting),
      value,
      reason: '${setting.name} at $elapsed ms',
    );
    expect(feedback, error == null ? findsNothing : findsOneWidget);
    if (error != null) {
      expect(
        find.descendant(of: feedback, matching: find.text(error)),
        findsOneWidget,
      );
    }
    if (elapsed == milliseconds) return;
    final next = (milliseconds - elapsed).clamp(1, frame.inMilliseconds);
    await tester.pump(Duration(milliseconds: next));
    elapsed += next;
  }
}

void main() {
  for (final setting in RemoteSetting.values) {
    for (final scenario in [
      'immediate',
      'delayed',
      'stale',
      'rejected',
      'no state event',
      'different device value',
    ]) {
      testWidgets('${setting.command} / $scenario', (tester) async {
        final devices = DetailFixture();
        devices.change({
          'media': {...detailMedia.toJson(), 'state': 'paused'},
        });
        final reply = Completer<Reply>();
        late int sent;
        devices.onCommand = (request) {
          expect(request.body['target'], setting.command);
          sent = (request.body['args'] as Document)[setting.argument] as int;
          return reply.future;
        };
        await open(tester, devices);
        final original = shown(tester, setting);
        final target = await release(tester, setting);
        expect(sent, target);
        expect(target, isNot(original));
        await expectFrames(tester, setting, target);
        if (scenario == 'stale') {
          devices.value(setting.command, target);
          await expectFrames(tester, setting, target, milliseconds: 160);
          devices.value(setting.command, original.round());
          await expectFrames(tester, setting, target, milliseconds: 320);
        }
        if (scenario == 'rejected') {
          devices.value(setting.command, original.round() - 1);
          await expectFrames(tester, setting, target, milliseconds: 320);
          reply.complete(denied);
          await tester.pump(frame);
          await expectFrames(
            tester,
            setting,
            original - 1,
            milliseconds: 80,
            error: '权限不足，设备拒绝了此操作。',
          );
        } else {
          reply.complete(accepted);
          await tester.pump();
          if (scenario == 'no state event') {
            await expectFrames(tester, setting, target, milliseconds: 1499);
            await tester.pump(const Duration(milliseconds: 1));
            await expectFrames(tester, setting, original, milliseconds: 160);
          } else {
            final returned = scenario == 'different device value'
                ? target + 1
                : target;
            final delay = scenario == 'delayed' ? 1000 : 0;
            await expectFrames(tester, setting, target, milliseconds: delay);
            devices.value(setting.command, returned);
            await tester.pump(frame);
            await expectFrames(tester, setting, returned, milliseconds: 160);
            devices.value(setting.command, original.round());
            await tester.pump(frame);
            await expectFrames(tester, setting, original);
          }
        }
        await closeDetail(tester, devices);
      });
    }
  }

  for (final (setting, target, reported) in [
    (RemoteSetting.volume, 55, 53),
    (RemoteSetting.brightness, 63, 65),
    (RemoteSetting.brightness, 10, 20),
    (RemoteSetting.position, 120000, 120400),
  ]) {
    testWidgets('${setting.command} accepts $target and reports $reported', (
      tester,
    ) async {
      final devices = DetailFixture();
      final reply = Completer<Reply>();
      devices.onCommand = (request) {
        expect(request.body, {
          'target': setting.command,
          'args': {setting.argument: target},
        });
        return reply.future;
      };
      await open(tester, devices);
      expect(await release(tester, setting, target: target), target);
      devices.value(setting.command, target - 1);
      await expectFrames(tester, setting, target, milliseconds: 1200);
      reply.complete(accepted);
      await tester.pump();
      await expectFrames(tester, setting, target, milliseconds: 1000);
      devices.value(setting.command, reported);
      await tester.pump(frame);
      await expectFrames(tester, setting, reported, milliseconds: 192);
      if (setting == RemoteSetting.position) {
        await tester.pump(const Duration(seconds: 1));
        expect(shown(tester, setting), reported + 1000);
      }
      await closeDetail(tester, devices);
    });
  }

  testWidgets(
    'volume stays at the selected value while the same hardware step is silent',
    (tester) async {
      const setting = RemoteSetting.volume;
      final devices = DetailFixture()..value(setting.command, 53);
      await open(tester, devices);
      expect(await release(tester, setting, target: 55), 55);
      await expectFrames(tester, setting, 55, milliseconds: 1499);
      await tester.pump(const Duration(milliseconds: 1));
      await expectFrames(tester, setting, 53, milliseconds: 160);
      await closeDetail(tester, devices);
    },
  );

  for (final stateEvent in [true, false]) {
    testWidgets(
      'uses the latest volume reading after acceptance (state event: $stateEvent)',
      (tester) async {
        const setting = RemoteSetting.volume;
        final devices = DetailFixture();
        final reply = Completer<Reply>();
        devices.onCommand = (_) => reply.future;
        await open(tester, devices);
        expect(await release(tester, setting, target: 55), 55);
        devices.value(setting.command, 53);
        await expectFrames(tester, setting, 55, milliseconds: 2256);
        reply.complete(accepted);
        await tester.pump();
        await expectFrames(
          tester,
          setting,
          55,
          milliseconds: stateEvent ? 160 : 1499,
        );
        if (stateEvent) devices.change({'attention': 'AMBIENT'});
        await tester.pump(stateEvent ? frame : const Duration(milliseconds: 1));
        await expectFrames(tester, setting, 53, milliseconds: 160);
        await closeDetail(tester, devices);
      },
    );
  }

  testWidgets(
    'a missing command response rolls back at the transport timeout',
    (tester) async {
      const setting = RemoteSetting.volume;
      final devices = DetailFixture();
      final reply = Completer<Reply>();
      devices.onCommand = (_) => reply.future;
      await open(tester, devices);
      final original = shown(tester, setting);
      final target = await release(tester, setting);
      await expectFrames(tester, setting, target, milliseconds: 7999);
      await tester.pump(const Duration(milliseconds: 1));
      await expectFrames(tester, setting, original, error: '无法连接设备，请检查设备与局域网。');
      reply.complete(accepted);
      await tester.pump(frame);
      await expectFrames(tester, setting, original, error: '无法连接设备，请检查设备与局域网。');
      await closeDetail(tester, devices);
    },
  );
  testWidgets('a new command owns the readback timer after a second drag', (
    tester,
  ) async {
    const setting = RemoteSetting.brightness;
    final devices = DetailFixture();
    await open(tester, devices);
    expect(await release(tester, setting, target: 63), 63);
    await expectFrames(tester, setting, 63, milliseconds: 1000);
    final second = Completer<Reply>();
    devices.onCommand = (_) => second.future;
    expect(await release(tester, setting, target: 10), 10);
    devices.value(setting.command, 65);
    await expectFrames(tester, setting, 10, milliseconds: 1000);
    second.complete(accepted);
    await tester.pump();
    devices.value(setting.command, 20);
    await tester.pump(frame);
    await expectFrames(tester, setting, 20);
    await closeDetail(tester, devices);
  });

  testWidgets(
    'state events and the playback clock rebuild only their own controls',
    (tester) async {
      final devices = DetailFixture();
      await open(tester, devices);
      final counts = <String, int>{};
      final previous = debugOnRebuildDirtyWidget;
      debugOnRebuildDirtyWidget = (element, builtOnce) {
        previous?.call(element, builtOnce);
        final widget = element.widget;
        final name = switch (widget) {
          RemoteSlider() => widget.setting.name,
          DevicePage() => 'page',
          _ => switch (widget.key) {
            ValueKey(value: 'detail-cover') => 'cover',
            ValueKey(value: 'detail-display-actions') => 'buttons',
            ValueKey(value: 'detail-now-playing') => 'nowPlaying',
            _ => null,
          },
        };
        if (name != null) counts.update(name, (n) => n + 1, ifAbsent: () => 1);
      };
      addTearDown(() => debugOnRebuildDirtyWidget = previous);
      for (final setting in RemoteSetting.values) {
        counts.clear();
        devices.value(
          setting.command,
          setting == RemoteSetting.position ? 120000 : 60,
        );
        await settleDetail(tester);
        expect(counts, {setting.name: 1});
        debugPrint(
          'event ${setting.command}: $counts (page, cover, buttons and nowPlaying: 0)',
        );
      }
      counts.clear();
      final before = shown(tester, RemoteSetting.position);
      await tester.pump(const Duration(seconds: 1));
      expect(counts, {'position': 1});
      expect(shown(tester, RemoteSetting.position), before + 1000);
      debugPrint('one-second tick: $counts');
      await closeDetail(tester, devices);
    },
  );

  testWidgets(
    'new drag supersedes the previous command and its late rejection',
    (tester) async {
      final devices = DetailFixture();
      final first = Completer<Reply>();
      final second = Completer<Reply>();
      var calls = 0;
      devices.onCommand = (_) => ++calls == 1 ? first.future : second.future;
      await open(tester, devices);
      final older = await release(tester, RemoteSetting.volume, fraction: .3);
      final newer = await release(tester, RemoteSetting.volume, fraction: .7);
      devices.value('media.volume', older);
      await settleDetail(tester);
      expect(shown(tester, RemoteSetting.volume), newer);
      first.complete(denied);
      await settleDetail(tester);
      expect(find.textContaining('权限不足'), findsNothing);
      second.complete(accepted);
      await tester.pump();
      devices.value('media.volume', newer);
      await settleDetail(tester);
      expect(shown(tester, RemoteSetting.volume), newer);
      await closeDetail(tester, devices);
    },
  );

  testWidgets(
    'cover remains visible while replacing it and drops superseded responses',
    (tester) async {
      final devices = DetailFixture();
      await open(tester, devices);
      Uint8List pixels() =>
          (tester
                      .widget<Image>(
                        find.descendant(
                          of: find.byKey(const ValueKey('detail-cover')),
                          matching: find.byType(Image),
                        ),
                      )
                      .image
                  as MemoryImage)
              .bytes;
      expect(pixels(), orderedEquals(devices.cover));
      final earlier = Completer<Uint8List?>(), latest = Completer<Uint8List?>();
      devices.readArt = () => earlier.future;
      devices.change({
        'media': {...devices.current.media!.toJson(), 'artRev': 2},
      });
      await settleDetail(tester);
      expect(pixels(), orderedEquals(devices.cover));
      devices.readArt = () => latest.future;
      devices.change({
        'media': {...devices.current.media!.toJson(), 'artRev': 3},
      });
      await settleDetail(tester);
      final replacement = DetailFixture.recordSleeve(120);
      latest.complete(replacement);
      await settleDetail(tester);
      expect(pixels(), orderedEquals(replacement));
      earlier.complete(devices.cover);
      await settleDetail(tester);
      expect(pixels(), orderedEquals(replacement));
      devices.change({
        'media': {...devices.current.media!.toJson(), 'artRev': null},
      });
      await settleDetail(tester);
      expect(find.byIcon(Icons.music_note), findsOneWidget);
      await closeDetail(tester, devices);
    },
  );

  for (final scope in ['owner', 'control', 'unavailable']) {
    testWidgets('page menu uses the available pages for $scope', (
      tester,
    ) async {
      final devices = DetailFixture(control: scope == 'control')
        ..deckFails = scope == 'unavailable';
      await open(tester, devices);
      await tester.tap(find.byTooltip('翻页'));
      await settleDetail(tester);
      await tester.pump(const Duration(milliseconds: 250));
      final menu = find.byType(MenuItemButton);
      expect(menu, findsNWidgets(scope == 'owner' ? 7 : 3));
      final title = scope == 'owner' ? '天气详情' : '时钟';
      await tester.tap(find.descendant(of: menu, matching: find.text(title)));
      await settleDetail(tester);
      expect(
        devices.requests.where((r) => r.route == 'deck').length,
        scope == 'control' ? 0 : 1,
      );
      expect(devices.requests.lastWhere((r) => r.route == 'commands').body, {
        'target': 'page.go',
        'args': {'page': scope == 'owner' ? 'weather.detail' : 'clock.face'},
      });
      await closeDetail(tester, devices);
    });
  }
}
