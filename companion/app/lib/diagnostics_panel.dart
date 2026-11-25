import 'dart:convert';

import 'package:flutter/material.dart';
import 'package:thinkos_link/thinkos_link.dart';

import 'devices.dart';
import 'management_files.dart';

class DiagnosticsPanel extends StatefulWidget {
  const DiagnosticsPanel(this.peer, this.files, {super.key});
  final ThinkosLink peer;
  final ManagementFiles files;

  @override
  State<DiagnosticsPanel> createState() => _DiagnosticsPanelState();
}

class _DiagnosticsPanelState extends State<DiagnosticsPanel> {
  Map<String, Object?>? report;
  String? error;
  bool logs = false, saving = false;
  int generation = 0;

  @override
  void initState() {
    super.initState();
    load();
  }

  Future<void> load() async {
    final request = ++generation;
    setState(() {
      report = null;
      error = null;
    });
    try {
      final includeLogs = logs;
      final data = await widget.peer.diagnostics(logs: includeLogs);
      if (mounted && request == generation) {
        setState(
          () => report = {
            for (final entry in data.entries)
              if (includeLogs || entry.key != 'logs') entry.key: entry.value,
          },
        );
      }
    } catch (failure) {
      if (mounted && request == generation) {
        setState(() => error = managementProblem(failure));
      }
    }
  }

  Future<void> export() async {
    final snapshot = report;
    if (snapshot == null || saving) return;
    setState(() {
      saving = true;
      error = null;
    });
    try {
      final saved = await widget.files.save(
        'thinkos-diagnostics.json',
        snapshot,
      );
      if (saved && mounted) {
        ScaffoldMessenger.of(context)
            .showSnackBar(const SnackBar(content: Text('诊断包已导出')));
      }
    } catch (failure) {
      if (mounted) setState(() => error = managementProblem(failure));
    } finally {
      if (mounted) setState(() => saving = false);
    }
  }

  @override
  Widget build(BuildContext context) {
    final data = report;
    const sections = {
      'app': 'ThinkOS 版本',
      'device': '设备',
      'modules': '系统模块',
      'link': '伙伴连接',
      'plugins': '插件状态',
      'overrides': '改过的设置键',
      'crashes': '最近错误',
      'storage': '存储',
      'update': '系统更新',
      'logs': '应用日志',
    };
    return ListView(
      padding: const EdgeInsets.all(16),
      children: [
        SwitchListTile(
          key: const ValueKey('diagnostics-logs'),
          title: const Text('包含最近的应用日志'),
          value: logs,
          onChanged: saving
              ? null
              : (on) {
                  setState(() => logs = on);
                  load();
                },
        ),
        Wrap(
          spacing: 12,
          children: [
            OutlinedButton(
              onPressed: saving ? null : load,
              child: const Text('刷新诊断'),
            ),
            FilledButton(
              key: const ValueKey('diagnostics-export'),
              onPressed: data == null || saving ? null : export,
              child: const Text('导出诊断包'),
            ),
          ],
        ),
        if (error != null) ListTile(title: Text(error!)),
        if (data == null && error == null) const LinearProgressIndicator(),
        if (data != null) ...[
          if (data['generatedAt'] case final int at
              when at >= 0 && at <= 8640000000000000)
            ListTile(
              title: const Text('生成时间'),
              subtitle: Text(
                DateTime.fromMillisecondsSinceEpoch(at).toString(),
              ),
            ),
          for (final section in sections.entries)
            if (data.containsKey(section.key))
              ExpansionTile(
                key: PageStorageKey('diagnostics-${section.key}'),
                title: Text(section.value),
                children: [_ReportValue(section.key, data[section.key])],
              ),
        ],
      ],
    );
  }
}

class _ReportValue extends StatelessWidget {
  const _ReportValue(this.section, this.value);
  final String section;
  final Object? value;

  @override
  Widget build(BuildContext context) {
    final data = value;
    if (section == 'app' && data is Map) {
      return ListTile(
        title: Text('ThinkOS ${data['version']}'),
        subtitle: Text('构建 ${data['code']} · 插件 API ${data['api']}'),
      );
    }
    if (section == 'plugins' && data is List) {
      const states = {'running': '运行中', 'stopped': '已停止', 'error': '出错'};
      return Column(
        children: [
          for (final item in data.whereType<Map>())
            ListTile(
              title: Text('${item['id']} · ${item['version']}'),
              subtitle: Text(
                [
                  states[item['state']] ?? item['state'],
                  item['source'],
                  item['error'],
                ].whereType<String>().join(' · '),
              ),
            ),
        ],
      );
    }
    if (section == 'overrides' && data is Map) {
      final plugins = data['plugins'];
      final groups = {
        '系统': data['system'],
        if (plugins is Map<String, Object?>) ...plugins,
      };
      return Column(
        children: [
          for (final group in groups.entries)
            if (group.value case final List keys)
              ListTile(
                title: Text(group.key),
                subtitle: Text(
                  keys.isEmpty ? '无' : keys.whereType<String>().join('、'),
                ),
              ),
        ],
      );
    }
    return Padding(
      padding: const EdgeInsets.all(12),
      child: Align(
        alignment: Alignment.centerLeft,
        child: SelectionArea(
          child: Text(const JsonEncoder.withIndent('  ').convert(data)),
        ),
      ),
    );
  }
}
