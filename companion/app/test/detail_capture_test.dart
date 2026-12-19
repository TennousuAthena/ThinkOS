import 'dart:io';
import 'dart:ui' as ui;

import 'package:flutter/material.dart';
import 'package:flutter/rendering.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';

import 'detail_fixture.dart';

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  final stage = Platform.environment['LINK_UI_CAPTURE'];
  if (stage == null) return;
  final directory = Directory('../../artifacts/link/LINK-UI/$stage');
  setUpAll(() async {
    await directory.create(recursive: true);
    final chinese = FontLoader('Screenshot Chinese')
      ..addFont(
        File('/System/Library/Fonts/STHeiti Light.ttc')
            .readAsBytes()
            .then(ByteData.sublistView),
      );
    final latin = FontLoader('Screenshot Text')
      ..addFont(rootBundle.load('fonts/Roboto-Regular.ttf'));
    final icons = FontLoader('MaterialIcons')
      ..addFont(rootBundle.load('fonts/MaterialIcons-Regular.otf'));
    await Future.wait([chinese.load(), latin.load(), icons.load()]);
  });
  for (final width in [600, 390]) {
    for (final brightness in Brightness.values) {
      for (final status in ['playing', 'empty', 'offline', 'control']) {
        testWidgets('$stage $width ${brightness.name} $status', (tester) async {
          tester.view.devicePixelRatio = 1;
          tester.view.physicalSize = Size(width.toDouble(), 844);
          addTearDown(tester.view.resetPhysicalSize);
          addTearDown(tester.view.resetDevicePixelRatio);
          final devices = DetailFixture(
            control: status == 'control',
            playing: status != 'empty',
          );
          final key = GlobalKey();
          await tester.pumpWidget(
            RepaintBoundary(
              key: key,
              child: MaterialApp(
                debugShowCheckedModeBanner: false,
                theme: ThemeData(
                  useMaterial3: true,
                  colorScheme: ColorScheme.fromSeed(
                    seedColor: const Color(0xff345b66),
                    brightness: brightness,
                  ),
                  fontFamily: 'Screenshot Text',
                  fontFamilyFallback: const ['Screenshot Chinese'],
                ),
                home: devices.page(),
              ),
            ),
          );
          await settleDetail(tester);
          final scrollable = tester.state<ScrollableState>(
            find.byType(Scrollable).first,
          );
          while (scrollable.position.maxScrollExtent > 0.5) {
            tester.view.physicalSize = Size(
              width.toDouble(),
              tester.view.physicalSize.height +
                  scrollable.position.maxScrollExtent.ceil(),
            );
            await tester.pump();
          }
          await tester.pump(const Duration(milliseconds: 16));
          expect(find.text('已连接'), findsOneWidget);
          expect(
            find.text('布局'),
            status == 'control' ? findsNothing : findsOneWidget,
          );
          if (status == 'empty') {
            expect(find.text('暂无播放内容'), findsOneWidget);
          } else {
            bool paintedCover() => tester
                .widgetList<RawImage>(find.byType(RawImage))
                .any((image) => image.image != null);
            for (var frame = 0; !paintedCover() && frame < 50; frame++) {
              await tester.runAsync(
                () => Future<void>.delayed(const Duration(milliseconds: 10)),
              );
              await tester.pump(const Duration(milliseconds: 1));
            }
            expect(
              paintedCover(),
              isTrue,
              reason: 'Wait for the album cover to decode and paint',
            );
          }
          if (status == 'offline') {
            expect(
              devices.requests.any((request) => request.route == 'events'),
              isTrue,
            );
            devices.offline = true;
            devices.disconnectEvents();
            for (
              var frame = 0;
              find.text('已连接').evaluate().isNotEmpty && frame < 40;
              frame++
            ) {
              await tester.runAsync(
                () => Future<void>.delayed(const Duration(milliseconds: 5)),
              );
              await tester.pump(const Duration(milliseconds: 50));
            }
            expect(find.text('离线'), findsOneWidget);
            expect(
              tester
                  .widgetList<Slider>(find.byType(Slider))
                  .every((slider) => slider.onChanged == null),
              isTrue,
            );
          }
          await tester.pump(const Duration(milliseconds: 200));
          final boundary =
              key.currentContext!.findRenderObject()! as RenderRepaintBoundary;
          await tester.runAsync(() async {
            final image = await boundary.toImage();
            try {
              final png = await image.toByteData(
                format: ui.ImageByteFormat.png,
              );
              await File(
                '${directory.path}/$width-${brightness.name}-$status.png',
              ).writeAsBytes(png!.buffer.asUint8List());
            } finally {
              image.dispose();
            }
          });
          await closeDetail(tester, devices);
        });
      }
    }
  }
}
