import 'wire.dart';

abstract final class LinkLimits {
  static const int headerBytes = 16384;
  static const int jsonBytes = 65536;
  static const int connections = 8;
  static const int requestsPerSecond = 20;
  static const int requestBurst = 40;
  static const int pairRequestsPerSecond = 2;
  static const int readMs = 5000;
  static const int idleMs = 15000;
  static const int requestsPerConnection = 100;
  static const int webSocketsPerClient = 4;
  static const int frameBytes = 65536;
  static const int eventsPerSecond = 10;
  static const int queueBytes = 262144;
  static const int ticketMs = 30000;
  static const int pingMs = 20000;
  static const int pongTimeoutMs = 40000;
  static const int clients = 8;
  static const int windowMs = 120000;
  static const int confirmMs = 60000;
  static const int attempts = 5;
  static const int lockMs = 600000;
  static const int artBytes = 524288;
  static const int chunkBytes = 4194304;
  static const int activeTransfers = 2;
  static const int albumItems = 300;
  static const int libraryPage = 200;
  static const int backupBytes = 1048576;
  static const int diagnosticsBytes = 262144;
}

final class LinkDeckRoles {
  final String? home;
  final String? ambient;
  final String? sleep;
  const LinkDeckRoles({this.home, this.ambient, this.sleep});
  factory LinkDeckRoles.fromJson(Map<String, Object?> json) => LinkDeckRoles(
    home: json.containsKey("home") ? wireString(json["home"], minimum: 1, maxBytes: 255) : null,
    ambient: json.containsKey("ambient") ? wireString(json["ambient"], minimum: 1, maxBytes: 255) : null,
    sleep: json.containsKey("sleep") ? wireString(json["sleep"], minimum: 1, maxBytes: 255) : null,
  );
  Map<String, Object?> toJson() => {
    if (home != null) "home": home,
    if (ambient != null) "ambient": ambient,
    if (sleep != null) "sleep": sleep,
  };
}

final class LinkDeckConfig {
  final List<String>? order;
  final List<String>? hidden;
  final LinkDeckRoles? roles;
  const LinkDeckConfig({this.order, this.hidden, this.roles});
  factory LinkDeckConfig.fromJson(Map<String, Object?> json) => LinkDeckConfig(
    order: json.containsKey("order") ? wireList(json["order"], 64, (item) => wireString(item, minimum: 1, maxBytes: 255)) : null,
    hidden: json.containsKey("hidden") ? wireList(json["hidden"], 64, (item) => wireString(item, minimum: 1, maxBytes: 255)) : null,
    roles: json.containsKey("roles") ? LinkDeckRoles.fromJson(wireObject(json["roles"])) : null,
  );
  Map<String, Object?> toJson() => {
    if (order != null) "order": order,
    if (hidden != null) "hidden": hidden,
    if (roles != null) "roles": roles?.toJson(),
  };
}

final class LinkApk {
  final String version;
  final int code;
  const LinkApk({required this.version, required this.code});
  factory LinkApk.fromJson(Map<String, Object?> json) => LinkApk(
    version: wireString(json["version"], minimum: 1),
    code: wireInt(json["code"], 0),
  );
  Map<String, Object?> toJson() => {
    "version": version,
    "code": code,
  };
}

final class LinkPairingInfo {
  final bool open;
  final List<String> methods;
  const LinkPairingInfo({required this.open, required this.methods});
  factory LinkPairingInfo.fromJson(Map<String, Object?> json) => LinkPairingInfo(
    open: wireBool(json["open"]),
    methods: wireList(json["methods"], null, (item) => wireString(item, minimum: 1)),
  );
  Map<String, Object?> toJson() => {
    "open": open,
    "methods": methods,
  };
}

final class LinkHello {
  final int proto;
  final int protoMin;
  final String deviceId;
  final String name;
  final String model;
  final LinkApk apk;
  final int api;
  final LinkPairingInfo pairing;
  const LinkHello({required this.proto, required this.protoMin, required this.deviceId, required this.name, required this.model, required this.apk, required this.api, required this.pairing});
  factory LinkHello.fromJson(Map<String, Object?> json) => LinkHello(
    proto: wireInt(json["proto"], 1),
    protoMin: wireInt(json["protoMin"], 1),
    deviceId: wireString(json["deviceId"], pattern: r'^[a-f0-9]{32}$'),
    name: wireString(json["name"], minimum: 1, maxBytes: 63),
    model: wireString(json["model"], minimum: 1),
    apk: LinkApk.fromJson(wireObject(json["apk"])),
    api: wireInt(json["api"], 1),
    pairing: LinkPairingInfo.fromJson(wireObject(json["pairing"])),
  );
  Map<String, Object?> toJson() => {
    "proto": proto,
    "protoMin": protoMin,
    "deviceId": deviceId,
    "name": name,
    "model": model,
    "apk": apk.toJson(),
    "api": api,
    "pairing": pairing.toJson(),
  };
}

final class LinkQrRequest {
  final String clientId;
  final String name;
  final String platform;
  final String secret;
  const LinkQrRequest({required this.clientId, required this.name, required this.platform, required this.secret});
  factory LinkQrRequest.fromJson(Map<String, Object?> json) => LinkQrRequest(
    clientId: wireString(json["clientId"], pattern: r'^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'),
    name: wireString(json["name"], minimum: 1, maxBytes: 64, pattern: r'^[^\u0000-\u001f\u007f-\u009f]+$'),
    platform: wireString(json["platform"], allowed: const {"ios", "android", "macos", "windows", "linux"}),
    secret: wireString(json["secret"], pattern: r'^[A-Za-z0-9_-]{21}[AQgw]$'),
  );
  Map<String, Object?> toJson() => {
    "clientId": clientId,
    "name": name,
    "platform": platform,
    "secret": secret,
  };
}

final class LinkSasStart {
  final String clientId;
  final String name;
  final String platform;
  final String commit;
  const LinkSasStart({required this.clientId, required this.name, required this.platform, required this.commit});
  factory LinkSasStart.fromJson(Map<String, Object?> json) => LinkSasStart(
    clientId: wireString(json["clientId"], pattern: r'^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'),
    name: wireString(json["name"], minimum: 1, maxBytes: 64, pattern: r'^[^\u0000-\u001f\u007f-\u009f]+$'),
    platform: wireString(json["platform"], allowed: const {"ios", "android", "macos", "windows", "linux"}),
    commit: wireString(json["commit"], pattern: r'^[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]$'),
  );
  Map<String, Object?> toJson() => {
    "clientId": clientId,
    "name": name,
    "platform": platform,
    "commit": commit,
  };
}

final class LinkSasChallenge {
  final String pairingId;
  final String nd;
  const LinkSasChallenge({required this.pairingId, required this.nd});
  factory LinkSasChallenge.fromJson(Map<String, Object?> json) => LinkSasChallenge(
    pairingId: wireString(json["pairingId"], minimum: 1),
    nd: wireString(json["nd"], pattern: r'^[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]$'),
  );
  Map<String, Object?> toJson() => {
    "pairingId": pairingId,
    "nd": nd,
  };
}

final class LinkSasReveal {
  final String pairingId;
  final String nc;
  const LinkSasReveal({required this.pairingId, required this.nc});
  factory LinkSasReveal.fromJson(Map<String, Object?> json) => LinkSasReveal(
    pairingId: wireString(json["pairingId"], minimum: 1),
    nc: wireString(json["nc"], pattern: r'^[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]$'),
  );
  Map<String, Object?> toJson() => {
    "pairingId": pairingId,
    "nc": nc,
  };
}

final class LinkPairingRef {
  final String pairingId;
  const LinkPairingRef({required this.pairingId});
  factory LinkPairingRef.fromJson(Map<String, Object?> json) => LinkPairingRef(
    pairingId: wireString(json["pairingId"], minimum: 1),
  );
  Map<String, Object?> toJson() => {
    "pairingId": pairingId,
  };
}

final class LinkPairResult {
  final String deviceId;
  final String name;
  final String token;
  final String role;
  const LinkPairResult({required this.deviceId, required this.name, required this.token, required this.role});
  factory LinkPairResult.fromJson(Map<String, Object?> json) => LinkPairResult(
    deviceId: wireString(json["deviceId"], pattern: r'^[a-f0-9]{32}$'),
    name: wireString(json["name"], minimum: 1, maxBytes: 63),
    token: wireString(json["token"], pattern: r'^[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]$'),
    role: wireString(json["role"], allowed: const {"owner", "control"}),
  );
  Map<String, Object?> toJson() => {
    "deviceId": deviceId,
    "name": name,
    "token": token,
    "role": role,
  };
}

final class LinkScreen {
  final int w;
  final int h;
  final int dpi;
  const LinkScreen({required this.w, required this.h, required this.dpi});
  factory LinkScreen.fromJson(Map<String, Object?> json) => LinkScreen(
    w: wireInt(json["w"], 1),
    h: wireInt(json["h"], 1),
    dpi: wireInt(json["dpi"], 1),
  );
  Map<String, Object?> toJson() => {
    "w": w,
    "h": h,
    "dpi": dpi,
  };
}

final class LinkModule {
  final String id;
  final String version;
  const LinkModule({required this.id, required this.version});
  factory LinkModule.fromJson(Map<String, Object?> json) => LinkModule(
    id: wireString(json["id"], minimum: 1),
    version: wireString(json["version"]),
  );
  Map<String, Object?> toJson() => {
    "id": id,
    "version": version,
  };
}

final class LinkDevice {
  final String deviceId;
  final String name;
  final String model;
  final LinkApk apk;
  final int api;
  final LinkScreen screen;
  final List<LinkModule> modules;
  final List<String> features;
  final List<String> commands;
  const LinkDevice({required this.deviceId, required this.name, required this.model, required this.apk, required this.api, required this.screen, required this.modules, required this.features, required this.commands});
  factory LinkDevice.fromJson(Map<String, Object?> json) => LinkDevice(
    deviceId: wireString(json["deviceId"], pattern: r'^[a-f0-9]{32}$'),
    name: wireString(json["name"], minimum: 1, maxBytes: 63),
    model: wireString(json["model"], minimum: 1),
    apk: LinkApk.fromJson(wireObject(json["apk"])),
    api: wireInt(json["api"], 1),
    screen: LinkScreen.fromJson(wireObject(json["screen"])),
    modules: wireList(json["modules"], null, (item) => LinkModule.fromJson(wireObject(item))),
    features: wireList(json["features"], null, (item) => wireString(item, minimum: 1)),
    commands: wireList(json["commands"], null, (item) => wireString(item, minimum: 1)),
  );
  Map<String, Object?> toJson() => {
    "deviceId": deviceId,
    "name": name,
    "model": model,
    "apk": apk.toJson(),
    "api": api,
    "screen": screen.toJson(),
    "modules": modules.map((item) => item.toJson()).toList(),
    "features": features,
    "commands": commands,
  };
}

final class LinkVolume {
  final int level;
  final bool muted;
  const LinkVolume({required this.level, required this.muted});
  factory LinkVolume.fromJson(Map<String, Object?> json) => LinkVolume(
    level: wireInt(json["level"], 0, 100),
    muted: wireBool(json["muted"]),
  );
  Map<String, Object?> toJson() => {
    "level": level,
    "muted": muted,
  };
}

final class LinkBrightness {
  final int level;
  const LinkBrightness({required this.level});
  factory LinkBrightness.fromJson(Map<String, Object?> json) => LinkBrightness(
    level: wireInt(json["level"], 0, 100),
  );
  Map<String, Object?> toJson() => {
    "level": level,
  };
}

final class LinkMedia {
  final String state;
  final String kind;
  final String title;
  final String artist;
  final String album;
  final int? artRev;
  final int positionMs;
  final int durationMs;
  final bool live;
  final int queueIndex;
  final int queueLength;
  const LinkMedia({required this.state, required this.kind, required this.title, required this.artist, required this.album, required this.artRev, required this.positionMs, required this.durationMs, required this.live, required this.queueIndex, required this.queueLength});
  factory LinkMedia.fromJson(Map<String, Object?> json) => LinkMedia(
    state: wireString(json["state"], allowed: const {"idle", "buffering", "playing", "paused", "error"}),
    kind: wireString(json["kind"]),
    title: wireString(json["title"], maxBytes: 240),
    artist: wireString(json["artist"], maxBytes: 240),
    album: wireString(json["album"], maxBytes: 240),
    artRev: wireNullable(wireField(json, "artRev"), (item) => wireInt(item, 0)),
    positionMs: wireInt(json["positionMs"], 0),
    durationMs: wireInt(json["durationMs"], 0),
    live: wireBool(json["live"]),
    queueIndex: wireInt(json["queueIndex"], 0),
    queueLength: wireInt(json["queueLength"], 0),
  );
  Map<String, Object?> toJson() => {
    "state": state,
    "kind": kind,
    "title": title,
    "artist": artist,
    "album": album,
    "artRev": artRev,
    "positionMs": positionMs,
    "durationMs": durationMs,
    "live": live,
    "queueIndex": queueIndex,
    "queueLength": queueLength,
  };
}

final class LinkConnectionCount {
  final int connected;
  const LinkConnectionCount({required this.connected});
  factory LinkConnectionCount.fromJson(Map<String, Object?> json) => LinkConnectionCount(
    connected: wireInt(json["connected"], 0),
  );
  Map<String, Object?> toJson() => {
    "connected": connected,
  };
}

final class LinkState {
  final int rev;
  final String attention;
  final String mode;
  final String theme;
  final String page;
  final LinkVolume volume;
  final LinkBrightness brightness;
  final LinkMedia? media;
  final LinkConnectionCount clients;
  final LinkStorageSpace? storage;
  const LinkState({required this.rev, required this.attention, required this.mode, required this.theme, required this.page, required this.volume, required this.brightness, required this.media, required this.clients, this.storage});
  factory LinkState.fromJson(Map<String, Object?> json) => LinkState(
    rev: wireInt(json["rev"], 0),
    attention: wireString(json["attention"], allowed: const {"ASLEEP", "AMBIENT", "AWAKE", "ENGAGED"}),
    mode: wireString(json["mode"], allowed: const {"day", "redshift", "sleep"}),
    theme: wireString(json["theme"], allowed: const {"LIGHT", "DARK"}),
    page: wireString(json["page"]),
    volume: LinkVolume.fromJson(wireObject(json["volume"])),
    brightness: LinkBrightness.fromJson(wireObject(json["brightness"])),
    media: wireNullable(wireField(json, "media"), (item) => LinkMedia.fromJson(wireObject(item))),
    clients: LinkConnectionCount.fromJson(wireObject(json["clients"])),
    storage: json.containsKey("storage") ? LinkStorageSpace.fromJson(wireObject(json["storage"])) : null,
  );
  Map<String, Object?> toJson() => {
    "rev": rev,
    "attention": attention,
    "mode": mode,
    "theme": theme,
    "page": page,
    "volume": volume.toJson(),
    "brightness": brightness.toJson(),
    "media": media?.toJson(),
    "clients": clients.toJson(),
    if (storage != null) "storage": storage?.toJson(),
  };
}

final class LinkCommand {
  final String target;
  final Map<String, Object?> args;
  const LinkCommand({required this.target, required this.args});
  factory LinkCommand.fromJson(Map<String, Object?> json) => LinkCommand(
    target: wireString(json["target"], minimum: 1),
    args: wireObject(json["args"]),
  );
  Map<String, Object?> toJson() => {
    "target": target,
    "args": args,
  };
}

final class LinkCommandResult {
  final bool ok;
  final Object? result;
  const LinkCommandResult({required this.ok, this.result});
  factory LinkCommandResult.fromJson(Map<String, Object?> json) => LinkCommandResult(
    ok: wireBool(json["ok"]),
    result: json.containsKey("result") ? json["result"] : null,
  );
  Map<String, Object?> toJson() => {
    "ok": ok,
    if (result != null) "result": result,
  };
}

final class LinkTicket {
  final String ticket;
  final int expiresInMs;
  const LinkTicket({required this.ticket, required this.expiresInMs});
  factory LinkTicket.fromJson(Map<String, Object?> json) => LinkTicket(
    ticket: wireString(json["ticket"], minimum: 1),
    expiresInMs: wireInt(json["expiresInMs"], 1),
  );
  Map<String, Object?> toJson() => {
    "ticket": ticket,
    "expiresInMs": expiresInMs,
  };
}

final class LinkClient {
  final String clientId;
  final String name;
  final String platform;
  final String role;
  final int createdAt;
  final int lastSeenAt;
  final bool self;
  const LinkClient({required this.clientId, required this.name, required this.platform, required this.role, required this.createdAt, required this.lastSeenAt, required this.self});
  factory LinkClient.fromJson(Map<String, Object?> json) => LinkClient(
    clientId: wireString(json["clientId"], pattern: r'^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'),
    name: wireString(json["name"], minimum: 1, maxBytes: 64, pattern: r'^[^\u0000-\u001f\u007f-\u009f]+$'),
    platform: wireString(json["platform"], allowed: const {"ios", "android", "macos", "windows", "linux", "web"}),
    role: wireString(json["role"], allowed: const {"owner", "control"}),
    createdAt: wireInt(json["createdAt"], 0),
    lastSeenAt: wireInt(json["lastSeenAt"], 0),
    self: wireBool(json["self"]),
  );
  Map<String, Object?> toJson() => {
    "clientId": clientId,
    "name": name,
    "platform": platform,
    "role": role,
    "createdAt": createdAt,
    "lastSeenAt": lastSeenAt,
    "self": self,
  };
}

final class LinkClients {
  final List<LinkClient> clients;
  const LinkClients({required this.clients});
  factory LinkClients.fromJson(Map<String, Object?> json) => LinkClients(
    clients: wireList(json["clients"], 8, (item) => LinkClient.fromJson(wireObject(item))),
  );
  Map<String, Object?> toJson() => {
    "clients": clients.map((item) => item.toJson()).toList(),
  };
}

final class LinkSettingIssue {
  final String key;
  final String reason;
  const LinkSettingIssue({required this.key, required this.reason});
  factory LinkSettingIssue.fromJson(Map<String, Object?> json) => LinkSettingIssue(
    key: wireString(json["key"]),
    reason: wireString(json["reason"]),
  );
  Map<String, Object?> toJson() => {
    "key": key,
    "reason": reason,
  };
}

final class LinkSettingsScope {
  final String scope;
  final String name;
  final int count;
  const LinkSettingsScope({required this.scope, required this.name, required this.count});
  factory LinkSettingsScope.fromJson(Map<String, Object?> json) => LinkSettingsScope(
    scope: wireString(json["scope"]),
    name: wireString(json["name"]),
    count: wireInt(json["count"], 0),
  );
  Map<String, Object?> toJson() => {
    "scope": scope,
    "name": name,
    "count": count,
  };
}

final class LinkSettingsList {
  final List<LinkSettingsScope> scopes;
  const LinkSettingsList({required this.scopes});
  factory LinkSettingsList.fromJson(Map<String, Object?> json) => LinkSettingsList(
    scopes: wireList(json["scopes"], null, (item) => LinkSettingsScope.fromJson(wireObject(item))),
  );
  Map<String, Object?> toJson() => {
    "scopes": scopes.map((item) => item.toJson()).toList(),
  };
}

final class LinkSettingsPage {
  final String scope;
  final String name;
  final String rev;
  final List<Map<String, Object?>>? sections;
  final List<Map<String, Object?>> fields;
  const LinkSettingsPage({required this.scope, required this.name, required this.rev, this.sections, required this.fields});
  factory LinkSettingsPage.fromJson(Map<String, Object?> json) => LinkSettingsPage(
    scope: wireString(json["scope"]),
    name: wireString(json["name"]),
    rev: wireString(json["rev"], minimum: 1, maxBytes: 64),
    sections: json.containsKey("sections") ? wireList(json["sections"], null, (item) => wireObject(item)) : null,
    fields: wireList(json["fields"], null, (item) => wireObject(item)),
  );
  Map<String, Object?> toJson() => {
    "scope": scope,
    "name": name,
    "rev": rev,
    if (sections != null) "sections": sections,
    "fields": fields,
  };
}

final class LinkSettingsPatch {
  final Map<String, Object?> values;
  const LinkSettingsPatch({required this.values});
  factory LinkSettingsPatch.fromJson(Map<String, Object?> json) => LinkSettingsPatch(
    values: wireObject(json["values"]),
  );
  Map<String, Object?> toJson() => {
    "values": values,
  };
}

final class LinkSettingsReset {
  final List<String>? keys;
  const LinkSettingsReset({this.keys});
  factory LinkSettingsReset.fromJson(Map<String, Object?> json) => LinkSettingsReset(
    keys: json.containsKey("keys") ? wireList(json["keys"], null, (item) => wireString(item)) : null,
  );
  Map<String, Object?> toJson() => {
    if (keys != null) "keys": keys,
  };
}

final class LinkSettingsEvent {
  final String type;
  final String scope;
  final String rev;
  const LinkSettingsEvent({required this.type, required this.scope, required this.rev});
  factory LinkSettingsEvent.fromJson(Map<String, Object?> json) => LinkSettingsEvent(
    type: wireString(json["type"], allowed: const {"settings"}),
    scope: wireString(json["scope"]),
    rev: wireString(json["rev"], minimum: 1, maxBytes: 64),
  );
  Map<String, Object?> toJson() => {
    "type": type,
    "scope": scope,
    "rev": rev,
  };
}

final class LinkLocationQuery {
  final String query;
  const LinkLocationQuery({required this.query});
  factory LinkLocationQuery.fromJson(Map<String, Object?> json) => LinkLocationQuery(
    query: wireString(json["query"], minimum: 1, maxBytes: 80),
  );
  Map<String, Object?> toJson() => {
    "query": query,
  };
}

final class LinkPlaceOption {
  final String id;
  final String name;
  final String? detail;
  const LinkPlaceOption({required this.id, required this.name, this.detail});
  factory LinkPlaceOption.fromJson(Map<String, Object?> json) => LinkPlaceOption(
    id: wireString(json["id"]),
    name: wireString(json["name"]),
    detail: json.containsKey("detail") ? wireString(json["detail"]) : null,
  );
  Map<String, Object?> toJson() => {
    "id": id,
    "name": name,
    if (detail != null) "detail": detail,
  };
}

final class LinkPlaceResults {
  final List<LinkPlaceOption> items;
  final bool offline;
  const LinkPlaceResults({required this.items, required this.offline});
  factory LinkPlaceResults.fromJson(Map<String, Object?> json) => LinkPlaceResults(
    items: wireList(json["items"], 20, (item) => LinkPlaceOption.fromJson(wireObject(item))),
    offline: wireBool(json["offline"]),
  );
  Map<String, Object?> toJson() => {
    "items": items.map((item) => item.toJson()).toList(),
    "offline": offline,
  };
}

final class LinkPlaceSelection {
  final String? placeId;
  final Map<String, Object?>? manual;
  const LinkPlaceSelection({this.placeId, this.manual});
  factory LinkPlaceSelection.fromJson(Map<String, Object?> json) => LinkPlaceSelection(
    placeId: json.containsKey("placeId") ? wireString(json["placeId"]) : null,
    manual: json.containsKey("manual") ? wireObject(json["manual"]) : null,
  );
  Map<String, Object?> toJson() => {
    if (placeId != null) "placeId": placeId,
    if (manual != null) "manual": manual,
  };
}

final class LinkSettingsRevision {
  final String rev;
  const LinkSettingsRevision({required this.rev});
  factory LinkSettingsRevision.fromJson(Map<String, Object?> json) => LinkSettingsRevision(
    rev: wireString(json["rev"], minimum: 1, maxBytes: 64),
  );
  Map<String, Object?> toJson() => {
    "rev": rev,
  };
}

final class LinkSettingOption {
  final String value;
  final String label;
  final String? detail;
  const LinkSettingOption({required this.value, required this.label, this.detail});
  factory LinkSettingOption.fromJson(Map<String, Object?> json) => LinkSettingOption(
    value: wireString(json["value"]),
    label: wireString(json["label"]),
    detail: json.containsKey("detail") ? wireString(json["detail"]) : null,
  );
  Map<String, Object?> toJson() => {
    "value": value,
    "label": label,
    if (detail != null) "detail": detail,
  };
}

final class LinkSettingChoices {
  final List<LinkSettingOption> items;
  const LinkSettingChoices({required this.items});
  factory LinkSettingChoices.fromJson(Map<String, Object?> json) => LinkSettingChoices(
    items: wireList(json["items"], null, (item) => LinkSettingOption.fromJson(wireObject(item))),
  );
  Map<String, Object?> toJson() => {
    "items": items.map((item) => item.toJson()).toList(),
  };
}

final class LinkDeckDefaults {
  final List<String> order;
  final LinkDeckRoles roles;
  const LinkDeckDefaults({required this.order, required this.roles});
  factory LinkDeckDefaults.fromJson(Map<String, Object?> json) => LinkDeckDefaults(
    order: wireList(json["order"], null, (item) => wireString(item, minimum: 1, maxBytes: 255)),
    roles: LinkDeckRoles.fromJson(wireObject(json["roles"])),
  );
  Map<String, Object?> toJson() => {
    "order": order,
    "roles": roles.toJson(),
  };
}

final class LinkDeckPage {
  final String key;
  final String plugin;
  final String title;
  final List<String> roles;
  final bool inDeck;
  const LinkDeckPage({required this.key, required this.plugin, required this.title, required this.roles, required this.inDeck});
  factory LinkDeckPage.fromJson(Map<String, Object?> json) => LinkDeckPage(
    key: wireString(json["key"], minimum: 1, maxBytes: 255),
    plugin: wireString(json["plugin"], minimum: 1),
    title: wireString(json["title"]),
    roles: wireList(json["roles"], null, (item) => wireString(item, minimum: 1)),
    inDeck: wireBool(json["inDeck"]),
  );
  Map<String, Object?> toJson() => {
    "key": key,
    "plugin": plugin,
    "title": title,
    "roles": roles,
    "inDeck": inDeck,
  };
}

final class LinkDeckDescription {
  final String rev;
  final List<String> order;
  final List<String> hidden;
  final LinkDeckRoles roles;
  final LinkDeckDefaults defaults;
  final List<LinkDeckPage> pages;
  const LinkDeckDescription({required this.rev, required this.order, required this.hidden, required this.roles, required this.defaults, required this.pages});
  factory LinkDeckDescription.fromJson(Map<String, Object?> json) => LinkDeckDescription(
    rev: wireString(json["rev"], minimum: 1, maxBytes: 64),
    order: wireList(json["order"], null, (item) => wireString(item, minimum: 1, maxBytes: 255)),
    hidden: wireList(json["hidden"], null, (item) => wireString(item, minimum: 1, maxBytes: 255)),
    roles: LinkDeckRoles.fromJson(wireObject(json["roles"])),
    defaults: LinkDeckDefaults.fromJson(wireObject(json["defaults"])),
    pages: wireList(json["pages"], null, (item) => LinkDeckPage.fromJson(wireObject(item))),
  );
  Map<String, Object?> toJson() => {
    "rev": rev,
    "order": order,
    "hidden": hidden,
    "roles": roles.toJson(),
    "defaults": defaults.toJson(),
    "pages": pages.map((item) => item.toJson()).toList(),
  };
}

final class LinkDeckProblem {
  final String? key;
  final String reason;
  const LinkDeckProblem({this.key, required this.reason});
  factory LinkDeckProblem.fromJson(Map<String, Object?> json) => LinkDeckProblem(
    key: json.containsKey("key") ? wireString(json["key"]) : null,
    reason: wireString(json["reason"], allowed: const {"unknown_page", "not_navigable", "role_not_declared", "home_hidden", "duplicate"}),
  );
  Map<String, Object?> toJson() => {
    if (key != null) "key": key,
    "reason": reason,
  };
}

final class LinkDeckEvent {
  final String type;
  final String rev;
  const LinkDeckEvent({required this.type, required this.rev});
  factory LinkDeckEvent.fromJson(Map<String, Object?> json) => LinkDeckEvent(
    type: wireString(json["type"], allowed: const {"deck"}),
    rev: wireString(json["rev"], minimum: 1, maxBytes: 64),
  );
  Map<String, Object?> toJson() => {
    "type": type,
    "rev": rev,
  };
}

final class LinkFailureProblem {
  final String? key;
  final String reason;
  const LinkFailureProblem({this.key, required this.reason});
  factory LinkFailureProblem.fromJson(Map<String, Object?> json) => LinkFailureProblem(
    key: json.containsKey("key") ? wireString(json["key"], maxBytes: 128) : null,
    reason: wireString(json["reason"], maxBytes: 128),
  );
  Map<String, Object?> toJson() => {
    if (key != null) "key": key,
    "reason": reason,
  };
}

final class LinkErrorDetail {
  final String code;
  final String message;
  final int? retryAfterMs;
  final int? min;
  final int? max;
  final int? received;
  final String? rev;
  final List<LinkSettingIssue>? fields;
  final List<LinkFailureProblem>? problems;
  final String? reason;
  final Map<String, Object?>? offer;
  const LinkErrorDetail({required this.code, required this.message, this.retryAfterMs, this.min, this.max, this.received, this.rev, this.fields, this.problems, this.reason, this.offer});
  factory LinkErrorDetail.fromJson(Map<String, Object?> json) => LinkErrorDetail(
    code: wireString(json["code"], minimum: 1),
    message: wireString(json["message"]),
    retryAfterMs: json.containsKey("retryAfterMs") ? wireInt(json["retryAfterMs"], 0) : null,
    min: json.containsKey("min") ? wireInt(json["min"], 0) : null,
    max: json.containsKey("max") ? wireInt(json["max"], 0) : null,
    received: json.containsKey("received") ? wireInt(json["received"], 0) : null,
    rev: json.containsKey("rev") ? wireString(json["rev"], minimum: 1, maxBytes: 64) : null,
    fields: json.containsKey("fields") ? wireList(json["fields"], null, (item) => LinkSettingIssue.fromJson(wireObject(item))) : null,
    problems: json.containsKey("problems") ? wireList(json["problems"], null, (item) => LinkFailureProblem.fromJson(wireObject(item))) : null,
    reason: json.containsKey("reason") ? wireString(json["reason"], maxBytes: 128) : null,
    offer: json.containsKey("offer") ? wireObject(json["offer"]) : null,
  );
  Map<String, Object?> toJson() => {
    "code": code,
    "message": message,
    if (retryAfterMs != null) "retryAfterMs": retryAfterMs,
    if (min != null) "min": min,
    if (max != null) "max": max,
    if (received != null) "received": received,
    if (rev != null) "rev": rev,
    if (fields != null) "fields": fields?.map((item) => item.toJson()).toList(),
    if (problems != null) "problems": problems?.map((item) => item.toJson()).toList(),
    if (reason != null) "reason": reason,
    if (offer != null) "offer": offer,
  };
}

final class LinkFailure {
  final LinkErrorDetail error;
  const LinkFailure({required this.error});
  factory LinkFailure.fromJson(Map<String, Object?> json) => LinkFailure(
    error: LinkErrorDetail.fromJson(wireObject(json["error"])),
  );
  Map<String, Object?> toJson() => {
    "error": error.toJson(),
  };
}

final class LinkStateEvent {
  final String type;
  final int rev;
  final LinkState state;
  const LinkStateEvent({required this.type, required this.rev, required this.state});
  factory LinkStateEvent.fromJson(Map<String, Object?> json) => LinkStateEvent(
    type: wireString(json["type"], allowed: const {"state"}),
    rev: wireInt(json["rev"], 0),
    state: LinkState.fromJson(wireObject(json["state"])),
  );
  Map<String, Object?> toJson() => {
    "type": type,
    "rev": rev,
    "state": state.toJson(),
  };
}

final class LinkPatchEvent {
  final String type;
  final int rev;
  final Map<String, Object?> changed;
  const LinkPatchEvent({required this.type, required this.rev, required this.changed});
  factory LinkPatchEvent.fromJson(Map<String, Object?> json) => LinkPatchEvent(
    type: wireString(json["type"], allowed: const {"patch"}),
    rev: wireInt(json["rev"], 0),
    changed: wireObject(json["changed"]),
  );
  Map<String, Object?> toJson() => {
    "type": type,
    "rev": rev,
    "changed": changed,
  };
}

final class LinkHeartbeat {
  final String type;
  const LinkHeartbeat({required this.type});
  factory LinkHeartbeat.fromJson(Map<String, Object?> json) => LinkHeartbeat(
    type: wireString(json["type"], allowed: const {"ping", "pong"}),
  );
  Map<String, Object?> toJson() => {
    "type": type,
  };
}

final class LinkStorageSpace {
  final int freeBytes;
  final int reserveBytes;
  const LinkStorageSpace({required this.freeBytes, required this.reserveBytes});
  factory LinkStorageSpace.fromJson(Map<String, Object?> json) => LinkStorageSpace(
    freeBytes: wireInt(json["freeBytes"], 0),
    reserveBytes: wireInt(json["reserveBytes"], 0),
  );
  Map<String, Object?> toJson() => {
    "freeBytes": freeBytes,
    "reserveBytes": reserveBytes,
  };
}

final class LinkRootUsage {
  final int bytes;
  final int files;
  const LinkRootUsage({required this.bytes, required this.files});
  factory LinkRootUsage.fromJson(Map<String, Object?> json) => LinkRootUsage(
    bytes: wireInt(json["bytes"], 0),
    files: wireInt(json["files"], 0),
  );
  Map<String, Object?> toJson() => {
    "bytes": bytes,
    "files": files,
  };
}

final class LinkRootStats {
  final LinkRootUsage? pictures;
  final LinkRootUsage? music;
  final LinkRootUsage? movies;
  const LinkRootStats({required this.pictures, required this.music, required this.movies});
  factory LinkRootStats.fromJson(Map<String, Object?> json) => LinkRootStats(
    pictures: wireNullable(wireField(json, "pictures"), (item) => LinkRootUsage.fromJson(wireObject(item))),
    music: wireNullable(wireField(json, "music"), (item) => LinkRootUsage.fromJson(wireObject(item))),
    movies: wireNullable(wireField(json, "movies"), (item) => LinkRootUsage.fromJson(wireObject(item))),
  );
  Map<String, Object?> toJson() => {
    "pictures": pictures?.toJson(),
    "music": music?.toJson(),
    "movies": movies?.toJson(),
  };
}

final class LinkStorage {
  final int freeBytes;
  final int reserveBytes;
  final LinkRootStats roots;
  const LinkStorage({required this.freeBytes, required this.reserveBytes, required this.roots});
  factory LinkStorage.fromJson(Map<String, Object?> json) => LinkStorage(
    freeBytes: wireInt(json["freeBytes"], 0),
    reserveBytes: wireInt(json["reserveBytes"], 0),
    roots: LinkRootStats.fromJson(wireObject(json["roots"])),
  );
  Map<String, Object?> toJson() => {
    "freeBytes": freeBytes,
    "reserveBytes": reserveBytes,
    "roots": roots.toJson(),
  };
}

final class LinkLibraryItem {
  final String path;
  final String name;
  final String kind;
  final int size;
  final int modifiedAt;
  final String? sha256;
  final int? width;
  final int? height;
  final int? durationMs;
  final String? title;
  final String? artist;
  final String? album;
  const LinkLibraryItem({required this.path, required this.name, required this.kind, required this.size, required this.modifiedAt, this.sha256, this.width, this.height, this.durationMs, this.title, this.artist, this.album});
  factory LinkLibraryItem.fromJson(Map<String, Object?> json) => LinkLibraryItem(
    path: wireString(json["path"], maxBytes: 2047),
    name: wireString(json["name"], maxBytes: 255),
    kind: wireString(json["kind"], allowed: const {"image", "audio", "video"}),
    size: wireInt(json["size"], 0),
    modifiedAt: wireInt(json["modifiedAt"], 0),
    sha256: json.containsKey("sha256") ? wireString(json["sha256"], pattern: r'^[a-f0-9]{64}$') : null,
    width: json.containsKey("width") ? wireInt(json["width"], 0) : null,
    height: json.containsKey("height") ? wireInt(json["height"], 0) : null,
    durationMs: json.containsKey("durationMs") ? wireInt(json["durationMs"], 0) : null,
    title: json.containsKey("title") ? wireString(json["title"], maxBytes: 240) : null,
    artist: json.containsKey("artist") ? wireString(json["artist"], maxBytes: 240) : null,
    album: json.containsKey("album") ? wireString(json["album"], maxBytes: 240) : null,
  );
  Map<String, Object?> toJson() => {
    "path": path,
    "name": name,
    "kind": kind,
    "size": size,
    "modifiedAt": modifiedAt,
    if (sha256 != null) "sha256": sha256,
    if (width != null) "width": width,
    if (height != null) "height": height,
    if (durationMs != null) "durationMs": durationMs,
    if (title != null) "title": title,
    if (artist != null) "artist": artist,
    if (album != null) "album": album,
  };
}

final class LinkLibraryPage {
  final List<String> dirs;
  final List<LinkLibraryItem> items;
  final String? nextCursor;
  const LinkLibraryPage({required this.dirs, required this.items, required this.nextCursor});
  factory LinkLibraryPage.fromJson(Map<String, Object?> json) => LinkLibraryPage(
    dirs: wireList(json["dirs"], 200, (item) => wireString(item, maxBytes: 2047)),
    items: wireList(json["items"], 200, (item) => LinkLibraryItem.fromJson(wireObject(item))),
    nextCursor: wireNullable(wireField(json, "nextCursor"), (item) => wireString(item, maxBytes: 2048)),
  );
  Map<String, Object?> toJson() => {
    "dirs": dirs,
    "items": items.map((item) => item.toJson()).toList(),
    "nextCursor": nextCursor,
  };
}

final class LinkTransferRequest {
  final String root;
  final String dir;
  final String name;
  final int size;
  final String sha256;
  final String? onConflict;
  final String? priority;
  final String? albumId;
  const LinkTransferRequest({required this.root, required this.dir, required this.name, required this.size, required this.sha256, this.onConflict, this.priority, this.albumId});
  factory LinkTransferRequest.fromJson(Map<String, Object?> json) => LinkTransferRequest(
    root: wireString(json["root"], allowed: const {"music", "movies", "pictures"}),
    dir: wireString(json["dir"], maxBytes: 2047),
    name: wireString(json["name"], maxBytes: 255),
    size: wireInt(json["size"], 0),
    sha256: wireString(json["sha256"], pattern: r'^[a-f0-9]{64}$'),
    onConflict: json.containsKey("onConflict") ? wireString(json["onConflict"], allowed: const {"rename", "replace", "skip"}) : null,
    priority: json.containsKey("priority") ? wireString(json["priority"], allowed: const {"user", "background"}) : null,
    albumId: json.containsKey("albumId") ? wireNullable(json["albumId"], (item) => wireString(item, maxBytes: 255)) : null,
  );
  Map<String, Object?> toJson() => {
    "root": root,
    "dir": dir,
    "name": name,
    "size": size,
    "sha256": sha256,
    if (onConflict != null) "onConflict": onConflict,
    if (priority != null) "priority": priority,
    if (albumId != null) "albumId": albumId,
  };
}

final class LinkTransferCreated {
  final String id;
  final int chunkMax;
  final int received;
  const LinkTransferCreated({required this.id, required this.chunkMax, required this.received});
  factory LinkTransferCreated.fromJson(Map<String, Object?> json) => LinkTransferCreated(
    id: wireString(json["id"], maxBytes: 64),
    chunkMax: wireInt(json["chunkMax"], 0),
    received: wireInt(json["received"], 0),
  );
  Map<String, Object?> toJson() => {
    "id": id,
    "chunkMax": chunkMax,
    "received": received,
  };
}

final class LinkTransferDone {
  final bool done;
  final LinkLibraryItem item;
  const LinkTransferDone({required this.done, required this.item});
  factory LinkTransferDone.fromJson(Map<String, Object?> json) => LinkTransferDone(
    done: wireBool(json["done"]),
    item: LinkLibraryItem.fromJson(wireObject(json["item"])),
  );
  Map<String, Object?> toJson() => {
    "done": done,
    "item": item.toJson(),
  };
}

final class LinkCommitted {
  final LinkLibraryItem item;
  const LinkCommitted({required this.item});
  factory LinkCommitted.fromJson(Map<String, Object?> json) => LinkCommitted(
    item: LinkLibraryItem.fromJson(wireObject(json["item"])),
  );
  Map<String, Object?> toJson() => {
    "item": item.toJson(),
  };
}

final class LinkTransferOffset {
  final int received;
  const LinkTransferOffset({required this.received});
  factory LinkTransferOffset.fromJson(Map<String, Object?> json) => LinkTransferOffset(
    received: wireInt(json["received"], 0),
  );
  Map<String, Object?> toJson() => {
    "received": received,
  };
}

final class LinkTransferStatus {
  final int received;
  final int size;
  final String state;
  const LinkTransferStatus({required this.received, required this.size, required this.state});
  factory LinkTransferStatus.fromJson(Map<String, Object?> json) => LinkTransferStatus(
    received: wireInt(json["received"], 0),
    size: wireInt(json["size"], 0),
    state: wireString(json["state"], allowed: const {"receiving", "committing", "done", "cancelled", "error"}),
  );
  Map<String, Object?> toJson() => {
    "received": received,
    "size": size,
    "state": state,
  };
}

final class LinkCommitPending {
  final String state;
  const LinkCommitPending({required this.state});
  factory LinkCommitPending.fromJson(Map<String, Object?> json) => LinkCommitPending(
    state: wireString(json["state"], allowed: const {"committing"}),
  );
  Map<String, Object?> toJson() => {
    "state": state,
  };
}

final class LinkAlbumPhoto {
  final String sha256;
  final String name;
  final int size;
  const LinkAlbumPhoto({required this.sha256, required this.name, required this.size});
  factory LinkAlbumPhoto.fromJson(Map<String, Object?> json) => LinkAlbumPhoto(
    sha256: wireString(json["sha256"], pattern: r'^[a-f0-9]{64}$'),
    name: wireString(json["name"], maxBytes: 255),
    size: wireInt(json["size"], 0),
  );
  Map<String, Object?> toJson() => {
    "sha256": sha256,
    "name": name,
    "size": size,
  };
}

final class LinkAlbumUpdate {
  final String name;
  final List<LinkAlbumPhoto> items;
  final int rev;
  const LinkAlbumUpdate({required this.name, required this.items, required this.rev});
  factory LinkAlbumUpdate.fromJson(Map<String, Object?> json) => LinkAlbumUpdate(
    name: wireString(json["name"], maxBytes: 255),
    items: wireList(json["items"], 300, (item) => LinkAlbumPhoto.fromJson(wireObject(item))),
    rev: wireInt(json["rev"], 0),
  );
  Map<String, Object?> toJson() => {
    "name": name,
    "items": items.map((item) => item.toJson()).toList(),
    "rev": rev,
  };
}

final class LinkAlbumMissing {
  final List<String> missing;
  final int rev;
  const LinkAlbumMissing({required this.missing, required this.rev});
  factory LinkAlbumMissing.fromJson(Map<String, Object?> json) => LinkAlbumMissing(
    missing: wireList(json["missing"], 300, (item) => wireString(item, pattern: r'^[a-f0-9]{64}$')),
    rev: wireInt(json["rev"], 0),
  );
  Map<String, Object?> toJson() => {
    "missing": missing,
    "rev": rev,
  };
}

final class LinkAlbumInfo {
  final String albumId;
  final String name;
  final String ownerClientId;
  final int rev;
  final int count;
  final int bytes;
  const LinkAlbumInfo({required this.albumId, required this.name, required this.ownerClientId, required this.rev, required this.count, required this.bytes});
  factory LinkAlbumInfo.fromJson(Map<String, Object?> json) => LinkAlbumInfo(
    albumId: wireString(json["albumId"], maxBytes: 255),
    name: wireString(json["name"], maxBytes: 255),
    ownerClientId: wireString(json["ownerClientId"], pattern: r'^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$'),
    rev: wireInt(json["rev"], 0),
    count: wireInt(json["count"], 0),
    bytes: wireInt(json["bytes"], 0),
  );
  Map<String, Object?> toJson() => {
    "albumId": albumId,
    "name": name,
    "ownerClientId": ownerClientId,
    "rev": rev,
    "count": count,
    "bytes": bytes,
  };
}

final class LinkTransferEvent {
  final String type;
  final String id;
  final String state;
  final int received;
  final int size;
  const LinkTransferEvent({required this.type, required this.id, required this.state, required this.received, required this.size});
  factory LinkTransferEvent.fromJson(Map<String, Object?> json) => LinkTransferEvent(
    type: wireString(json["type"], allowed: const {"transfer"}),
    id: wireString(json["id"], maxBytes: 64),
    state: wireString(json["state"], allowed: const {"receiving", "committing", "done", "cancelled", "error"}),
    received: wireInt(json["received"], 0),
    size: wireInt(json["size"], 0),
  );
  Map<String, Object?> toJson() => {
    "type": type,
    "id": id,
    "state": state,
    "received": received,
    "size": size,
  };
}

final class LinkLibraryEvent {
  final String type;
  final String root;
  const LinkLibraryEvent({required this.type, required this.root});
  factory LinkLibraryEvent.fromJson(Map<String, Object?> json) => LinkLibraryEvent(
    type: wireString(json["type"], allowed: const {"library"}),
    root: wireString(json["root"], allowed: const {"music", "movies", "pictures"}),
  );
  Map<String, Object?> toJson() => {
    "type": type,
    "root": root,
  };
}

final class LinkAlbumEvent {
  final String type;
  final String albumId;
  final int rev;
  const LinkAlbumEvent({required this.type, required this.albumId, required this.rev});
  factory LinkAlbumEvent.fromJson(Map<String, Object?> json) => LinkAlbumEvent(
    type: wireString(json["type"], allowed: const {"album"}),
    albumId: wireString(json["albumId"], maxBytes: 255),
    rev: wireInt(json["rev"], 0),
  );
  Map<String, Object?> toJson() => {
    "type": type,
    "albumId": albumId,
    "rev": rev,
  };
}

final class LinkPluginConsent {
  final String commit;
  final List<String> permissions;
  final String repo;
  final String tier;
  const LinkPluginConsent({required this.commit, required this.permissions, required this.repo, required this.tier});
  factory LinkPluginConsent.fromJson(Map<String, Object?> json) => LinkPluginConsent(
    commit: wireString(json["commit"], maxBytes: 64),
    permissions: wireList(json["permissions"], 64, (item) => wireString(item, maxBytes: 128)),
    repo: wireString(json["repo"], minimum: 1, maxBytes: 256),
    tier: wireString(json["tier"], minimum: 1, maxBytes: 40),
  );
  Map<String, Object?> toJson() => {
    "commit": commit,
    "permissions": permissions,
    "repo": repo,
    "tier": tier,
  };
}

final class LinkPluginInstall {
  final LinkPluginConsent? consent;
  const LinkPluginInstall({this.consent});
  factory LinkPluginInstall.fromJson(Map<String, Object?> json) => LinkPluginInstall(
    consent: json.containsKey("consent") ? LinkPluginConsent.fromJson(wireObject(json["consent"])) : null,
  );
  Map<String, Object?> toJson() => {
    if (consent != null) "consent": consent?.toJson(),
  };
}

final class LinkPluginAuto {
  final bool on;
  const LinkPluginAuto({required this.on});
  factory LinkPluginAuto.fromJson(Map<String, Object?> json) => LinkPluginAuto(
    on: wireBool(json["on"]),
  );
  Map<String, Object?> toJson() => {
    "on": on,
  };
}

final class LinkPluginVersion {
  final String version;
  const LinkPluginVersion({required this.version});
  factory LinkPluginVersion.fromJson(Map<String, Object?> json) => LinkPluginVersion(
    version: wireString(json["version"], maxBytes: 64),
  );
  Map<String, Object?> toJson() => {
    "version": version,
  };
}

final class LinkPluginItem {
  final String id;
  final String name;
  final String version;
  final String source;
  final bool removable;
  final bool? autoUpdate;
  final List<String> pages;
  final List<String> permissions;
  final LinkPluginVersion? update;
  const LinkPluginItem({required this.id, required this.name, required this.version, required this.source, required this.removable, this.autoUpdate, required this.pages, required this.permissions, this.update});
  factory LinkPluginItem.fromJson(Map<String, Object?> json) => LinkPluginItem(
    id: wireString(json["id"], pattern: r'^[a-z][a-z0-9-]{0,63}$'),
    name: wireString(json["name"], maxBytes: 512),
    version: wireString(json["version"], maxBytes: 64),
    source: wireString(json["source"], allowed: const {"builtin", "registry", "local"}),
    removable: wireBool(json["removable"]),
    autoUpdate: json.containsKey("autoUpdate") ? wireBool(json["autoUpdate"]) : null,
    pages: wireList(json["pages"], 256, (item) => wireString(item, maxBytes: 128)),
    permissions: wireList(json["permissions"], 128, (item) => wireString(item, maxBytes: 128)),
    update: json.containsKey("update") ? LinkPluginVersion.fromJson(wireObject(json["update"])) : null,
  );
  Map<String, Object?> toJson() => {
    "id": id,
    "name": name,
    "version": version,
    "source": source,
    "removable": removable,
    if (autoUpdate != null) "autoUpdate": autoUpdate,
    "pages": pages,
    "permissions": permissions,
    if (update != null) "update": update?.toJson(),
  };
}

final class LinkPluginList {
  final String rev;
  final List<LinkPluginItem> items;
  const LinkPluginList({required this.rev, required this.items});
  factory LinkPluginList.fromJson(Map<String, Object?> json) => LinkPluginList(
    rev: wireString(json["rev"], maxBytes: 128),
    items: wireList(json["items"], 512, (item) => LinkPluginItem.fromJson(wireObject(item))),
  );
  Map<String, Object?> toJson() => {
    "rev": rev,
    "items": items.map((item) => item.toJson()).toList(),
  };
}

final class LinkPluginCatalog {
  final List<Map<String, Object?>> items;
  final int total;
  final int offset;
  final bool configured;
  final bool refreshing;
  final String? error;
  final bool expired;
  const LinkPluginCatalog({required this.items, required this.total, required this.offset, required this.configured, required this.refreshing, required this.error, required this.expired});
  factory LinkPluginCatalog.fromJson(Map<String, Object?> json) => LinkPluginCatalog(
    items: wireList(json["items"], 50, (item) => wireObject(item)),
    total: wireInt(json["total"], 0),
    offset: wireInt(json["offset"], 0),
    configured: wireBool(json["configured"]),
    refreshing: wireBool(json["refreshing"]),
    error: wireNullable(wireField(json, "error"), (item) => wireString(item, maxBytes: 1024)),
    expired: wireBool(json["expired"]),
  );
  Map<String, Object?> toJson() => {
    "items": items,
    "total": total,
    "offset": offset,
    "configured": configured,
    "refreshing": refreshing,
    "error": error,
    "expired": expired,
  };
}

final class LinkPluginProgress {
  final String type;
  final String id;
  final String state;
  final String? error;
  const LinkPluginProgress({required this.type, required this.id, required this.state, this.error});
  factory LinkPluginProgress.fromJson(Map<String, Object?> json) => LinkPluginProgress(
    type: wireString(json["type"], allowed: const {"plugin"}),
    id: wireString(json["id"], pattern: r'^[a-z][a-z0-9-]{0,63}$'),
    state: wireString(json["state"], allowed: const {"installing", "installed", "failed"}),
    error: json.containsKey("error") ? wireString(json["error"], maxBytes: 128) : null,
  );
  Map<String, Object?> toJson() => {
    "type": type,
    "id": id,
    "state": state,
    if (error != null) "error": error,
  };
}

final class LinkPluginsEvent {
  final String type;
  final String rev;
  const LinkPluginsEvent({required this.type, required this.rev});
  factory LinkPluginsEvent.fromJson(Map<String, Object?> json) => LinkPluginsEvent(
    type: wireString(json["type"], allowed: const {"plugins"}),
    rev: wireString(json["rev"], maxBytes: 128),
  );
  Map<String, Object?> toJson() => {
    "type": type,
    "rev": rev,
  };
}

final class LinkUpdateEvent {
  final String type;
  const LinkUpdateEvent({required this.type});
  factory LinkUpdateEvent.fromJson(Map<String, Object?> json) => LinkUpdateEvent(
    type: wireString(json["type"], allowed: const {"update"}),
  );
  Map<String, Object?> toJson() => {
    "type": type,
  };
}

final class LinkInstallAccepted {
  final String state;
  const LinkInstallAccepted({required this.state});
  factory LinkInstallAccepted.fromJson(Map<String, Object?> json) => LinkInstallAccepted(
    state: wireString(json["state"], allowed: const {"installing"}),
  );
  Map<String, Object?> toJson() => {
    "state": state,
  };
}

final class LinkBackupSettings {
  final Map<String, Object?> system;
  final Map<String, Object?> plugins;
  const LinkBackupSettings({required this.system, required this.plugins});
  factory LinkBackupSettings.fromJson(Map<String, Object?> json) => LinkBackupSettings(
    system: wireObject(json["system"]),
    plugins: wireObject(json["plugins"]),
  );
  Map<String, Object?> toJson() => {
    "system": system,
    "plugins": plugins,
  };
}

final class LinkBackupPlugin {
  final String id;
  final String version;
  final String repo;
  final String commit;
  const LinkBackupPlugin({required this.id, required this.version, required this.repo, required this.commit});
  factory LinkBackupPlugin.fromJson(Map<String, Object?> json) => LinkBackupPlugin(
    id: wireString(json["id"], pattern: r'^[a-z][a-z0-9-]{0,63}$'),
    version: wireString(json["version"], maxBytes: 64),
    repo: wireString(json["repo"], maxBytes: 256),
    commit: wireString(json["commit"], maxBytes: 64),
  );
  Map<String, Object?> toJson() => {
    "id": id,
    "version": version,
    "repo": repo,
    "commit": commit,
  };
}

final class LinkBackup {
  final String format;
  final int version;
  final String model;
  final int api;
  final LinkBackupSettings settings;
  final LinkDeckConfig? deck;
  final List<LinkBackupPlugin> plugins;
  const LinkBackup({required this.format, required this.version, required this.model, required this.api, required this.settings, this.deck, required this.plugins});
  factory LinkBackup.fromJson(Map<String, Object?> json) => LinkBackup(
    format: wireString(json["format"], allowed: const {"thinkos-backup"}),
    version: wireInt(json["version"], 1, 1),
    model: wireString(json["model"], maxBytes: 128),
    api: wireInt(json["api"], 0),
    settings: LinkBackupSettings.fromJson(wireObject(json["settings"])),
    deck: json.containsKey("deck") ? wireNullable(json["deck"], (item) => LinkDeckConfig.fromJson(wireObject(item))) : null,
    plugins: wireList(json["plugins"], 256, (item) => LinkBackupPlugin.fromJson(wireObject(item))),
  );
  Map<String, Object?> toJson() => {
    "format": format,
    "version": version,
    "model": model,
    "api": api,
    "settings": settings.toJson(),
    if (deck != null) "deck": deck?.toJson(),
    "plugins": plugins.map((item) => item.toJson()).toList(),
  };
}

final class LinkRestoreRequest {
  final String planId;
  final LinkBackup backup;
  const LinkRestoreRequest({required this.planId, required this.backup});
  factory LinkRestoreRequest.fromJson(Map<String, Object?> json) => LinkRestoreRequest(
    planId: wireString(json["planId"], pattern: r'^[a-f0-9]{64}$'),
    backup: LinkBackup.fromJson(wireObject(json["backup"])),
  );
  Map<String, Object?> toJson() => {
    "planId": planId,
    "backup": backup.toJson(),
  };
}

final class LinkSettingChange {
  final String scope;
  final String key;
  final Object? from;
  final Object? to;
  const LinkSettingChange({required this.scope, required this.key, required this.from, required this.to});
  factory LinkSettingChange.fromJson(Map<String, Object?> json) => LinkSettingChange(
    scope: wireString(json["scope"], maxBytes: 128),
    key: wireString(json["key"], maxBytes: 128),
    from: json["from"],
    to: json["to"],
  );
  Map<String, Object?> toJson() => {
    "scope": scope,
    "key": key,
    "from": from,
    "to": to,
  };
}

final class LinkRestoreRejected {
  final String scope;
  final String key;
  final String reason;
  const LinkRestoreRejected({required this.scope, required this.key, required this.reason});
  factory LinkRestoreRejected.fromJson(Map<String, Object?> json) => LinkRestoreRejected(
    scope: wireString(json["scope"], maxBytes: 128),
    key: wireString(json["key"], maxBytes: 128),
    reason: wireString(json["reason"], maxBytes: 128),
  );
  Map<String, Object?> toJson() => {
    "scope": scope,
    "key": key,
    "reason": reason,
  };
}

final class LinkRestoreSettings {
  final List<LinkSettingChange> changes;
  final List<LinkRestoreRejected> rejected;
  const LinkRestoreSettings({required this.changes, required this.rejected});
  factory LinkRestoreSettings.fromJson(Map<String, Object?> json) => LinkRestoreSettings(
    changes: wireList(json["changes"], 8192, (item) => LinkSettingChange.fromJson(wireObject(item))),
    rejected: wireList(json["rejected"], 8192, (item) => LinkRestoreRejected.fromJson(wireObject(item))),
  );
  Map<String, Object?> toJson() => {
    "changes": changes.map((item) => item.toJson()).toList(),
    "rejected": rejected.map((item) => item.toJson()).toList(),
  };
}

final class LinkRestoreDeck {
  final bool change;
  final List<LinkDeckProblem> problems;
  const LinkRestoreDeck({required this.change, required this.problems});
  factory LinkRestoreDeck.fromJson(Map<String, Object?> json) => LinkRestoreDeck(
    change: wireBool(json["change"]),
    problems: wireList(json["problems"], 128, (item) => LinkDeckProblem.fromJson(wireObject(item))),
  );
  Map<String, Object?> toJson() => {
    "change": change,
    "problems": problems.map((item) => item.toJson()).toList(),
  };
}

final class LinkMissingPlugin {
  final String id;
  final String version;
  final bool offer;
  const LinkMissingPlugin({required this.id, required this.version, required this.offer});
  factory LinkMissingPlugin.fromJson(Map<String, Object?> json) => LinkMissingPlugin(
    id: wireString(json["id"], pattern: r'^[a-z][a-z0-9-]{0,63}$'),
    version: wireString(json["version"], maxBytes: 64),
    offer: wireBool(json["offer"]),
  );
  Map<String, Object?> toJson() => {
    "id": id,
    "version": version,
    "offer": offer,
  };
}

final class LinkRestorePlugins {
  final List<LinkMissingPlugin> missing;
  final List<String> installed;
  const LinkRestorePlugins({required this.missing, required this.installed});
  factory LinkRestorePlugins.fromJson(Map<String, Object?> json) => LinkRestorePlugins(
    missing: wireList(json["missing"], 256, (item) => LinkMissingPlugin.fromJson(wireObject(item))),
    installed: wireList(json["installed"], 256, (item) => wireString(item, pattern: r'^[a-z][a-z0-9-]{0,63}$')),
  );
  Map<String, Object?> toJson() => {
    "missing": missing.map((item) => item.toJson()).toList(),
    "installed": installed,
  };
}

final class LinkRestorePlan {
  final String planId;
  final LinkRestoreSettings settings;
  final LinkRestoreDeck deck;
  final LinkRestorePlugins plugins;
  const LinkRestorePlan({required this.planId, required this.settings, required this.deck, required this.plugins});
  factory LinkRestorePlan.fromJson(Map<String, Object?> json) => LinkRestorePlan(
    planId: wireString(json["planId"], pattern: r'^[a-f0-9]{64}$'),
    settings: LinkRestoreSettings.fromJson(wireObject(json["settings"])),
    deck: LinkRestoreDeck.fromJson(wireObject(json["deck"])),
    plugins: LinkRestorePlugins.fromJson(wireObject(json["plugins"])),
  );
  Map<String, Object?> toJson() => {
    "planId": planId,
    "settings": settings.toJson(),
    "deck": deck.toJson(),
    "plugins": plugins.toJson(),
  };
}

final class LinkDiagnostics {
  final int generatedAt;
  final Map<String, Object?> app;
  final Map<String, Object?> device;
  final List<Map<String, Object?>> modules;
  final Map<String, Object?> link;
  final List<Map<String, Object?>> plugins;
  final Map<String, Object?> overrides;
  final Map<String, Object?> crashes;
  final LinkStorageSpace storage;
  final Map<String, Object?> update;
  final List<Map<String, Object?>>? logs;
  const LinkDiagnostics({required this.generatedAt, required this.app, required this.device, required this.modules, required this.link, required this.plugins, required this.overrides, required this.crashes, required this.storage, required this.update, this.logs});
  factory LinkDiagnostics.fromJson(Map<String, Object?> json) => LinkDiagnostics(
    generatedAt: wireInt(json["generatedAt"], 0),
    app: wireObject(json["app"]),
    device: wireObject(json["device"]),
    modules: wireList(json["modules"], 32, (item) => wireObject(item)),
    link: wireObject(json["link"]),
    plugins: wireList(json["plugins"], 512, (item) => wireObject(item)),
    overrides: wireObject(json["overrides"]),
    crashes: wireObject(json["crashes"]),
    storage: LinkStorageSpace.fromJson(wireObject(json["storage"])),
    update: wireObject(json["update"]),
    logs: json.containsKey("logs") ? wireList(json["logs"], 500, (item) => wireObject(item)) : null,
  );
  Map<String, Object?> toJson() => {
    "generatedAt": generatedAt,
    "app": app,
    "device": device,
    "modules": modules,
    "link": link,
    "plugins": plugins,
    "overrides": overrides,
    "crashes": crashes,
    "storage": storage.toJson(),
    "update": update,
    if (logs != null) "logs": logs,
  };
}
