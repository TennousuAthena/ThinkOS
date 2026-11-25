import 'dart:async';
import 'dart:convert';
import 'dart:typed_data';
import 'endpoint.dart';
import 'link_models.dart';
import 'sas.dart';
import 'transport_stub.dart' if (dart.library.io) 'transport_io.dart';

part 'files.dart';
part 'settings.dart';
part 'deck.dart';
part 'management.dart';

final class ThinkosLink {
  ThinkosLink(this.address, {String? expectedFingerprint, this.token})
    : transport = nativeTransport(address, expectedFingerprint);
  final LinkAddress address;
  final LinkTransport transport;
  String? token;
  String? get fingerprint => transport.fingerprint;
  bool _closed = false;
  String? _peerId;
  final _mediaChanges = StreamController<Map<String, Object?>>.broadcast();
  Stream<Map<String, Object?>> get mediaChanges => _mediaChanges.stream;
  final _settingsChanges = StreamController<LinkSettingsEvent>.broadcast();
  Stream<LinkSettingsEvent> get settingsChanges => _settingsChanges.stream;

  final _deckChanges = StreamController<LinkDeckEvent>.broadcast();
  Stream<LinkDeckEvent> get deckChanges => _deckChanges.stream;

  final _management = StreamController<Map<String, Object?>>.broadcast();
  Stream<Map<String, Object?>> get managementChanges => _management.stream;

  static Future<({ThinkosLink client, LinkDevice device})> reconnect({
    required String deviceId,
    required String fingerprint,
    required String token,
    required LinkAddress lastAddress,
    required Iterable<LinkAddress> discovered,
  }) async {
    Object? trustError, lastError;
    final candidates = <String, LinkAddress>{};
    for (final address in discovered.take(64)) {
      candidates[address.toString()] = address;
      if (candidates.length == 3) break;
    }
    candidates[lastAddress.toString()] = lastAddress;
    for (final address in candidates.values) {
      final client = ThinkosLink(
        address,
        expectedFingerprint: fingerprint,
        token: token,
      );
      try {
        await client.hello(expectedId: deviceId);
        final info = await client.device();
        if (info.deviceId != deviceId)
          throw const LinkProblem('identity_changed');
        return (client: client, device: info);
      } catch (error) {
        client.close();
        lastError = error;
        if (error is LinkProblem &&
            (error.status == 401 ||
                error.code == 'certificate_changed' ||
                error.code == 'identity_changed'))
          trustError = error;
      }
    }
    throw trustError ?? lastError ?? const LinkProblem('unavailable');
  }

  Future<Map<String, Object?>> _json(
    String method,
    String route, {
    Map<String, Object?>? body,
    bool authenticated = true,
    Duration? timeout,
    String? language,
    String? revision,
    int? maximum,
    Map<String, String>? query,
  }) async {
    if (authenticated && token == null)
      throw const LinkProblem('unauthorized', status: 401);
    final result = await transport.request(
      method,
      route,
      body: body,
      token: authenticated ? token : null,
      timeout: timeout,
      ifMatch: revision,
      language: language,
      maximum: maximum,
      query: query,
    );
    if (result.status == 204) return {};
    final value = jsonDecode(utf8.decode(result.bytes));
    if (value is! Map<String, Object?>) throw const LinkProblem('bad_response');
    if (result.status < 200 || result.status >= 300) {
      final error = LinkFailure.fromJson(value).error;
      throw LinkProblem(
        error.code,
        status: result.status,
        retryAfterMs: error.retryAfterMs,
        rev: error.rev,
        fields: error.fields ?? const [],
        problems: [
          for (final item in error.problems ?? const <LinkFailureProblem>[])
            LinkDeckProblem(key: item.key, reason: item.reason),
        ],
        offer: error.offer,
        reason: error.reason,
      );
    }
    return value;
  }

  Future<LinkHello> hello({String? expectedId}) async {
    final response = LinkHello.fromJson(
      await _json('GET', 'hello', authenticated: false),
    );
    if (response.protoMin > 1 || response.proto < 1)
      throw const LinkProblem('proto_unsupported');
    if ((expectedId != null && response.deviceId != expectedId) ||
        (_peerId != null && response.deviceId != _peerId))
      throw const LinkProblem('identity_changed');
    _peerId = response.deviceId;
    return response;
  }

  LinkPairResult _grant(Map<String, Object?> value) {
    final grant = LinkPairResult.fromJson(value);
    if (grant.deviceId != _peerId) throw const LinkProblem('identity_changed');
    token = grant.token;
    return grant;
  }

  Future<LinkPairResult> pairQr(
    LinkQr qr,
    String clientId,
    String name,
    String platform,
  ) async {
    if (fingerprint != qr.fingerprint)
      throw const LinkProblem('certificate_changed');
    await hello(expectedId: qr.deviceId);
    return _grant(
      await _json(
        'POST',
        'pair/qr',
        authenticated: false,
        body: LinkQrRequest(
          clientId: clientId,
          name: name,
          platform: platform,
          secret: qr.secret,
        ).toJson(),
      ),
    );
  }

  Future<LinkSasSession> startSas(
    String clientId,
    String name,
    String platform,
  ) async {
    final peer = await hello();
    if (!peer.pairing.open) throw const LinkProblem('pairing_closed');
    final nonce = linkRandom(32);
    final challenge = LinkSasChallenge.fromJson(
      await _json(
        'POST',
        'pair/sas/start',
        authenticated: false,
        body: LinkSasStart(
          clientId: clientId,
          name: name,
          platform: platform,
          commit: sasCommit(nonce),
        ).toJson(),
      ),
    );
    await _json(
      'POST',
      'pair/sas/reveal',
      authenticated: false,
      body: LinkSasReveal(
        pairingId: challenge.pairingId,
        nc: linkBase64(nonce),
      ).toJson(),
    );
    final code = sasCode(
      fingerprintBytes(fingerprint!),
      clientId,
      nonce,
      linkDecode(challenge.nd, 32),
    );
    return LinkSasSession._(this, challenge.pairingId, code);
  }

  Future<LinkDevice> device() async =>
      LinkDevice.fromJson(await _json('GET', 'device'));
  Future<LinkState> state() async =>
      LinkState.fromJson(await _json('GET', 'state'));
  Future<List<LinkClient>> clients() async =>
      LinkClients.fromJson(await _json('GET', 'clients')).clients;
  Future<void> remove(String id) async {
    if (id != 'self' && !RegExp(r'^[a-f0-9-]{36}$').hasMatch(id))
      throw const FormatException('无效的伙伴标识');
    await _json('DELETE', 'clients/$id');
    if (id == 'self') token = null;
  }

  Future<void> command(
    String target, [
    Map<String, Object?> args = const {},
  ]) async {
    final reply = LinkCommandResult.fromJson(
      await _json(
        'POST',
        'commands',
        body: LinkCommand(target: target, args: args).toJson(),
      ),
    );
    if (!reply.ok) throw const LinkProblem('command_failed');
  }

  Future<Uint8List?> art() async {
    if (token == null) throw const LinkProblem('unauthorized');
    final reply = await transport.request(
      'GET',
      'media/art',
      token: token,
      maximum: LinkLimits.artBytes,
    );
    if (reply.status == 404) return null;
    if (reply.status != 200)
      throw LinkProblem('art_unavailable', status: reply.status);
    return reply.bytes;
  }

  Stream<LinkState> watch({
    bool reconnect = true,
    void Function(bool)? online,
  }) async* {
    var delay = 250;
    while (!_closed) {
      Map<String, Object?>? current;
      try {
        final ticket = LinkTicket.fromJson(
          await _json('POST', 'events/ticket'),
        );
        await for (final event in transport.events(ticket.ticket)) {
          if (const {'library', 'album', 'transfer'}.contains(event['type'])) {
            if (!_mediaChanges.isClosed) _mediaChanges.add(event);
          } else if (const {
            'plugin',
            'plugins',
            'update',
          }.contains(event['type'])) {
            if (!_management.isClosed) _management.add(event);
          } else if (event['type'] == 'deck') {
            if (!_deckChanges.isClosed)
              _deckChanges.add(LinkDeckEvent.fromJson(event));
          } else if (event['type'] == 'settings') {
            if (!_settingsChanges.isClosed)
              _settingsChanges.add(LinkSettingsEvent.fromJson(event));
          } else if (event['type'] == 'state') {
            final full = LinkStateEvent.fromJson(event);
            if (full.state.rev != full.rev)
              throw const LinkProblem('bad_event');
            current = full.state.toJson();
            online?.call(true);
            delay = 250;
            yield full.state;
          } else if (event['type'] == 'patch') {
            if (current == null) throw const LinkProblem('bad_event');
            final patch = LinkPatchEvent.fromJson(event);
            if (patch.rev <= (current['rev'] as int)) continue;
            final state = LinkState.fromJson({
              ...current,
              ...patch.changed,
              'rev': patch.rev,
            });
            current = state.toJson();
            yield state;
          }
        }
      } catch (error) {
        if (!_closed &&
            (!reconnect ||
                (error is LinkProblem &&
                    (error.status == 401 ||
                        error.code == 'certificate_changed'))))
          rethrow;
      } finally {
        online?.call(false);
      }
      if (!reconnect || _closed) break;
      await Future<void>.delayed(Duration(milliseconds: delay));
      delay = (delay * 2).clamp(250, 10000);
    }
  }

  void close() {
    _closed = true;
    transport.close();
    _mediaChanges.close();
    _settingsChanges.close();
    _deckChanges.close();
    _management.close();
  }
}

final class LinkSasSession {
  LinkSasSession._(this._client, this.id, this.code);
  final ThinkosLink _client;
  final String id;
  final String code;

  Future<Map<String, Object?>> _decision(String choice) async {
    final body = LinkPairingRef(pairingId: id).toJson();
    try {
      return await _client._json(
        'POST',
        'pair/sas/$choice',
        body: body,
        authenticated: false,
        timeout: const Duration(seconds: 65),
      );
    } on LinkProblem catch (error) {
      if (error.code != 'rate_limited') rethrow;
      await Future<void>.delayed(
        Duration(milliseconds: (error.retryAfterMs ?? 500).clamp(1, 1000)),
      );
      return _client._json(
        'POST',
        'pair/sas/$choice',
        body: body,
        authenticated: false,
        timeout: const Duration(seconds: 65),
      );
    }
  }

  Future<LinkPairResult> confirm() async =>
      _client._grant(await _decision('confirm'));
  Future<void> cancel() async {
    await _decision('cancel');
  }
}
