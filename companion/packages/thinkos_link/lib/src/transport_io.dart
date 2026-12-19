import 'dart:async';
import 'dart:convert';
import 'dart:io';
import 'dart:typed_data';
import 'package:crypto/crypto.dart';
import 'endpoint.dart';
import 'event_frames.dart';
import 'link_models.dart';
import 'sas.dart';

bool privateAddress(InternetAddress address) {
  final bytes = address.rawAddress;
  if (bytes.length == 4)
    return bytes[0] == 127 ||
        bytes[0] == 10 ||
        (bytes[0] == 172 && bytes[1] >= 16 && bytes[1] <= 31) ||
        (bytes[0] == 192 && bytes[1] == 168) ||
        (bytes[0] == 169 && bytes[1] == 254);
  return address.isLoopback || address.isLinkLocal || bytes[0] & 0xfe == 0xfc;
}

LinkTransport nativeTransport(LinkAddress address, String? fingerprint) =>
    _NativeTransport(address, fingerprint);

final class _NativeTransport implements LinkTransport {
  _NativeTransport(this.address, this.fingerprint) {
    client.findProxy = (_) => 'DIRECT';
    client.autoUncompress = false;
    client.idleTimeout = const Duration(seconds: 15);
    client.maxConnectionsPerHost = 3;
    client.connectionFactory = _connection;
  }
  final LinkAddress address;
  @override
  String? fingerprint;
  final client = HttpClient();
  final sockets = <Socket>{};
  bool closed = false;
  static const connectTimeout = Duration(seconds: 5);

  Future<ConnectionTask<Socket>> _connection(
    Uri uri,
    String? proxyHost,
    int? proxyPort,
  ) async {
    if (closed ||
        uri.host != address.host ||
        uri.port != address.port ||
        proxyHost != null)
      throw const LinkProblem('invalid_address');
    final addresses = await InternetAddress.lookup(
      address.host,
    ).timeout(connectTimeout);
    final allowed = addresses.where(privateAddress).toList();
    if (allowed.isEmpty || allowed.length != addresses.length)
      throw const LinkProblem('invalid_address');
    Socket? raw;
    var cancelled = false;
    Future<Socket> connect() async {
      for (final peer in allowed) {
        try {
          raw = await Socket.connect(
            peer,
            address.port,
            timeout: connectTimeout,
          );
          break;
        } on SocketException {
          if (peer == allowed.last) rethrow;
        }
      }
      if (cancelled || closed) {
        raw?.destroy();
        throw const LinkProblem('closed');
      }
      var changed = false;
      try {
        final context = SecurityContext(withTrustedRoots: false)
          ..minimumTlsProtocolVersion = TlsProtocolVersion.tls1_2;
        final secure = await SecureSocket.secure(
          raw!,
          host: address.host,
          context: context,
          onBadCertificate: (cert) {
            changed =
                fingerprint != null &&
                sha256.convert(cert.der).toString() != fingerprint;
            return !changed;
          },
        ).timeout(connectTimeout);
        raw = secure;
        final leaf = secure.peerCertificate;
        if (leaf == null) throw const LinkProblem('certificate_changed');
        final seen = sha256.convert(leaf.der).toString();
        if (fingerprint != null && fingerprint != seen)
          throw const LinkProblem('certificate_changed');
        if (cancelled || closed) throw const LinkProblem('closed');
        fingerprint ??= seen;
        return secure;
      } on HandshakeException {
        raw?.destroy();
        throw LinkProblem(changed ? 'certificate_changed' : 'tls_failed');
      } catch (_) {
        raw?.destroy();
        rethrow;
      }
    }

    return ConnectionTask.fromSocket(connect(), () {
      cancelled = true;
      raw?.destroy();
    });
  }

  Uri uri(String route, [Map<String, String>? query]) => Uri(
    scheme: 'http',
    host: address.host,
    port: address.port,
    path: '/link/v1/$route',
    query: query == null || query.isEmpty
        ? null
        : query.entries
              .map(
                (entry) =>
                    '${linkComponent(entry.key)}=${linkComponent(entry.value)}',
              )
              .join('&'),
  );

  @override
  Future<({int status, Uint8List bytes, String? language})> request(
    String method,
    String route, {
    String? token,
    Map<String, Object?>? body,
    Duration? timeout,
    int? maximum,
    Map<String, String>? query,
    Uint8List? binary,
    String? contentRange,
    String? range,
    String? ifMatch,
    String? language,
    void Function(List<int>)? receive,
  }) async {
    if (fingerprint == null && (route != 'hello' || token != null))
      throw const LinkProblem('unverified_peer');
    final budget = timeout ?? const Duration(seconds: 8);
    final req = await client.openUrl(method, uri(route, query)).timeout(budget);
    req.followRedirects = false;
    if (route != 'hello') req.headers.set('X-Link-Proto', '1');
    if (token != null)
      req.headers.set(HttpHeaders.authorizationHeader, 'Bearer $token');
    if (contentRange != null) req.headers.set('Content-Range', contentRange);
    if (range != null) req.headers.set('Range', range);
    if (ifMatch != null) req.headers.set('If-Match', '"' + ifMatch + '"');
    if (language != null) req.headers.set('Accept-Language', language);
    if (binary != null) {
      if (body != null || binary.length > LinkLimits.chunkBytes) {
        req.abort();
        throw const LinkProblem('too_large');
      }
      req.headers.contentType = ContentType.binary;
      req.contentLength = binary.length;
      req.add(binary);
    }
    if (body != null) {
      final data = utf8.encode(jsonEncode(body));
      final limit =
          method == 'POST' &&
              const {'restore', 'restore/preview'}.contains(route)
          ? LinkLimits.backupBytes
          : LinkLimits.jsonBytes;
      if (data.length > limit) {
        req.abort();
        throw const LinkProblem('too_large');
      }
      req.headers.contentType = ContentType.json;
      req.contentLength = data.length;
      req.add(data);
    }
    final limit = maximum ?? LinkLimits.jsonBytes;
    int? responseStatus;
    Future<({int status, Uint8List bytes, String? language})> response() async {
      final result = await req.close();
      responseStatus = result.statusCode;
      final success = result.statusCode >= 200 && result.statusCode < 300;
      final cap = success ? limit : LinkLimits.jsonBytes;
      LinkProblem oversized() => LinkProblem(
        success ? 'too_large' : 'http_error',
        status: result.statusCode,
      );
      if (result.contentLength > cap) throw oversized();
      final bytes = BytesBuilder(copy: false);
      var count = 0;
      await for (final part in result) {
        count += part.length;
        if (count > cap) throw oversized();
        if (receive != null && success) {
          receive(part);
        } else {
          bytes.add(part);
        }
      }
      return (
        status: result.statusCode,
        bytes: bytes.takeBytes(),
        language: result.headers.value('content-language'),
      );
    }

    try {
      return await response().timeout(budget);
    } catch (error) {
      req.abort();
      if (responseStatus != null &&
          (error is IOException || error is TimeoutException)) {
        throw LinkProblem(
          responseStatus! >= 400 ? 'http_error' : 'incomplete_response',
          status: responseStatus,
        );
      }
      rethrow;
    }
  }

  @override
  Stream<Map<String, Object?>> events(String ticket) async* {
    if (fingerprint == null) throw const LinkProblem('unverified_peer');
    final request = await client
        .getUrl(uri('events', {'ticket': ticket}))
        .timeout(connectTimeout);
    final key = base64.encode(linkRandom(16));
    request.followRedirects = false;
    request.headers.set('Connection', 'Upgrade');
    request.headers.set('Upgrade', 'websocket');
    request.headers.set('Sec-WebSocket-Version', '13');
    request.headers.set('Sec-WebSocket-Key', key);
    final response = await request.close().timeout(connectTimeout);
    final accept = base64.encode(
      sha1
          .convert(ascii.encode(key + '258EAFA5-E914-47DA-95CA-C5AB0DC85B11'))
          .bytes,
    );
    if (response.statusCode != 101) {
      final body = BytesBuilder();
      try {
        await response
            .forEach((part) {
              if (part.length + body.length > LinkLimits.jsonBytes)
                throw const FormatException();
              body.add(part);
            })
            .timeout(connectTimeout);
      } on Exception {
        request.abort();
        throw LinkProblem(
          response.statusCode >= 400 ? 'http_error' : 'events_rejected',
          status: response.statusCode,
        );
      }
      if (response.statusCode >= 400)
        throw LinkProblem.fromResponse(response.statusCode, body.takeBytes());
      throw LinkProblem('events_rejected', status: response.statusCode);
    }
    if (response.headers.value('sec-websocket-accept') != accept ||
        response.headers.value('upgrade')?.toLowerCase() != 'websocket' ||
        !(response.headers['connection'] ?? [])
            .expand((value) => value.toLowerCase().split(','))
            .any((value) => value.trim() == 'upgrade') ||
        response.headers['sec-websocket-extensions'] != null) {
      request.abort();
      throw LinkProblem('events_rejected', status: response.statusCode);
    }
    final socket = await response.detachSocket();
    if (closed) {
      socket.destroy();
      throw const LinkProblem('closed');
    }
    sockets.add(socket);
    try {
      yield* decodeLinkEvents(socket, socket.add);
    } finally {
      if (sockets.remove(socket)) await _finish(socket);
    }
  }

  Future<void> _finish(Socket socket, {bool goingAway = false}) async {
    try {
      if (goingAway) socket.add(linkGoingAway());
      await socket.flush().timeout(const Duration(milliseconds: 300));
    } catch (_) {
    } finally {
      socket.destroy();
    }
  }

  @override
  void close() {
    closed = true;
    for (final socket in sockets.toList()) {
      sockets.remove(socket);
      unawaited(_finish(socket, goingAway: true));
    }
    client.close(force: true);
  }
}
