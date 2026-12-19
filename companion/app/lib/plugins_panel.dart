import 'package:flutter/material.dart';
import 'package:thinkos_link/thinkos_link.dart';

import 'devices.dart';
import 'plugin_consent.dart';

class PluginsPanel extends StatefulWidget {
  const PluginsPanel(
    this.peer, {
    super.key,
    required this.revision,
    required this.install,
  });
  final ThinkosLink peer;
  final int revision;
  final InstallPlugin? install;

  @override
  State<PluginsPanel> createState() => _PluginsPanelState();
}

class _PluginsPanelState extends State<PluginsPanel> {
  Map<String, LinkPluginItem>? installed;
  LinkPluginCatalog? page;
  List<Map<String, Object?>> rows = [];
  final search = TextEditingController();
  String query = '', tag = '';
  String? listError, catalogError, actionError;
  bool catalog = false, loadingCatalog = false, writing = false;
  int listRequest = 0, catalogRequest = 0;

  @override
  void initState() {
    super.initState();
    loadInstalled();
  }

  @override
  void didUpdateWidget(PluginsPanel oldWidget) {
    super.didUpdateWidget(oldWidget);
    if (widget.revision != oldWidget.revision) {
      loadInstalled();
      if (catalog) loadCatalog();
    }
  }

  @override
  void dispose() {
    search.dispose();
    super.dispose();
  }

  Future<void> loadInstalled() async {
    final request = ++listRequest;
    try {
      final list = await widget.peer.plugins(language: pluginLanguage);
      if (mounted && request == listRequest) {
        setState(() {
          installed = {for (final item in list.items) item.id: item};
          listError = null;
        });
      }
    } catch (error) {
      if (mounted && request == listRequest) {
        setState(() => listError = managementProblem(error));
      }
    }
  }

  Future<void> loadCatalog({bool more = false, bool refresh = false}) async {
    final request = ++catalogRequest;
    final previous = more ? rows : const <Map<String, Object?>>[];
    final offset = more ? page!.offset + page!.items.length : 0;
    setState(() {
      loadingCatalog = true;
      catalogError = null;
    });
    try {
      final next = await widget.peer.pluginCatalog(
        language: pluginLanguage,
        query: query,
        tag: tag,
        offset: offset,
        refresh: refresh,
      );
      if (next.offset != offset) throw const FormatException('目录分页已变化，请刷新。');
      if (mounted && request == catalogRequest) {
        setState(() {
          page = next;
          rows = [...previous, ...next.items];
        });
      }
    } catch (error) {
      if (mounted && request == catalogRequest) {
        setState(() => catalogError = managementProblem(error));
      }
    } finally {
      if (mounted && request == catalogRequest) {
        setState(() => loadingCatalog = false);
      }
    }
  }

  void filter(String text, String category) {
    setState(() {
      query = text.trim();
      tag = category;
      rows = [];
      page = null;
    });
    loadCatalog();
  }

  Future<void> change(Future<void> Function() action) async {
    if (writing) return;
    setState(() {
      writing = true;
      actionError = null;
    });
    try {
      await action();
      if (mounted) await loadInstalled();
    } catch (error) {
      if (mounted) setState(() => actionError = managementProblem(error));
    } finally {
      if (mounted) setState(() => writing = false);
    }
  }

  Future<void> remove(LinkPluginItem item) async {
    final confirmed = await showDialog<bool>(
      context: context,
      builder: (ctx) => AlertDialog(
        title: Text('卸载“${item.name}”？'),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(ctx, false),
            child: const Text('取消'),
          ),
          FilledButton(
            onPressed: () => Navigator.pop(ctx, true),
            child: const Text('确认卸载'),
          ),
        ],
      ),
    );
    if (mounted && confirmed == true) {
      await change(() => widget.peer.removePlugin(item.id));
    }
  }

  Widget installedRow(LinkPluginItem item) {
    final registry = item.source == 'registry';
    final source = {
      'builtin': '出厂自带',
      'registry': '签名仓库',
      'local': '本地目录',
    }[item.source];
    final enabled = !writing && widget.install != null;
    return ExpansionTile(
      key: PageStorageKey('installed-${item.id}'),
      title: Text(item.name),
      subtitle: Text(
        [
          item.version,
          source,
          if (item.update != null) '可更新至 ${item.update!.version}',
        ].join(' · '),
      ),
      children: [
        ListTile(
          title: Text(item.id),
          subtitle: Text(
            [
              '页面：${item.pages.isEmpty ? '无' : item.pages.join('、')}',
              '权限：${item.permissions.isEmpty ? '无' : item.permissions.join('、')}',
            ].join('\n'),
          ),
        ),
        if (registry && item.autoUpdate != null)
          SwitchListTile(
            title: const Text('自动更新'),
            value: item.autoUpdate!,
            onChanged: enabled
                ? (on) => change(() => widget.peer.pluginAuto(item.id, on))
                : null,
          ),
        if (registry)
          Wrap(
            spacing: 12,
            children: [
              if (item.update != null)
                TextButton(
                  key: ValueKey('plugin-update-${item.id}'),
                  onPressed: enabled
                      ? () => widget.install!(item.id, update: true)
                      : null,
                  child: const Text('更新插件'),
                ),
              if (item.removable)
                TextButton(
                  onPressed: enabled ? () => remove(item) : null,
                  child: const Text('卸载'),
                ),
            ],
          ),
      ],
    );
  }

  Widget catalogRow(Map<String, Object?> item) {
    final id = item['id'];
    if (id is! String) return const ListTile(title: Text('无效的目录条目'));
    final local = installed?[id];
    final isInstalled = local != null || item['installed'] == true;
    final update =
        isInstalled && item['update'] == true && local?.source == 'registry';
    final revoked = item['revoked'] == true;
    final enabled =
        installed != null &&
        page?.configured == true &&
        page?.expired == false &&
        !revoked &&
        catalogError == null &&
        !loadingCatalog &&
        !writing &&
        widget.install != null &&
        (!isInstalled || update);
    return ListTile(
      title: Text('${item['name'] ?? id} · ${item['version'] ?? ''}'),
      subtitle: Text(
        [
          item['summary'],
          item['repo'],
          item['tier'],
          item['error'],
        ].whereType<String>().where((s) => s.isNotEmpty).join('\n'),
      ),
      trailing: TextButton(
        key: ValueKey('plugin-${update ? 'update' : 'install'}-$id'),
        onPressed: enabled
            ? () => widget.install!(id, update: update, offer: item)
            : null,
        child: Text(
          revoked
              ? '已撤销'
              : update
              ? '更新'
              : isInstalled
              ? '已安装'
              : '安装',
        ),
      ),
    );
  }

  @override
  Widget build(BuildContext context) {
    final current = page;
    final tags = <String>{
      if (tag.isNotEmpty) tag,
      for (final row in rows)
        if (row['tags'] case final List values) ...values.whereType<String>(),
    };
    return ListView(
      padding: const EdgeInsets.all(16),
      children: [
        SegmentedButton<bool>(
          segments: const [
            ButtonSegment(value: false, label: Text('已安装')),
            ButtonSegment(value: true, label: Text('签名目录')),
          ],
          selected: {catalog},
          onSelectionChanged: (selection) {
            setState(() => catalog = selection.single);
            if (catalog) loadCatalog();
          },
        ),
        if (listError != null)
          ListTile(
            title: Text(listError!),
            trailing: TextButton(
              onPressed: loadInstalled,
              child: const Text('重试'),
            ),
          ),
        if (actionError != null) ListTile(title: Text(actionError!)),
        if (!catalog) ...[
          if (installed == null && listError == null)
            const LinearProgressIndicator(),
          if (installed?.isEmpty == true)
            const ListTile(title: Text('没有已安装的插件')),
          for (final item in installed?.values ?? <LinkPluginItem>[])
            installedRow(item),
        ] else ...[
          TextField(
            controller: search,
            maxLength: 128,
            textInputAction: TextInputAction.search,
            decoration: InputDecoration(
              labelText: '搜索插件',
              counterText: '',
              suffixIcon: IconButton(
                tooltip: '搜索',
                onPressed: () => filter(search.text, tag),
                icon: const Icon(Icons.search),
              ),
            ),
            onSubmitted: (value) => filter(value, tag),
          ),
          if (tags.isNotEmpty)
            Wrap(
              spacing: 6,
              children: [
                for (final value in tags)
                  FilterChip(
                    label: Text(value),
                    selected: value == tag,
                    onSelected: (on) => filter(search.text, on ? value : ''),
                  ),
              ],
            ),
          Align(
            alignment: Alignment.centerRight,
            child: TextButton.icon(
              onPressed: loadingCatalog
                  ? null
                  : () => loadCatalog(refresh: true),
              icon: const Icon(Icons.refresh),
              label: const Text('刷新签名目录'),
            ),
          ),
          if (loadingCatalog) const LinearProgressIndicator(),
          if (catalogError != null) Text(catalogError!),
          if (current != null) ...[
            if (!current.configured) const Text('设备未配置签名目录'),
            if (current.expired) const Text('签名目录已过期'),
            if (current.refreshing) const Text('设备正在刷新目录…'),
            if (current.error?.isNotEmpty == true) Text(current.error!),
            if (rows.isEmpty && current.configured && !current.refreshing)
              const ListTile(title: Text('没有匹配的插件')),
            for (final row in rows) catalogRow(row),
            if (current.items.isNotEmpty &&
                current.offset + current.items.length < current.total)
              TextButton(
                onPressed: loadingCatalog
                    ? null
                    : () => loadCatalog(more: true),
                child: const Text('更多插件'),
              ),
          ],
        ],
      ],
    );
  }
}
