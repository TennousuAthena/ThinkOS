import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart' show PlatformException;
import 'package:flutter_test/flutter_test.dart';
import 'package:thinkos_companion/devices.dart';
import 'package:thinkos_link/thinkos_link.dart';

void main() {
  test('every protocol error has specific companion text', () {
    final schema = jsonDecode(
      File('../../shared/protocol/schema/link/v1.json').readAsStringSync(),
    );
    final codes = schema['x-errors'] as Map<String, dynamic>;
    final documented = File('../../docs/50-link-protocol.md').readAsLinesSync();
    for (final line in documented) {
      final row = RegExp(r'^\| (\d{3}) \| (.+) \|$').firstMatch(line);
      if (row == null) continue;
      final entries = row[2]!.replaceAll(RegExp('（[^）]*）'), '');
      for (final entry in RegExp(r'\x60(\w+)\x60').allMatches(entries)) {
        expect(codes[row[1]], contains(entry[1]), reason: line);
      }
    }
    for (final group in codes.entries) {
      final status = int.parse(group.key);
      for (final code in group.value as List) {
        final error = LinkProblem(code as String, status: status);
        for (final label in [problem(error), managementProblem(error)]) {
          expect(label, matches(RegExp('[\u4e00-\u9fff]')), reason: code);
          expect(
            label,
            isNot(problem(LinkProblem('future_code', status: status))),
            reason: code,
          );
          expect(label, isNot(contains('连接失败')), reason: code);
          expect(label, isNot(contains(code)), reason: code);
        }
      }
    }
  });

  test('deletion, permission, HTTP and transport failures remain distinct', () {
    expect(
      problem(const LinkProblem('not_found', status: 404), deletingFile: true),
      '文件已不存在。',
    );
    expect(
      problem(const LinkProblem('forbidden', status: 403), deletingFile: true),
      contains('不允许删除'),
    );
    expect(
      problem(const LinkProblem('future', status: 418)),
      contains('HTTP 418'),
    );
    expect(
      problem(const LinkProblem('future', status: 502)),
      contains('设备内部错误'),
    );
    expect(problem(const HttpException('partial header')), contains('完整响应'));
  });

  for (final failure in [
    const SocketException('offline'),
    const HandshakeException(),
    const TlsException(),
    TimeoutException('time'),
  ]) {
    test('${failure.runtimeType} identifies a connection failure', () {
      expect(problem(failure), '无法连接设备，请检查设备与局域网。');
    });
  }
  test('native source access and local file reads have distinct messages', () {
    expect(
      problem(PlatformException(code: 'source_unavailable')),
      '来源文件已移动或发生变化，请重新选择。',
    );
    for (final code in [2, 13]) {
      expect(
        problem(
          FileSystemException('read', '/private/source', OSError('test', code)),
        ),
        '无法读取所选文件，请确认它还在原位后重新选择。',
      );
    }
  });
  test('only an upload identifies an oversized file', () {
    const failure = LinkProblem('too_large', status: 413);
    expect(uploadProblem(failure), '文件太大，超过了设备允许的大小。');
    expect(problem(failure), '数据超过了设备允许的大小。');
  });
  test('unknown errors log only their type and a safe platform code', () {
    final log = <String?>[];
    final previous = debugPrint;
    debugPrint = (message, {wrapWidth}) => log.add(message);
    addTearDown(() => debugPrint = previous);
    for (final error in [
      StateError('/private/source'),
      PlatformException(
        code: 'future_error',
        message: '192.0.2.1',
        details: '/private/song.flac',
      ),
      PlatformException(code: '/private/song.flac'),
    ]) {
      expect(problem(error), '操作未完成，请重试。');
    }
    expect(log, [
      'ThinkOS 伙伴 StateError',
      'ThinkOS 伙伴 PlatformException future_error',
      'ThinkOS 伙伴 PlatformException',
    ]);
  });
}
