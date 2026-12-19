import 'dart:convert';
import 'dart:io';

import 'package:thinkos_link/thinkos_link.dart';

final class LinkDiagnostics {
  final enabled =
      Platform.isMacOS &&
      Platform.environment['THINKOS_LINK_DIAGNOSTICS'] == '1';
  final target = Platform.environment['THINKOS_LINK_DIAGNOSTIC_ID'];
  final Set<String> _checked = {};

  void record(String event, [Map<String, Object?> fields = const {}]) {
    if (!enabled) return;
    stdout.writeln(
      jsonEncode({
        'time': DateTime.now().toUtc().toIso8601String(),
        'event': event,
        ...fields,
      }),
    );
  }

  Future<void> checkHello(String prefix, LinkAddress address) async {
    final id = target;
    if (!enabled ||
        id == null ||
        prefix.length != 16 ||
        !id.startsWith(prefix) ||
        _checked.length >= 3 ||
        !_checked.add(address.toString())) {
      return;
    }
    final link = ThinkosLink(address);
    try {
      final hello = await link.hello(expectedId: id);
      record('hello', {
        'deviceId': hello.deviceId,
        'address': address.toString(),
        'proto': hello.proto,
        'fingerprint': link.fingerprint,
      });
    } catch (error) {
      record('hello.error', {
        'error': error is LinkProblem
            ? error.code
            : error.runtimeType.toString(),
      });
    } finally {
      link.close();
    }
  }
}
