import 'package:multicast_dns/multicast_dns.dart';
import 'endpoint.dart';

Stream<LinkAddress> discoverLink({
  Duration timeout = const Duration(seconds: 3),
}) async* {
  final client = MDnsClient();
  final seen = <String>{};
  await client.start();
  try {
    await for (final instance in client.lookup<PtrResourceRecord>(
      ResourceRecordQuery.serverPointer('_thinkos-link._tcp.local'),
      timeout: timeout,
    )) {
      if (seen.length >= 64 || !seen.add(instance.domainName)) continue;
      final records = client.lookup<SrvResourceRecord>(
        ResourceRecordQuery.service(instance.domainName),
        timeout: timeout,
      );
      await for (final record in records) {
        if (record.port > 0 && record.port <= 65535)
          yield LinkAddress(record.target, record.port);
        break;
      }
    }
  } finally {
    client.stop();
  }
}
