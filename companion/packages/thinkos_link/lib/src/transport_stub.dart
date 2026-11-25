import 'endpoint.dart';

LinkTransport nativeTransport(LinkAddress address, String? fingerprint) =>
    throw const LinkProblem('native_pairing_required');
