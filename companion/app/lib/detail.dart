import 'dart:async';

import 'package:flutter/material.dart';
import 'package:thinkos_link/thinkos_link.dart';

import 'device_controls.dart';
import 'devices.dart';
import 'deck_page.dart';
import 'media_page.dart';
import 'management_page.dart';
import 'settings_page.dart';

class DevicePage extends StatefulWidget {
  const DevicePage(
    this.devices,
    this.id, {
    super.key,
    required this.onRemoved,
    required this.onRepair,
    this.onBack,
  });
  final Devices devices;
  final String id;
  final VoidCallback onRemoved, onRepair;
  final VoidCallback? onBack;
  @override
  State<DevicePage> createState() => _DevicePageState();
}

class _DevicePageState extends State<DevicePage> {
  ThinkosLink? client;
  ValueNotifier<LinkState>? readings;
  LinkDevice? info;
  String? error;
  bool online = false, working = false, alive = true;
  bool repair = false;
  String get title => widget.devices.saved[widget.id]?.name ?? 'ThinkOS';
  @override
  void initState() {
    super.initState();
    connect();
  }

  @override
  void dispose() {
    alive = false;
    client?.close();
    readings?.dispose();
    super.dispose();
  }

  void apply(ThinkosLink current, LinkState fresh) {
    if (!alive || current != client) return;
    final state = readings;
    if (state == null) {
      readings = ValueNotifier(fresh);
    } else {
      state.value = fresh;
    }
    if (!online || error != null) {
      setState(() {
        online = true;
        error = null;
      });
    }
  }

  Future<void> connect() async {
    var wait = 300;
    while (alive) {
      final record = widget.devices.saved[widget.id];
      if (record == null) break;
      ThinkosLink? current;
      try {
        current = await widget.devices.connect(record);
        if (!alive) {
          current.close();
          return;
        }
        client = current;
        info = await current.device();
        apply(current, await current.state());
        wait = 300;
        await for (final fresh in current.watch(reconnect: false)) {
          apply(current, fresh);
        }
      } catch (e) {
        if (alive) {
          setState(() {
            online = false;
            error = problem(e);
          });
        }
        if (e is LinkProblem &&
            (e.status == 401 ||
                e.code == 'certificate_changed' ||
                e.code == 'identity_changed')) {
          if (alive) setState(() => repair = true);
          if (e.code == 'unauthorized' || e.status == 401) {
            try {
              await widget.devices.markRevoked(record);
            } catch (storageError) {
              if (alive) setState(() => error = problem(storageError));
            }
          }
          break;
        }
      } finally {
        current?.close();
        if (alive && online) setState(() => online = false);
      }
      if (alive) await Future<void>.delayed(Duration(milliseconds: wait));
      wait = (wait * 2).clamp(300, 10000);
    }
  }

  Future<void> action(Future<void> Function(ThinkosLink) run) async {
    final current = client;
    if (!online || working || current == null) return;
    setState(() => working = true);
    try {
      await run(current);
    } catch (e) {
      if (mounted) {
        ScaffoldMessenger.of(context)
            .showSnackBar(SnackBar(content: Text(problem(e))));
      }
    } finally {
      if (mounted) setState(() => working = false);
    }
  }

  Future<void> unpair() async {
    final accepted = await showDialog<bool>(
      context: context,
      builder: (ctx) => AlertDialog(
        title: const Text('解除与此设备的配对？'),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(ctx, false),
            child: const Text('取消'),
          ),
          TextButton(
            onPressed: () => Navigator.pop(ctx, true),
            child: const Text('解除配对'),
          ),
        ],
      ),
    );
    if (accepted != true || !mounted) return;
    if (widget.devices.saved[widget.id]?.revoked == true) {
      try {
        await widget.devices.forget(widget.id);
        if (mounted) widget.onRemoved();
      } catch (e) {
        if (mounted) setState(() => error = problem(e));
      }
      return;
    }
    await action((current) async {
      await current.remove('self');
      await widget.devices.forget(widget.id);
      if (mounted) widget.onRemoved();
    });
  }

  Future<void> notifyDevice() async {
    String title = '', body = '', level = 'info';
    final confirmed = await showDialog<bool>(
      context: context,
      builder: (ctx) => StatefulBuilder(
        builder: (ctx, update) => AlertDialog(
          title: const Text('发通知'),
          content: SingleChildScrollView(
            child: Column(
              mainAxisSize: MainAxisSize.min,
              children: [
                TextField(
                  autofocus: true,
                  decoration: const InputDecoration(labelText: '标题'),
                  onChanged: (v) => update(() => title = v),
                ),
                TextField(
                  decoration: const InputDecoration(labelText: '正文'),
                  maxLines: 3,
                  onChanged: (v) => body = v,
                ),
                SwitchListTile(
                  title: const Text('紧急通知'),
                  value: level == 'urgent',
                  onChanged: (v) => update(() => level = v ? 'urgent' : 'info'),
                ),
              ],
            ),
          ),
          actions: [
            TextButton(
              onPressed: () => Navigator.pop(ctx, false),
              child: const Text('取消'),
            ),
            FilledButton(
              onPressed: title.trim().isEmpty
                  ? null
                  : () => Navigator.pop(ctx, true),
              child: const Text('发送'),
            ),
          ],
        ),
      ),
    );
    if (confirmed == true && mounted) {
      await action(
        (c) => c.command('alert.show', {
          'title': title,
          'body': body,
          'level': level,
        }),
      );
    }
  }

  @override
  Widget build(BuildContext context) {
    final snapshot = readings;
    final enabled = online && !working;
    bool can(String command) =>
        enabled && (info?.commands.contains(command) ?? false);
    void send(String target, [Map<String, Object?> args = const {}]) {
      unawaited(action((current) => current.command(target, args)));
    }

    return Scaffold(
      appBar: AppBar(
        title: Text(title),
        leading: widget.onBack == null
            ? null
            : BackButton(onPressed: widget.onBack),
        actions: [
          IconButton(
            tooltip: '解除配对',
            onPressed:
                enabled || widget.devices.saved[widget.id]?.revoked == true
                ? unpair
                : null,
            icon: const Icon(Icons.link_off),
          ),
        ],
      ),
      body: SafeArea(
        child: Center(
          child: ConstrainedBox(
            constraints: const BoxConstraints(maxWidth: 620),
            child: ListView(
              padding: const EdgeInsets.all(24),
              children: [
                ListTile(
                  contentPadding: EdgeInsets.zero,
                  leading: Icon(
                    online
                        ? Icons.wifi
                        : error == null
                        ? Icons.wifi_off
                        : Icons.info_outline,
                  ),
                  title: Text(online ? '已连接' : error ?? '离线'),
                  subtitle: info == null
                      ? null
                      : Text('${info!.model}  ThinkOS ${info!.apk.version}'),
                  trailing: IconButton(
                    tooltip: '识别设备',
                    onPressed: can('device.identify')
                        ? () => send('device.identify')
                        : null,
                    icon: const Icon(Icons.center_focus_strong),
                  ),
                ),
                if (online && error != null) Text(error!),
                if (repair)
                  TextButton(
                    onPressed: widget.onRepair,
                    child: const Text('重新配对'),
                  ),
                if (snapshot != null) ...[
                  if (info?.features.contains('deck') == true &&
                      widget.devices.saved[widget.id]?.role == 'owner')
                    ListTile(
                      contentPadding: EdgeInsets.zero,
                      leading: const Icon(Icons.view_carousel_outlined),
                      title: const Text('布局'),
                      trailing: const Icon(Icons.chevron_right),
                      onTap: enabled
                          ? () => Navigator.push(
                              context,
                              MaterialPageRoute(
                                builder: (_) =>
                                    DeviceDeckPage(widget.devices, widget.id),
                              ),
                            )
                          : null,
                    ),
                  if (info?.features.contains('settings') == true &&
                      widget.devices.saved[widget.id]?.role == 'owner')
                    ListTile(
                      contentPadding: EdgeInsets.zero,
                      leading: const Icon(Icons.settings_outlined),
                      title: const Text('设置'),
                      trailing: const Icon(Icons.chevron_right),
                      onTap: enabled
                          ? () => Navigator.push(
                              context,
                              MaterialPageRoute(
                                builder: (_) => DeviceSettingsPage(
                                  widget.devices,
                                  widget.id,
                                ),
                              ),
                            )
                          : null,
                    ),
                  if (info?.features.contains('transfer') == true &&
                      widget.devices.saved[widget.id]?.role == 'owner')
                    ListTile(
                      contentPadding: EdgeInsets.zero,
                      leading: const Icon(Icons.folder_outlined),
                      title: const Text('媒体库、传输与相册'),
                      trailing: const Icon(Icons.chevron_right),
                      onTap: enabled
                          ? () => Navigator.push(
                              context,
                              MaterialPageRoute(
                                builder: (_) =>
                                    MediaPage(widget.devices, widget.id),
                              ),
                            )
                          : null,
                    ),
                  if (widget.devices.saved[widget.id]?.role == 'owner')
                    for (final section in ManagementSection.values)
                      if (info?.features.contains(section.name) == true)
                        ListTile(
                          key: ValueKey('management-${section.name}'),
                          contentPadding: EdgeInsets.zero,
                          leading: Icon(section.icon),
                          title: Text(section.title),
                          trailing: const Icon(Icons.chevron_right),
                          onTap: enabled
                              ? () => Navigator.push(
                                  context,
                                  MaterialPageRoute(
                                    builder: (_) => ManagementPage(
                                      widget.devices,
                                      widget.id,
                                      section,
                                    ),
                                  ),
                                )
                              : null,
                        ),
                  DeviceControls(
                    snapshot: snapshot,
                    peer: enabled ? client : null,
                    commands: info!.commands,
                    owner: widget.devices.saved[widget.id]?.role == 'owner',
                    notify: notifyDevice,
                  ),
                ],
              ],
            ),
          ),
        ),
      ),
    );
  }
}
