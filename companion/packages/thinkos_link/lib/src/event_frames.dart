import 'dart:async';
import 'dart:convert';
import 'dart:typed_data';

import 'endpoint.dart';
import 'link_models.dart';
import 'sas.dart';

final class _SocketBytes {
  _SocketBytes(Stream<Uint8List> source) : source = StreamIterator(source);
  final StreamIterator<Uint8List> source;
  Uint8List chunk = Uint8List(0);
  int offset = 0;
  final clock = Stopwatch()..start();

  Future<Uint8List?> read(int size, {bool eofAllowed = false}) async {
    final bytes = Uint8List(size);
    var copied = 0;
    while (copied < size) {
      if (offset == chunk.length) {
        final remaining = const Duration(seconds: 45) - clock.elapsed;
        if (remaining <= Duration.zero)
          throw const LinkProblem('events_timeout');
        if (!await source.moveNext().timeout(remaining)) {
          if (eofAllowed && copied == 0) return null;
          throw const LinkProblem('bad_event');
        }
        chunk = source.current;
        offset = 0;
        continue;
      }
      final take = (size - copied).clamp(0, chunk.length - offset);
      bytes.setRange(copied, copied + take, chunk, offset);
      copied += take;
      offset += take;
    }
    return bytes;
  }
}

Uint8List _reply(int opcode, List<int> bytes) {
  final mask = linkRandom(4);
  return Uint8List.fromList([
    0x80 | opcode,
    0x80 | bytes.length,
    ...mask,
    for (var index = 0; index < bytes.length; index++)
      bytes[index] ^ mask[index % 4],
  ]);
}

Uint8List linkGoingAway() => _reply(8, [3, 233]);

Stream<Map<String, Object?>> decodeLinkEvents(
  Stream<Uint8List> source,
  void Function(Uint8List) send,
) async* {
  final input = _SocketBytes(source);
  BytesBuilder? partial;
  final interval = Stopwatch()..start();
  var received = 0;
  try {
    while (true) {
      final head = await input.read(2, eofAllowed: partial == null);
      if (head == null) return;
      final opcode = head[0] & 15,
          finalFrame = head[0] & 128 != 0,
          length = head[1] & 127;
      if (head[0] & 112 != 0 ||
          head[1] & 128 != 0 ||
          !const {0, 1, 8, 9, 10}.contains(opcode))
        throw const LinkProblem('bad_event');
      if (opcode >= 8 && (!finalFrame || length > 125))
        throw const LinkProblem('bad_event');
      if (opcode != 0) {
        if (interval.elapsedMilliseconds >= 1000) {
          interval.reset();
          received = 0;
        }
        if (++received > LinkLimits.eventsPerSecond)
          throw const LinkProblem('rate_limited');
      }
      var size = length;
      if (length >= 126) {
        final count = length == 126 ? 2 : 8;
        final extended = (await input.read(count))!;
        size = 0;
        for (final byte in extended) {
          size = size * 256 + byte;
          if (size > LinkLimits.frameBytes)
            throw const LinkProblem('too_large');
        }
        if (size < (length == 126 ? 126 : 65536))
          throw const LinkProblem('bad_event');
      }
      if (opcode < 8) {
        if ((opcode == 0) != (partial != null))
          throw const LinkProblem('bad_event');
        if ((partial?.length ?? 0) + size > LinkLimits.frameBytes)
          throw const LinkProblem('too_large');
      }
      final bytes = (await input.read(size))!;
      if (opcode == 8) {
        if (size == 1) throw const LinkProblem('bad_event');
        if (size >= 2) {
          final code = (bytes[0] << 8) | bytes[1];
          if (code < 1000 ||
              code >= 5000 ||
              const {1004, 1005, 1006, 1015}.contains(code))
            throw const LinkProblem('bad_event');
          utf8.decode(bytes.sublist(2));
          send(_reply(8, bytes));
          if (code == 4001)
            throw const LinkProblem('unauthorized', status: 401);
        } else {
          send(_reply(8, bytes));
        }
        return;
      }
      if (opcode >= 9) {
        if (opcode == 9) send(_reply(10, bytes));
        continue;
      }
      final message = partial ?? BytesBuilder(copy: false);
      message.add(bytes);
      if (!finalFrame) {
        partial = message;
        continue;
      }
      partial = null;
      final event = jsonDecode(utf8.decode(message.takeBytes()));
      if (event is! Map<String, Object?>) throw const LinkProblem('bad_event');
      input.clock.reset();
      if (event['type'] == 'ping') {
        send(_reply(1, utf8.encode('{"type":"pong"}')));
      } else {
        yield event;
        input.clock.reset();
      }
    }
  } finally {
    await input.source.cancel();
  }
}
