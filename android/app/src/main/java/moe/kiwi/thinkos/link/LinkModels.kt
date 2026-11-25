package moe.kiwi.thinkos.link

import org.json.JSONArray
import org.json.JSONObject

internal object LinkLimits {
    const val headerBytes = 16384
    const val jsonBytes = 65536
    const val connections = 8
    const val requestsPerSecond = 20
    const val requestBurst = 40
    const val pairRequestsPerSecond = 2
    const val readMs = 5000
    const val idleMs = 15000
    const val requestsPerConnection = 100
    const val webSocketsPerClient = 4
    const val frameBytes = 65536
    const val eventsPerSecond = 10
    const val queueBytes = 262144
    const val ticketMs = 30000
    const val pingMs = 20000
    const val pongTimeoutMs = 40000
    const val clients = 8
    const val windowMs = 120000
    const val confirmMs = 60000
    const val attempts = 5
    const val lockMs = 600000
    const val artBytes = 524288
    const val chunkBytes = 4194304
    const val activeTransfers = 2
    const val albumItems = 300
    const val libraryPage = 200
}

internal data class LinkDeckRoles(
    val `home`: String? = null,
    val `ambient`: String? = null,
    val `sleep`: String? = null,
) {
    companion object {
        fun fromJson(json: JSONObject) = LinkDeckRoles(
            `home` = if (json.has("home")) wireString(json.get("home"), minimum = 1, maxBytes = 255) else null,
            `ambient` = if (json.has("ambient")) wireString(json.get("ambient"), minimum = 1, maxBytes = 255) else null,
            `sleep` = if (json.has("sleep")) wireString(json.get("sleep"), minimum = 1, maxBytes = 255) else null,
        )
    }
    fun toJson() = JSONObject().apply {
        if (this@LinkDeckRoles.`home` != null) put("home", this@LinkDeckRoles.`home`)
        if (this@LinkDeckRoles.`ambient` != null) put("ambient", this@LinkDeckRoles.`ambient`)
        if (this@LinkDeckRoles.`sleep` != null) put("sleep", this@LinkDeckRoles.`sleep`)
    }
}

internal data class LinkDeckConfig(
    val `order`: List<String>? = null,
    val `hidden`: List<String>? = null,
    val `roles`: LinkDeckRoles? = null,
) {
    companion object {
        fun fromJson(json: JSONObject) = LinkDeckConfig(
            `order` = if (json.has("order")) wireList(json.get("order"), 64) { item -> wireString(item, minimum = 1, maxBytes = 255) } else null,
            `hidden` = if (json.has("hidden")) wireList(json.get("hidden"), 64) { item -> wireString(item, minimum = 1, maxBytes = 255) } else null,
            `roles` = if (json.has("roles")) LinkDeckRoles.fromJson(wireObject(json.get("roles"))) else null,
        )
    }
    fun toJson() = JSONObject().apply {
        if (this@LinkDeckConfig.`order` != null) put("order", JSONArray().apply { this@LinkDeckConfig.`order`.forEach { item -> put(item) } })
        if (this@LinkDeckConfig.`hidden` != null) put("hidden", JSONArray().apply { this@LinkDeckConfig.`hidden`.forEach { item -> put(item) } })
        if (this@LinkDeckConfig.`roles` != null) put("roles", this@LinkDeckConfig.`roles`.toJson())
    }
}

internal data class LinkApk(
    val `version`: String,
    val `code`: Long,
) {
    companion object {
        fun fromJson(json: JSONObject) = LinkApk(
            `version` = wireString(json.get("version"), minimum = 1),
            `code` = wireInt(json.get("code"), 0),
        )
    }
    fun toJson() = JSONObject().apply {
        put("version", this@LinkApk.`version`)
        put("code", this@LinkApk.`code`)
    }
}

internal data class LinkPairingInfo(
    val `open`: Boolean,
    val `methods`: List<String>,
) {
    companion object {
        fun fromJson(json: JSONObject) = LinkPairingInfo(
            `open` = wireBool(json.get("open")),
            `methods` = wireList(json.get("methods"), null) { item -> wireString(item, minimum = 1) },
        )
    }
    fun toJson() = JSONObject().apply {
        put("open", this@LinkPairingInfo.`open`)
        put("methods", JSONArray().apply { this@LinkPairingInfo.`methods`.forEach { item -> put(item) } })
    }
}

internal data class LinkHello(
    val `proto`: Long,
    val `protoMin`: Long,
    val `deviceId`: String,
    val `name`: String,
    val `model`: String,
    val `apk`: LinkApk,
    val `api`: Long,
    val `pairing`: LinkPairingInfo,
) {
    companion object {
        fun fromJson(json: JSONObject) = LinkHello(
            `proto` = wireInt(json.get("proto"), 1),
            `protoMin` = wireInt(json.get("protoMin"), 1),
            `deviceId` = wireString(json.get("deviceId"), pattern = "^[a-f0-9]{32}\$"),
            `name` = wireString(json.get("name"), minimum = 1, maxBytes = 63),
            `model` = wireString(json.get("model"), minimum = 1),
            `apk` = LinkApk.fromJson(wireObject(json.get("apk"))),
            `api` = wireInt(json.get("api"), 1),
            `pairing` = LinkPairingInfo.fromJson(wireObject(json.get("pairing"))),
        )
    }
    fun toJson() = JSONObject().apply {
        put("proto", this@LinkHello.`proto`)
        put("protoMin", this@LinkHello.`protoMin`)
        put("deviceId", this@LinkHello.`deviceId`)
        put("name", this@LinkHello.`name`)
        put("model", this@LinkHello.`model`)
        put("apk", this@LinkHello.`apk`.toJson())
        put("api", this@LinkHello.`api`)
        put("pairing", this@LinkHello.`pairing`.toJson())
    }
}

internal data class LinkQrRequest(
    val `clientId`: String,
    val `name`: String,
    val `platform`: String,
    val `secret`: String,
) {
    companion object {
        fun fromJson(json: JSONObject) = LinkQrRequest(
            `clientId` = wireString(json.get("clientId"), pattern = "^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\$"),
            `name` = wireString(json.get("name"), minimum = 1, maxBytes = 64, pattern = "^[^\\u0000-\\u001f\\u007f-\\u009f]+\$"),
            `platform` = wireString(json.get("platform"), allowed = setOf("ios", "android", "macos", "windows", "linux")),
            `secret` = wireString(json.get("secret"), pattern = "^[A-Za-z0-9_-]{21}[AQgw]\$"),
        )
    }
    fun toJson() = JSONObject().apply {
        put("clientId", this@LinkQrRequest.`clientId`)
        put("name", this@LinkQrRequest.`name`)
        put("platform", this@LinkQrRequest.`platform`)
        put("secret", this@LinkQrRequest.`secret`)
    }
}

internal data class LinkSasStart(
    val `clientId`: String,
    val `name`: String,
    val `platform`: String,
    val `commit`: String,
) {
    companion object {
        fun fromJson(json: JSONObject) = LinkSasStart(
            `clientId` = wireString(json.get("clientId"), pattern = "^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\$"),
            `name` = wireString(json.get("name"), minimum = 1, maxBytes = 64, pattern = "^[^\\u0000-\\u001f\\u007f-\\u009f]+\$"),
            `platform` = wireString(json.get("platform"), allowed = setOf("ios", "android", "macos", "windows", "linux")),
            `commit` = wireString(json.get("commit"), pattern = "^[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]\$"),
        )
    }
    fun toJson() = JSONObject().apply {
        put("clientId", this@LinkSasStart.`clientId`)
        put("name", this@LinkSasStart.`name`)
        put("platform", this@LinkSasStart.`platform`)
        put("commit", this@LinkSasStart.`commit`)
    }
}

internal data class LinkSasChallenge(
    val `pairingId`: String,
    val `nd`: String,
) {
    companion object {
        fun fromJson(json: JSONObject) = LinkSasChallenge(
            `pairingId` = wireString(json.get("pairingId"), minimum = 1),
            `nd` = wireString(json.get("nd"), pattern = "^[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]\$"),
        )
    }
    fun toJson() = JSONObject().apply {
        put("pairingId", this@LinkSasChallenge.`pairingId`)
        put("nd", this@LinkSasChallenge.`nd`)
    }
}

internal data class LinkSasReveal(
    val `pairingId`: String,
    val `nc`: String,
) {
    companion object {
        fun fromJson(json: JSONObject) = LinkSasReveal(
            `pairingId` = wireString(json.get("pairingId"), minimum = 1),
            `nc` = wireString(json.get("nc"), pattern = "^[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]\$"),
        )
    }
    fun toJson() = JSONObject().apply {
        put("pairingId", this@LinkSasReveal.`pairingId`)
        put("nc", this@LinkSasReveal.`nc`)
    }
}

internal data class LinkPairingRef(
    val `pairingId`: String,
) {
    companion object {
        fun fromJson(json: JSONObject) = LinkPairingRef(
            `pairingId` = wireString(json.get("pairingId"), minimum = 1),
        )
    }
    fun toJson() = JSONObject().apply {
        put("pairingId", this@LinkPairingRef.`pairingId`)
    }
}

internal data class LinkPairResult(
    val `deviceId`: String,
    val `name`: String,
    val `token`: String,
    val `role`: String,
) {
    companion object {
        fun fromJson(json: JSONObject) = LinkPairResult(
            `deviceId` = wireString(json.get("deviceId"), pattern = "^[a-f0-9]{32}\$"),
            `name` = wireString(json.get("name"), minimum = 1, maxBytes = 63),
            `token` = wireString(json.get("token"), pattern = "^[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]\$"),
            `role` = wireString(json.get("role"), allowed = setOf("owner", "control")),
        )
    }
    fun toJson() = JSONObject().apply {
        put("deviceId", this@LinkPairResult.`deviceId`)
        put("name", this@LinkPairResult.`name`)
        put("token", this@LinkPairResult.`token`)
        put("role", this@LinkPairResult.`role`)
    }
}

internal data class LinkScreen(
    val `w`: Long,
    val `h`: Long,
    val `dpi`: Long,
) {
    companion object {
        fun fromJson(json: JSONObject) = LinkScreen(
            `w` = wireInt(json.get("w"), 1),
            `h` = wireInt(json.get("h"), 1),
            `dpi` = wireInt(json.get("dpi"), 1),
        )
    }
    fun toJson() = JSONObject().apply {
        put("w", this@LinkScreen.`w`)
        put("h", this@LinkScreen.`h`)
        put("dpi", this@LinkScreen.`dpi`)
    }
}

internal data class LinkModule(
    val `id`: String,
    val `version`: String,
) {
    companion object {
        fun fromJson(json: JSONObject) = LinkModule(
            `id` = wireString(json.get("id"), minimum = 1),
            `version` = wireString(json.get("version")),
        )
    }
    fun toJson() = JSONObject().apply {
        put("id", this@LinkModule.`id`)
        put("version", this@LinkModule.`version`)
    }
}

internal data class LinkDevice(
    val `deviceId`: String,
    val `name`: String,
    val `model`: String,
    val `apk`: LinkApk,
    val `api`: Long,
    val `screen`: LinkScreen,
    val `modules`: List<LinkModule>,
    val `features`: List<String>,
    val `commands`: List<String>,
) {
    companion object {
        fun fromJson(json: JSONObject) = LinkDevice(
            `deviceId` = wireString(json.get("deviceId"), pattern = "^[a-f0-9]{32}\$"),
            `name` = wireString(json.get("name"), minimum = 1, maxBytes = 63),
            `model` = wireString(json.get("model"), minimum = 1),
            `apk` = LinkApk.fromJson(wireObject(json.get("apk"))),
            `api` = wireInt(json.get("api"), 1),
            `screen` = LinkScreen.fromJson(wireObject(json.get("screen"))),
            `modules` = wireList(json.get("modules"), null) { item -> LinkModule.fromJson(wireObject(item)) },
            `features` = wireList(json.get("features"), null) { item -> wireString(item, minimum = 1) },
            `commands` = wireList(json.get("commands"), null) { item -> wireString(item, minimum = 1) },
        )
    }
    fun toJson() = JSONObject().apply {
        put("deviceId", this@LinkDevice.`deviceId`)
        put("name", this@LinkDevice.`name`)
        put("model", this@LinkDevice.`model`)
        put("apk", this@LinkDevice.`apk`.toJson())
        put("api", this@LinkDevice.`api`)
        put("screen", this@LinkDevice.`screen`.toJson())
        put("modules", JSONArray().apply { this@LinkDevice.`modules`.forEach { item -> put(item.toJson()) } })
        put("features", JSONArray().apply { this@LinkDevice.`features`.forEach { item -> put(item) } })
        put("commands", JSONArray().apply { this@LinkDevice.`commands`.forEach { item -> put(item) } })
    }
}

internal data class LinkVolume(
    val `level`: Long,
    val `muted`: Boolean,
) {
    companion object {
        fun fromJson(json: JSONObject) = LinkVolume(
            `level` = wireInt(json.get("level"), 0, 100),
            `muted` = wireBool(json.get("muted")),
        )
    }
    fun toJson() = JSONObject().apply {
        put("level", this@LinkVolume.`level`)
        put("muted", this@LinkVolume.`muted`)
    }
}

internal data class LinkBrightness(
    val `level`: Long,
) {
    companion object {
        fun fromJson(json: JSONObject) = LinkBrightness(
            `level` = wireInt(json.get("level"), 0, 100),
        )
    }
    fun toJson() = JSONObject().apply {
        put("level", this@LinkBrightness.`level`)
    }
}

internal data class LinkMedia(
    val `state`: String,
    val `kind`: String,
    val `title`: String,
    val `artist`: String,
    val `album`: String,
    val `artRev`: Long?,
    val `positionMs`: Long,
    val `durationMs`: Long,
    val `live`: Boolean,
    val `queueIndex`: Long,
    val `queueLength`: Long,
) {
    companion object {
        fun fromJson(json: JSONObject) = LinkMedia(
            `state` = wireString(json.get("state"), allowed = setOf("idle", "buffering", "playing", "paused", "error")),
            `kind` = wireString(json.get("kind")),
            `title` = wireString(json.get("title"), maxBytes = 240),
            `artist` = wireString(json.get("artist"), maxBytes = 240),
            `album` = wireString(json.get("album"), maxBytes = 240),
            `artRev` = wireNullable(json.get("artRev")) { item -> wireInt(item, 0) },
            `positionMs` = wireInt(json.get("positionMs"), 0),
            `durationMs` = wireInt(json.get("durationMs"), 0),
            `live` = wireBool(json.get("live")),
            `queueIndex` = wireInt(json.get("queueIndex"), 0),
            `queueLength` = wireInt(json.get("queueLength"), 0),
        )
    }
    fun toJson() = JSONObject().apply {
        put("state", this@LinkMedia.`state`)
        put("kind", this@LinkMedia.`kind`)
        put("title", this@LinkMedia.`title`)
        put("artist", this@LinkMedia.`artist`)
        put("album", this@LinkMedia.`album`)
        put("artRev", this@LinkMedia.`artRev` ?: JSONObject.NULL)
        put("positionMs", this@LinkMedia.`positionMs`)
        put("durationMs", this@LinkMedia.`durationMs`)
        put("live", this@LinkMedia.`live`)
        put("queueIndex", this@LinkMedia.`queueIndex`)
        put("queueLength", this@LinkMedia.`queueLength`)
    }
}

internal data class LinkConnectionCount(
    val `connected`: Long,
) {
    companion object {
        fun fromJson(json: JSONObject) = LinkConnectionCount(
            `connected` = wireInt(json.get("connected"), 0),
        )
    }
    fun toJson() = JSONObject().apply {
        put("connected", this@LinkConnectionCount.`connected`)
    }
}

internal data class LinkState(
    val `rev`: Long,
    val `attention`: String,
    val `mode`: String,
    val `theme`: String,
    val `page`: String,
    val `volume`: LinkVolume,
    val `brightness`: LinkBrightness,
    val `media`: LinkMedia?,
    val `clients`: LinkConnectionCount,
    val `storage`: LinkStorageSpace? = null,
) {
    companion object {
        fun fromJson(json: JSONObject) = LinkState(
            `rev` = wireInt(json.get("rev"), 0),
            `attention` = wireString(json.get("attention"), allowed = setOf("ASLEEP", "AMBIENT", "AWAKE", "ENGAGED")),
            `mode` = wireString(json.get("mode"), allowed = setOf("day", "redshift", "sleep")),
            `theme` = wireString(json.get("theme"), allowed = setOf("LIGHT", "DARK")),
            `page` = wireString(json.get("page")),
            `volume` = LinkVolume.fromJson(wireObject(json.get("volume"))),
            `brightness` = LinkBrightness.fromJson(wireObject(json.get("brightness"))),
            `media` = wireNullable(json.get("media")) { item -> LinkMedia.fromJson(wireObject(item)) },
            `clients` = LinkConnectionCount.fromJson(wireObject(json.get("clients"))),
            `storage` = if (json.has("storage")) LinkStorageSpace.fromJson(wireObject(json.get("storage"))) else null,
        )
    }
    fun toJson() = JSONObject().apply {
        put("rev", this@LinkState.`rev`)
        put("attention", this@LinkState.`attention`)
        put("mode", this@LinkState.`mode`)
        put("theme", this@LinkState.`theme`)
        put("page", this@LinkState.`page`)
        put("volume", this@LinkState.`volume`.toJson())
        put("brightness", this@LinkState.`brightness`.toJson())
        put("media", this@LinkState.`media`?.toJson() ?: JSONObject.NULL)
        put("clients", this@LinkState.`clients`.toJson())
        if (this@LinkState.`storage` != null) put("storage", this@LinkState.`storage`.toJson())
    }
}

internal data class LinkCommand(
    val `target`: String,
    val `args`: JSONObject,
) {
    companion object {
        fun fromJson(json: JSONObject) = LinkCommand(
            `target` = wireString(json.get("target"), minimum = 1),
            `args` = wireObject(json.get("args")),
        )
    }
    fun toJson() = JSONObject().apply {
        put("target", this@LinkCommand.`target`)
        put("args", this@LinkCommand.`args`)
    }
}

internal data class LinkCommandResult(
    val `ok`: Boolean,
    val `result`: Any? = null,
) {
    companion object {
        fun fromJson(json: JSONObject) = LinkCommandResult(
            `ok` = wireBool(json.get("ok")),
            `result` = if (json.has("result")) json.get("result") else null,
        )
    }
    fun toJson() = JSONObject().apply {
        put("ok", this@LinkCommandResult.`ok`)
        if (this@LinkCommandResult.`result` != null) put("result", this@LinkCommandResult.`result`)
    }
}

internal data class LinkTicket(
    val `ticket`: String,
    val `expiresInMs`: Long,
) {
    companion object {
        fun fromJson(json: JSONObject) = LinkTicket(
            `ticket` = wireString(json.get("ticket"), minimum = 1),
            `expiresInMs` = wireInt(json.get("expiresInMs"), 1),
        )
    }
    fun toJson() = JSONObject().apply {
        put("ticket", this@LinkTicket.`ticket`)
        put("expiresInMs", this@LinkTicket.`expiresInMs`)
    }
}

internal data class LinkClient(
    val `clientId`: String,
    val `name`: String,
    val `platform`: String,
    val `role`: String,
    val `createdAt`: Long,
    val `lastSeenAt`: Long,
    val `self`: Boolean,
) {
    companion object {
        fun fromJson(json: JSONObject) = LinkClient(
            `clientId` = wireString(json.get("clientId"), pattern = "^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\$"),
            `name` = wireString(json.get("name"), minimum = 1, maxBytes = 64, pattern = "^[^\\u0000-\\u001f\\u007f-\\u009f]+\$"),
            `platform` = wireString(json.get("platform"), allowed = setOf("ios", "android", "macos", "windows", "linux", "web")),
            `role` = wireString(json.get("role"), allowed = setOf("owner", "control")),
            `createdAt` = wireInt(json.get("createdAt"), 0),
            `lastSeenAt` = wireInt(json.get("lastSeenAt"), 0),
            `self` = wireBool(json.get("self")),
        )
    }
    fun toJson() = JSONObject().apply {
        put("clientId", this@LinkClient.`clientId`)
        put("name", this@LinkClient.`name`)
        put("platform", this@LinkClient.`platform`)
        put("role", this@LinkClient.`role`)
        put("createdAt", this@LinkClient.`createdAt`)
        put("lastSeenAt", this@LinkClient.`lastSeenAt`)
        put("self", this@LinkClient.`self`)
    }
}

internal data class LinkClients(
    val `clients`: List<LinkClient>,
) {
    companion object {
        fun fromJson(json: JSONObject) = LinkClients(
            `clients` = wireList(json.get("clients"), 8) { item -> LinkClient.fromJson(wireObject(item)) },
        )
    }
    fun toJson() = JSONObject().apply {
        put("clients", JSONArray().apply { this@LinkClients.`clients`.forEach { item -> put(item.toJson()) } })
    }
}

internal data class LinkSettingIssue(
    val `key`: String,
    val `reason`: String,
) {
    companion object {
        fun fromJson(json: JSONObject) = LinkSettingIssue(
            `key` = wireString(json.get("key")),
            `reason` = wireString(json.get("reason")),
        )
    }
    fun toJson() = JSONObject().apply {
        put("key", this@LinkSettingIssue.`key`)
        put("reason", this@LinkSettingIssue.`reason`)
    }
}

internal data class LinkSettingsScope(
    val `scope`: String,
    val `name`: String,
    val `count`: Long,
) {
    companion object {
        fun fromJson(json: JSONObject) = LinkSettingsScope(
            `scope` = wireString(json.get("scope")),
            `name` = wireString(json.get("name")),
            `count` = wireInt(json.get("count"), 0),
        )
    }
    fun toJson() = JSONObject().apply {
        put("scope", this@LinkSettingsScope.`scope`)
        put("name", this@LinkSettingsScope.`name`)
        put("count", this@LinkSettingsScope.`count`)
    }
}

internal data class LinkSettingsList(
    val `scopes`: List<LinkSettingsScope>,
) {
    companion object {
        fun fromJson(json: JSONObject) = LinkSettingsList(
            `scopes` = wireList(json.get("scopes"), null) { item -> LinkSettingsScope.fromJson(wireObject(item)) },
        )
    }
    fun toJson() = JSONObject().apply {
        put("scopes", JSONArray().apply { this@LinkSettingsList.`scopes`.forEach { item -> put(item.toJson()) } })
    }
}

internal data class LinkSettingsPage(
    val `scope`: String,
    val `name`: String,
    val `rev`: String,
    val `sections`: List<JSONObject>? = null,
    val `fields`: List<JSONObject>,
) {
    companion object {
        fun fromJson(json: JSONObject) = LinkSettingsPage(
            `scope` = wireString(json.get("scope")),
            `name` = wireString(json.get("name")),
            `rev` = wireString(json.get("rev"), minimum = 1, maxBytes = 64),
            `sections` = if (json.has("sections")) wireList(json.get("sections"), null) { item -> wireObject(item) } else null,
            `fields` = wireList(json.get("fields"), null) { item -> wireObject(item) },
        )
    }
    fun toJson() = JSONObject().apply {
        put("scope", this@LinkSettingsPage.`scope`)
        put("name", this@LinkSettingsPage.`name`)
        put("rev", this@LinkSettingsPage.`rev`)
        if (this@LinkSettingsPage.`sections` != null) put("sections", JSONArray().apply { this@LinkSettingsPage.`sections`.forEach { item -> put(item) } })
        put("fields", JSONArray().apply { this@LinkSettingsPage.`fields`.forEach { item -> put(item) } })
    }
}

internal data class LinkSettingsPatch(
    val `values`: JSONObject,
) {
    companion object {
        fun fromJson(json: JSONObject) = LinkSettingsPatch(
            `values` = wireObject(json.get("values")),
        )
    }
    fun toJson() = JSONObject().apply {
        put("values", this@LinkSettingsPatch.`values`)
    }
}

internal data class LinkSettingsReset(
    val `keys`: List<String>? = null,
) {
    companion object {
        fun fromJson(json: JSONObject) = LinkSettingsReset(
            `keys` = if (json.has("keys")) wireList(json.get("keys"), null) { item -> wireString(item) } else null,
        )
    }
    fun toJson() = JSONObject().apply {
        if (this@LinkSettingsReset.`keys` != null) put("keys", JSONArray().apply { this@LinkSettingsReset.`keys`.forEach { item -> put(item) } })
    }
}

internal data class LinkSettingsEvent(
    val `type`: String,
    val `scope`: String,
    val `rev`: String,
) {
    companion object {
        fun fromJson(json: JSONObject) = LinkSettingsEvent(
            `type` = wireString(json.get("type"), allowed = setOf("settings")),
            `scope` = wireString(json.get("scope")),
            `rev` = wireString(json.get("rev"), minimum = 1, maxBytes = 64),
        )
    }
    fun toJson() = JSONObject().apply {
        put("type", this@LinkSettingsEvent.`type`)
        put("scope", this@LinkSettingsEvent.`scope`)
        put("rev", this@LinkSettingsEvent.`rev`)
    }
}

internal data class LinkLocationQuery(
    val `query`: String,
) {
    companion object {
        fun fromJson(json: JSONObject) = LinkLocationQuery(
            `query` = wireString(json.get("query"), minimum = 1, maxBytes = 80),
        )
    }
    fun toJson() = JSONObject().apply {
        put("query", this@LinkLocationQuery.`query`)
    }
}

internal data class LinkPlaceOption(
    val `id`: String,
    val `name`: String,
    val `detail`: String? = null,
) {
    companion object {
        fun fromJson(json: JSONObject) = LinkPlaceOption(
            `id` = wireString(json.get("id")),
            `name` = wireString(json.get("name")),
            `detail` = if (json.has("detail")) wireString(json.get("detail")) else null,
        )
    }
    fun toJson() = JSONObject().apply {
        put("id", this@LinkPlaceOption.`id`)
        put("name", this@LinkPlaceOption.`name`)
        if (this@LinkPlaceOption.`detail` != null) put("detail", this@LinkPlaceOption.`detail`)
    }
}

internal data class LinkPlaceResults(
    val `items`: List<LinkPlaceOption>,
    val `offline`: Boolean,
) {
    companion object {
        fun fromJson(json: JSONObject) = LinkPlaceResults(
            `items` = wireList(json.get("items"), 20) { item -> LinkPlaceOption.fromJson(wireObject(item)) },
            `offline` = wireBool(json.get("offline")),
        )
    }
    fun toJson() = JSONObject().apply {
        put("items", JSONArray().apply { this@LinkPlaceResults.`items`.forEach { item -> put(item.toJson()) } })
        put("offline", this@LinkPlaceResults.`offline`)
    }
}

internal data class LinkPlaceSelection(
    val `placeId`: String? = null,
    val `manual`: JSONObject? = null,
) {
    companion object {
        fun fromJson(json: JSONObject) = LinkPlaceSelection(
            `placeId` = if (json.has("placeId")) wireString(json.get("placeId")) else null,
            `manual` = if (json.has("manual")) wireObject(json.get("manual")) else null,
        )
    }
    fun toJson() = JSONObject().apply {
        if (this@LinkPlaceSelection.`placeId` != null) put("placeId", this@LinkPlaceSelection.`placeId`)
        if (this@LinkPlaceSelection.`manual` != null) put("manual", this@LinkPlaceSelection.`manual`)
    }
}

internal data class LinkSettingsRevision(
    val `rev`: String,
) {
    companion object {
        fun fromJson(json: JSONObject) = LinkSettingsRevision(
            `rev` = wireString(json.get("rev"), minimum = 1, maxBytes = 64),
        )
    }
    fun toJson() = JSONObject().apply {
        put("rev", this@LinkSettingsRevision.`rev`)
    }
}

internal data class LinkSettingOption(
    val `value`: String,
    val `label`: String,
    val `detail`: String? = null,
) {
    companion object {
        fun fromJson(json: JSONObject) = LinkSettingOption(
            `value` = wireString(json.get("value")),
            `label` = wireString(json.get("label")),
            `detail` = if (json.has("detail")) wireString(json.get("detail")) else null,
        )
    }
    fun toJson() = JSONObject().apply {
        put("value", this@LinkSettingOption.`value`)
        put("label", this@LinkSettingOption.`label`)
        if (this@LinkSettingOption.`detail` != null) put("detail", this@LinkSettingOption.`detail`)
    }
}

internal data class LinkSettingChoices(
    val `items`: List<LinkSettingOption>,
) {
    companion object {
        fun fromJson(json: JSONObject) = LinkSettingChoices(
            `items` = wireList(json.get("items"), null) { item -> LinkSettingOption.fromJson(wireObject(item)) },
        )
    }
    fun toJson() = JSONObject().apply {
        put("items", JSONArray().apply { this@LinkSettingChoices.`items`.forEach { item -> put(item.toJson()) } })
    }
}

internal data class LinkDeckDefaults(
    val `order`: List<String>,
    val `roles`: LinkDeckRoles,
) {
    companion object {
        fun fromJson(json: JSONObject) = LinkDeckDefaults(
            `order` = wireList(json.get("order"), null) { item -> wireString(item, minimum = 1, maxBytes = 255) },
            `roles` = LinkDeckRoles.fromJson(wireObject(json.get("roles"))),
        )
    }
    fun toJson() = JSONObject().apply {
        put("order", JSONArray().apply { this@LinkDeckDefaults.`order`.forEach { item -> put(item) } })
        put("roles", this@LinkDeckDefaults.`roles`.toJson())
    }
}

internal data class LinkDeckPage(
    val `key`: String,
    val `plugin`: String,
    val `title`: String,
    val `roles`: List<String>,
    val `inDeck`: Boolean,
) {
    companion object {
        fun fromJson(json: JSONObject) = LinkDeckPage(
            `key` = wireString(json.get("key"), minimum = 1, maxBytes = 255),
            `plugin` = wireString(json.get("plugin"), minimum = 1),
            `title` = wireString(json.get("title")),
            `roles` = wireList(json.get("roles"), null) { item -> wireString(item, minimum = 1) },
            `inDeck` = wireBool(json.get("inDeck")),
        )
    }
    fun toJson() = JSONObject().apply {
        put("key", this@LinkDeckPage.`key`)
        put("plugin", this@LinkDeckPage.`plugin`)
        put("title", this@LinkDeckPage.`title`)
        put("roles", JSONArray().apply { this@LinkDeckPage.`roles`.forEach { item -> put(item) } })
        put("inDeck", this@LinkDeckPage.`inDeck`)
    }
}

internal data class LinkDeckDescription(
    val `rev`: String,
    val `order`: List<String>,
    val `hidden`: List<String>,
    val `roles`: LinkDeckRoles,
    val `defaults`: LinkDeckDefaults,
    val `pages`: List<LinkDeckPage>,
) {
    companion object {
        fun fromJson(json: JSONObject) = LinkDeckDescription(
            `rev` = wireString(json.get("rev"), minimum = 1, maxBytes = 64),
            `order` = wireList(json.get("order"), null) { item -> wireString(item, minimum = 1, maxBytes = 255) },
            `hidden` = wireList(json.get("hidden"), null) { item -> wireString(item, minimum = 1, maxBytes = 255) },
            `roles` = LinkDeckRoles.fromJson(wireObject(json.get("roles"))),
            `defaults` = LinkDeckDefaults.fromJson(wireObject(json.get("defaults"))),
            `pages` = wireList(json.get("pages"), null) { item -> LinkDeckPage.fromJson(wireObject(item)) },
        )
    }
    fun toJson() = JSONObject().apply {
        put("rev", this@LinkDeckDescription.`rev`)
        put("order", JSONArray().apply { this@LinkDeckDescription.`order`.forEach { item -> put(item) } })
        put("hidden", JSONArray().apply { this@LinkDeckDescription.`hidden`.forEach { item -> put(item) } })
        put("roles", this@LinkDeckDescription.`roles`.toJson())
        put("defaults", this@LinkDeckDescription.`defaults`.toJson())
        put("pages", JSONArray().apply { this@LinkDeckDescription.`pages`.forEach { item -> put(item.toJson()) } })
    }
}

internal data class LinkDeckProblem(
    val `key`: String? = null,
    val `reason`: String,
) {
    companion object {
        fun fromJson(json: JSONObject) = LinkDeckProblem(
            `key` = if (json.has("key")) wireString(json.get("key")) else null,
            `reason` = wireString(json.get("reason"), allowed = setOf("unknown_page", "not_navigable", "role_not_declared", "home_hidden", "duplicate")),
        )
    }
    fun toJson() = JSONObject().apply {
        if (this@LinkDeckProblem.`key` != null) put("key", this@LinkDeckProblem.`key`)
        put("reason", this@LinkDeckProblem.`reason`)
    }
}

internal data class LinkDeckEvent(
    val `type`: String,
    val `rev`: String,
) {
    companion object {
        fun fromJson(json: JSONObject) = LinkDeckEvent(
            `type` = wireString(json.get("type"), allowed = setOf("deck")),
            `rev` = wireString(json.get("rev"), minimum = 1, maxBytes = 64),
        )
    }
    fun toJson() = JSONObject().apply {
        put("type", this@LinkDeckEvent.`type`)
        put("rev", this@LinkDeckEvent.`rev`)
    }
}

internal data class LinkErrorDetail(
    val `code`: String,
    val `message`: String,
    val `retryAfterMs`: Long? = null,
    val `min`: Long? = null,
    val `max`: Long? = null,
    val `received`: Long? = null,
    val `rev`: String? = null,
    val `fields`: List<LinkSettingIssue>? = null,
    val `problems`: List<LinkDeckProblem>? = null,
) {
    companion object {
        fun fromJson(json: JSONObject) = LinkErrorDetail(
            `code` = wireString(json.get("code"), minimum = 1),
            `message` = wireString(json.get("message")),
            `retryAfterMs` = if (json.has("retryAfterMs")) wireInt(json.get("retryAfterMs"), 0) else null,
            `min` = if (json.has("min")) wireInt(json.get("min"), 0) else null,
            `max` = if (json.has("max")) wireInt(json.get("max"), 0) else null,
            `received` = if (json.has("received")) wireInt(json.get("received"), 0) else null,
            `rev` = if (json.has("rev")) wireString(json.get("rev"), minimum = 1, maxBytes = 64) else null,
            `fields` = if (json.has("fields")) wireList(json.get("fields"), null) { item -> LinkSettingIssue.fromJson(wireObject(item)) } else null,
            `problems` = if (json.has("problems")) wireList(json.get("problems"), null) { item -> LinkDeckProblem.fromJson(wireObject(item)) } else null,
        )
    }
    fun toJson() = JSONObject().apply {
        put("code", this@LinkErrorDetail.`code`)
        put("message", this@LinkErrorDetail.`message`)
        if (this@LinkErrorDetail.`retryAfterMs` != null) put("retryAfterMs", this@LinkErrorDetail.`retryAfterMs`)
        if (this@LinkErrorDetail.`min` != null) put("min", this@LinkErrorDetail.`min`)
        if (this@LinkErrorDetail.`max` != null) put("max", this@LinkErrorDetail.`max`)
        if (this@LinkErrorDetail.`received` != null) put("received", this@LinkErrorDetail.`received`)
        if (this@LinkErrorDetail.`rev` != null) put("rev", this@LinkErrorDetail.`rev`)
        if (this@LinkErrorDetail.`fields` != null) put("fields", JSONArray().apply { this@LinkErrorDetail.`fields`.forEach { item -> put(item.toJson()) } })
        if (this@LinkErrorDetail.`problems` != null) put("problems", JSONArray().apply { this@LinkErrorDetail.`problems`.forEach { item -> put(item.toJson()) } })
    }
}

internal data class LinkFailure(
    val `error`: LinkErrorDetail,
) {
    companion object {
        fun fromJson(json: JSONObject) = LinkFailure(
            `error` = LinkErrorDetail.fromJson(wireObject(json.get("error"))),
        )
    }
    fun toJson() = JSONObject().apply {
        put("error", this@LinkFailure.`error`.toJson())
    }
}

internal data class LinkStateEvent(
    val `type`: String,
    val `rev`: Long,
    val `state`: LinkState,
) {
    companion object {
        fun fromJson(json: JSONObject) = LinkStateEvent(
            `type` = wireString(json.get("type"), allowed = setOf("state")),
            `rev` = wireInt(json.get("rev"), 0),
            `state` = LinkState.fromJson(wireObject(json.get("state"))),
        )
    }
    fun toJson() = JSONObject().apply {
        put("type", this@LinkStateEvent.`type`)
        put("rev", this@LinkStateEvent.`rev`)
        put("state", this@LinkStateEvent.`state`.toJson())
    }
}

internal data class LinkPatchEvent(
    val `type`: String,
    val `rev`: Long,
    val `changed`: JSONObject,
) {
    companion object {
        fun fromJson(json: JSONObject) = LinkPatchEvent(
            `type` = wireString(json.get("type"), allowed = setOf("patch")),
            `rev` = wireInt(json.get("rev"), 0),
            `changed` = wireObject(json.get("changed")),
        )
    }
    fun toJson() = JSONObject().apply {
        put("type", this@LinkPatchEvent.`type`)
        put("rev", this@LinkPatchEvent.`rev`)
        put("changed", this@LinkPatchEvent.`changed`)
    }
}

internal data class LinkHeartbeat(
    val `type`: String,
) {
    companion object {
        fun fromJson(json: JSONObject) = LinkHeartbeat(
            `type` = wireString(json.get("type"), allowed = setOf("ping", "pong")),
        )
    }
    fun toJson() = JSONObject().apply {
        put("type", this@LinkHeartbeat.`type`)
    }
}

internal data class LinkStorageSpace(
    val `freeBytes`: Long,
    val `reserveBytes`: Long,
) {
    companion object {
        fun fromJson(json: JSONObject) = LinkStorageSpace(
            `freeBytes` = wireInt(json.get("freeBytes"), 0),
            `reserveBytes` = wireInt(json.get("reserveBytes"), 0),
        )
    }
    fun toJson() = JSONObject().apply {
        put("freeBytes", this@LinkStorageSpace.`freeBytes`)
        put("reserveBytes", this@LinkStorageSpace.`reserveBytes`)
    }
}

internal data class LinkRootUsage(
    val `bytes`: Long,
    val `files`: Long,
) {
    companion object {
        fun fromJson(json: JSONObject) = LinkRootUsage(
            `bytes` = wireInt(json.get("bytes"), 0),
            `files` = wireInt(json.get("files"), 0),
        )
    }
    fun toJson() = JSONObject().apply {
        put("bytes", this@LinkRootUsage.`bytes`)
        put("files", this@LinkRootUsage.`files`)
    }
}

internal data class LinkRootStats(
    val `pictures`: LinkRootUsage?,
    val `music`: LinkRootUsage?,
    val `movies`: LinkRootUsage?,
) {
    companion object {
        fun fromJson(json: JSONObject) = LinkRootStats(
            `pictures` = wireNullable(json.get("pictures")) { item -> LinkRootUsage.fromJson(wireObject(item)) },
            `music` = wireNullable(json.get("music")) { item -> LinkRootUsage.fromJson(wireObject(item)) },
            `movies` = wireNullable(json.get("movies")) { item -> LinkRootUsage.fromJson(wireObject(item)) },
        )
    }
    fun toJson() = JSONObject().apply {
        put("pictures", this@LinkRootStats.`pictures`?.toJson() ?: JSONObject.NULL)
        put("music", this@LinkRootStats.`music`?.toJson() ?: JSONObject.NULL)
        put("movies", this@LinkRootStats.`movies`?.toJson() ?: JSONObject.NULL)
    }
}

internal data class LinkStorage(
    val `freeBytes`: Long,
    val `reserveBytes`: Long,
    val `roots`: LinkRootStats,
) {
    companion object {
        fun fromJson(json: JSONObject) = LinkStorage(
            `freeBytes` = wireInt(json.get("freeBytes"), 0),
            `reserveBytes` = wireInt(json.get("reserveBytes"), 0),
            `roots` = LinkRootStats.fromJson(wireObject(json.get("roots"))),
        )
    }
    fun toJson() = JSONObject().apply {
        put("freeBytes", this@LinkStorage.`freeBytes`)
        put("reserveBytes", this@LinkStorage.`reserveBytes`)
        put("roots", this@LinkStorage.`roots`.toJson())
    }
}

internal data class LinkLibraryItem(
    val `path`: String,
    val `name`: String,
    val `kind`: String,
    val `size`: Long,
    val `modifiedAt`: Long,
    val `sha256`: String? = null,
    val `width`: Long? = null,
    val `height`: Long? = null,
    val `durationMs`: Long? = null,
    val `title`: String? = null,
    val `artist`: String? = null,
    val `album`: String? = null,
) {
    companion object {
        fun fromJson(json: JSONObject) = LinkLibraryItem(
            `path` = wireString(json.get("path"), maxBytes = 2047),
            `name` = wireString(json.get("name"), maxBytes = 255),
            `kind` = wireString(json.get("kind"), allowed = setOf("image", "audio", "video")),
            `size` = wireInt(json.get("size"), 0),
            `modifiedAt` = wireInt(json.get("modifiedAt"), 0),
            `sha256` = if (json.has("sha256")) wireString(json.get("sha256"), pattern = "^[a-f0-9]{64}\$") else null,
            `width` = if (json.has("width")) wireInt(json.get("width"), 0) else null,
            `height` = if (json.has("height")) wireInt(json.get("height"), 0) else null,
            `durationMs` = if (json.has("durationMs")) wireInt(json.get("durationMs"), 0) else null,
            `title` = if (json.has("title")) wireString(json.get("title"), maxBytes = 240) else null,
            `artist` = if (json.has("artist")) wireString(json.get("artist"), maxBytes = 240) else null,
            `album` = if (json.has("album")) wireString(json.get("album"), maxBytes = 240) else null,
        )
    }
    fun toJson() = JSONObject().apply {
        put("path", this@LinkLibraryItem.`path`)
        put("name", this@LinkLibraryItem.`name`)
        put("kind", this@LinkLibraryItem.`kind`)
        put("size", this@LinkLibraryItem.`size`)
        put("modifiedAt", this@LinkLibraryItem.`modifiedAt`)
        if (this@LinkLibraryItem.`sha256` != null) put("sha256", this@LinkLibraryItem.`sha256`)
        if (this@LinkLibraryItem.`width` != null) put("width", this@LinkLibraryItem.`width`)
        if (this@LinkLibraryItem.`height` != null) put("height", this@LinkLibraryItem.`height`)
        if (this@LinkLibraryItem.`durationMs` != null) put("durationMs", this@LinkLibraryItem.`durationMs`)
        if (this@LinkLibraryItem.`title` != null) put("title", this@LinkLibraryItem.`title`)
        if (this@LinkLibraryItem.`artist` != null) put("artist", this@LinkLibraryItem.`artist`)
        if (this@LinkLibraryItem.`album` != null) put("album", this@LinkLibraryItem.`album`)
    }
}

internal data class LinkLibraryPage(
    val `dirs`: List<String>,
    val `items`: List<LinkLibraryItem>,
    val `nextCursor`: String?,
) {
    companion object {
        fun fromJson(json: JSONObject) = LinkLibraryPage(
            `dirs` = wireList(json.get("dirs"), 200) { item -> wireString(item, maxBytes = 2047) },
            `items` = wireList(json.get("items"), 200) { item -> LinkLibraryItem.fromJson(wireObject(item)) },
            `nextCursor` = wireNullable(json.get("nextCursor")) { item -> wireString(item, maxBytes = 2048) },
        )
    }
    fun toJson() = JSONObject().apply {
        put("dirs", JSONArray().apply { this@LinkLibraryPage.`dirs`.forEach { item -> put(item) } })
        put("items", JSONArray().apply { this@LinkLibraryPage.`items`.forEach { item -> put(item.toJson()) } })
        put("nextCursor", this@LinkLibraryPage.`nextCursor` ?: JSONObject.NULL)
    }
}

internal data class LinkTransferRequest(
    val `root`: String,
    val `dir`: String,
    val `name`: String,
    val `size`: Long,
    val `sha256`: String,
    val `onConflict`: String? = null,
    val `priority`: String? = null,
    val `albumId`: String? = null,
) {
    companion object {
        fun fromJson(json: JSONObject) = LinkTransferRequest(
            `root` = wireString(json.get("root"), allowed = setOf("music", "movies", "pictures")),
            `dir` = wireString(json.get("dir"), maxBytes = 2047),
            `name` = wireString(json.get("name"), maxBytes = 255),
            `size` = wireInt(json.get("size"), 0),
            `sha256` = wireString(json.get("sha256"), pattern = "^[a-f0-9]{64}\$"),
            `onConflict` = if (json.has("onConflict")) wireString(json.get("onConflict"), allowed = setOf("rename", "replace", "skip")) else null,
            `priority` = if (json.has("priority")) wireString(json.get("priority"), allowed = setOf("user", "background")) else null,
            `albumId` = if (json.has("albumId")) wireNullable(json.get("albumId")) { item -> wireString(item, maxBytes = 255) } else null,
        )
    }
    fun toJson() = JSONObject().apply {
        put("root", this@LinkTransferRequest.`root`)
        put("dir", this@LinkTransferRequest.`dir`)
        put("name", this@LinkTransferRequest.`name`)
        put("size", this@LinkTransferRequest.`size`)
        put("sha256", this@LinkTransferRequest.`sha256`)
        if (this@LinkTransferRequest.`onConflict` != null) put("onConflict", this@LinkTransferRequest.`onConflict`)
        if (this@LinkTransferRequest.`priority` != null) put("priority", this@LinkTransferRequest.`priority`)
        if (this@LinkTransferRequest.`albumId` != null) put("albumId", this@LinkTransferRequest.`albumId` ?: JSONObject.NULL)
    }
}

internal data class LinkTransferCreated(
    val `id`: String,
    val `chunkMax`: Long,
    val `received`: Long,
) {
    companion object {
        fun fromJson(json: JSONObject) = LinkTransferCreated(
            `id` = wireString(json.get("id"), maxBytes = 64),
            `chunkMax` = wireInt(json.get("chunkMax"), 0),
            `received` = wireInt(json.get("received"), 0),
        )
    }
    fun toJson() = JSONObject().apply {
        put("id", this@LinkTransferCreated.`id`)
        put("chunkMax", this@LinkTransferCreated.`chunkMax`)
        put("received", this@LinkTransferCreated.`received`)
    }
}

internal data class LinkTransferDone(
    val `done`: Boolean,
    val `item`: LinkLibraryItem,
) {
    companion object {
        fun fromJson(json: JSONObject) = LinkTransferDone(
            `done` = wireBool(json.get("done")),
            `item` = LinkLibraryItem.fromJson(wireObject(json.get("item"))),
        )
    }
    fun toJson() = JSONObject().apply {
        put("done", this@LinkTransferDone.`done`)
        put("item", this@LinkTransferDone.`item`.toJson())
    }
}

internal data class LinkCommitted(
    val `item`: LinkLibraryItem,
) {
    companion object {
        fun fromJson(json: JSONObject) = LinkCommitted(
            `item` = LinkLibraryItem.fromJson(wireObject(json.get("item"))),
        )
    }
    fun toJson() = JSONObject().apply {
        put("item", this@LinkCommitted.`item`.toJson())
    }
}

internal data class LinkTransferOffset(
    val `received`: Long,
) {
    companion object {
        fun fromJson(json: JSONObject) = LinkTransferOffset(
            `received` = wireInt(json.get("received"), 0),
        )
    }
    fun toJson() = JSONObject().apply {
        put("received", this@LinkTransferOffset.`received`)
    }
}

internal data class LinkTransferStatus(
    val `received`: Long,
    val `size`: Long,
    val `state`: String,
) {
    companion object {
        fun fromJson(json: JSONObject) = LinkTransferStatus(
            `received` = wireInt(json.get("received"), 0),
            `size` = wireInt(json.get("size"), 0),
            `state` = wireString(json.get("state"), allowed = setOf("receiving", "committing", "done", "cancelled", "error")),
        )
    }
    fun toJson() = JSONObject().apply {
        put("received", this@LinkTransferStatus.`received`)
        put("size", this@LinkTransferStatus.`size`)
        put("state", this@LinkTransferStatus.`state`)
    }
}

internal data class LinkCommitPending(
    val `state`: String,
) {
    companion object {
        fun fromJson(json: JSONObject) = LinkCommitPending(
            `state` = wireString(json.get("state"), allowed = setOf("committing")),
        )
    }
    fun toJson() = JSONObject().apply {
        put("state", this@LinkCommitPending.`state`)
    }
}

internal data class LinkAlbumPhoto(
    val `sha256`: String,
    val `name`: String,
    val `size`: Long,
) {
    companion object {
        fun fromJson(json: JSONObject) = LinkAlbumPhoto(
            `sha256` = wireString(json.get("sha256"), pattern = "^[a-f0-9]{64}\$"),
            `name` = wireString(json.get("name"), maxBytes = 255),
            `size` = wireInt(json.get("size"), 0),
        )
    }
    fun toJson() = JSONObject().apply {
        put("sha256", this@LinkAlbumPhoto.`sha256`)
        put("name", this@LinkAlbumPhoto.`name`)
        put("size", this@LinkAlbumPhoto.`size`)
    }
}

internal data class LinkAlbumUpdate(
    val `name`: String,
    val `items`: List<LinkAlbumPhoto>,
    val `rev`: Long,
) {
    companion object {
        fun fromJson(json: JSONObject) = LinkAlbumUpdate(
            `name` = wireString(json.get("name"), maxBytes = 255),
            `items` = wireList(json.get("items"), 300) { item -> LinkAlbumPhoto.fromJson(wireObject(item)) },
            `rev` = wireInt(json.get("rev"), 0),
        )
    }
    fun toJson() = JSONObject().apply {
        put("name", this@LinkAlbumUpdate.`name`)
        put("items", JSONArray().apply { this@LinkAlbumUpdate.`items`.forEach { item -> put(item.toJson()) } })
        put("rev", this@LinkAlbumUpdate.`rev`)
    }
}

internal data class LinkAlbumMissing(
    val `missing`: List<String>,
    val `rev`: Long,
) {
    companion object {
        fun fromJson(json: JSONObject) = LinkAlbumMissing(
            `missing` = wireList(json.get("missing"), 300) { item -> wireString(item, pattern = "^[a-f0-9]{64}\$") },
            `rev` = wireInt(json.get("rev"), 0),
        )
    }
    fun toJson() = JSONObject().apply {
        put("missing", JSONArray().apply { this@LinkAlbumMissing.`missing`.forEach { item -> put(item) } })
        put("rev", this@LinkAlbumMissing.`rev`)
    }
}

internal data class LinkAlbumInfo(
    val `albumId`: String,
    val `name`: String,
    val `ownerClientId`: String,
    val `rev`: Long,
    val `count`: Long,
    val `bytes`: Long,
) {
    companion object {
        fun fromJson(json: JSONObject) = LinkAlbumInfo(
            `albumId` = wireString(json.get("albumId"), maxBytes = 255),
            `name` = wireString(json.get("name"), maxBytes = 255),
            `ownerClientId` = wireString(json.get("ownerClientId"), pattern = "^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\$"),
            `rev` = wireInt(json.get("rev"), 0),
            `count` = wireInt(json.get("count"), 0),
            `bytes` = wireInt(json.get("bytes"), 0),
        )
    }
    fun toJson() = JSONObject().apply {
        put("albumId", this@LinkAlbumInfo.`albumId`)
        put("name", this@LinkAlbumInfo.`name`)
        put("ownerClientId", this@LinkAlbumInfo.`ownerClientId`)
        put("rev", this@LinkAlbumInfo.`rev`)
        put("count", this@LinkAlbumInfo.`count`)
        put("bytes", this@LinkAlbumInfo.`bytes`)
    }
}

internal data class LinkTransferEvent(
    val `type`: String,
    val `id`: String,
    val `state`: String,
    val `received`: Long,
    val `size`: Long,
) {
    companion object {
        fun fromJson(json: JSONObject) = LinkTransferEvent(
            `type` = wireString(json.get("type"), allowed = setOf("transfer")),
            `id` = wireString(json.get("id"), maxBytes = 64),
            `state` = wireString(json.get("state"), allowed = setOf("receiving", "committing", "done", "cancelled", "error")),
            `received` = wireInt(json.get("received"), 0),
            `size` = wireInt(json.get("size"), 0),
        )
    }
    fun toJson() = JSONObject().apply {
        put("type", this@LinkTransferEvent.`type`)
        put("id", this@LinkTransferEvent.`id`)
        put("state", this@LinkTransferEvent.`state`)
        put("received", this@LinkTransferEvent.`received`)
        put("size", this@LinkTransferEvent.`size`)
    }
}

internal data class LinkLibraryEvent(
    val `type`: String,
    val `root`: String,
) {
    companion object {
        fun fromJson(json: JSONObject) = LinkLibraryEvent(
            `type` = wireString(json.get("type"), allowed = setOf("library")),
            `root` = wireString(json.get("root"), allowed = setOf("music", "movies", "pictures")),
        )
    }
    fun toJson() = JSONObject().apply {
        put("type", this@LinkLibraryEvent.`type`)
        put("root", this@LinkLibraryEvent.`root`)
    }
}

internal data class LinkAlbumEvent(
    val `type`: String,
    val `albumId`: String,
    val `rev`: Long,
) {
    companion object {
        fun fromJson(json: JSONObject) = LinkAlbumEvent(
            `type` = wireString(json.get("type"), allowed = setOf("album")),
            `albumId` = wireString(json.get("albumId"), maxBytes = 255),
            `rev` = wireInt(json.get("rev"), 0),
        )
    }
    fun toJson() = JSONObject().apply {
        put("type", this@LinkAlbumEvent.`type`)
        put("albumId", this@LinkAlbumEvent.`albumId`)
        put("rev", this@LinkAlbumEvent.`rev`)
    }
}
