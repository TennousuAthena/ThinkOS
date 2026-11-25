import 'dart:convert';
import 'dart:typed_data';
import 'package:test/test.dart';
import 'package:thinkos_link/thinkos_link.dart';
import 'package:thinkos_link/src/event_frames.dart';

Stream<Uint8List> chunks(List<List<int>> values) =>
    Stream.fromIterable(values.map(Uint8List.fromList));

void main() {
  test(
    'fragmented text, interleaved control frames and masked heartbeats',
    () async {
      final replies = <Uint8List>[];
      final first = utf8.encode('{"type":'),
          last = utf8.encode('"state"}'),
          ping = utf8.encode('{"type":"ping"}');
      final events = await decodeLinkEvents(
        chunks([
          [1, first.length, ...first],
          [0x89, 1, 7],
          [0x80, last.length, ...last],
          [0x81, ping.length, ...ping],
          [0x88, 2, 3, 233],
        ]),
        replies.add,
      ).toList();
      expect(events, [
        {'type': 'state'},
      ]);
      expect(replies.map((value) => value[0]), [0x8a, 0x81, 0x88]);
      List<int> payload(Uint8List frame) {
        expect(frame[1] & 128, 128);
        return [
          for (var i = 6; i < frame.length; i++)
            frame[i] ^ frame[2 + (i - 6) % 4],
        ];
      }

      expect(payload(replies[0]), [7]);
      expect(jsonDecode(utf8.decode(payload(replies[1]))), {'type': 'pong'});
      expect(payload(replies[2]), [3, 233]);
    },
  );

  test(
    'declared oversized input is rejected before a payload arrives',
    () async {
      await expectLater(
        decodeLinkEvents(
          chunks([
            [0x81, 127, 0, 0, 0, 0, 0, 1, 0, 1],
          ]),
          (_) {},
        ).drain<void>(),
        throwsA(
          isA<LinkProblem>().having((error) => error.code, 'code', 'too_large'),
        ),
      );
    },
  );

  test('unexpected continuation and invalid UTF-8 are refused', () async {
    await expectLater(
      decodeLinkEvents(
        chunks([
          [0x80, 0],
        ]),
        (_) {},
      ).drain<void>(),
      throwsA(isA<LinkProblem>()),
    );
    await expectLater(
      decodeLinkEvents(
        chunks([
          [0x81, 1, 255],
        ]),
        (_) {},
      ).drain<void>(),
      throwsFormatException,
    );
  });
}
