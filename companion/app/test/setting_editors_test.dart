import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:thinkos_companion/setting_editors.dart';
import 'package:thinkos_link/thinkos_link.dart';

void main() {
  late ThinkosLink link;
  setUp(() {
    link = ThinkosLink(const LinkAddress('127.0.0.1', 8766));
  });
  tearDown(() => link.close());
  Future<void> open(
    WidgetTester tester,
    Map<String, Object?> field,
    ValueChanged<Object?> result,
  ) async {
    await tester.pumpWidget(
      MaterialApp(
        home: Scaffold(
          body: Builder(
            builder: (context) => TextButton(
              onPressed: () async {
                result(await editSetting(context, link, field, 'zh-Hans'));
              },
              child: const Text('打开'),
            ),
          ),
        ),
      ),
    );
    await tester.tap(find.text('打开'));
    await tester.pumpAndSettle();
  }

  testWidgets(
    'renders an unrecognized plugin number, range, step and device-labelled presets',
    (tester) async {
      Object? value;
      await open(tester, {
        'key': 'third.interval',
        'type': 'number',
        'label': '样本间隔',
        'value': 15,
        'min': 5,
        'max': 65,
        'step': 5,
        'unit': '秒',
        'presets': [
          {'value': 35, 'label': '半分钟加五秒'},
        ],
      }, (v) => value = v);
      expect(find.text('样本间隔'), findsOneWidget);
      expect(find.text('秒'), findsOneWidget);
      await tester.enterText(find.byType(TextField), '13');
      await tester.tap(find.text('保存'));
      await tester.pumpAndSettle();
      expect(find.text('不符合步长'), findsOneWidget);
      await tester.tap(find.text('半分钟加五秒'));
      await tester.tap(find.text('保存'));
      await tester.pumpAndSettle();
      expect(value, 35);
    },
  );
  testWidgets('secret editor opens empty and returns only the new text', (
    tester,
  ) async {
    Object? value;
    await open(tester, {
      'key': 'arbitrary',
      'type': 'text',
      'label': '口令',
      'value': '',
      'default': '',
      'secret': true,
      'set': true,
      'maxLength': 24,
    }, (v) => value = v);
    final field = tester.widget<TextField>(find.byType(TextField));
    expect(field.obscureText, isTrue);
    expect(field.controller!.text, isEmpty);
    await tester.enterText(find.byType(TextField), 'test value');
    await tester.tap(find.text('保存'));
    await tester.pumpAndSettle();
    expect(value, 'test value');
  });
  testWidgets('keeps time in HH:mm with five-minute increments', (
    tester,
  ) async {
    Object? value;
    await open(tester, {
      'key': 'at',
      'type': 'time',
      'label': '起始时间',
      'value': '07:05',
    }, (v) => value = v);
    final inputs = tester
        .widgetList<DropdownButton<int>>(find.byType(DropdownButton<int>))
        .toList();
    expect(inputs.first.items!.length, 24);
    expect(
      inputs.last.items!.map((i) => i.value),
      Iterable.generate(12, (i) => i * 5),
    );
    await tester.tap(find.text('保存'));
    await tester.pumpAndSettle();
    expect(value, '07:05');
  });
}
