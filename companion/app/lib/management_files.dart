import 'dart:convert';
import 'dart:typed_data';

import 'package:file_selector/file_selector.dart';
import 'package:flutter/foundation.dart'
    show defaultTargetPlatform, TargetPlatform;
import 'package:flutter/services.dart';
import 'package:thinkos_link/thinkos_link.dart';

class ManagementFiles {
  const ManagementFiles();

  static const _jsonType = XTypeGroup(
    label: 'JSON',
    extensions: ['json'],
    mimeTypes: ['application/json'],
    uniformTypeIdentifiers: ['public.json'],
  );

  Future<bool> save(String name, Map<String, Object?> document) async {
    final bytes = utf8.encode(jsonEncode(document));
    if (defaultTargetPlatform == TargetPlatform.iOS ||
        defaultTargetPlatform == TargetPlatform.android) {
      return await const MethodChannel('thinkos/management-files')
              .invokeMethod<bool>('saveJson', {'name': name, 'bytes': bytes}) ??
          false;
    }
    final target = await getSaveLocation(
      suggestedName: name,
      acceptedTypeGroups: const [_jsonType],
    );
    if (target == null) return false;
    await XFile.fromData(
      bytes,
      mimeType: 'application/json',
    ).saveTo(target.path);
    return true;
  }

  Future<Map<String, Object?>?> openBackup() async {
    final file = await openFile(acceptedTypeGroups: const [_jsonType]);
    return file == null ? null : readBackup(file);
  }

  static Future<Map<String, Object?>> readBackup(XFile file) async {
    const tooLarge = FormatException('备份超过 1 MiB。');
    if (await file.length() > LinkLimits.backupBytes) throw tooLarge;
    final bytes = BytesBuilder(copy: false);
    await for (final chunk in file.openRead()) {
      if (bytes.length + chunk.length > LinkLimits.backupBytes) throw tooLarge;
      bytes.add(chunk);
    }
    try {
      final value = jsonDecode(utf8.decode(bytes.takeBytes()));
      if (value is Map<String, Object?>) return value;
    } on FormatException {
      throw const FormatException('备份文件不是有效的 UTF-8 JSON。');
    }
    throw const FormatException('备份文件必须是 JSON 对象。');
  }
}
