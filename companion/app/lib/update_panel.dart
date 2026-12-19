import 'package:flutter/material.dart';
import 'package:thinkos_link/thinkos_link.dart';

import 'devices.dart';
import 'media_page.dart' show formatBytes;

class UpdatePanel extends StatefulWidget {
  const UpdatePanel(
    this.peer, {
    super.key,
    required this.revision,
    required this.onStatus,
  });
  final ThinkosLink peer;
  final int revision;
  final ValueChanged<String> onStatus;

  @override
  State<UpdatePanel> createState() => _UpdatePanelState();
}

class _UpdatePanelState extends State<UpdatePanel> {
  Map<String, Object?>? status;
  String? readError, actionError;
  bool sending = false;
  int generation = 0;

  @override
  void initState() {
    super.initState();
    load();
  }

  @override
  void didUpdateWidget(UpdatePanel oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (widget.revision != oldWidget.revision) load();
  }

  Future<void> load() async {
    final request = ++generation;
    try {
      final value = await widget.peer.updateStatus();
      if (mounted && request == generation) {
        setState(() {
          status = value;
          readError = null;
        });
        widget.onStatus(updatePhase(value['phase']));
      }
    } catch (error) {
      if (mounted && request == generation) {
        setState(() => readError = managementProblem(error));
      }
    }
  }

  Future<void> request(bool download) async {
    if (sending) return;
    setState(() {
      sending = true;
      actionError = null;
    });
    try {
      await widget.peer.requestUpdate(download: download);
    } catch (error) {
      if (mounted) setState(() => actionError = managementProblem(error));
    } finally {
      if (mounted) await load();
      if (mounted) setState(() => sending = false);
    }
  }

  @override
  Widget build(BuildContext context) {
    final data = status;
    final size = data?['size'], bytes = data?['downloaded'];
    return ListView(
      padding: const EdgeInsets.all(16),
      children: [
        if (readError case final message?)
          ListTile(
            title: Text(message),
            trailing: TextButton(onPressed: load, child: const Text('重试')),
          ),
        if (data == null && readError == null) const LinearProgressIndicator(),
        if (data != null) ...[
          ListTile(
            title: Text(updatePhase(data['phase'])),
            subtitle: Text(
              '当前版本 ${data['current_version']} (${data['current_code']}) · 通道 ${data['channel']}',
            ),
          ),
          if (data['version'] case final String version)
            ListTile(title: const Text('目标版本'), subtitle: Text(version)),
          if (data['notes'] case final String notes when notes.isNotEmpty)
            ListTile(title: const Text('更新说明'), subtitle: Text(notes)),
          if (data['configured'] == false)
            const ListTile(title: Text('设备未配置更新来源')),
          if (data['error'] case final String error) Text('更新错误：$error'),
          if (data['blocked'] case final String reason) Text('暂时受限：$reason'),
          if (size is int && size > 0 && bytes is int) ...[
            LinearProgressIndicator(value: (bytes / size).clamp(0, 1)),
            Text('${formatBytes(bytes)} / ${formatBytes(size)}'),
          ],
          if (data['can_install'] == true)
            const ListTile(title: Text('新版已下载，请在设备上安装，或等安静时段自动安装。')),
          Wrap(
            spacing: 12,
            children: [
              FilledButton.tonal(
                key: const ValueKey('update-check'),
                onPressed:
                    !sending && readError == null && data['can_check'] == true
                    ? () => request(false)
                    : null,
                child: const Text('检查更新'),
              ),
              FilledButton(
                key: const ValueKey('update-download'),
                onPressed:
                    !sending &&
                        readError == null &&
                        data['can_download'] == true
                    ? () => request(true)
                    : null,
                child: const Text('下载更新'),
              ),
            ],
          ),
          if (actionError != null) ListTile(title: Text(actionError!)),
          if (data['components'] case final List components
              when components.isNotEmpty) ...[
            const Divider(),
            Text('系统组件', style: Theme.of(context).textTheme.titleMedium),
            for (final component in components.whereType<Map>())
              ListTile(
                title: Text('${component['id']} · ${component['version']}'),
                subtitle: Text('${component['state']}'),
              ),
          ],
        ],
      ],
    );
  }
}
