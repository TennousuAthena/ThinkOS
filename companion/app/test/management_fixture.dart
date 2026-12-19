import 'dart:async';
import 'dart:convert';
import 'dart:io';
import 'dart:typed_data';

import 'package:crypto/crypto.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:thinkos_companion/devices.dart';
import 'package:thinkos_companion/management_files.dart';
import 'package:thinkos_link/thinkos_link.dart';

typedef Document = Map<String, Object?>;
typedef Reply = (int, Document);

class MemoryFiles extends ManagementFiles {
  Document? selected;
  final exports = <String, Document>{};

  @override
  Future<Document?> openBackup() async => selected;

  @override
  Future<bool> save(String name, Document document) async {
    exports[name] = document;
    return true;
  }
}

class MemoryDevices extends Devices {
  MemoryDevices(this.respond, {required MemoryFiles files})
    : super(managementFiles: files);
  final FutureOr<Reply> Function(MemoryRequest) respond;
  final requests = <MemoryRequest>[];
  Future<Uint8List?> Function()? readArt;
  final _sockets = <_EventSocket>[];
  final state = const LinkState(
    rev: 1,
    attention: 'AWAKE',
    mode: 'day',
    theme: 'LIGHT',
    page: 'clock.face',
    volume: LinkVolume(level: 0, muted: true),
    brightness: LinkBrightness(level: 40),
    media: null,
    clients: LinkConnectionCount(connected: 1),
  );

  SavedDevice device(
    String digit,
    String name, {
    List<String> features = const [
      'plugins',
      'update',
      'diagnostics',
      'backup',
    ],
    String role = 'owner',
  }) {
    final id = digit * 32;
    final item = SavedDevice(
      id,
      name,
      digit * 64,
      'memory-$digit',
      const LinkAddress('127.0.0.1', 8766),
      role,
    );
    saved[id] = item;
    descriptions[id] = LinkDevice(
      deviceId: id,
      name: name,
      model: 'fixture',
      apk: LinkApk(version: '1.0.$digit', code: 1),
      api: 15,
      screen: const LinkScreen(w: 100, h: 100, dpi: 160),
      modules: [],
      features: features,
      commands: [],
    );
    return item;
  }

  @override
  Future<void> start() async {
    ready = true;
  }

  @override
  Future<ThinkosLink> connect(SavedDevice item) async => HttpOverrides.runZoned(
    () => ThinkosLink(
      item.address,
      expectedFingerprint: item.fp,
      token: item.token,
    ),
    createHttpClient: (_) => _Client(this, item),
  );

  void event(Document data) {
    for (final socket in _sockets) {
      socket.emit(data);
    }
  }

  void disconnectEvents() {
    for (final socket in _sockets) {
      socket.destroy();
    }
  }
}

class _Headers extends Fake implements HttpHeaders {
  final values = <String, String>{};
  @override
  ContentType? contentType;
  @override
  void set(String name, Object value, {bool preserveHeaderCase = false}) {
    values[name.toLowerCase()] = value.toString();
  }

  @override
  String? value(String name) => values[name.toLowerCase()];
  @override
  List<String>? operator [](String name) =>
      value(name) == null ? null : [value(name)!];
}

class _Client extends Fake implements HttpClient {
  _Client(this.devices, this.item);
  final MemoryDevices devices;
  final SavedDevice item;
  @override
  dynamic noSuchMethod(Invocation invocation) =>
      invocation.isSetter ? null : super.noSuchMethod(invocation);
  @override
  Future<HttpClientRequest> openUrl(String method, Uri url) async =>
      MemoryRequest(devices, item, method, url);
  @override
  Future<HttpClientRequest> getUrl(Uri url) => openUrl('GET', url);
  @override
  void close({bool force = false}) {}
}

class MemoryRequest extends Fake implements HttpClientRequest {
  MemoryRequest(this.devices, this.device, this.method, this.uri);
  final MemoryDevices devices;
  final SavedDevice device;
  @override
  final String method;
  @override
  final Uri uri;
  String get route => uri.path.substring('/link/v1/'.length);
  final bytes = <int>[];
  Document get body => jsonDecode(utf8.decode(bytes)) as Document;
  @override
  final HttpHeaders headers = _Headers();
  @override
  bool followRedirects = false;
  @override
  int contentLength = 0;
  @override
  void add(List<int> data) => bytes.addAll(data);
  @override
  void abort([Object? exception, StackTrace? stackTrace]) {}

  @override
  Future<HttpClientResponse> close() async {
    devices.requests.add(this);
    if (route == 'events') {
      expect(uri.queryParameters['ticket'], 'local-ticket');
      final socket = _EventSocket();
      devices._sockets.add(socket);
      socket.emit({
        'type': 'state',
        'rev': devices.state.rev,
        'state': devices.state.toJson(),
      });
      final key = headers.value('sec-websocket-key')!;
      return _Response((101, {}), socket: socket)
        ..headers.set('upgrade', 'websocket')
        ..headers.set('connection', 'upgrade')
        ..headers.set(
          'sec-websocket-accept',
          base64.encode(
            sha1
                .convert(
                  ascii.encode('${key}258EAFA5-E914-47DA-95CA-C5AB0DC85B11'),
                )
                .bytes,
          ),
        );
    }
    expect(headers.value('authorization'), 'Bearer ${device.token}');
    if (route == 'media/art' && devices.readArt != null) {
      final bytes = await devices.readArt!();
      return _Response.bytes(bytes == null ? 404 : 200, bytes ?? Uint8List(0));
    }
    final Reply reply = switch (route) {
      'events/ticket' => (200, {'ticket': 'local-ticket', 'expiresInMs': 3000}),
      'state' => (200, devices.state.toJson()),
      'device' => (200, devices.descriptions[device.id]!.toJson()),
      _ => await devices.respond(this),
    };
    return _Response(reply);
  }
}

class _Response extends Fake implements HttpClientResponse {
  _Response.bytes(this.statusCode, this.bytes) : socket = null;
  _Response(Reply reply, {this.socket})
    : statusCode = reply.$1,
      bytes = utf8.encode(jsonEncode(reply.$2));
  @override
  final int statusCode;
  final Uint8List bytes;
  final _EventSocket? socket;
  @override
  int get contentLength => bytes.length;
  @override
  final HttpHeaders headers = _Headers();
  @override
  Future<Socket> detachSocket() async => socket!;
  @override
  StreamSubscription<List<int>> listen(
    void Function(List<int>)? onData, {
    Function? onError,
    void Function()? onDone,
    bool? cancelOnError,
  }) => Stream<List<int>>.value(bytes).listen(
    onData,
    onDone: onDone,
    onError: onError,
    cancelOnError: cancelOnError,
  );
}

class _EventSocket extends Fake implements Socket {
  final frames = StreamController<Uint8List>();
  void emit(Document data) {
    if (frames.isClosed) return;
    final bytes = utf8.encode(jsonEncode(data));
    frames.add(
      Uint8List.fromList([
        0x81,
        if (bytes.length < 126)
          bytes.length
        else ...[
          126,
          bytes.length >> 8,
          bytes.length & 255,
        ],
        ...bytes,
      ]),
    );
  }

  @override
  void add(List<int> data) {}
  @override
  Future<void> flush() async {}
  @override
  void destroy() {
    if (!frames.isClosed) frames.close();
  }

  @override
  StreamSubscription<Uint8List> listen(
    void Function(Uint8List)? onData, {
    Function? onError,
    void Function()? onDone,
    bool? cancelOnError,
  }) => frames.stream.listen(
    onData,
    onDone: onDone,
    onError: onError,
    cancelOnError: cancelOnError,
  );
}
