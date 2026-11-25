import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:thinkos_companion/deck_page.dart';
import 'package:thinkos_link/thinkos_link.dart';

void main() {
  const roles = LinkDeckRoles(
    home: 'home.main',
    ambient: 'home.main',
    sleep: 'clock.face',
  );
  const deck = LinkDeckDescription(
    rev: 'one',
    order: ['home.main', 'clock.face'],
    hidden: ['tiles.main'],
    roles: roles,
    defaults: LinkDeckDefaults(
      order: ['home.main', 'clock.face', 'tiles.main'],
      roles: roles,
    ),
    pages: [
      LinkDeckPage(
        key: 'home.main',
        plugin: 'home',
        title: '主页',
        roles: ['home', 'ambient'],
        inDeck: true,
      ),
      LinkDeckPage(
        key: 'clock.face',
        plugin: 'clock',
        title: '时钟',
        roles: ['sleep', 'ambient'],
        inDeck: true,
      ),
      LinkDeckPage(
        key: 'tiles.main',
        plugin: 'tiles',
        title: '磁贴',
        roles: ['home'],
        inDeck: false,
      ),
    ],
  );
  testWidgets(
    'home stays in the deck and assigning a hidden candidate reveals it',
    (tester) async {
      LinkDeckConfig? sent;
      await tester.pumpWidget(
        MaterialApp(
          home: Scaffold(
            body: DeckEditor(
              deck,
              enabled: true,
              onEdit: (patch) => sent = patch,
            ),
          ),
        ),
      );
      final homeRow = find.byKey(const ValueKey('home.main'));
      expect(
        tester
            .widget<IconButton>(
              find.descendant(of: homeRow, matching: find.byType(IconButton)),
            )
            .onPressed,
        isNull,
      );
      final selects = tester
          .widgetList<DropdownButton<String>>(
            find.byType(DropdownButton<String>),
          )
          .toList();
      expect(selects[0].items!.map((i) => i.value), [
        'home.main',
        'tiles.main',
      ]);
      expect(selects[2].items!.map((i) => i.value), ['clock.face']);
      selects[0].onChanged!('tiles.main');
      expect(sent!.roles!.home, 'tiles.main');
      expect(sent!.hidden, isEmpty);
      expect(sent!.order!.last, 'tiles.main');
      final list = tester.widget<ReorderableListView>(
        find.byType(ReorderableListView),
      );
      list.onReorderItem!(1, 0);
      expect(sent!.order, ['clock.face', 'home.main']);
      await tester.tap(
        find.descendant(
          of: find.byKey(const ValueKey('clock.face')),
          matching: find.byType(IconButton),
        ),
      );
      expect(sent!.hidden, ['tiles.main', 'clock.face']);
      await tester.ensureVisible(find.text('恢复默认布局'));
      await tester.tap(find.text('恢复默认布局'));
      await tester.pumpAndSettle();
      await tester.tap(find.text('取消'));
      await tester.pumpAndSettle();
      expect(sent, isNotNull);
      await tester.tap(find.text('恢复默认布局'));
      await tester.pumpAndSettle();
      await tester.tap(find.text('恢复'));
      await tester.pumpAndSettle();
      expect(sent, isNull);
    },
  );
}
