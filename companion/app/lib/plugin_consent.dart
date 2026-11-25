import 'package:flutter/foundation.dart' show listEquals;
import 'package:flutter/material.dart';
import 'package:thinkos_link/thinkos_link.dart';

import 'devices.dart' show pluginRejectionReason, problem;

typedef InstallPlugin = Future<void> Function(
  String id, {
  required bool update,
  Map<String, Object?>? offer,
});

String get pluginLanguage {
  final locale = WidgetsBinding.instance.platformDispatcher.locale;
  return locale.languageCode == 'zh' ? locale.toLanguageTag() : 'zh-Hans';
}

String pluginActivity(LinkPluginProgress progress) => switch (progress.state) {
  'installing' => '正在安装',
  'installed' => '安装完成',
  _ when progress.error != null =>
    pluginRejectionReason(progress.error) ??
        problem(LinkProblem(progress.error!)),
  _ => '安装失败',
};

Future<Map<String, Object?>> _catalogOffer(ThinkosLink peer, String id) async {
  var offset = 0;
  while (offset <= 256) {
    final page = await peer.pluginCatalog(
      language: pluginLanguage,
      query: id,
      offset: offset,
    );
    if (!page.configured) throw const FormatException('设备未配置签名目录。');
    if (page.expired) throw const FormatException('签名目录已过期，请刷新目录后重试。');
    for (final item in page.items) {
      if (item['id'] == id) return item;
    }
    final next = page.offset + page.items.length;
    if (page.items.isEmpty || next <= offset || next >= page.total) break;
    offset = next;
  }
  throw const FormatException('签名目录中没有可用的插件版本。');
}

bool _hasReasons(Map<String, Object?> row, LinkPluginConsent consent) {
  final why = row['why'];
  return consent.permissions.every(
    (key) =>
        why is Map &&
        why[key] is String &&
        (why[key] as String).trim().isNotEmpty,
  );
}

Future<Map<String, Object?>> _replacementOffer(
  ThinkosLink peer,
  String id,
  Map<String, Object?>? offer,
) async {
  if (offer == null) return _catalogOffer(peer, id);
  if (offer['id'] != null && offer['id'] != id) {
    throw const FormatException('设备返回了其他插件的安装信息。');
  }
  final requested = LinkPluginConsent.fromJson(offer);
  if (_hasReasons(offer, requested)) return {...offer, 'id': id};
  final row = await _catalogOffer(peer, id);
  final listed = LinkPluginConsent.fromJson(row);
  if (listed.repo != requested.repo ||
      listed.commit != requested.commit ||
      listed.tier != requested.tier ||
      !listEquals(listed.permissions, requested.permissions)) {
    throw const FormatException('签名目录与设备提供的权限说明尚未一致，请刷新目录后重试。');
  }
  return {...row, ...offer, 'id': id, 'why': row['why']};
}

Future<bool> confirmPluginInstall(
  BuildContext context,
  ThinkosLink peer,
  String id, {
  required bool update,
  Map<String, Object?>? offer,
}) async {
  if (!RegExp(r'^[a-z][a-z0-9-]{0,63}$').hasMatch(id)) {
    throw const FormatException('插件标识无效。');
  }
  var row = offer ?? await _catalogOffer(peer, id);
  var changed = false;
  while (true) {
    if (!context.mounted) return false;
    final consent = LinkPluginConsent.fromJson(row);
    if (row['id'] != id ||
        row['revoked'] == true ||
        consent.commit.isEmpty ||
        !_hasReasons(row, consent)) {
      throw const FormatException('此版本已撤销或缺少完整的权限说明。请刷新签名目录。');
    }
    final verb = update ? '更新' : '安装';
    final accepted = await showDialog<bool>(
      context: context,
      builder: (ctx) => AlertDialog(
        scrollable: true,
        title: Text(changed ? '重新确认插件$verb' : '确认插件$verb'),
        content: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            if (changed) const Text('设备提供了新的安装信息，请重新核对。'),
            Text(
              [
                row['name'] ?? id,
                row['version'],
              ].whereType<String>().join(' · '),
            ),
            SelectableText('插件 ID：$id'),
            SelectableText('来源仓库：${consent.repo}'),
            SelectableText('层级：${consent.tier}'),
            SelectableText('提交：${consent.commit}'),
            if (row['size'] case final int size) Text('大小：$size B'),
            const SizedBox(height: 12),
            Text(
              consent.permissions.isEmpty ? '无需权限' : '请求的权限',
              style: Theme.of(ctx).textTheme.titleSmall,
            ),
            for (final permission in consent.permissions)
              ListTile(
                contentPadding: EdgeInsets.zero,
                title: Text(permission),
                subtitle: Text((row['why'] as Map)[permission] as String),
              ),
          ],
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(ctx, false),
            child: const Text('取消'),
          ),
          FilledButton(
            key: const ValueKey('plugin-confirm'),
            onPressed: () => Navigator.pop(ctx, true),
            child: Text('确认$verb'),
          ),
        ],
      ),
    );
    if (accepted != true || !context.mounted) return false;
    try {
      await peer.installPlugin(
        id,
        update: update,
        consent: consent,
        language: pluginLanguage,
      );
      return true;
    } on LinkProblem catch (failure) {
      if (!(failure.status == 409 && failure.code == 'consent_mismatch') &&
          !(failure.status == 428 && failure.code == 'consent_required')) {
        rethrow;
      }
      row = await _replacementOffer(peer, id, failure.offer);
      changed = true;
    }
  }
}
