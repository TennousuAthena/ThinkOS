import 'dart:async';

import 'package:flutter/material.dart';
import 'package:thinkos_link/thinkos_link.dart';

import 'backup_panel.dart';
import 'devices.dart';
import 'diagnostics_panel.dart';
import 'plugin_consent.dart';
import 'plugins_panel.dart';
import 'update_panel.dart';

enum ManagementSection {
  plugins('插件', Icons.extension_outlined),
  update('系统更新', Icons.system_update_alt),
  diagnostics('诊断', Icons.monitor_heart_outlined),
  backup('备份与恢复', Icons.settings_backup_restore);

  const ManagementSection(this.title, this.icon);
  final String title;
  final IconData icon;
}

class ManagementPage extends StatefulWidget {
  const ManagementPage(this.devices, this.id, this.section, {super.key});
  final Devices devices;
  final String id;
  final ManagementSection section;

  @override
  State<ManagementPage> createState() => _ManagementPageState();
}

class _ManagementPageState extends State<ManagementPage> {
  ThinkosLink? peer;
  SavedDevice? record;
  StreamSubscription<LinkState>? states;
  StreamSubscription<Map<String, Object?>>? events;
  LinkPluginProgress? progress;
  int revision = 0;
  bool confirming = false, connectedBefore = false, disconnected = false;
  String? error;

  @override
  void initState() {
    super.initState();
    open();
  }

  Future<void> open() async {
    setState(() => error = null);
    ThinkosLink? opened;
    try {
      final item = widget.devices.saved[widget.id];
      if (item == null || item.revoked) throw const LinkProblem('unauthorized');
      if (item.role != 'owner') throw const LinkProblem('forbidden');
      final link = opened = await widget.devices.connect(item);
      final info =
          widget.devices.descriptions[widget.id] ?? await link.device();
      if (!info.features.contains(widget.section.name)) {
        throw const LinkProblem('not_applicable');
      }
      if (!mounted) return;
      widget.devices.descriptions[item.id] = info;
      setState(() {
        peer = link;
        record = item;
      });
      if (widget.section == ManagementSection.diagnostics) return;
      events = link.managementChanges.listen(event);
      states = link
          .watch(
            online: (up) {
              if (!mounted) return;
              setState(() {
                if (up) revision++;
                disconnected = !up;
                connectedBefore |= up;
                if (!up && progress?.state == 'installing') progress = null;
              });
            },
          )
          .listen(
            (_) {},
            onError: (Object failure) {
              if (mounted) setState(() => error = managementProblem(failure));
            },
          );
    } catch (failure) {
      if (mounted) setState(() => error = managementProblem(failure));
    } finally {
      if (opened != peer) opened?.close();
    }
  }

  void event(Map<String, Object?> event) {
    if (!mounted) return;
    final section = widget.section;
    final pluginPage =
        section == ManagementSection.plugins ||
        section == ManagementSection.backup;
    try {
      if (event['type'] == 'plugin' && pluginPage) {
        final next = LinkPluginProgress.fromJson(event);
        setState(() {
          progress = next;
          if (next.state == 'installed') revision++;
        });
      } else if (event['type'] == 'plugins' && pluginPage ||
          event['type'] == 'update' && section == ManagementSection.update) {
        setState(() => revision++);
      }
    } on FormatException {
      setState(() => error = '设备发送的插件进度无效。');
    }
  }

  Future<void> install(
    String id, {
    required bool update,
    Map<String, Object?>? offer,
  }) async {
    if (confirming ||
        progress?.state == 'installing' ||
        !connectedBefore ||
        disconnected) {
      return;
    }
    final previous = progress;
    setState(() {
      confirming = true;
      error = null;
    });
    try {
      final accepted = await confirmPluginInstall(
        context,
        peer!,
        id,
        update: update,
        offer: offer,
      );
      if (mounted && accepted && progress == previous && !disconnected) {
        setState(
          () => progress = LinkPluginProgress(
            type: 'plugin',
            id: id,
            state: 'installing',
          ),
        );
      }
    } catch (failure) {
      if (mounted) setState(() => error = managementProblem(failure));
    } finally {
      if (mounted) setState(() => confirming = false);
    }
  }

  @override
  void dispose() {
    events?.cancel();
    states?.cancel();
    peer?.close();
    super.dispose();
  }

  @override
  Widget build(BuildContext context) {
    final link = peer;
    final canInstall =
        connectedBefore &&
        !confirming &&
        !disconnected &&
        progress?.state != 'installing' &&
        widget.devices.descriptions[widget.id]?.features.contains('plugins') ==
            true;
    return Scaffold(
      appBar: AppBar(
        title: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Text(widget.section.title),
            if (record case final item?)
              Text(item.name, style: Theme.of(context).textTheme.bodySmall),
          ],
        ),
      ),
      body: SafeArea(
        child: Center(
          child: ConstrainedBox(
            constraints: const BoxConstraints(maxWidth: 680),
            child: Column(
              children: [
                if (error case final message?)
                  ListTile(
                    title: Text(message),
                    trailing: link == null
                        ? TextButton(onPressed: open, child: const Text('重试'))
                        : null,
                  ),
                if (disconnected && error == null)
                  const ListTile(title: Text('实时连接中断，正在重连…')),
                if (progress case final job?)
                  ListTile(
                    title: Text('${job.id} · ${pluginActivity(job)}'),
                    leading: Icon(
                      job.state == 'failed'
                          ? Icons.error_outline
                          : Icons.extension_outlined,
                    ),
                  ),
                if (link == null && error == null)
                  const LinearProgressIndicator(),
                if (link != null)
                  Expanded(
                    child: switch (widget.section) {
                      ManagementSection.plugins => PluginsPanel(
                        link,
                        revision: revision,
                        install: canInstall ? install : null,
                      ),
                      ManagementSection.update => UpdatePanel(
                        link,
                        revision: revision,
                        onStatus: (label) =>
                            widget.devices.updateBadge(record!, label),
                      ),
                      ManagementSection.diagnostics => DiagnosticsPanel(
                        link,
                        widget.devices.managementFiles,
                      ),
                      ManagementSection.backup => BackupPanel(
                        link,
                        widget.devices.managementFiles,
                        revision: revision,
                        install: canInstall ? install : null,
                      ),
                    },
                  ),
              ],
            ),
          ),
        ),
      ),
    );
  }
}
