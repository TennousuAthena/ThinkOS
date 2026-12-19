import 'dart:convert';
import 'dart:typed_data';

import 'sas.dart';
import 'link_models.dart';

String linkComponent(String value) =>
    Uri.encodeQueryComponent(value).replaceAll('+', '%20');

String linkRoute(String group, String id, [String? action]) {
  if (id.isEmpty || id == '.' || id == '..') {
    throw const LinkProblem('invalid_args');
  }
  return [group, linkComponent(id), ?action].join('/');
}

final class LinkAddress {
  const LinkAddress(this.host, this.port);
  final String host;
  final int port;

  factory LinkAddress.parse(String input) {
    final text = input.trim();
    if (text.isEmpty ||
        text.length > 512 ||
        RegExp(r'[\s/?#@\\]').hasMatch(text)) {
      throw const FormatException('请输入设备的局域网地址');
    }
    final uri = Uri.parse('tcp://$text');
    final explicitPort = text.startsWith('[')
        ? !text.endsWith(']')
        : text.contains(':');
    if (uri.host.isEmpty ||
        text.endsWith(':') ||
        (explicitPort && (uri.port < 1 || uri.port > 65535)))
      throw const FormatException('设备地址或端口无效');
    return LinkAddress(uri.host, uri.hasPort ? uri.port : 8766);
  }

  @override
  String toString() => host.contains(':') ? '[$host]:$port' : '$host:$port';
}

Uint8List fingerprintBytes(String hex) {
  if (hex.length != 64 || !RegExp(r'^[0-9a-f]+$').hasMatch(hex))
    throw const FormatException('设备指纹无效');
  return Uint8List.fromList([
    for (var index = 0; index < 64; index += 2)
      int.parse(hex.substring(index, index + 2), radix: 16),
  ]);
}

String linkHex(List<int> bytes) =>
    bytes.map((value) => value.toRadixString(16).padLeft(2, '0')).join();

final class LinkQr {
  const LinkQr(this.deviceId, this.addresses, this.fingerprint, this.secret);
  final String deviceId;
  final List<LinkAddress> addresses;
  final String fingerprint;
  final String secret;

  factory LinkQr.parse(String text) {
    if (utf8.encode(text).length > 4096) throw const FormatException('二维码过长');
    final uri = Uri.parse(text.trim());
    if (uri.scheme != 'thinkos-link' ||
        uri.authority != 'pair' ||
        uri.path.isNotEmpty ||
        uri.hasFragment)
      throw const FormatException('二维码格式无效');
    String field(String key) {
      final values = uri.queryParametersAll[key];
      if (values == null || values.length != 1)
        throw const FormatException('二维码缺少字段或有重复字段');
      return values.single;
    }

    final id = field('id');
    if (field('v') != '1' ||
        id.length != 32 ||
        !RegExp(r'^[a-f0-9]+$').hasMatch(id))
      throw const FormatException('设备标识或版本无效');
    final addresses = field('a').split(',');
    if (addresses.isEmpty || addresses.length > 3)
      throw const FormatException('设备地址无效');
    final secret = field('s');
    linkDecode(secret, 16);
    return LinkQr(
      id,
      addresses.map(LinkAddress.parse).toList(),
      linkHex(linkDecode(field('fp'), 32)),
      secret,
    );
  }
}

String newClientId() {
  final bytes = linkRandom(16);
  bytes[6] = (bytes[6] & 15) | 64;
  bytes[8] = (bytes[8] & 63) | 128;
  final hex = linkHex(bytes);
  return [
    hex.substring(0, 8),
    hex.substring(8, 12),
    hex.substring(12, 16),
    hex.substring(16, 20),
    hex.substring(20),
  ].join('-');
}

final class LinkProblem implements Exception {
  const LinkProblem(
    this.code, {
    this.status,
    this.retryAfterMs,
    this.received,
    this.rev,
    this.fields = const [],
    this.problems = const [],
    this.reason,
    this.offer,
  });
  final String code;
  final int? status;
  final int? retryAfterMs;
  final int? received;
  final String? rev;
  final List<LinkSettingIssue> fields;
  final List<LinkDeckProblem> problems;
  final String? reason;
  final Map<String, Object?>? offer;
  factory LinkProblem.fromResponse(int status, List<int> bytes) {
    var code = 'http_error';
    try {
      final value = jsonDecode(utf8.decode(bytes));
      if (value case {
        'error': {'code': final String reason},
      } when reason.isNotEmpty) {
        code = reason;
        final error = LinkFailure.fromJson(value as Map<String, Object?>).error;
        return LinkProblem(
          code,
          status: status,
          retryAfterMs: error.retryAfterMs,
          received: error.received,
          rev: error.rev,
          fields: error.fields ?? const [],
          problems: [
            for (final issue in error.problems ?? const <LinkFailureProblem>[])
              LinkDeckProblem(key: issue.key, reason: issue.reason),
          ],
          reason: error.reason,
          offer: error.offer,
        );
      }
    } on FormatException {
      return LinkProblem(code, status: status);
    }
    return LinkProblem(code, status: status);
  }
  @override
  String toString() => code;
}

void checkLinkStatus(int status, List<int> bytes) {
  if (status < 200 || status >= 300)
    throw LinkProblem.fromResponse(status, bytes);
}

Object? decodeLinkReply(int status, List<int> bytes) {
  checkLinkStatus(status, bytes);
  if (status == 204) return null;
  try {
    return jsonDecode(utf8.decode(bytes));
  } on FormatException {
    throw LinkProblem('bad_response', status: status);
  }
}

abstract interface class LinkTransport {
  String? get fingerprint;
  Future<({int status, Uint8List bytes, String? language})> request(
    String method,
    String route, {
    String? token,
    Map<String, Object?>? body,
    Duration? timeout,
    int? maximum,
    Map<String, String>? query,
    Uint8List? binary,
    String? contentRange,
    String? range,
    String? ifMatch,
    String? language,
    void Function(List<int>)? receive,
  });
  Stream<Map<String, Object?>> events(String ticket);
  void close();
}
