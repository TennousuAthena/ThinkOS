import 'dart:async';
import 'dart:io';
import 'dart:typed_data';

import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:image/image.dart' as raster;
import 'package:thinkos_companion/detail.dart';
import 'package:thinkos_companion/devices.dart';
import 'package:thinkos_link/thinkos_link.dart';

import 'management_fixture.dart';

const detailCommands = [
  'device.identify',
  'display.brightness',
  'mode.set',
  'page.go',
  'display.wake',
  'alert.show',
  'media.prev',
  'media.next',
  'media.toggle',
  'media.seek',
  'media.volume',
];
const detailPages = {
  'home.main': '首页',
  'clock.face': '时钟',
  'gallery.slideshow': '相册',
  'tiles.main': '磁贴',
  'tiles.apps': '应用',
  'aero.main': '天气',
  'weather.detail': '天气详情',
};
const detailMedia = LinkMedia(
  state: 'playing',
  kind: 'audio',
  title: '月光奏鸣曲',
  artist: '贝多芬',
  album: '钢琴奏鸣曲',
  artRev: 1,
  positionMs: 62000,
  durationMs: 258000,
  live: false,
  queueIndex: 0,
  queueLength: 4,
);

class DetailFixture extends MemoryDevices {
  DetailFixture({bool control = false, bool playing = true})
    : super((_) => (404, <String, Object?>{}), files: MemoryFiles()) {
    final savedDevice = device('1', '客厅', role: control ? 'control' : 'owner');
    id = savedDevice.id;
    descriptions[id] = LinkDevice.fromJson({
      ...descriptions[id]!.toJson(),
      'model': 'ThinkSmart View',
      'commands': detailCommands,
      'features': [
        'deck',
        'settings',
        'transfer',
        'plugins',
        'update',
        'diagnostics',
        'backup',
      ],
    });
    current = LinkState(
      rev: 1,
      attention: 'AWAKE',
      mode: 'redshift',
      theme: 'DARK',
      page: 'home.main',
      volume: const LinkVolume(level: 80, muted: false),
      brightness: const LinkBrightness(level: 100),
      media: playing ? detailMedia : null,
      clients: const LinkConnectionCount(connected: 1),
    );
    readArt = () async => cover;
  }
  late final String id;
  late LinkState current;
  bool offline = false;
  @override
  Future<ThinkosLink> connect(SavedDevice item) async {
    if (offline) throw const SocketException('offline');
    return super.connect(item);
  }

  @override
  LinkState get state => current;
  static Uint8List recordSleeve(int center) {
    final image = raster.Image(width: 80, height: 80);
    raster.fill(image, color: raster.ColorRgb8(68, 102, 108));
    for (final radius in [39, 34, 28, 22, 15]) {
      raster.drawCircle(
        image,
        x: 29,
        y: 47,
        radius: radius,
        color: raster.ColorRgb8(170, 204, 197),
      );
    }
    raster.fillCircle(
      image,
      x: 29,
      y: 47,
      radius: 10,
      color: raster.ColorRgb8(center, 175, 110),
    );
    return raster.encodePng(image);
  }

  final Uint8List cover = recordSleeve(231);
  FutureOr<Reply> Function(MemoryRequest)? onCommand;
  bool deckFails = false;
  @override
  FutureOr<Reply> Function(MemoryRequest) get respond => (request) {
    if (request.route == 'commands') {
      return onCommand?.call(request) ??
          (200, {'ok': true, 'rev': current.rev});
    }
    if (request.route == 'deck' && !deckFails) {
      const roles = {
        'home': 'home.main',
        'ambient': 'home.main',
        'sleep': 'clock.face',
      };
      return (
        200,
        {
          'rev': 'layout-1',
          'order': detailPages.keys.toList(),
          'hidden': [],
          'roles': roles,
          'defaults': {'order': detailPages.keys.toList(), 'roles': roles},
          'pages': [
            for (final item in detailPages.entries)
              {
                'key': item.key,
                'plugin': item.key.split('.').first,
                'title': item.value,
                'roles': [],
                'inDeck': true,
              },
          ],
        },
      );
    }
    return (
      403,
      {
        'error': {'code': 'forbidden', 'message': 'forbidden'},
      },
    );
  };
  void change(Document changes) {
    final rev = current.rev + 1;
    current = LinkState.fromJson({...current.toJson(), ...changes, 'rev': rev});
    event({'type': 'patch', 'rev': rev, 'changed': changes});
  }

  void value(String command, int level) => change(switch (command) {
    'media.volume' => {
      'volume': {'level': level, 'muted': false},
    },
    'display.brightness' => {
      'brightness': {'level': level},
    },
    _ => {
      'media': {...current.media!.toJson(), 'positionMs': level},
    },
  });
  Widget page() =>
      DevicePage(this, id, onRemoved: () {}, onRepair: () {}, onBack: () {});
}

Future<void> settleDetail(WidgetTester tester) async {
  for (var frame = 0; frame < 4; frame++) {
    await tester.pump();
  }
}

Future<void> closeDetail(WidgetTester tester, DetailFixture devices) async {
  await tester.pumpWidget(const SizedBox());
  devices.disconnectEvents();
  await tester.pump(const Duration(seconds: 11));
  devices.dispose();
}
