import 'dart:async';
import 'dart:convert';
import 'dart:io';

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
    expect(problem(StateError('local')), isNot(contains('连接失败')));
    expect(problem(const HttpException('partial header')), contains('完整响应'));
    for (final failure in [
      const SocketException('offline'),
      TimeoutException('time'),
    ]) {
      expect(problem(failure), contains('连接失败'));
    }
  });
}
