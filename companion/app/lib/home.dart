import 'dart:async';

import 'package:flutter/material.dart';
import 'package:thinkos_link/thinkos_link.dart';

import 'detail.dart';
import 'devices.dart';
import 'management_page.dart';
import 'pair.dart';

class CompanionHome extends StatefulWidget {
  const CompanionHome({super.key, this.devices});
  final Devices? devices;

  @override
  State<CompanionHome> createState() => _CompanionHomeState();
}

class _CompanionHomeState extends State<CompanionHome> {
  late final devices = widget.devices ?? Devices();
  String? selected;
  int session = 0;

  @override
  void initState() {
    super.initState();
    unawaited(devices.start());
  }

  @override
  void dispose() {
    if (widget.devices == null) devices.dispose();
    super.dispose();
  }

  Future<void> pair([LinkAddress? address]) async {
    final id = await Navigator.of(context).push<String>(
      MaterialPageRoute(builder: (_) => PairPage(devices, address: address)),
    );
    if (mounted && id != null) {
      setState(() {
        selected = id;
        session++;
      });
    }
  }

  void backToList() => setState(() => selected = null);

  @override
  Widget build(BuildContext context) => ListenableBuilder(
    listenable: devices,
    builder: (context, _) => LayoutBuilder(
      builder: (context, constraints) {
        final wide = constraints.maxWidth >= 760;
        final item = devices.saved[selected];
        final detail = item == null
            ? null
            : DevicePage(
                devices,
                item.id,
                key: ValueKey((item.id, session)),
                onRemoved: backToList,
                onBack: wide ? null : backToList,
                onRepair: () => pair(item.address),
              );
        if (!wide && detail != null) {
          return PopScope(
            canPop: false,
            onPopInvokedWithResult: (popped, _) {
              if (!popped) backToList();
            },
            child: detail,
          );
        }
        final list = Scaffold(
          appBar: AppBar(
            title: const Text('设备'),
            actions: [
              IconButton(
                tooltip: '刷新',
                onPressed: devices.refreshing ? null : devices.refresh,
                icon: const Icon(Icons.refresh),
              ),
              IconButton(
                tooltip: '添加设备',
                onPressed: devices.ready ? () => pair() : null,
                icon: const Icon(Icons.add),
              ),
            ],
          ),
          body: SafeArea(
            child: ListView(
              padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 8),
              children: [
                if (!devices.ready && devices.storageError == null)
                  const LinearProgressIndicator(),
                if (devices.storageError case final String message)
                  ListTile(
                    title: Text(message),
                    trailing: TextButton(
                      onPressed: devices.start,
                      child: const Text('重试'),
                    ),
                  ),
                if (devices.saved.isNotEmpty) ...[
                  const _ListHeading('已配对'),
                  for (final device in devices.saved.values)
                    ListTile(
                      selected: wide && selected == device.id,
                      leading: const Icon(Icons.speaker_group_outlined),
                      title: Text(
                        device.name,
                        maxLines: 1,
                        overflow: TextOverflow.ellipsis,
                      ),
                      subtitle: Column(
                        crossAxisAlignment: CrossAxisAlignment.start,
                        children: [
                          Text(
                            device.revoked
                                ? problem(const LinkProblem('unauthorized'))
                                : devices.summaries[device.id] ?? '正在检查连接',
                            maxLines: 2,
                            overflow: TextOverflow.ellipsis,
                          ),
                          if (!device.revoked &&
                              device.role == 'owner' &&
                              devices.updateBadges[device.id] != null)
                            ActionChip(
                              key: ValueKey('update-badge-${device.id}'),
                              avatar: const Icon(
                                Icons.system_update_alt,
                                size: 16,
                              ),
                              label: Text(devices.updateBadges[device.id]!),
                              visualDensity: VisualDensity.compact,
                              onPressed: () => Navigator.push(
                                context,
                                MaterialPageRoute(
                                  builder: (_) => ManagementPage(
                                    devices,
                                    device.id,
                                    ManagementSection.update,
                                  ),
                                ),
                              ),
                            ),
                        ],
                      ),
                      onTap: () => setState(() => selected = device.id),
                    ),
                ],
                const _ListHeading('局域网设备'),
                for (final nearby in devices.unpaired)
                  ListTile(
                    leading: const Icon(Icons.devices_other),
                    title: Text(nearby.name),
                    subtitle: Text(nearby.address.toString()),
                    onTap: devices.ready ? () => pair(nearby.address) : null,
                  ),
                if (devices.discoveryError case final String message)
                  ListTile(title: Text(message))
                else if (devices.unpaired.isEmpty)
                  ListTile(
                    title: Text(devices.refreshing ? '正在搜索…' : '尚未发现可添加的设备'),
                  ),
              ],
            ),
          ),
        );
        if (!wide) return list;
        return Row(
          children: [
            SizedBox(width: 304, child: ScaffoldMessenger(child: list)),
            const VerticalDivider(width: 1),
            Expanded(
              child:
                  detail ?? const Scaffold(body: Center(child: Text('选择一台设备'))),
            ),
          ],
        );
      },
    ),
  );
}

class _ListHeading extends StatelessWidget {
  const _ListHeading(this.label);
  final String label;
  @override
  Widget build(BuildContext context) => Padding(
    padding: const EdgeInsets.fromLTRB(16, 16, 16, 4),
    child: Text(label, style: Theme.of(context).textTheme.titleSmall),
  );
}
