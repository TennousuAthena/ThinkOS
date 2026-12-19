import 'dart:async';

import 'package:flutter/material.dart';
import 'package:thinkos_link/thinkos_link.dart';

import 'devices.dart';
import 'setting_editors.dart';

class DeviceSettingsPage extends StatefulWidget {
  const DeviceSettingsPage(this.devices, this.id, {super.key});
  final Devices devices;
  final String id;
  @override
  State<DeviceSettingsPage> createState() => _DeviceSettingsPageState();
}

class _DeviceSettingsPageState extends State<DeviceSettingsPage> {
  ThinkosLink? peer;
  List<LinkSettingsScope>? scopes;
  String? error;
  StreamSubscription<LinkState>? states;
  StreamSubscription<LinkSettingsEvent>? changes;
  final connections = StreamController<void>.broadcast();
  int request = 0;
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
      changes = link.settingsChanges.listen((_) {
        if (mounted && ModalRoute.of(context)?.isCurrent == true) load();
      });
      states = link
          .watch(
            online: (up) {
              if (up && mounted) {
                connections.add(null);
                load();
              }
            },
          )
          .listen(
            (_) {},
            onError: (Object value) {
              if (mounted) setState(() => error = problem(value));
            },
          );
      await load();
    } catch (e) {
      if (mounted) setState(() => error = problem(e));
    }
  }

  Future<void> load() async {
    final id = ++request;
    try {
      final result = await peer!.settingsScopes(language: language);
      if (mounted && id == request) {
        setState(() {
          scopes = result;
          error = null;
        });
      }
    } catch (e) {
      if (mounted && id == request) setState(() => error = problem(e));
    }
  }

  @override
  void dispose() {
    peer?.close();
    states?.cancel();
    changes?.cancel();
    connections.close();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) => Scaffold(
    appBar: AppBar(title: const Text('设置')),
    body: ListView(
      children: [
        if (error != null)
          ListTile(
            title: Text(error!),
            trailing: IconButton(
              tooltip: '重试',
              icon: const Icon(Icons.refresh),
              onPressed: peer == null ? open : load,
            ),
          ),
        if (scopes == null && error == null) const LinearProgressIndicator(),
        for (final entry in scopes ?? <LinkSettingsScope>[])
          ListTile(
            title: Text(entry.name),
            trailing: const Icon(Icons.chevron_right),
            onTap: () async {
              await Navigator.push<void>(
                context,
                MaterialPageRoute(
                  builder: (_) =>
                      ScopeSettings(peer!, entry, language, connections.stream),
                ),
              );
              if (mounted) await load();
            },
          ),
      ],
    ),
  );
}

class ScopeSettings extends StatefulWidget {
  const ScopeSettings(
    this.peer,
    this.scope,
    this.language,
    this.connections, {
    super.key,
  });
  final ThinkosLink peer;
  final LinkSettingsScope scope;
  final String language;
  final Stream<void> connections;
  @override
  State<ScopeSettings> createState() => _ScopeSettingsState();
}

class _ScopeSettingsState extends State<ScopeSettings> {
  LinkSettingsPage? page, system;
  StreamSubscription<LinkSettingsEvent>? events;
  StreamSubscription<void>? connections;
  final pendingRevisions = <String, String>{};
  String? issue;
  bool editing = false;
  int request = 0;
  String get scope => widget.scope.scope;
  String get language => widget.language;
  ThinkosLink get peer => widget.peer;
  @override
  void initState() {
    super.initState();
    events = peer.settingsChanges.listen((e) {
      if (e.scope != scope && e.scope != 'system') return;
      if (editing) {
        pendingRevisions[e.scope] = e.rev;
      } else if (revisionFor(e.scope) != e.rev) {
        load();
      }
    });
    connections = widget.connections.listen((_) => load());
    load();
  }

  @override
  void dispose() {
    events?.cancel();
    connections?.cancel();
    super.dispose();
  }

  String? revisionFor(String owner) => owner == scope ? page?.rev : system?.rev;

  Future<void> load({LinkSettingsPage? updatedSystem}) async {
    final stamp = ++request;
    try {
      final fresh = await peer.settingsPage(scope, language: language);
      final related = scope == 'system'
          ? fresh
          : fresh.fields.any((f) => f['scope'] == 'system')
          ? updatedSystem ??
                await peer.settingsPage('system', language: language)
          : null;
      if (mounted && stamp == request) {
        setState(() {
          page = fresh;
          system = related;
        });
      }
    } catch (e) {
      if (mounted && stamp == request) setState(() => issue = problem(e));
    }
  }

  Future<bool> conflict(LinkSettingsPage fresh, List<String> changed) async {
    if (!mounted) return false;
    final names = changed
        .map(
          (key) =>
              fresh.fields
                  .where((f) => f['key'] == key)
                  .firstOrNull?['label'] ??
              key,
        )
        .join('、');
    return await showDialog<bool>(
          context: context,
          builder: (dialog) => AlertDialog(
            title: const Text('设置已更改'),
            content: Text(names),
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

  Future<void> edit(
    Map<String, Object?>? field, {
    bool reset = false,
    Object? direct,
  }) async {
    if (editing || page == null) return;
    final base = field?['scope'] == 'system' ? system : page;
    if (base == null) return;
    final key = field?['key'] as String?;
    final current = key == null
        ? null
        : base.fields.where((f) => f['key'] == key).firstOrNull;
    if (key != null && (current == null || current['deviceOnly'] == true)) {
      return;
    }
    setState(() {
      editing = true;
      issue = null;
    });
    try {
      Object? value = direct;
      if (!reset && value == null) {
        value = await editSetting(context, peer, current!, language);
        if (value == null || !mounted) return;
      }
      final updated = await peer.editSettings(
        base,
        key == null ? null : [key],
        (rev) async {
          if (reset) {
            return peer.resetSettings(
              base.scope,
              rev,
              keys: key == null ? null : [key],
              language: language,
            );
          }
          if (value is LinkPlaceSelection) {
            await peer.selectPlace(rev, value, language: language);
            return peer.settingsPage('system', language: language);
          }
          return peer.changeSettings(base.scope, rev, {
            key!: value,
          }, language: language);
        },
        conflict,
        language: language,
      );
      if (mounted && updated.scope == scope) {
        ++request;
        setState(() {
          page = updated;
          if (scope == 'system') system = updated;
        });
      } else if (mounted) {
        await load(updatedSystem: updated);
      }
    } catch (e) {
      if (mounted) setState(() => issue = settingError(e, base.fields));
    } finally {
      if (mounted) {
        setState(() => editing = false);
        final refresh = pendingRevisions.entries.any(
          (entry) => revisionFor(entry.key) != entry.value,
        );
        pendingRevisions.clear();
        if (refresh) await load();
      }
    }
  }

  Widget row(Map<String, Object?> field) {
    final title = field['label'] as String,
        locked = field['deviceOnly'] == true;
    final subtitle = [
      if (field['warn'] is String) field['warn'] as String,
      if (field['type'] != 'bool' &&
          field['display']?.toString().isNotEmpty == true)
        field['display'].toString(),
    ];
    return ListTile(
      title: Text(title),
      subtitle: subtitle.isEmpty ? null : Text(subtitle.join('\n')),
      onTap: editing || locked
          ? null
          : () => field['type'] == 'bool'
                ? edit(field, direct: field['value'] != true)
                : edit(field),
      trailing: Row(
        mainAxisSize: MainAxisSize.min,
        children: [
          if (locked)
            const Icon(Icons.lock_outline, semanticLabel: '仅可在设备上修改')
          else if (field['overridden'] == true)
            IconButton(
              tooltip: '恢复默认',
              icon: const Icon(Icons.restore),
              onPressed: editing ? null : () => edit(field, reset: true),
            ),
          if (field['type'] == 'bool')
            Switch(
              value: field['value'] == true,
              onChanged: locked || editing
                  ? null
                  : (v) => edit(field, direct: v),
            ),
        ],
      ),
    );
  }

  List<Widget> form(List<Map<String, Object?>> fields) {
    List<Widget> rows(Iterable<Map<String, Object?>> selected) {
      String? last;
      final result = <Widget>[];
      for (final field in selected) {
        final group = field['group'] as String?;
        if (group != null && last != group) {
          result.add(
            Padding(
              padding: const EdgeInsets.fromLTRB(16, 12, 16, 0),
              child: Text(group),
            ),
          );
        }
        last = group;
        result.add(row(field));
      }
      return result;
    }

    final advanced = fields.where((f) => f['level'] == 'advanced');
    return [
      ...rows(fields.where((f) => f['level'] != 'advanced')),
      if (advanced.isNotEmpty)
        ExpansionTile(title: const Text('高级'), children: rows(advanced)),
    ];
  }

  @override
  Widget build(BuildContext context) {
    final data = page;
    return Scaffold(
      appBar: AppBar(
        title: Text(data?.name ?? widget.scope.name),
        actions: [
          IconButton(
            icon: const Icon(Icons.restore),
            tooltip: '恢复此范围默认值',
            onPressed: data == null || editing
                ? null
                : () => edit(null, reset: true),
          ),
        ],
      ),
      body: ListView(
        children: [
          if (issue != null)
            ListTile(
              title: Text(issue!),
              trailing: IconButton(
                tooltip: '重试',
                icon: const Icon(Icons.refresh),
                onPressed: load,
              ),
            ),
          if (data == null || editing) const LinearProgressIndicator(),
          if (data != null && data.sections == null) ...form(data.fields),
          if (data != null && data.sections != null)
            ...form(
              data.fields
                  .where(
                    (field) => !data.sections!.any(
                      (section) => section['id'] == field['section'],
                    ),
                  )
                  .toList(),
            ),
          if (data != null && data.sections != null)
            for (final section in data.sections!)
              if (data.fields.any((f) => f['section'] == section['id']))
                ExpansionTile(
                  key: PageStorageKey(section['id']),
                  title: Text(section['label'] as String),
                  children: form(
                    data.fields
                        .where((f) => f['section'] == section['id'])
                        .toList(),
                  ),
                ),
        ],
      ),
    );
  }
}
