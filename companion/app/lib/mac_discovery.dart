import 'dart:async';
import 'dart:io';

import 'package:flutter/services.dart';
import 'package:nsd/nsd.dart' as nsd;

class MacLinkDiscovery {
  MacLinkDiscovery(this.changed);

  static const channel = EventChannel('thinkos/link-browse');
  static const denied = 'macOS 限制了本地网络访问。请在“隐私与安全性”的“本地网络”中检查 ThinkOS 伙伴的权限。';
  static const unavailable = '局域网发现暂不可用，可以输入地址或扫描二维码。';
  final void Function(Iterable<nsd.Service>, String?) changed;
  final _pending = <String, Object>{};
  final _resolved = <String, nsd.Service>{};
  StreamSubscription<dynamic>? _stream;

  void start() {
    _stream = channel.receiveBroadcastStream().listen((dynamic message) {
      if (message is! Map || message['state'] != 'ready') {
        _clear(
          message is Map && message['state'] == 'denied' ? denied : unavailable,
        );
        return;
      }
      final names = (message['services'] as List)
          .whereType<String>()
          .take(64)
          .toSet();
      _pending.removeWhere((name, _) => !names.contains(name));
      _resolved.removeWhere((name, _) => !names.contains(name));
      changed(_resolved.values, null);
      for (final name in names) {
        if (_pending.containsKey(name) || _resolved.containsKey(name)) continue;
        final request = Object();
        _pending[name] = request;
        unawaited(_resolve(name, request));
      }
    }, onError: (Object _) => _clear(unavailable));
  }

  Future<void> _resolve(String name, Object request) async {
    try {
      final record = await nsd.resolve(
        nsd.Service(name: name, type: '_thinkos-link._tcp'),
      );
      if (_pending[name] != request || record.host == null) return;
      final addresses = await InternetAddress.lookup(record.host!)
          .timeout(const Duration(seconds: 5));
      if (_pending[name] != request) return;
      _resolved[name] = nsd.Service(
        name: name,
        host: record.host,
        port: record.port,
        type: record.type,
        txt: record.txt,
        addresses: addresses,
      );
      changed(_resolved.values, null);
    } on Exception {
      return;
    } finally {
      if (_pending[name] == request) _pending.remove(name);
    }
  }

  void _clear(String reason) {
    _pending.clear();
    _resolved.clear();
    changed(const [], reason);
  }

  Future<void> stop() async {
    _pending.clear();
    _resolved.clear();
    await _stream?.cancel();
  }
}
