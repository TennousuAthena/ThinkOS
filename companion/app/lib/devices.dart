import 'dart:async';
import 'dart:convert';
import 'dart:io'
    show
        FileSystemException,
        HttpException,
        InternetAddress,
        Platform,
        SocketException,
        TlsException;

import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart' show PlatformException;
import 'package:flutter_secure_storage/flutter_secure_storage.dart';
import 'package:nsd/nsd.dart' as nsd;
import 'package:thinkos_link/thinkos_link.dart' hide LinkDiagnostics;

import 'media_tasks.dart';
import 'link_diagnostics.dart';
import 'mac_discovery.dart';
import 'management_files.dart';

String get platformName =>
    kIsWeb ? 'web' : defaultTargetPlatform.name.toLowerCase();
String get clientLabel => switch (platformName) {
  'macos' => 'Mac 伙伴',
  'ios' => 'iPhone 伙伴',
  'android' => 'Android 伙伴',
  'windows' => 'Windows 伙伴',
  _ => '伙伴',
};

String updatePhase(Object? phase) => switch (phase) {
  'idle' => '待检查',
  'checking' => '正在检查',
  'available' => '有可用更新',
  'paused' => '下载已暂停',
  'downloading' => '正在下载',
  'ready' => '已下载',
  'installing' => '正在安装',
  'failed' => '更新失败',
  'up_to_date' => '已是最新',
  'unavailable' => '更新不可用',
  _ => '更新状态未知',
};

String managementProblem(Object error) {
  if (error is! LinkProblem) return problem(error);
  return switch (error.code) {
    'busy' when error.status == 409 => '设备正在安装另一个插件，请稍后重试。',
    'invalid_backup' when error.problems.isNotEmpty => [
      '备份无效',
      for (final issue in error.problems)
        '${issue.key ?? '备份'} · ${fieldProblem(issue.reason)}',
    ].join('\n'),
    _ => problem(error),
  };
}

String fieldProblem(String reason) => switch (reason) {
  'type' => '类型有误',
  'range' => '超出范围',
  'step' => '不符合步长',
  'choice' => '选项无效',
  'length' => '文字过长',
  'format' => '格式有误',
  'constraint' => '与另一项冲突',
  'scope' => '设置范围有误',
  'unknown' => '未知设置',
  'module' => '组件未就绪，请在 ThinkOS 设备上开启',
  'not_installed' => '对应插件未安装',
  'unknown_page' => '页面已移除',
  'not_navigable' => '页面不能加入翻页',
  'role_not_declared' => '页面不支持此角色',
  'home_hidden' => '首页需要保留在翻页中',
  'duplicate' => '页面重复',
  _ => '设备无法应用此项',
};

bool _unreachable(Object error) =>
    error is SocketException ||
    error is TlsException ||
    error is TimeoutException;

String? pluginRejectionReason(String? reason) => switch (reason) {
  'revoked' => '这个插件版本已被撤回。',
  'not-newer' => '插件版本不比已安装的更新。',
  'blocked' => '设备禁止此插件申请的权限。',
  'plugin-unavailable' => '此插件暂不可用。',
  'trial-in-progress' => '设备正在试运行另一个插件版本。',
  'blob-hash' => '插件文件校验失败。',
  'activation' => '设备未能启用此插件。',
  _ => null,
};

const _sourceUnavailable = '来源文件已移动或发生变化，请重新选择。';

String uploadProblem(Object error) =>
    error is LinkProblem && error.code == 'too_large'
    ? '文件太大，超过了设备允许的大小。'
    : problem(error);

String problem(Object error, {bool deletingFile = false}) {
  if (_unreachable(error)) return '无法连接设备，请检查设备与局域网。';
  if (error is PlatformException && error.code == 'source_unavailable') {
    return _sourceUnavailable;
  }
  if (error is FileSystemException) return '无法读取所选文件，请确认它还在原位后重新选择。';
  if (error is HttpException) return '未收到设备的完整响应，请重试。';
  if (error is FormatException) {
    return switch (error.message) {
      'Invalid Link field' => '设备返回的数据格式有误。',
      'Wrong byte length' ||
      'Invalid Link encoding' ||
      'Wrong nonce length' ||
      'Invalid SAS input' => '配对信息格式有误。',
      _ => error.message,
    };
  }
  if (error is LinkProblem) {
    return switch (error.code) {
      'bad_request' => '设备无法识别这个请求。',
      'invalid_args' => '操作参数无效。',
      'invalid_settings' => '设置值无效。',
      'invalid_deck' => '布局无效。',
      'invalid_backup' => '备份无效。',
      'not_found' => deletingFile ? '文件已不存在。' : '设备上找不到此项目。',
      'unknown_target' => '设备不认识这个指令。',
      'device_only' => '只能在设备上更改此项。',
      'certificate_changed' || 'identity_changed' => '设备身份已变更，请在设备旁重新配对。',
      'pairing_closed' => '请在设备的“ThinkOS 伙伴”设置中重新打开配对窗口。',
      'pairing_timeout' => '配对已超时，请重新配对。',
      'pairing_rejected' => '配对已被拒绝。',
      'pairing_busy' => '设备正在与另一个伙伴配对。',
      'locked' =>
        '配对已锁定，约 ${((error.retryAfterMs ?? 600000) / 60000).ceil()} 分钟后可重试。',
      'unauthorized' => '此伙伴的配对已失效，请重新配对。',
      'too_many_clients' => '设备的配对列表已满。',
      'not_applicable' => '设备当前状态不支持此操作。',
      'forbidden' => deletingFile ? '权限不足，设备不允许删除此文件。' : '权限不足，设备拒绝了此操作。',
      'range_mismatch' => '文件传输位置不一致，请续传或重试。',
      'too_many_transfers' => '设备的传输任务已满，请稍后再试。',
      'too_many_items' => '项目数量超过设备上限。',
      'hash_mismatch' => '文件校验失败，请重新传输。',
      'busy' => '设备正忙，请稍后重试。',
      'not_removable' => '设备不允许修改此插件。',
      'consent_required' => '请先确认插件来源和权限。',
      'consent_mismatch' => '插件来源或权限已更改，请重新确认。',
      'plan_changed' => '恢复计划已更改，请重新预览。',
      'rev_mismatch' => '设备上的内容已更改，请刷新后重试。',
      'rev_required' => '缺少设备数据版本，请刷新后重试。',
      'plugin_rejected' => pluginRejectionReason(error.reason) ?? '设备拒绝安装此插件。',
      'rate_limited' => '请求过于频繁，请稍后重试。',
      'cooldown' => '此操作刚刚执行过，请稍后重试。',
      'internal' => '设备内部错误，请稍后重试。',
      'unavailable' => deletingFile ? '设备暂时无法写入媒体库。' : '设备暂时无法完成此操作。',
      'no_space' => '空间不足，设备需要保留设置中的可用空间。',
      'unsupported_type' => '设备不能播放这种文件，或扩展名与内容不符。',
      'too_large' => '数据超过了设备允许的大小。',
      'album_owned_by_other' => '这个相册由另一个伙伴管理。',
      'source_changed' || 'source_unavailable' => _sourceUnavailable,
      'proto_unsupported' => '协议版本不兼容，请更新伙伴。',
      'invalid_address' => '请输入局域网内的设备地址。',
      'native_pairing_required' => '首次配对请使用手机或电脑应用。',
      'unverified_peer' => '尚未验证设备身份，请重新连接。',
      'tls_failed' => '无法建立与设备的加密连接。',
      'closed' => '连接已关闭，请重新连接。',
      'bad_response' || 'bad_event' => '设备返回的数据格式有误。',
      'incomplete_response' => '设备的响应不完整，请重试。',
      'events_rejected' => '设备未接受状态订阅。',
      'events_timeout' => '等待设备状态超时。',
      'art_unavailable' => '设备无法提供封面。',
      'command_failed' => '设备未能执行指令。',
      'commit_failed' => '设备未能保存文件。',
      _ when error.status != null =>
        error.status! >= 500
            ? '设备内部错误（HTTP ${error.status}）。'
            : '设备未能完成请求（HTTP ${error.status}）。',
      _ => '操作未完成，请重试。',
    };
  }
  final code =
      error is PlatformException &&
          RegExp(r'^[A-Za-z][A-Za-z0-9_]{0,47}$').hasMatch(error.code)
      ? ' ${error.code}'
      : '';
  debugPrint('ThinkOS 伙伴 ${error.runtimeType}$code');
  return '操作未完成，请重试。';
}

final class SavedDevice {
  const SavedDevice(
    this.id,
    this.name,
    this.fp,
    this.token,
    this.address, [
    this.role = 'owner',
    this.revoked = false,
  ]);
  final String role;
  final bool revoked;
  final String id, name, fp, token;
  final LinkAddress address;
  factory SavedDevice.read(Map<String, dynamic> data) => SavedDevice(
    data['id'],
    data['name'],
    data['fp'],
    data['token'],
    LinkAddress.parse(data['address']),
    data['role'] as String? ?? 'owner',
    data['revoked'] == true,
  );
  Map<String, Object?> serialize() => {
    'id': id,
    'name': name,
    'fp': fp,
    'token': token,
    'address': address.toString(),
    'role': role,
    if (revoked) 'revoked': true,
  };
}

final class Nearby {
  const Nearby(this.name, this.idPrefix, this.address);
  final String name, idPrefix;
  final LinkAddress address;
}

class Devices extends ChangeNotifier {
  Devices({this.managementFiles = const ManagementFiles()});
  final ManagementFiles managementFiles;
  final _diagnostics = LinkDiagnostics();
  static const _appleCredentialService = 'moe.kiwi.thinkosCompanion.pairing';
  static const storage = FlutterSecureStorage(
    iOptions: IOSOptions(accountName: _appleCredentialService),
    mOptions: MacOsOptions(
      accountName: _appleCredentialService,
      usesDataProtectionKeychain: false,
    ),
  );
  final saved = <String, SavedDevice>{};
  final _uploadQueues = <String, DeviceUploads>{};
  DeviceUploads uploads(String id) => _uploadQueues.putIfAbsent(
    id,
    () => DeviceUploads(id, () async {
      final record = saved[id];
      if (record == null) throw const LinkProblem('unauthorized');
      return connect(record);
    }),
  );
  List<Nearby> nearby = [];
  String clientId = '';
  bool ready = false;
  String? storageError;
  String? discoveryError;
  nsd.Discovery? discovery;
  MacLinkDiscovery? _macDiscovery;
  bool _disposed = false;
  bool refreshing = false;
  bool _checking = false;
  final summaries = <String, String>{};
  final descriptions = <String, LinkDevice>{};
  final updateBadges = <String, String>{};

  void updateBadge(SavedDevice record, String label) {
    if (_disposed ||
        saved[record.id]?.token != record.token ||
        saved[record.id]?.revoked != false ||
        updateBadges[record.id] == label) {
      return;
    }
    updateBadges[record.id] = label;
    notifyListeners();
  }

  Timer? _timer;
  Future<void> _writes = Future.value();

  Iterable<Nearby> get unpaired {
    final unique = <String, Nearby>{};
    for (final item in nearby) {
      if (item.idPrefix.isNotEmpty &&
          saved.keys.any((id) => id.startsWith(item.idPrefix))) {
        continue;
      }
      unique.putIfAbsent(
        item.idPrefix.isEmpty ? item.address.toString() : item.idPrefix,
        () => item,
      );
    }
    return unique.values;
  }

  Future<void> start() async {
    if (kIsWeb) {
      ready = true;
      notifyListeners();
      return;
    }
    try {
      storageError = null;
      _diagnostics.record('credentials.read');
      final storedId = await storage.read(key: 'link.clientId');
      clientId = storedId ?? newClientId();
      final verifyWrite =
          _diagnostics.enabled &&
          Platform.environment['THINKOS_LINK_VERIFY_CREDENTIAL_WRITE'] == '1';
      if (storedId == null || verifyWrite) {
        await storage.write(key: 'link.clientId', value: clientId);
      }
      if (verifyWrite) {
        if (await storage.read(key: 'link.clientId') != clientId) {
          throw StateError('凭据读回不一致');
        }
        _diagnostics.record('credentials.writeVerified');
      }
      final records = await storage.read(key: 'link.devices');
      if (records != null) {
        for (final entry in jsonDecode(records) as List) {
          final item = SavedDevice.read(entry);
          saved[item.id] = item;
        }
      }
      ready = true;
      _diagnostics.record('credentials.ready', {
        'existingIdentity': storedId != null,
        'saved': saved.length,
      });
    } catch (error) {
      _diagnostics.record('credentials.error', {
        'type': error.runtimeType.toString(),
      });
      storageError = '无法读取系统凭据存储。';
    }
    if (_disposed) return;
    notifyListeners();
    for (final id in saved.keys) {
      unawaited(
        uploads(id).open().catchError((Object _) {
          if (_disposed) return;
          storageError = '无法恢复本机传输队列。';
          notifyListeners();
        }),
      );
    }
    await refresh();
    if (!_disposed) {
      _timer ??= Timer.periodic(
        const Duration(seconds: 30),
        (_) => refreshSummaries(),
      );
    }
  }

  Future<void> refresh() async {
    if (kIsWeb || _disposed || refreshing) return;
    refreshing = true;
    notifyListeners();
    final old = discovery;
    discovery = null;
    try {
      if (Platform.isMacOS) {
        await _macDiscovery?.stop();
        if (_disposed) return;
        _macDiscovery = MacLinkDiscovery((services, issue) {
          if (_disposed) return;
          discoveryError = issue;
          _services(services);
        })..start();
        return;
      }
      if (old != null) {
        old.removeListener(_services);
        await nsd.stopDiscovery(old);
      }
      final active = await nsd.startDiscovery(
        '_thinkos-link._tcp',
        ipLookupType: nsd.IpLookupType.any,
      );
      if (_disposed) {
        await nsd.stopDiscovery(active);
        return;
      }
      discovery = active;
      discoveryError = null;
      _diagnostics.record('discovery.started');
      active.addListener(_services);
      _services();
    } catch (_) {
      nearby = [];
      _diagnostics.record('discovery.error');
      discoveryError = '局域网发现暂不可用，可以输入地址或扫描二维码。';
    } finally {
      refreshing = false;
      if (!_disposed) {
        notifyListeners();
        unawaited(refreshSummaries());
      }
    }
  }

  void _services([Iterable<nsd.Service>? macServices]) {
    final results = <Nearby>[];
    for (final service
        in (macServices ?? discovery?.services ?? <nsd.Service>[]).take(64)) {
      String field(String key) =>
          utf8.decode(service.txt?[key] ?? [], allowMalformed: true);
      final port = service.port;
      if (port == null || port < 1 || port > 65535 || field('v') != '1') {
        continue;
      }
      final resolved = service.addresses ?? const <InternetAddress>[];
      final addresses = [
        for (final ip in resolved)
          if (!ip.isLinkLocal) ip.address,
        for (final ip in resolved)
          if (ip.isLinkLocal) ip.address,
      ];
      if (addresses.isEmpty && service.host != null) {
        addresses.add(service.host!);
      }
      for (final host in addresses.take(3)) {
        final name = field('name');
        final prefix = field('id');
        results.add(
          Nearby(
            name.isEmpty ? service.name ?? 'ThinkOS' : name,
            RegExp(r'^[a-f0-9]{16}$').hasMatch(prefix) ? prefix : '',
            LinkAddress(host, port),
          ),
        );
      }
    }
    nearby = results;
    if (_diagnostics.enabled) {
      _diagnostics.record('discovery.list', {
        'nearby': unpaired.length,
        'resolved': nearby.length,
      });
      for (final item in unpaired) {
        unawaited(_diagnostics.checkHello(item.idPrefix, item.address));
      }
    }
    if (!_disposed) {
      notifyListeners();
      unawaited(refreshSummaries());
    }
  }

  Future<void> refreshSummaries() async {
    if (_checking || _disposed) return;
    _checking = true;
    try {
      for (final item in saved.values.toList()) {
        if (_disposed) break;
        ThinkosLink? link;
        String label;
        String? badge;
        try {
          link = await connect(item);
          final state = await link.state();
          final mode =
              {'day': '日间', 'redshift': '暖光', 'sleep': '睡眠'}[state.mode] ??
              state.mode;
          label = [
            '在线',
            mode,
            if (descriptions[item.id] case final info?) info.apk.version,
            if (state.media case final media? when media.title.isNotEmpty)
              media.title,
          ].join(' · ');
          if (item.role == 'owner' &&
              descriptions[item.id]?.features.contains('update') == true) {
            try {
              badge = updatePhase((await link.updateStatus())['phase']);
            } on LinkProblem catch (error) {
              if (error.status == 401) rethrow;
              if (error.status != 403 && error.status != 404) badge = '更新状态未知';
            } catch (_) {
              badge = '更新状态未知';
            }
          }
        } catch (error) {
          if (error is LinkProblem && error.status == 401 && !item.revoked) {
            try {
              await markRevoked(item);
            } catch (_) {
              storageError = '无法保存配对状态。';
            }
          }
          label = _unreachable(error)
              ? [
                  '离线',
                  if (descriptions[item.id] case final info?) info.apk.version,
                ].join(' · ')
              : problem(error);
        } finally {
          link?.close();
        }
        if (!_disposed &&
            saved[item.id]?.token == item.token &&
            (summaries[item.id] != label || updateBadges[item.id] != badge)) {
          summaries[item.id] = label;
          if (badge == null) {
            updateBadges.remove(item.id);
          } else {
            updateBadges[item.id] = badge;
          }
          notifyListeners();
        }
      }
    } finally {
      _checking = false;
    }
  }

  Future<void> _update(void Function(Map<String, SavedDevice>) change) {
    final write = _writes.then((_) async {
      final next = Map.of(saved);
      change(next);
      await storage.write(
        key: 'link.devices',
        value: jsonEncode(next.values.map((item) => item.serialize()).toList()),
      );
      saved
        ..clear()
        ..addAll(next);
      if (!_disposed) notifyListeners();
    });
    _writes = write.catchError((_) {});
    return write;
  }

  Future<void> remember(ThinkosLink client, LinkPairResult grant) async {
    final item = SavedDevice(
      grant.deviceId,
      grant.name,
      client.fingerprint!,
      grant.token,
      client.address,
      grant.role,
    );
    await _update((next) => next[item.id] = item);
    unawaited(refreshSummaries());
  }

  Future<ThinkosLink> connect(SavedDevice item) async {
    if (item.revoked) throw const LinkProblem('unauthorized', status: 401);
    final result = await ThinkosLink.reconnect(
      deviceId: item.id,
      fingerprint: item.fp,
      token: item.token,
      lastAddress: item.address,
      discovered: nearby
          .where(
            (near) =>
                near.idPrefix.length == 16 && item.id.startsWith(near.idPrefix),
          )
          .map((near) => near.address),
    );
    final address = result.client.address, name = result.device.name;
    try {
      if (saved[item.id]?.token != item.token) {
        throw const LinkProblem('unauthorized', status: 401);
      }
      descriptions[item.id] = result.device;
      if (address.toString() != item.address.toString() || name != item.name) {
        await _update((next) {
          if (next[item.id]?.token == item.token &&
              next[item.id]?.revoked == false) {
            next[item.id] = SavedDevice(
              item.id,
              name,
              item.fp,
              item.token,
              address,
              item.role,
            );
          }
        });
      }
      return result.client;
    } catch (_) {
      result.client.close();
      rethrow;
    }
  }

  Future<void> forget(String id) async {
    await _update((next) => next.remove(id));
    summaries.remove(id);
    descriptions.remove(id);
    updateBadges.remove(id);
  }

  Future<void> markRevoked(SavedDevice item) async {
    if (saved[item.id]?.token != item.token ||
        saved[item.id]?.revoked == true) {
      return;
    }
    await _update((next) {
      final current = next[item.id];
      if (current == null || current.token != item.token) return;
      next[item.id] = SavedDevice(
        current.id,
        current.name,
        current.fp,
        current.token,
        current.address,
        current.role,
        true,
      );
    });
  }

  @override
  void dispose() {
    _disposed = true;
    _timer?.cancel();
    unawaited(_macDiscovery?.stop());
    final old = discovery;
    if (old != null) {
      old.removeListener(_services);
      unawaited(nsd.stopDiscovery(old).catchError((_) {}));
    }
    super.dispose();
  }
}
