import 'dart:async';
import 'dart:convert';
import 'dart:io' show InternetAddress, Platform;

import 'package:flutter/foundation.dart';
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
    'busy' => '设备正在安装另一个插件，请稍后重试。',
    'not_removable' => '设备不允许修改此插件。',
    'unavailable' => '设备暂时无法完成此操作。',
    'plugin_rejected' => '设备拒绝安装：${error.reason ?? error.code}',
    'invalid_backup' => [
      '备份无效',
      for (final issue in error.problems)
        '${issue.key ?? '备份'} · ${issue.reason}',
    ].join('\n'),
    'too_large' => '数据超过了设备允许的大小。',
    _ => problem(error),
  };
}

String problem(Object error) {
  if (error is FormatException) return error.message;
  if (error is LinkProblem) {
    return switch (error.code) {
      'certificate_changed' || 'identity_changed' => '设备身份已变更，请在设备旁重新配对。',
      'pairing_closed' || 'pairing_timeout' => '请在设备的“ThinkOS 伙伴”设置中重新打开配对窗口。',
      'pairing_rejected' => '配对已被拒绝。',
      'pairing_busy' => '设备正在与另一个伙伴配对。',
      'locked' =>
        '配对已锁定，约 ${((error.retryAfterMs ?? 600000) / 60000).ceil()} 分钟后可重试。',
      'unauthorized' => '此伙伴的配对已失效，请重新配对。',
      'too_many_clients' => '设备的配对列表已满。',
      'not_applicable' => '设备当前状态不支持此操作。',
      'forbidden' => '当前角色没有此权限。',
      'no_space' => '空间不足，设备需要保留设置中的可用空间。',
      'unsupported_type' => '设备不能播放这种文件，或扩展名与内容不符。',
      'too_large' => '文件超过该媒体类型的上限。',
      'album_owned_by_other' => '这个相册由另一个伙伴管理。',
      'source_changed' || 'source_unavailable' => '来源文件已移动或发生变化，请重新选择。',
      'proto_unsupported' => '协议版本不兼容，请更新伙伴。',
      'invalid_address' => '请输入局域网内的设备地址。',
      'native_pairing_required' => '首次配对请使用手机或电脑应用。',
      _ => '连接失败，请检查设备与局域网。',
    };
  }
  return '操作未完成，请检查设备连接及系统权限。';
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
          label =
              error is LinkProblem &&
                  (error.status == 401 ||
                      error.code == 'certificate_changed' ||
                      error.code == 'identity_changed')
              ? problem(error)
              : [
                  '离线',
                  if (descriptions[item.id] case final info?) info.apk.version,
                ].join(' · ');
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
