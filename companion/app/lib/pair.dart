import 'package:flutter/material.dart';
import 'package:thinkos_link/thinkos_link.dart';

import 'devices.dart';
import 'scan.dart';

class PairPage extends StatefulWidget {
  const PairPage(this.devices, {super.key, this.address});
  final Devices devices;
  final LinkAddress? address;
  @override
  State<PairPage> createState() => _PairPageState();
}

class _PairPageState extends State<PairPage> {
  final input = TextEditingController();
  final name = TextEditingController(text: clientLabel);
  ThinkosLink? client;
  LinkSasSession? sas;
  String? error;
  String method = 'sas';
  bool busy = false, completed = false;
  @override
  void initState() {
    super.initState();
    input.text = widget.address?.toString() ?? '';
  }

  @override
  void dispose() {
    client?.close();
    input.dispose();
    name.dispose();
    super.dispose();
  }

  Future<void> run(Future<void> Function() action) async {
    if (busy) return;
    setState(() {
      busy = true;
      error = null;
    });
    try {
      await action();
    } catch (e) {
      if (mounted) setState(() => error = problem(e));
    } finally {
      if (mounted) setState(() => busy = false);
    }
  }

  Future<void> finish(LinkPairResult grant) async {
    try {
      await widget.devices.remember(client!, grant);
    } catch (_) {
      try {
        await client!.remove('self');
      } catch (_) {}
      rethrow;
    }
    completed = true;
    if (mounted) Navigator.pop(context, grant.deviceId);
  }

  Future<void> begin() async {
    client?.close();
    if (name.text.trim().isEmpty) throw const FormatException('请输入伙伴名称');
    if (method == 'qr') {
      final qr = LinkQr.parse(input.text);
      Object? last;
      for (final address in qr.addresses) {
        final next = ThinkosLink(address, expectedFingerprint: qr.fingerprint);
        client = next;
        try {
          await next.hello(expectedId: qr.deviceId);
        } catch (e) {
          last = e;
          next.close();
          continue;
        }
        final grant = await next.pairQr(
          qr,
          widget.devices.clientId,
          name.text.trim(),
          platformName,
        );
        await finish(grant);
        return;
      }
      throw last ?? const LinkProblem('unavailable');
    }
    final next = ThinkosLink(LinkAddress.parse(input.text));
    client = next;
    final session = await next.startSas(
      widget.devices.clientId,
      name.text.trim(),
      platformName,
    );
    if (mounted) setState(() => sas = session);
  }

  Future<void> cancel() async {
    try {
      await sas?.cancel();
    } finally {
      if (mounted) {
        setState(() => sas = null);
        client?.close();
      }
    }
  }

  @override
  Widget build(BuildContext context) {
    final session = sas;
    final phone = platformName == 'android' || platformName == 'ios';
    return PopScope(
      canPop: session == null || completed,
      onPopInvokedWithResult: (popped, _) async {
        if (!popped && !busy) {
          await run(cancel);
          if (context.mounted) Navigator.pop(context);
        }
      },
      child: Scaffold(
        appBar: AppBar(title: const Text('添加设备')),
        body: SafeArea(
          child: Center(
            child: ConstrainedBox(
              constraints: const BoxConstraints(maxWidth: 500),
              child: ListView(
                padding: const EdgeInsets.all(24),
                children: [
                  if (session == null) ...[
                    Wrap(
                      spacing: 8,
                      runSpacing: 6,
                      children: [
                        for (final pair in [
                          ('sas', '核对六位码'),
                          ('qr', '二维码'),
                          ('address', '输入地址'),
                        ])
                          ChoiceChip(
                            label: Text(pair.$2),
                            selected: method == pair.$1,
                            onSelected: busy
                                ? null
                                : (_) {
                                    setState(() {
                                      method = pair.$1;
                                      error = null;
                                      input.text = pair.$1 == 'qr'
                                          ? ''
                                          : widget.address?.toString() ?? '';
                                    });
                                  },
                          ),
                      ],
                    ),
                    const SizedBox(height: 24),
                    if (method == 'qr' && phone) ...[
                      FilledButton.icon(
                        onPressed: busy
                            ? null
                            : () async {
                                final text = await Navigator.push<String>(
                                  context,
                                  MaterialPageRoute(
                                    builder: (_) => const ScanPage(),
                                  ),
                                );
                                if (text != null && mounted) {
                                  input.text = text;
                                  await run(begin);
                                }
                              },
                        icon: const Icon(Icons.qr_code_scanner),
                        label: const Text('扫描二维码'),
                      ),
                      const SizedBox(height: 14),
                    ],
                    if (method == 'sas' &&
                        widget.devices.nearby.isNotEmpty) ...[
                      for (final near in widget.devices.unpaired)
                        ListTile(
                          contentPadding: EdgeInsets.zero,
                          leading: const Icon(Icons.devices),
                          title: Text(near.name),
                          subtitle: Text(near.address.toString()),
                          onTap: busy
                              ? null
                              : () {
                                  input.text = near.address.toString();
                                },
                        ),
                      const SizedBox(height: 8),
                    ],
                    TextField(
                      controller: input,
                      enabled: !busy,
                      maxLines: method == 'qr' ? 3 : 1,
                      decoration: InputDecoration(
                        labelText: method == 'qr' ? '二维码内容' : '设备地址',
                        hintText: method == 'qr'
                            ? 'thinkos-link://pair?…'
                            : '192.168.1.20:8766',
                        border: const OutlineInputBorder(),
                      ),
                    ),
                    const SizedBox(height: 16),
                    TextField(
                      controller: name,
                      enabled: !busy,
                      decoration: const InputDecoration(
                        labelText: '伙伴名称',
                        border: OutlineInputBorder(),
                      ),
                    ),
                    const SizedBox(height: 20),
                    FilledButton(
                      onPressed: busy ? null : () => run(begin),
                      child: Text(method == 'qr' ? '配对' : '获取核对码'),
                    ),
                  ] else ...[
                    Text(
                      '核对设备屏幕上的六位码',
                      style: Theme.of(context).textTheme.titleLarge,
                    ),
                    const SizedBox(height: 24),
                    SelectableText(
                      session.code,
                      textAlign: TextAlign.center,
                      style: Theme.of(context).textTheme.displayMedium
                          ?.copyWith(letterSpacing: 6),
                    ),
                    const SizedBox(height: 24),
                    FilledButton(
                      onPressed: busy
                          ? null
                          : () => run(
                              () async => finish(await session.confirm()),
                            ),
                      child: Text(busy ? '等待设备确认' : '一致'),
                    ),
                    TextButton(
                      onPressed: busy ? null : () => run(cancel),
                      child: const Text('不一致，取消配对'),
                    ),
                  ],
                  if (busy)
                    const Padding(
                      padding: EdgeInsets.only(top: 14),
                      child: LinearProgressIndicator(),
                    ),
                  if (error != null)
                    Padding(
                      padding: const EdgeInsets.only(top: 16),
                      child: Text(
                        error!,
                        style: TextStyle(
                          color: Theme.of(context).colorScheme.error,
                        ),
                      ),
                    ),
                ],
              ),
            ),
          ),
        ),
      ),
    );
  }
}
