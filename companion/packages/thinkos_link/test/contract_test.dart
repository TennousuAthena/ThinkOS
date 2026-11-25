import 'dart:convert';
import 'dart:io';

import 'package:test/test.dart';
import 'package:thinkos_link/thinkos_link.dart';

void main() {
  test('manual addresses preserve explicit ports and bracketed IPv6', () {
    expect(LinkAddress.parse('host.local:443').port, 443);
    expect(LinkAddress.parse('host.local').port, 8766);
    expect(LinkAddress.parse('[::1]:8767').host, '::1');
    for (final value in [
      'host:0',
      'host:65536',
      'host:',
      'https://host',
      'user@host',
    ]) {
      expect(() => LinkAddress.parse(value), throwsFormatException);
    }
  });
  final vector =
      jsonDecode(
            File(
              '../../../shared/protocol/schema/link/sas-vector.json',
            ).readAsStringSync(),
          )
          as Map<String, dynamic>;
  test('fixed commitment and six digits bind the TLS certificate', () {
    final clientNonce = linkDecode(vector['nc'], 32);
    final deviceNonce = linkDecode(vector['nd'], 32);
    final hex = vector['fpHex'] as String;
    final fingerprint = [
      for (var index = 0; index < hex.length; index += 2)
        int.parse(hex.substring(index, index + 2), radix: 16),
    ];
    expect(sasCommit(clientNonce), vector['commit']);
    expect(
      sasCode(fingerprint, vector['clientId'], clientNonce, deviceNonce),
      vector['code'],
    );
    fingerprint[0]++;
    expect(
      sasCode(fingerprint, vector['clientId'], clientNonce, deviceNonce),
      isNot(vector['code']),
    );
  });
  test('wire fields validate bytes and types and ignore unknown keys', () {
    final input = {
      'name': '客厅',
      'clientId': vector['clientId'],
      'platform': 'macos',
      'extra': true,
      'commit': vector['commit'],
    };
    expect(LinkSasStart.fromJson(input).name, '客厅');
    expect(
      () => LinkSasStart.fromJson({...input, 'name': '猫' * 22}),
      throwsFormatException,
    );
    expect(
      () => LinkVolume.fromJson({'level': 1.5, 'muted': false}),
      throwsFormatException,
    );
    expect(() => linkDecode(vector['nc'] + '=', 32), throwsFormatException);
  });
  test('P1 pairs native platforms and can read a stored web client', () {
    final record = <String, Object?>{
      'clientId': vector['clientId'],
      'name': 'QA',
      'platform': 'web',
      'role': 'control',
      'createdAt': 0,
      'lastSeenAt': 0,
      'self': false,
    };
    expect(LinkClient.fromJson(record).platform, 'web');
    final request = {
      ...record,
      'commit': vector['commit'],
      'secret': linkBase64(List<int>.filled(16, 0)),
    };
    expect(() => LinkSasStart.fromJson(request), throwsFormatException);
    expect(() => LinkQrRequest.fromJson(request), throwsFormatException);
    request['platform'] = 'ios';
    expect(LinkSasStart.fromJson(request).platform, 'ios');
    expect(LinkQrRequest.fromJson(request).platform, 'ios');
  });
}
