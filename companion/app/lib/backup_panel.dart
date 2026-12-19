import 'dart:convert';

import 'package:flutter/material.dart';
import 'package:thinkos_link/thinkos_link.dart';

import 'devices.dart';
import 'management_files.dart';
import 'plugin_consent.dart';

class BackupPanel extends StatefulWidget {
  const BackupPanel(
    this.peer,
    this.files, {
    super.key,
    required this.revision,
    required this.install,
  });
  final ThinkosLink peer;
  final ManagementFiles files;
  final int revision;
  final InstallPlugin? install;

  @override
  State<BackupPanel> createState() => _BackupPanelState();
}

class _BackupPanelState extends State<BackupPanel> {
  Map<String, Object?>? document;
  LinkRestorePlan? plan;
  LinkRestoreSettings? restoredSettings;
  LinkRestoreDeck? restoredDeck;
  String? receipt, error, notice;
  bool location = false, busy = false, pendingPreview = false;

  bool hasLocation(Map<String, Object?> data) {
    final settings = data['settings'];
    final system = settings is Map ? settings['system'] : null;
    return system is Map &&
        system.keys.whereType<String>().any(
          (key) => key.startsWith('location.'),
        );
  }

  @override
  void didUpdateWidget(BackupPanel oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (oldWidget.revision != widget.revision && document != null) {
      if (busy) {
        pendingPreview = true;
      } else {
        run(preview);
      }
    }
  }

  Future<void> run(Future<void> Function() action) async {
    if (busy) return;
    setState(() {
      busy = true;
      error = null;
    });
    try {
      await action();
    } catch (failure) {
      if (mounted) setState(() => error = managementProblem(failure));
    } finally {
      if (mounted) {
        setState(() => busy = false);
        if (pendingPreview && document != null) {
          pendingPreview = false;
          run(preview);
        }
      }
    }
  }

  Future<void> export() async {
    final data = await widget.peer.backup(location: location);
    if (!mounted) return;
    final contains = hasLocation(data);
    if (!location && contains) {
      throw const FormatException('设备返回了未经选择的地点数据，无法导出。');
    }
    final saved = await widget.files.save('thinkos-backup.json', data);
    if (saved && mounted) {
      ScaffoldMessenger.of(context).showSnackBar(
        SnackBar(content: Text('备份已导出（${contains ? '包含地点' : '不含地点'}，未加密）')),
      );
    }
  }

  Future<void> choose() async {
    Map<String, Object?>? selected;
    try {
      selected = await widget.files.openBackup();
    } catch (_) {
      if (mounted) {
        setState(() {
          document = null;
          plan = null;
          receipt = null;
          notice = null;
        });
      }
      rethrow;
    }
    if (selected == null || !mounted) return;
    setState(() {
      document = selected;
      notice = null;
      receipt = null;
    });
    await preview();
  }

  Future<void> preview() async {
    final data = document!;
    setState(() {
      plan = null;
      restoredSettings = null;
      restoredDeck = null;
    });
    final next = await widget.peer.previewRestore(data);
    if (mounted) setState(() => plan = next);
  }

  Future<void> apply() async {
    final reviewed = plan!, data = document!;
    setState(() {
      plan = null;
      notice = null;
      receipt = null;
    });
    try {
      final result = await widget.peer.applyRestore(reviewed.planId, data);
      if (!mounted) return;
      final rawSettings = result['settings'],
          rawDeck = result['deck'],
          applied = result['applied'];
      if (rawSettings is! Map<String, Object?> ||
          rawDeck is! Map<String, Object?> ||
          applied is! Map<String, Object?>) {
        throw const FormatException('设备返回的恢复结果不完整，请重新预览。');
      }
      final settings = LinkRestoreSettings.fromJson(rawSettings);
      final deck = LinkRestoreDeck.fromJson(rawDeck);
      final scopes = applied['scopes'];
      setState(() {
        restoredSettings = settings;
        restoredDeck = deck;
        plan = reviewed;
        receipt = [
          '恢复完成',
          if (scopes is List)
            '已写入的设置范围：${scopes.isEmpty ? '无' : scopes.join('、')}',
          if (applied['deck'] == true) '已写入布局',
        ].join('\n');
      });
    } on LinkProblem catch (failure) {
      if (failure.status != 409 || failure.code != 'plan_changed') rethrow;
      if (!mounted) return;
      setState(() => notice = '设备配置已变化，请核对新的预览后再恢复。');
      await preview();
    }
  }

  @override
  Widget build(BuildContext context) {
    final data = document, reviewed = plan;
    final settings = restoredSettings ?? reviewed?.settings;
    final deck = restoredDeck ?? reviewed?.deck;
    final title = Theme.of(context).textTheme.titleMedium;
    return ListView(
      padding: const EdgeInsets.all(16),
      children: [
        Text('导出备份', style: title),
        SwitchListTile(
          key: const ValueKey('backup-location'),
          title: const Text('包含地点'),
          subtitle: Text(
            location ? '导出的 JSON 文件包含已保存的地点，未加密。' : '导出的 JSON 文件不含地点，未加密。',
          ),
          value: location,
          onChanged: busy ? null : (on) => setState(() => location = on),
        ),
        Align(
          alignment: Alignment.centerLeft,
          child: OutlinedButton(
            key: const ValueKey('backup-export'),
            onPressed: busy ? null : () => run(export),
            child: const Text('导出备份文件'),
          ),
        ),
        const Divider(height: 32),
        Text('从文件恢复', style: title),
        Wrap(
          spacing: 12,
          children: [
            OutlinedButton(
              key: const ValueKey('restore-preview'),
              onPressed: busy ? null : () => run(choose),
              child: const Text('选择备份并预览'),
            ),
            if (data != null)
              TextButton(
                onPressed: busy ? null : () => run(preview),
                child: const Text('重新预览'),
              ),
          ],
        ),
        if (busy) const LinearProgressIndicator(),
        if (error != null) ListTile(title: Text(error!)),
        if (receipt != null) ListTile(title: Text(receipt!)),
        if (notice != null) ListTile(title: Text(notice!)),
        if (data != null &&
            reviewed != null &&
            settings != null &&
            deck != null) ...[
          ListTile(
            contentPadding: EdgeInsets.zero,
            title: Text(restoredSettings == null ? '恢复预览' : '恢复结果'),
            subtitle: Text(
              [
                if (data['model'] != null) '来源型号 ${data['model']}',
                hasLocation(data) ? '备份包含地点' : '保留设备当前地点',
              ].join(' · '),
            ),
          ),
          if (restoredSettings == null) const Text('只会改列出的项，其余保持不变'),
          if (settings.changes.isEmpty)
            const ListTile(title: Text('没有可写入的设置变更')),
          for (final change in settings.changes)
            ListTile(
              title: Text('${change.scope} · ${change.key}'),
              subtitle: Text(
                '${jsonEncode(change.from)} → ${jsonEncode(change.to)}',
              ),
            ),
          for (final rejected in settings.rejected)
            ListTile(
              leading: const Icon(Icons.error_outline),
              title: Text('${rejected.scope} · ${rejected.key}'),
              subtitle: Text('该范围未写入 · ${fieldProblem(rejected.reason)}'),
            ),
          ListTile(
            title: const Text('布局'),
            subtitle: Text(
              !deck.change
                  ? '保留设备当前布局'
                  : data['deck'] == null
                  ? '恢复出厂布局'
                  : '采用备份布局\n${jsonEncode(data['deck'])}',
            ),
          ),
          for (final issue in deck.problems)
            ListTile(
              title: Text(
                '${issue.key ?? '布局'} · ${fieldProblem(issue.reason)}',
              ),
            ),
          if (reviewed.plugins.installed.isNotEmpty)
            ListTile(
              title: const Text('已安装的插件'),
              subtitle: Text(reviewed.plugins.installed.join('、')),
            ),
          if (reviewed.plugins.missing.isNotEmpty) Text('缺少的插件', style: title),
          for (final missing in reviewed.plugins.missing)
            ListTile(
              title: Text(missing.id),
              subtitle: Text(
                '备份版本 ${missing.version}${missing.offer ? '' : ' · 目录中不可用'}',
              ),
              trailing: missing.offer
                  ? TextButton(
                      key: ValueKey('restore-install-${missing.id}'),
                      onPressed: busy || widget.install == null
                          ? null
                          : () => widget.install!(missing.id, update: false),
                      child: const Text('安装插件'),
                    )
                  : null,
            ),
          if (restoredSettings == null)
            Align(
              alignment: Alignment.centerLeft,
              child: FilledButton(
                key: const ValueKey('restore-apply'),
                onPressed: busy || (settings.changes.isEmpty && !deck.change)
                    ? null
                    : () => run(apply),
                child: const Text('确认恢复'),
              ),
            ),
        ],
      ],
    );
  }
}
