import 'dart:async';

import 'package:flutter/material.dart';
import 'package:thinkos_link/thinkos_link.dart';

import 'devices.dart';

const _labels = {
  'home': '首页',
  'ambient': '待机',
  'sleep': '睡眠',
  'order': '翻页顺序',
  'hidden': '移出翻页',
};

class DeviceDeckPage extends StatefulWidget {
  const DeviceDeckPage(this.devices, this.id, {super.key});
  final Devices devices;
  final String id;
  @override
  State<DeviceDeckPage> createState() => _DeviceDeckPageState();
}

class _DeviceDeckPageState extends State<DeviceDeckPage> {
  ThinkosLink? peer;
  StreamSubscription<LinkState>? states;
  StreamSubscription<LinkDeckEvent>? changes;
  LinkDeckDescription? data;
  String? error;
  bool busy = false;
  int generation = 0;
  String? pendingRevision;
  String get language {
    final locale = WidgetsBinding.instance.platformDispatcher.locale;
    return locale.languageCode == 'zh' ? locale.toLanguageTag() : 'zh-Hans';
  }

  @override
  void initState() {
    super.initState();
    open();
  }

  Future<void> open() async {
    try {
      final link = await widget.devices.connect(
        widget.devices.saved[widget.id]!,
      );
      if (!mounted) {
        link.close();
        return;
      }
      peer = link;
      changes = link.deckChanges.listen((event) {
        if (busy) {
          pendingRevision = event.rev;
        } else if (data?.rev != event.rev) {
          load();
        }
      });
      states = link
          .watch(
            online: (up) {
              if (up && !busy) load();
            },
          )
          .listen((_) {}, onError: fail);
      await load();
    } catch (e) {
      fail(e);
    }
  }

  void fail(Object e) {
    if (mounted) setState(() => error = problem(e));
  }

  Future<void> load() async {
    final request = ++generation;
    try {
      final fresh = await peer!.deck(language: language);
      if (mounted && generation == request) {
        setState(() {
          data = fresh;
          error = null;
        });
      }
    } catch (e) {
      if (generation == request) fail(e);
    }
  }

  Future<bool> conflict(List<String> keys) async {
    if (!mounted) return false;
    return await showDialog<bool>(
          context: context,
          builder: (dialog) => AlertDialog(
            title: const Text('布局已更改'),
            content: Text(keys.map((k) => _labels[k] ?? k).join('、')),
            actions: [
              TextButton(
                onPressed: () => Navigator.pop(dialog, false),
                child: const Text('保留设备值'),
              ),
              FilledButton(
                onPressed: () => Navigator.pop(dialog, true),
                child: const Text('使用我的修改'),
              ),
            ],
          ),
        ) ??
        false;
  }

  Future<void> edit(LinkDeckConfig? patch) async {
    final base = data;
    if (busy || base == null || peer == null) return;
    ++generation;
    setState(() {
      busy = true;
      error = null;
    });
    try {
      final fresh = await peer!.editDeck(
        base,
        patch,
        resolve: conflict,
        language: language,
      );
      if (mounted) setState(() => data = fresh);
    } on LinkProblem catch (e) {
      const reasons = {
        'unknown_page': '页面已移除',
        'not_navigable': '页面不能加入翻页',
        'role_not_declared': '页面不支持此角色',
        'home_hidden': '首页需要保留在翻页中',
        'duplicate': '页面重复',
      };
      final details = e.problems
          .map(
            (p) => [
              if (p.key != null) p.key!,
              reasons[p.reason] ?? p.reason,
            ].join(' · '),
          )
          .join('\n');
      if (mounted) {
        setState(() => error = details.isEmpty ? problem(e) : details);
      }
    } catch (e) {
      fail(e);
    } finally {
      if (mounted) {
        setState(() => busy = false);
        if (pendingRevision != null && pendingRevision != data?.rev) load();
        pendingRevision = null;
      }
    }
  }

  @override
  void dispose() {
    changes?.cancel();
    states?.cancel();
    peer?.close();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => Scaffold(
    appBar: AppBar(title: const Text('布局')),
    body: Column(
      children: [
        if (error != null)
          ListTile(
            title: Text(error!),
            trailing: IconButton(
              tooltip: '重试',
              icon: const Icon(Icons.refresh),
              onPressed: busy ? null : () => peer == null ? open() : load(),
            ),
          ),
        if (data != null)
          Expanded(
            child: DeckEditor(data!, enabled: !busy, onEdit: edit),
          )
        else if (error == null)
          const Expanded(child: Center(child: CircularProgressIndicator())),
      ],
    ),
  );
}

class DeckEditor extends StatelessWidget {
  const DeckEditor(
    this.deck, {
    super.key,
    required this.enabled,
    required this.onEdit,
  });
  final LinkDeckDescription deck;
  final bool enabled;
  final ValueChanged<LinkDeckConfig?> onEdit;

  @override
  Widget build(BuildContext context) {
    final pages = {for (final p in deck.pages) p.key: p};
    final roles = deck.roles.toJson();
    return ReorderableListView.builder(
      buildDefaultDragHandles: false,
      header: Column(
        children: [
          for (final role in ['home', 'ambient', 'sleep'])
            ListTile(
              title: Text(_labels[role]!),
              trailing: DropdownButton<String>(
                value: roles[role] as String?,
                items: [
                  for (final p in deck.pages.where(
                    (p) => p.roles.contains(role),
                  ))
                    DropdownMenuItem(
                      value: p.key,
                      child: ConstrainedBox(
                        constraints: const BoxConstraints(maxWidth: 160),
                        child: Text(p.title, overflow: TextOverflow.ellipsis),
                      ),
                    ),
                ],
                onChanged: !enabled
                    ? null
                    : (key) {
                        if (key == null || key == roles[role]) return;
                        final reveal =
                            role == 'home' && deck.hidden.contains(key);
                        onEdit(
                          LinkDeckConfig(
                            roles: LinkDeckRoles.fromJson({role: key}),
                            hidden: reveal
                                ? deck.hidden.where((k) => k != key).toList()
                                : null,
                            order: reveal ? [...deck.order, key] : null,
                          ),
                        );
                      },
              ),
            ),
          const ListTile(title: Text('翻页顺序')),
        ],
      ),
      itemCount: deck.order.length,
      onReorderItem: (oldIndex, newIndex) {
        if (!enabled || oldIndex == newIndex) return;
        final order = [...deck.order];
        order.insert(newIndex, order.removeAt(oldIndex));
        onEdit(LinkDeckConfig(order: order));
      },
      itemBuilder: (context, index) {
        final key = deck.order[index];
        return ListTile(
          key: ValueKey(key),
          leading: ReorderableDragStartListener(
            index: index,
            enabled: enabled,
            child: const Icon(Icons.drag_handle),
          ),
          title: Text(pages[key]?.title ?? key),
          trailing: IconButton(
            tooltip: '移出翻页',
            icon: const Icon(Icons.remove_circle_outline),
            onPressed: !enabled || key == deck.roles.home
                ? null
                : () => onEdit(
                    LinkDeckConfig(
                      order: deck.order.where((k) => k != key).toList(),
                      hidden: [...deck.hidden, key],
                    ),
                  ),
          ),
        );
      },
      footer: Column(
        children: [
          if (deck.hidden.isNotEmpty) const ListTile(title: Text('已移出翻页')),
          for (final key in deck.hidden)
            ListTile(
              title: Text(pages[key]?.title ?? key),
              trailing: IconButton(
                tooltip: '加入翻页',
                icon: const Icon(Icons.add_circle_outline),
                onPressed: !enabled
                    ? null
                    : () => onEdit(
                        LinkDeckConfig(
                          order: [...deck.order, key],
                          hidden: deck.hidden.where((k) => k != key).toList(),
                        ),
                      ),
              ),
            ),
          ListTile(
            title: const Text('恢复默认布局'),
            enabled: enabled,
            onTap: !enabled
                ? null
                : () async {
                    final reset = await showDialog<bool>(
                      context: context,
                      builder: (dialog) => AlertDialog(
                        title: const Text('恢复默认布局？'),
                        actions: [
                          TextButton(
                            onPressed: () => Navigator.pop(dialog, false),
                            child: const Text('取消'),
                          ),
                          FilledButton(
                            onPressed: () => Navigator.pop(dialog, true),
                            child: const Text('恢复'),
                          ),
                        ],
                      ),
                    );
                    if (reset == true && context.mounted) onEdit(null);
                  },
          ),
        ],
      ),
    );
  }
}
