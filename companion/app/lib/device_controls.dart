import 'dart:async';
import 'dart:typed_data';

import 'package:flutter/foundation.dart' show ValueListenable;
import 'package:flutter/material.dart';
import 'package:thinkos_link/thinkos_link.dart';

import 'devices.dart';
import 'remote_slider.dart';

const _modes = {'auto': '自动', 'day': '白天', 'redshift': '红移', 'sleep': '睡眠'};
const _fallbackPages = {
  'clock.face': '时钟',
  'gallery.slideshow': '相册',
  'home.main': '首页',
};
const _sectionTitle = TextStyle(fontSize: 18, fontWeight: FontWeight.w600);
const _caption = TextStyle(fontSize: 14);
const _divider = Padding(
  padding: EdgeInsets.symmetric(vertical: 20),
  child: Divider(height: 1),
);

typedef _Track = ({
  String title,
  String artist,
  String album,
  String kind,
  int index,
  bool seekable,
  bool playing,
});
typedef _Command = void Function(String target, [Map<String, Object?> args]);

class DeviceControls extends StatelessWidget {
  const DeviceControls({
    super.key,
    required this.snapshot,
    required this.peer,
    required this.commands,
    required this.owner,
    required this.notify,
  });
  final ValueListenable<LinkState> snapshot;
  final ThinkosLink? peer;
  final List<String> commands;
  final bool owner;
  final VoidCallback notify;

  @override
  Widget build(BuildContext context) {
    Future<void> send(
      String target, [
      Map<String, Object?> args = const {},
    ]) async {
      final current = peer;
      if (current == null) return;
      try {
        await current.command(target, args);
      } catch (error) {
        if (context.mounted) {
          ScaffoldMessenger.of(context)
              .showSnackBar(SnackBar(content: Text(problem(error))));
        }
      }
    }

    final cover = _Selected<int?>(
      snapshot,
      (state) => state.media?.artRev,
      (rev) => _Cover(
        key: const ValueKey('detail-cover'),
        peer: peer,
        revision: rev,
      ),
    );
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        _divider,
        Row(
          mainAxisAlignment: MainAxisAlignment.spaceBetween,
          children: [
            const Text('显示', style: _sectionTitle),
            _Selected<String>(
              snapshot,
              (state) => state.mode,
              (mode) => Text(_modes[mode] ?? mode, style: _caption),
            ),
          ],
        ),
        const SizedBox(height: 16),
        RemoteSlider(
          RemoteSetting.brightness,
          snapshot,
          peer,
          editable: commands.contains('display.brightness'),
        ),
        _DisplayActions(
          key: const ValueKey('detail-display-actions'),
          peer: peer,
          commands: commands,
          owner: owner,
          send: send,
          notify: notify,
        ),
        _divider,
        const Text('正在播放', style: _sectionTitle),
        const SizedBox(height: 16),
        _Selected<_Track?>(
          snapshot,
          (state) {
            final media = state.media;
            return media == null
                ? null
                : (
                    title: media.title,
                    artist: media.artist,
                    album: media.album,
                    kind: media.kind,
                    index: media.queueIndex,
                    seekable: !media.live && media.durationMs > 0,
                    playing: media.state == 'playing',
                  );
          },
          (track) => _NowPlaying(
            key: const ValueKey('detail-now-playing'),
            track: track,
            cover: cover,
            snapshot: snapshot,
            peer: peer,
            commands: commands,
            send: send,
          ),
        ),
        _divider,
        const Text('声音', style: _sectionTitle),
        const SizedBox(height: 16),
        RemoteSlider(
          RemoteSetting.volume,
          snapshot,
          peer,
          editable: commands.contains('media.volume'),
        ),
      ],
    );
  }
}

class _Selected<T> extends StatefulWidget {
  const _Selected(this.source, this.select, this.builder);
  final ValueListenable<LinkState> source;
  final T Function(LinkState) select;
  final Widget Function(T) builder;
  @override
  State<_Selected<T>> createState() => _SelectedState<T>();
}

class _SelectedState<T> extends State<_Selected<T>> {
  late T value;
  @override
  void initState() {
    super.initState();
    value = widget.select(widget.source.value);
    widget.source.addListener(update);
  }

  void update() {
    final fresh = widget.select(widget.source.value);
    if (value != fresh) setState(() => value = fresh);
  }

  @override
  void didUpdateWidget(_Selected<T> old) {
    super.didUpdateWidget(old);
    if (old.source != widget.source) {
      old.source.removeListener(update);
      widget.source.addListener(update);
    }
    value = widget.select(widget.source.value);
  }

  @override
  void dispose() {
    widget.source.removeListener(update);
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => widget.builder(value);
}

class _DisplayActions extends StatelessWidget {
  const _DisplayActions({
    super.key,
    required this.peer,
    required this.commands,
    required this.owner,
    required this.send,
    required this.notify,
  });
  final ThinkosLink? peer;
  final List<String> commands;
  final bool owner;
  final _Command send;
  final VoidCallback notify;

  Future<Map<String, String>> pages() async {
    final current = peer;
    if (!owner || current == null) return _fallbackPages;
    try {
      final locale = WidgetsBinding.instance.platformDispatcher.locale;
      final deck = await current.deck(
        language: locale.languageCode == 'zh'
            ? locale.toLanguageTag()
            : 'zh-Hans',
      );
      final titles = {
        for (final page in deck.pages)
          page.key: page.title.isEmpty ? page.key : page.title,
      };
      return {
        for (final key in deck.order)
          if (titles.containsKey(key)) key: titles[key]!,
      };
    } catch (_) {
      return _fallbackPages;
    }
  }

  @override
  Widget build(BuildContext context) => OutlinedButtonTheme(
    data: OutlinedButtonThemeData(
      style: OutlinedButton.styleFrom(
        textStyle: Theme.of(context).textTheme.labelLarge?.merge(_caption),
        minimumSize: const Size(60, 42),
        padding: const EdgeInsets.symmetric(horizontal: 12),
        shape: RoundedRectangleBorder(borderRadius: BorderRadius.circular(8)),
      ),
    ),
    child: Wrap(
      spacing: 8,
      runSpacing: 4,
      children: [
        if (commands.contains('mode.set'))
          _MenuAction(
            '模式',
            '切换模式',
            peer,
            () => _modes,
            (value) => send('mode.set', {'mode': value}),
          ),
        if (commands.contains('page.go'))
          _MenuAction(
            '翻页',
            '翻页',
            peer,
            pages,
            (value) => send('page.go', {'page': value}),
          ),
        if (commands.contains('display.wake'))
          OutlinedButton(
            onPressed: peer == null ? null : () => send('display.wake'),
            child: const Text('唤醒'),
          ),
        if (commands.contains('alert.show'))
          OutlinedButton(
            onPressed: peer == null ? null : notify,
            child: const Text('发通知'),
          ),
      ],
    ),
  );
}

class _MenuAction extends StatefulWidget {
  const _MenuAction(
    this.label,
    this.tooltip,
    this.peer,
    this.load,
    this.select,
  );
  final String label, tooltip;
  final ThinkosLink? peer;
  final FutureOr<Map<String, String>> Function() load;
  final ValueChanged<String> select;
  @override
  State<_MenuAction> createState() => _MenuActionState();
}

class _MenuActionState extends State<_MenuAction> {
  bool loading = false;
  Map<String, String> choices = const {};
  Future<void> toggle(MenuController menu) async {
    if (menu.isOpen) {
      menu.close();
      return;
    }
    if (loading) return;
    final peer = widget.peer;
    loading = true;
    try {
      final values = await widget.load();
      if (!mounted || peer != widget.peer) return;
      setState(() => choices = values);
      menu.open();
    } finally {
      loading = false;
    }
  }

  @override
  Widget build(BuildContext context) => MenuAnchor(
    menuChildren: [
      if (choices.isEmpty)
        const MenuItemButton(
          onPressed: null,
          child: Text('暂无页面', style: _caption),
        ),
      for (final entry in choices.entries)
        MenuItemButton(
          onPressed: widget.peer == null
              ? null
              : () => widget.select(entry.key),
          child: Text(entry.value, style: _caption),
        ),
    ],
    builder: (context, menu, child) => Tooltip(
      message: widget.tooltip,
      child: OutlinedButton(
        onPressed: widget.peer == null ? null : () => toggle(menu),
        child: Row(
          mainAxisSize: MainAxisSize.min,
          children: [
            Text(widget.label),
            const SizedBox(width: 2),
            const Icon(Icons.expand_more, size: 16),
          ],
        ),
      ),
    ),
  );
}

class _NowPlaying extends StatelessWidget {
  const _NowPlaying({
    super.key,
    required this.track,
    required this.cover,
    required this.snapshot,
    required this.peer,
    required this.commands,
    required this.send,
  });
  final _Track? track;
  final Widget cover;
  final ValueListenable<LinkState> snapshot;
  final ThinkosLink? peer;
  final List<String> commands;
  final _Command send;
  @override
  Widget build(BuildContext context) {
    final media = track;
    if (media == null) return const Text('暂无播放内容', style: _caption);
    final credit = [
      media.artist,
      media.album,
    ].where((value) => value.isNotEmpty).join('  ');
    bool can(String command) => peer != null && commands.contains(command);
    return Column(
      crossAxisAlignment: CrossAxisAlignment.stretch,
      children: [
        Row(
          children: [
            cover,
            const SizedBox(width: 12),
            Expanded(
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  Text(
                    media.title.isEmpty ? '未命名媒体' : media.title,
                    style: const TextStyle(fontSize: 18),
                    maxLines: 2,
                    overflow: TextOverflow.ellipsis,
                  ),
                  if (credit.isNotEmpty)
                    Text(
                      credit,
                      style: _caption,
                      maxLines: 2,
                      overflow: TextOverflow.ellipsis,
                    ),
                ],
              ),
            ),
          ],
        ),
        if (media.seekable) ...[
          const SizedBox(height: 16),
          RemoteSlider(
            RemoteSetting.position,
            snapshot,
            peer,
            key: ValueKey((
              media.kind,
              media.index,
              media.title,
              media.artist,
              media.album,
            )),
            editable: commands.contains('media.seek'),
          ),
        ],
        Row(
          mainAxisAlignment: MainAxisAlignment.center,
          children: [
            IconButton(
              tooltip: '上一首',
              onPressed: can('media.prev') ? () => send('media.prev') : null,
              icon: const Icon(Icons.skip_previous),
            ),
            const SizedBox(width: 8),
            IconButton.filled(
              tooltip: media.playing ? '暂停' : '播放',
              onPressed: can('media.toggle')
                  ? () => send('media.toggle')
                  : null,
              icon: Icon(media.playing ? Icons.pause : Icons.play_arrow),
            ),
            const SizedBox(width: 8),
            IconButton(
              tooltip: '下一首',
              onPressed: can('media.next') ? () => send('media.next') : null,
              icon: const Icon(Icons.skip_next),
            ),
          ],
        ),
      ],
    );
  }
}

class _Cover extends StatefulWidget {
  const _Cover({super.key, required this.peer, required this.revision});
  final ThinkosLink? peer;
  final int? revision;
  @override
  State<_Cover> createState() => _CoverState();
}

class _CoverState extends State<_Cover> {
  Uint8List? bytes;
  int request = 0;
  @override
  void initState() {
    super.initState();
    load();
  }

  @override
  void didUpdateWidget(_Cover old) {
    super.didUpdateWidget(old);
    if (old.revision != widget.revision || old.peer != widget.peer) load();
  }

  Future<void> load() async {
    final serial = ++request;
    if (widget.revision == null) {
      bytes = null;
      return;
    }
    final peer = widget.peer;
    if (peer == null) return;
    try {
      final fresh = await peer.art();
      if (mounted && serial == request) setState(() => bytes = fresh);
    } on Exception {
      return;
    }
  }

  @override
  Widget build(BuildContext context) {
    const fallback = Center(child: Icon(Icons.music_note, size: 28));
    return ClipRRect(
      borderRadius: BorderRadius.circular(8),
      child: SizedBox.square(
        dimension: 56,
        child: ColoredBox(
          color: Theme.of(context).colorScheme.surfaceContainerHighest,
          child: bytes == null
              ? fallback
              : Image.memory(
                  bytes!,
                  fit: BoxFit.cover,
                  gaplessPlayback: true,
                  errorBuilder: (_, _, _) => fallback,
                ),
        ),
      ),
    );
  }
}
