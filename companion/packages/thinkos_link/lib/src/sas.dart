import 'dart:convert';
import 'dart:math';
import 'dart:typed_data';
import 'package:crypto/crypto.dart';

String linkBase64(List<int> bytes) =>
    base64Url.encode(bytes).replaceAll('=', '');

Uint8List linkDecode(String text, int size) {
  if (text.length != (size * 8 + 5) ~/ 6)
    throw const FormatException('Wrong byte length');
  final bytes = base64Url.decode(base64Url.normalize(text));
  if (bytes.length != size || linkBase64(bytes) != text)
    throw const FormatException('Invalid Link encoding');
  return bytes;
}

Uint8List linkRandom(int length) {
  final random = Random.secure();
  return Uint8List.fromList(List.generate(length, (_) => random.nextInt(256)));
}

String sasCommit(List<int> nonce) {
  if (nonce.length != 32) throw const FormatException('Wrong nonce length');
  return linkBase64(
    sha256.convert([
      ...utf8.encode('thinkos-link/sas-commit/v1'),
      ...nonce,
    ]).bytes,
  );
}

String sasCode(
  List<int> fingerprint,
  String clientId,
  List<int> clientNonce,
  List<int> deviceNonce,
) {
  if (fingerprint.length != 32 ||
      clientNonce.length != 32 ||
      deviceNonce.length != 32 ||
      clientId.length != 36 ||
      !RegExp(
        r'^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$',
      ).hasMatch(clientId)) {
    throw const FormatException('Invalid SAS input');
  }
  final digest = sha256.convert([
    ...utf8.encode('thinkos-link/sas/v1'),
    ...fingerprint,
    ...utf8.encode(clientId),
    ...clientNonce,
    ...deviceNonce,
  ]);
  final prefix = ByteData.sublistView(
    Uint8List.fromList(digest.bytes),
  ).getUint32(0, Endian.big);
  return (prefix % 1000000).toString().padLeft(6, '0');
}
