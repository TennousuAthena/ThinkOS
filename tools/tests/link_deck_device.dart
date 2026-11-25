import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'package:thinkos_link/thinkos_link.dart';

Future<void> main(List<String> args) async {
  final output = Directory(args.first);
  final input = StreamIterator(
    stdin.transform(utf8.decoder).transform(const LineSplitter()),
  );
  Future<String> local(String action) async {
    stdout.writeln('LOCAL ' + action);
    if (!await input.moveNext().timeout(const Duration(minutes: 8)))
      throw StateError('USB driver closed');
    return input.current;
  }

  void check(bool ok, String label) {
    if (!ok) throw StateError(label);
    stdout.writeln('PASS ' + label);
  }

  final reference = jsonDecode(
    File(output.path + '/reference-layout.json').readAsStringSync(),
  ) as Map;
  final qr = LinkQr.parse(await local('qr'));
  final peer = ThinkosLink(
    qr.addresses.first,
    expectedFingerprint: qr.fingerprint,
  );
  final online = Completer<void>();
  ThinkosLink? watcher;
  StreamSubscription<LinkState>? subscription;
  bool paired = false;
  Future<void> act(String command) async {
    await local('deck ' + command);
  }

  Future<LinkDeckDescription> poll(
    bool Function(LinkDeckDescription) predicate,
  ) async {
    for (var attempt = 0; attempt < 35; attempt++) {
      final d = await peer.deck();
      if (predicate(d)) return d;
      await Future<void>.delayed(const Duration(milliseconds: 400));
    }
    throw StateError('Device catalog did not converge');
  }

  try {
    await peer.hello(expectedId: qr.deviceId);
    await peer.pairQr(qr, newClientId(), '布局验收', 'macos');
    paired = true;
    final events = ThinkosLink(
      qr.addresses.first,
      expectedFingerprint: qr.fingerprint,
      token: peer.token,
    );
    watcher = events;
    await events.hello(expectedId: qr.deviceId);
    subscription = events.watch().listen(
      (_) {
        if (!online.isCompleted) online.complete();
      },
      onError: (Object e) {
        if (!online.isCompleted) online.completeError(e);
      },
    );
    await online.future.timeout(const Duration(seconds: 8));
    final base = await peer.deck(language: 'zh-Hans');
    check(
      jsonEncode(base.order) == jsonEncode(reference['order']) &&
          jsonEncode(base.roles.toJson()) == jsonEncode(reference['roles']),
      'baseline order and roles',
    );
    final en = await peer.deck(language: 'en');
    check(
      base.pages.any(
        (p) => en.pages.singleWhere((v) => v.key == p.key).title != p.title,
      ),
      'native localized page titles',
    );
    if (args.contains('fault')) {
      await act('modeBaseline');
      final modeDeck = await peer.putDeck(
        base.rev,
        const LinkDeckConfig(
          roles: LinkDeckRoles(
            home: 'aero.main',
            ambient: 'gallery.slideshow',
            sleep: 'clock.face',
          ),
        ),
      );
      await act('open aero.main');
      await peer.command('mode.set', {'mode': 'sleep'});
      await act('modeCheck sleep');
      check(
        (await peer.state()).page == 'aero.main',
        'manual sleep keeps an ordinary foreground page',
      );
      await peer.command('mode.set', {'mode': 'auto'});
      await act('modeCheck day');
      await act('open gallery.slideshow');
      await peer.command('mode.set', {'mode': 'sleep'});
      await act('wait clock.face');
      await act('modeCheck sleep');
      await peer.command('mode.set', {'mode': 'auto'});
      await act('modeCheck day');
      await act('home aero.main');
      check(
        (await peer.state()).page == 'aero.main',
        'manual sleep redirects the ambient page; Home uses the assigned page after exit',
      );
      await peer.putDeck(
        modeDeck.rev,
        const LinkDeckConfig(hidden: ['tiles.apps']),
      );
      await act('damage');
      final fresh = await peer.deck();
      check(
        jsonEncode(fresh.order) == jsonEncode(base.order) &&
            jsonEncode(fresh.roles.toJson()) == jsonEncode(base.roles.toJson()),
        'damaged file falls back on cold restart',
      );
      await act('reset');
      check(
        (await peer.deck()).roles.home == base.roles.home,
        'native reset removes damaged config',
      );
      return;
    }
    await act('open weather.detail');
    final custom = await peer.putDeck(
      base.rev,
      const LinkDeckConfig(
        order: [
          'tiles.main',
          'clock.face',
          'gallery.slideshow',
          'home.main',
          'aero.main',
        ],
        hidden: ['tiles.apps', 'weather.detail'],
        roles: LinkDeckRoles(
          home: 'tiles.main',
          ambient: 'gallery.slideshow',
          sleep: 'clock.face',
        ),
      ),
    );
    check(
      (await peer.state()).page == 'weather.detail',
      'writing does not move the current hidden page',
    );
    await act('swipe tiles.main');
    await act('swipe clock.face');
    await act('home tiles.main');
    await act('shot custom-home');
    await act('attention ASLEEP');
    await act('wait clock.face');
    await act('attention AWAKE');
    await act('wait tiles.main');
    await act('attention AMBIENT');
    await act('wait gallery.slideshow');
    await act('shot custom-ambient');
    await act('attention AWAKE');
    await act('safe true');
    final safe = await peer.deck();
    check(
      jsonEncode(safe.order) == jsonEncode(base.order) &&
          safe.roles.home == base.roles.home,
      'safe mode ignores stored overrides',
    );
    await act('home home.main');
    await act('safe false');
    final same = await peer.putDeck(
      (await peer.deck()).rev,
      LinkDeckConfig(
        order: custom.order,
        hidden: custom.hidden,
        roles: const LinkDeckRoles(
          home: 'aero.main',
          ambient: 'clock.face',
          sleep: 'clock.face',
        ),
      ),
    );
    await act('home aero.main');
    await act('open clock.face');
    await act('theme NIGHT');
    await act('wait clock.face');
    await act('theme');
    const extra = 'link-deck-acceptance.main';
    await act('install');
    final added = await poll((d) => d.order.contains(extra));
    check(
      added.order.last == extra && added.roles.ambient == same.roles.ambient,
      'new page appends without taking ambient',
    );
    await peer.putDeck(
      added.rev,
      LinkDeckConfig(
        order: [extra, ...same.order],
        hidden: same.hidden,
        roles: const LinkDeckRoles(
          home: 'aero.main',
          ambient: extra,
          sleep: 'clock.face',
        ),
      ),
    );
    await act('uninstall');
    final removed = await poll((d) => !d.pages.any((p) => p.key == extra));
    check(
      removed.roles.ambient == base.roles.ambient &&
          !removed.order.contains(extra),
      'removing assigned page restores factory role',
    );
    final event = events.deckChanges
        .firstWhere((e) => e.rev != removed.rev)
        .timeout(const Duration(seconds: 50));
    await act('reset');
    final restored = await peer.deck();
    final message = await event;
    check(
      message.rev == restored.rev &&
          jsonEncode(restored.order) == jsonEncode(base.order) &&
          jsonEncode(restored.roles.toJson()) ==
              jsonEncode(base.roles.toJson()),
      'confirmed native reset and WebSocket revision',
    );
    final saved = await peer.putDeck(
      restored.rev,
      const LinkDeckConfig(hidden: ['tiles.apps']),
    );
    final deleted = await peer.resetDeck(saved.rev);
    check(
      jsonEncode(deleted.order) == jsonEncode(restored.order) &&
          jsonEncode(deleted.roles.toJson()) ==
              jsonEncode(restored.roles.toJson()),
      'DELETE and local reset agree',
    );
    File(output.path + '/device-final-layout.json').writeAsStringSync(
      const JsonEncoder.withIndent('  ').convert(deleted.toJson()),
    );
  } finally {
    watcher?.close();
    await subscription?.cancel();
    if (paired) {
      try {
        final current = await peer.deck();
        await peer.resetDeck(current.rev);
      } finally {
        await peer.remove('self');
      }
    }
    peer.close();
    await input.cancel();
  }
}
