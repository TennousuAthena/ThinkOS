import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'package:test/test.dart';
import 'package:thinkos_link/thinkos_link.dart';

void main() {
  test(
    'catalog consent round trips and only restore accepts larger JSON',
    () async {
      final simulator = await Process.start('python3', [
        '-m',
        'simulator',
        'link',
      ], workingDirectory: '../../..');
      final output = StreamIterator(
        simulator.stdout
            .transform(utf8.decoder)
            .transform(const LineSplitter()),
      );
      final errors = simulator.stderr.transform(utf8.decoder).join();
      ThinkosLink? connection;
      try {
        Future<Map<String, dynamic>> read() async {
          if (!await output.moveNext().timeout(const Duration(seconds: 10)))
            throw StateError('Simulator exited');
          return jsonDecode(output.current) as Map<String, dynamic>;
        }

        await read();
        simulator.stdin.writeln('0 open');
        final qr = LinkQr.parse((await read())['qr'] as String);
        final link = ThinkosLink(
          qr.addresses.first,
          expectedFingerprint: qr.fingerprint,
        );
        connection = link;
        await link.pairQr(qr, newClientId(), 'P4 client', 'macos');
        final catalog = await link.pluginCatalog(
          query: 'sim-radio',
          limit: 1,
          language: 'zh-Hans',
        );
        final item = catalog.items.single;
        final consent = LinkPluginConsent.fromJson(item);
        Future<void> refused(
          int status,
          String code, [
          LinkPluginConsent? supplied,
        ]) async {
          try {
            await link.installPlugin(
              'sim-radio',
              update: false,
              consent: supplied,
            );
            fail('Expected an offer');
          } on LinkProblem catch (error) {
            expect((error.status, error.code), (status, code));
            expect(
              LinkPluginConsent.fromJson(error.offer!).toJson(),
              consent.toJson(),
            );
          }
        }

        await refused(428, 'consent_required');
        await refused(
          409,
          'consent_mismatch',
          LinkPluginConsent.fromJson({...item, 'repo': 'different/source'}),
        );
        final imported = {
          ...await link.backup(),
          'settings': {
            'system': <String, Object?>{},
            'plugins': {
              'uninstalled-fixture': {
                for (var index = 0; index < 700; index++)
                  'entry$index': 'x' * 100,
              },
            },
          },
        };
        expect(
          utf8.encode(jsonEncode(imported)).length,
          greaterThan(LinkLimits.jsonBytes),
        );
        final plan = await link.previewRestore(imported);
        expect(plan.settings.rejected.length, 700);
        expect(plan.settings.rejected.map((field) => field.reason).toSet(), {
          'not_installed',
        });
        await link.applyRestore(plan.planId, imported);
        await expectLater(
          link.transport.request(
            'POST',
            'update/check',
            token: link.token,
            body: imported,
          ),
          throwsA(
            isA<LinkProblem>().having(
              (error) => error.code,
              'code',
              'too_large',
            ),
          ),
        );
        final oversized = {
          ...imported,
          'padding': 'x' * LinkLimits.backupBytes,
        };
        await expectLater(
          link.previewRestore(oversized),
          throwsA(
            isA<LinkProblem>().having(
              (error) => error.code,
              'code',
              'too_large',
            ),
          ),
        );
      } finally {
        connection?.close();
        simulator.stdin.writeln('quit');
        await simulator.stdin.close();
        await output.cancel();
        expect(
          await simulator.exitCode.timeout(
            const Duration(seconds: 10),
            onTimeout: () {
              simulator.kill();
              return -1;
            },
          ),
          0,
          reason: await errors,
        );
      }
    },
    timeout: const Timeout(Duration(seconds: 45)),
  );
}
