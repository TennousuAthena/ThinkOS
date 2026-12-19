# 50 · Link 协议（设备 ↔ ThinkOS 伙伴）

> 2026-11-25，ADR-050。本版定 P1 用到的部分：发现、传输、设备身份、配对、鉴权、错误、上限、状态与事件、指令。传输文件、设置、布局等在对应阶段补进本文。
> 机器可读版本在 `shared/protocol/schema/link/`，Kotlin 与 Dart 两端的数据类由 `shared/gen/` 的脚本生成，不手写。本文与 schema 不一致时，先改 schema 再改本文。
> 计划与验收见 `49-companion-plan.md`。

## 1. 总览

- 设备是服务端，伙伴是客户端，只在局域网内。
- 一个 TCP 端口（系统设置 `link.port`，默认 8766，被占用时依次试到 +9，并以实际端口通告），TLS 上跑 HTTP/1.1，WebSocket 也在同一端口。
- 路径前缀 `/link/v1/`；JSON，UTF-8；时间单位毫秒。设备没有 RTC，设备给出的时间只用于显示和排序，不用于任何安全判断。
- 系统设置 `link.enabled` 默认 false。关着时不监听、不通告。
- 地址里的编码：路径和名字一律按 UTF-8 加百分号编码。设备按 `application/x-www-form-urlencoded` 的规则解码查询参数：`%20` 和 `+` 都是空格，**字面的 `+` 必须写成 `%2B`**。伙伴一律用 `%20` 表示空格，不发 `+`；设备同时接受 `+`，是为了兼容已经发出去的旧版伙伴（旧版用 `+` 表示空格，曾因此删不掉名字带空格的文件）。路径段（如 `/plugins/{id}`）里的值本来就限定为小写字母、数字和连字符，不需要编码。名字带空格、`+`、`%`、`&`、`#`、中文的文件，必须都能列出、下载和删除。
- 设备对任何失败都回结构化错误（§7），不回没有错误码的错误，也不断开连接：文件不存在 404 `not_found`，没有权限 403 `forbidden`，共享根缺写入授权 503 `unavailable`，其它没有预料到的 500 `internal`（不带异常消息）。日志里只写错误码，不写路径和文件名。伙伴对每一个错误码都要有对应的文案，设备回了响应就不能显示“连接失败”；协议新增错误码而伙伴没有对应文案时，伙伴的测试会失败。

## 2. 发现

- mDNS 服务类型 `_thinkos-link._tcp`，实例名是设备名（`cast.name`，空则自动名 `ThinkOS-XXXX`），超过 63 字节时截断。只有 Link 开着时才通告；网络变化后重新注册。
- TXT：

| 键 | 值 |
|---|---|
| `v` | 协议版本，现为 `1` |
| `id` | 设备 id 的前 16 个十六进制字符 |
| `name` | 设备名 |
| `fp` | 证书指纹的前 16 个十六进制字符 |
| `m` | 型号代号：`starfire`、`sparrowprc` |

- TXT 只是提示。伙伴连上后以 `hello` 里的完整 id 和 TLS 里看到的完整指纹为准。
- 发现结果可能是残留：设备强退或断电时来不及发告别包，别的机器会一直列着旧记录，直到记录过期（PTR 的 TTL 是 4500 秒）。伙伴只把发现结果当作“可能在线”，连不上就显示离线。正常关闭 Link 时设备注销通告，应用本身不退出，告别包能发出去；参考机实测 Mac 约 1.1 秒后移除（P0-2）。
- 发现失败时的兜底：上次成功的地址、二维码里的地址、手动输入的地址。

## 3. 设备身份

- `deviceId`：128 位随机数，32 个小写十六进制字符。第一次打开 Link 时生成，存在应用私有存储，不是设置项，不进备份，不进 golden 镜像。
- 密钥：ECDSA P-256。证书：自签名 X.509 v3，CN 为 `ThinkOS <deviceId 前 8 位>`，序列号 16 字节随机，有效期 2000-01-01 到 2099-12-31（UTC）。伙伴不看有效期。
- 指纹 `fp`：证书 DER 的 SHA-256。JSON 和 TXT 里用小写十六进制，二维码里用无填充的 base64url。
- 密钥存放（P0-1 在参考机上实测通过）：AndroidKeyStore 里不可导出的硬件 P-256 密钥，用途 SIGN 和 VERIFY，摘要同时授权 NONE 和 SHA-256。API 27 的 Conscrypt 先自己算握手摘要，再用 NONEwithECDSA 交给硬件签名，只授权 SHA-256 会报 Incompatible digest。自签名证书存在同一别名下。TLS 用固定别名的 `X509ExtendedKeyManager`，只交出这一把私钥和它的证书链；默认的 `KeyManagerFactory` 在有多个别名时握手失败。证据在 `artifacts/link/P0-1/`。
- 别的固件连这样也不行时的退路（未实测）：用 AndroidKeyStore 里不可导出的 AES-GCM 密钥加密一把软件生成的 PKCS#8 私钥，密文和证书放在不备份的私有目录。代价是 TLS 私钥会短时出现在应用内存里。
- 清除应用数据会重新生成身份，原有配对全部失效。

## 4. 传输

- TLS 1.2 起；只用 ECDHE 加 AES-GCM 或 ChaCha20-Poly1305；不做重协商，不要求客户端证书。参考机实测协商为 `ECDHE-ECDSA-AES128-GCM-SHA256`，握手中位 53 ms（P0-1）。
- 设备支持按会话 ID 恢复，但 Dart 新建连接不会自动恢复，所以伙伴靠 keep-alive 复用连接，不依赖会话恢复。
- 伙伴只核对一件事：叶证书 DER 的 SHA-256 等于配对时记下的指纹。不看证书链、主机名和有效期。指纹不符直接断开，提示重新配对。
- HTTP/1.1，允许 keep-alive：空闲 15 秒断开，每条连接最多 100 个请求。
- 只接受私网来源：回环、10/8、172.16/12、192.168/16、169.254/16、fc00::/7、fe80::/10。判断沿用投屏的私网规则，其它来源直接断开。
- 除 `hello` 和 WebSocket 升级外，每个请求带 `X-Link-Proto: <版本>`，见 §11。浏览器的 WebSocket 设不了自定义头，所以升级请求不带它：版本在申请票据时校验，票据记住这个版本，只能用于同一版本的事件连接。

## 5. 鉴权与角色

- 请求头 `Authorization: Bearer <token>`。令牌是 32 字节随机数的无填充 base64url（43 个字符）。设备只存它的 SHA-256，用固定时间比较。
- 设备为每个伙伴记：`clientId`（伙伴生成的小写 UUID，36 个字符）、`name`（1–64 字节 UTF-8，只收可见字符）、`platform`（`ios`、`android`、`macos`、`windows`、`linux`、`web`）、`role`、`createdAt`、`lastSeenAt`。
- 角色：`owner` 可以用全部接口；`control` 只能看状态、收事件、发遥控指令。P1 配对出来的都是 `owner`。
- 一台设备最多 8 个伙伴。
- 不需要令牌的只有 `GET /link/v1/hello` 和 `/link/v1/pair/*`。其余接口缺令牌或令牌无效回 401，角色不够回 403。
- 伙伴被移除后，令牌立即失效；它已建立的 WebSocket 以 4001 关闭。

## 6. 配对

### 6.1 配对窗口

- 只在设备上打开：设置里点“配对新伙伴”。如果 Link 关着，这一下同时打开它。
- 窗口 120 秒。成功一次、用户取消、超时或被锁定时关闭。同一时间只进行一个配对。
- 窗口里显示：设备名、二维码、剩余时间；核对码出现后显示 6 位码和“配对”“取消”。按 ADR-044，不加说明文字。
- 设备上的入口：内置 `settings` 插件经公开的 `tos.link.*` 打开配对窗口、开关 Link、列出和移除伙伴。它要 `system.link` 权限，和别的 `system.*` 一样只授予出厂副本（ADR-039）。密钥、二维码内容和配对状态只在原生内核里；“配对”这一下由原生的可信确认控件接收真实点按。Lua、网络和普通插件都不能代替用户同意。`tos.link` 的接口写在 `06-plugins.md`。
- 失败计数：密钥错误、承诺不符、任一边拒绝，各算一次。连续 5 次后锁定 10 分钟，期间配对接口回 423 并带 `retryAfterMs`，窗口关闭。成功一次清零。

### 6.2 扫码

二维码内容：

```
thinkos-link://pair?v=1&id=<deviceId>&a=<地址:端口>[,<地址:端口>…]&fp=<指纹 base64url>&s=<密钥 base64url>
```

- `a` 最多 3 个地址，IPv4 在前，IPv6 加方括号。`s` 是 16 字节随机数，每次打开窗口重新生成，只能用一次。
- 伙伴按 `fp` 锁定证书后：

```
POST /link/v1/pair/qr
{"clientId": "…", "name": "…", "platform": "ios", "secret": "<s>"}
```

- 成功：`200 {"deviceId": "…", "name": "…", "token": "…", "role": "owner"}`，设备关闭窗口并短暂显示已配对。
- 失败：窗口没开 409 `pairing_closed`；密钥不对 403 `pairing_rejected`（计一次失败）；已满 409 `too_many_clients`；锁定中 423 `locked`。

### 6.3 核对 6 位码

用于电脑，或者没有摄像头的原生客户端。这里的承诺与揭示流程与通话配对（`44` §6）共用实现，输入按场景不同。

1. 伙伴先 `GET /link/v1/hello`，记下 TLS 里看到的指纹 `fpSeen`。
2. 伙伴生成 32 字节随机数 `nc`：

```
POST /link/v1/pair/sas/start
{"clientId": "…", "name": "…", "platform": "macos",
 "commit": base64url(SHA-256("thinkos-link/sas-commit/v1" ‖ nc))}
→ 200 {"pairingId": "…", "nd": base64url(nd)}
```

`nd` 是设备生成的 32 字节随机数。窗口没开回 409 `pairing_closed`，已有配对在进行回 409 `pairing_busy`。

3. 伙伴揭示：

```
POST /link/v1/pair/sas/reveal
{"pairingId": "…", "nc": base64url(nc)}
→ 200 {}
```

设备核对承诺，不符回 403 `pairing_rejected` 并计一次失败。相符后两边各自算码并显示：

```
code = uint32_be(SHA-256("thinkos-link/sas/v1" ‖ fp ‖ clientId ‖ nc ‖ nd)[0..4]) mod 1000000，补足 6 位
```

`fp` 是 32 字节原始指纹，设备用自己的，伙伴用 `fpSeen`。`clientId` 是 36 字节的 UTF-8。字符串常量都按 UTF-8 编码、不带结尾符。中间人换掉证书时，两边的码以 99.9999% 的概率不同。

4. 用户在伙伴上点“一致”后：

```
POST /link/v1/pair/sas/confirm
{"pairingId": "…"}
```

这个请求最多等 60 秒（不超过窗口剩余时间），等设备上的用户决定。设备上点“配对”：回 200，内容同扫码。点“取消”：回 403 `pairing_rejected`，计一次失败。超时回 408 `pairing_timeout`。

5. 用户在伙伴上点“不一致”时，伙伴调 `POST /link/v1/pair/sas/cancel {"pairingId": "…"}`，计一次失败，设备上的码随之消失。

- 只有两边都确认后令牌才会发出。
- `fpSeen` 只有原生客户端拿得到。浏览器里的 JS 读不到 TLS 叶证书，也做不了指纹锁定，所以 P1 只给原生客户端配对；网页版的首次信任和配对见 §15。P5 之前，扫码和核对码请求里的 `platform` 不能是 `web`，设备按参数错误拒绝（400）；§5 已配对记录里的 `web` 留给 P5。
- `pairingId` 随窗口一起失效。

## 7. 错误

```json
{"error": {"code": "unauthorized", "message": "token missing", "retryAfterMs": 0}}
```

`message` 是给开发者看的英文短句，不含令牌、密钥和完整地址。`retryAfterMs` 只在需要时出现。

| HTTP | code |
|---|---|
| 400 | `bad_request`、`invalid_args`、`proto_unsupported`（带 `min`、`max`） |
| 401 | `unauthorized` |
| 403 | `forbidden`、`pairing_rejected` |
| 404 | `not_found`、`unknown_target` |
| 408 | `pairing_timeout` |
| 409 | `pairing_closed`、`pairing_busy`、`too_many_clients`、`not_applicable` |
| 413 | `too_large` |
| 423 | `locked` |
| 429 | `rate_limited`、`cooldown` |
| 500 | `internal` |
| 503 | `unavailable`（功能或模块不在、服务忙） |

## 8. 上限

| 项 | 值 |
|---|---|
| 请求行加请求头 | 16 KiB |
| JSON 请求体 | 64 KiB |
| 同时连接 | 8 |
| 每个伙伴的请求 | 每秒 20 次，突发 40 |
| 配对接口 | 每个来源地址每秒 2 次 |
| 读超时 | 5 秒 |
| keep-alive 空闲 | 15 秒 |
| WebSocket | 每个伙伴最多 4 条；单条消息 64 KiB；事件每秒最多 10 条；发送积压超过 256 KiB 时以 4008 关闭 |
| 事件票据 | 30 秒有效，只能用一次 |
| 字符串字段 | 曲名、艺人、专辑各 240 字节；设备名 63 字节 |

## 9. 端点（P1）

| 方法与路径 | 鉴权 | 说明 |
|---|---|---|
| `GET /link/v1/hello` | 无 | `{proto, protoMin, deviceId, name, model, apk: {version, code}, api, pairing: {open, methods: ["qr", "sas"]}}` |
| `POST /link/v1/pair/…` | 无 | §6 |
| `GET /link/v1/device` | 任一角色 | `{deviceId, name, model, apk, api, screen: {w, h, dpi}, modules: [{id, version}], features: […], commands: […]}` |
| `GET /link/v1/state` | 任一角色 | 完整状态，§10.1 |
| `POST /link/v1/events/ticket` | 任一角色 | `{ticket, expiresInMs}` |
| `GET /link/v1/events?ticket=…` | 票据 | WebSocket，§10.2 |
| `POST /link/v1/commands` | 任一角色 | `{target, args}` → `{ok: true, result?}`，§12 |
| `GET /link/v1/media/art` | 任一角色 | 当前封面原图（JPEG、PNG 或 WebP，最大 512 KiB），`ETag` 为 `artRev`；没有封面回 404 |
| `GET /link/v1/clients` | `owner` | `{clients: [{clientId, name, platform, role, createdAt, lastSeenAt, self}]}` |
| `DELETE /link/v1/clients/self` | 任一角色 | 解除自己的配对，回 204 |
| `DELETE /link/v1/clients/{clientId}` | `owner` | 移除别的伙伴，回 204 |

- `features` 是字符串列表，P1 为 `pair.qr`、`pair.sas`、`events`、`commands`；以后加 `transfer`、`settings` 等。伙伴按它显示功能。
- `commands` 是本机支持的指令名列表。
- WebSocket 用票据而不用请求头，因为浏览器的 WebSocket 不能带请求头；原生端也走同一条路。版本也随票据走：申请票据的请求带 `X-Link-Proto`，升级请求不再带。

## 10. 状态与事件

### 10.1 状态

```json
{
  "rev": 42,
  "attention": "AWAKE",
  "mode": "day",
  "theme": "LIGHT",
  "page": "clock.face",
  "volume": {"level": 40, "muted": false},
  "brightness": {"level": 70},
  "media": {
    "state": "playing",
    "kind": "audio",
    "title": "…", "artist": "…", "album": "…",
    "artRev": 7,
    "positionMs": 61000, "durationMs": 215000, "live": false,
    "queueIndex": 3, "queueLength": 12
  },
  "clients": {"connected": 2}
}
```

- `rev` 任何变化都加一。
- `attention`：`ASLEEP`、`AMBIENT`、`AWAKE`、`ENGAGED`。`mode`：`day`、`redshift`、`sleep`。`theme`：`LIGHT`、`DARK`。
- `media` 没有媒体时为 null。`state`：`idle`、`buffering`、`playing`、`paused`、`error`。`queueIndex` 从 1 开始，空队列为 0（与 `tos.media` 一致）。没有封面时 `artRev` 为 null。
- `volume.level` 和 `brightness.level` 是 0–100，与设备操作栏的滑块同一个含义。

### 10.2 事件

连上后设备先发完整状态，之后只发变化：

```json
{"type": "state", "rev": 42, "state": {…}}
{"type": "patch", "rev": 43, "changed": {"media": {…}, "volume": {…}}}
{"type": "ping"}
```

- `changed` 里的每个键是状态的一个顶层字段，整体替换。
- 播放中至少每 5 秒发一次 `media`，用来校正进度；两次之间伙伴按收到的时间自己推算。
- 设备每 20 秒发一次 `ping`，伙伴回 `{"type": "pong"}`。40 秒没有回应就以 4000 关闭。
- 关闭码：4000 心跳超时；4001 令牌失效；4008 积压或超速；1001 Link 关闭或应用退出。伙伴断线后重连，重新拿一次完整状态。
- v1 里伙伴只会发 `pong`。设备忽略别的消息，以便以后扩展。

## 11. 版本

- `hello` 给出 `proto`（当前版本）和 `protoMin`（还支持的最老版本），现在都是 1。
- 伙伴的版本不在这个范围里时，设备回 400 `proto_unsupported`，伙伴提示需要更新。
- 两边都忽略不认识的字段和事件类型。新指令通过 `device.commands` 告知伙伴。

## 12. 指令（P1）

`POST /link/v1/commands`，请求体为 `{"target": "…", "args": {…}}`。

| target | args | 说明 |
|---|---|---|
| `device.identify` | — | 屏幕上显示设备名约 3 秒，不出声 |
| `media.toggle` | — | 播放、暂停切换 |
| `media.play`、`media.pause` | — | |
| `media.next`、`media.prev` | — | |
| `media.seek` | `{"positionMs": 整数 ≥ 0}` | |
| `media.volume` | `{"level": 0–100}` | 设媒体音量 |

- 效果等同在设备上操作，规则也一样：睡眠模式里不出声、不亮屏（ADR-048）。
- 不认识的指令回 404 `unknown_target`；参数不对回 400 `invalid_args`；当前不适用（比如没有媒体时下一首）回 409 `not_applicable`。
- 以后的指令：`display.*`、`mode.set`、`page.go`、`alert.show`（P2），插件公开指令 `plugin.<id>.<指令>`（P2，经现有 `CommandGate`）。

## 13. 设备端的行为

- Link 在首帧之后启动，不占冷启动时间。所有网络和解析工作都在专用线程，不碰 UI 和 Lua 线程（ADR-029）。
- 关掉 `link.enabled`：关闭监听和全部连接，停止通告，保留配对。移除最后一个伙伴时自动关掉。
- 日志不写令牌、密钥、配对码和完整地址。
- 远程请求不在设备屏幕上弹出界面，也不做要求设备上真实点按的系统级操作（经 root 守护进程的，比如改 Android 系统时区）。这类事只能在设备上做，设备上已有的点按约束保持不变。

## 14. 测试要求

- 配对：承诺与揭示的顺序、错误揭示、重放旧的 `pairingId`、窗口外请求、失败计数与锁定、证书被换时两边的码不同、两边都确认后才发令牌。
- 解析：畸形 JSON、超长请求头、超大请求体、慢速请求（读超时）、畸形 WebSocket 帧、票据重用和过期。
- 鉴权：缺令牌、错令牌、被移除后的令牌、角色不够。
- 两端互通：Dart 核心包对模拟器的假设备跑完整流程；设备端 JVM 测试覆盖同一组向量；真机冒烟脚本放 `tools/tests/`。
- 码的计算给出固定的测试向量，两端各测一遍。

## 15. 以后补充

- P2：见 §16。
- P3：设置见 §17，桌面布局见 §18。
- P4：插件、更新、诊断、备份见 §19。
- P5：网页版的首次信任、配对与会话。前提：浏览器既不能锁定证书也读不到指纹，核对码防不住第一次连接时的中间人。所以网页版默认角色是 `control`（ADR-050），升为 `owner` 要在设备上再确认一次；剩下的风险写进威胁模型。

## 16. P2：传输、媒体库、相册与更多指令

> 2026-11-25 定，ADR-050，计划见 `49` §7。P2 完成后 `features` 增加 `transfer`、`library`、`albums`、`storage`。

### 16.1 媒体库的根

| 根 | 位置 | 谁在读 |
|---|---|---|
| `pictures` | 应用外部私有目录的 `Pictures/` | gallery 的默认目录 |
| `music` | `/sdcard/Music` | 播放器 `music_dir` 的默认值 |
| `movies` | `/sdcard/Movies` | 播放器 `video_dir` 的默认值 |

- 写 `music` 和 `movies` 要写外部存储权限（ADR-050）。没有这个权限时，写这两个根回 503 `unavailable`，读照常。
- 路径一律是相对根、用 `/` 分隔的路径，最多 8 段，每一段 1–255 字节 UTF-8，不是 `.` 或 `..`，不含控制字符，不跟随符号链接，规范化后的最终路径必须仍在根里。这些检查对所有请求都做。**以下三条只对新写入的名字**（上传、相册文件名）：规范化成 NFC；不含 `\ : * ? " < > |`；不以 `.` 开头；只差大小写的名字算冲突。含禁用字符回 400 `invalid_args`。
- **设备上已经存在的文件不受上面那三条限制**：列举、分页、下载、删除和 `media.queue` 都用设备列出的原名，逐段精确匹配，不做规范化。名字里有引号、冒号、问号等字符的已有文件都能用；同一目录里 NFC 和 NFD 两个名字是两个不同的文件，各自可以引用。
- 只收设备能放的类型，按文件头判断：图片 jpg、png、webp、gif、bmp；音频和视频按 `27` 的支持矩阵。扩展名和文件头对不上回 415 `unsupported_type`。

### 16.2 传输

```
POST /link/v1/transfers
{"root": "music", "dir": "周杰伦/范特西", "name": "01 爱在西元前.flac", "size": 31457280,
 "sha256": "<64 个十六进制字符>", "onConflict": "rename", "priority": "user", "albumId": null}
→ 201 {"id": "…", "chunkMax": 4194304, "received": 0}
→ 200 {"done": true, "item": {…}}      目标目录里已有同样 sha256 的文件，不再传
```

- `onConflict`：`rename`（默认，加“ (2)”之类的后缀）、`replace`、`skip`。
- `priority`：`user` 随时可传。`background` 只在注意力为 AMBIENT 或 ASLEEP、并且没有在放视频或投屏时接收，否则回 503 `busy` 带 `retryAfterMs`。
- 单个文件上限：图片 30 MiB，音频 500 MiB，视频 4 GiB，超了回 413 `too_large`。
- 剩余空间扣掉 `link.storage_reserve_mb`（默认 1024）后放不下，回 507 `no_space`。
- 每台设备同时最多 2 个进行中的传输，多了回 409 `too_many_transfers`。

```
PUT /link/v1/transfers/{id}
Content-Range: bytes <起>-<止>/<总长>
（二进制，最多 chunkMax 字节）
→ 200 {"received": …}
```

- 只收顺序写入：`起` 必须等于已收到的字节数，否则回 409 `range_mismatch` 带 `received`。
- 设备边收边算 sha256。暂存放在和媒体库同一个文件系统上：应用外部私有目录下的隐藏目录 `.link-staging/`，里面放 `.nomedia`。参考机上 `/data` 和 `/sdcard` 是两个文件系统（st_dev 不同），三个媒体库的根都在 `/sdcard` 上，所以暂存也要放在那边，提交时才能直接改名。暂存不能进 Android 的备份。
- 退路：如果某台设备上暂存目录和媒体库的根之间改名失败（实测为准），暂存放回应用不备份的私有目录，提交时把文件顺序复制到目标目录里的隐藏临时文件，`fsync` 后在同目录改名，再 `fsync` 目录，摘要只在接收时算一次。走退路时：创建传输按两倍文件大小检查空间；提交改成异步，回 202 `{"state": "committing"}`，完成或失败看 `transfer` 事件和 `GET`；崩溃后清掉目标目录里的隐藏临时文件，私有暂存保留，可以续传。
- `GET /link/v1/transfers/{id}` → `{received, size, state}`，用于断点续传。应用重启后，第一次请求先把已收部分的摘要重算一遍。
- `POST /link/v1/transfers/{id}/commit`：核对大小、摘要和文件头，`fsync` 文件，在同一个文件系统内原子改名进媒体库，再 `fsync` 目录，回 200 `{"item": …}`（走退路时回 202，见上一条）。摘要不符回 422 `hash_mismatch`，丢掉暂存。
- `DELETE /link/v1/transfers/{id}` 取消并删掉暂存。暂存 24 小时没动自动清掉。
- 传输在后台优先级的专用 I/O 线程里做，不碰 UI 和 Lua 线程（ADR-029）。

### 16.3 媒体库

- `GET /link/v1/library/{root}?dir=…&cursor=…&limit=…`（limit 最大 200）→ `{"dirs": […], "items": [{"path", "name", "kind", "size", "modifiedAt", "sha256"?, "width"?, "height"?, "durationMs"?, "title"?, "artist"?, "album"?}], "nextCursor"}`。只有经 Link 写入的文件才带 `sha256`。
- `GET /link/v1/library/{root}/file?path=…` 下载文件，支持 Range。
- `DELETE /link/v1/library/{root}/file?path=…` 删除一个文件。
- `GET /link/v1/storage` → `{"freeBytes", "reserveBytes", "roots": {"pictures": {"bytes", "files"}, …}}`。各根的大小在后台计算，算好之前为 null。
- 写入或删除之后，OS 给伙伴发 `library` 事件，也通知持有 `library` 权限的插件（新的插件事件，写进 `06`），gallery 和播放器据此刷新。
- 这些通知和存储概况的重算都按根合并：同一个根第一次变化后等 2 秒，期间的变化合在一起，之后每 2 秒最多一次，最后一次变化之后一定再发一次。同步一个 300 张的相册，插件只会被叫醒几次，不是 300 次（ADR-029）。

### 16.4 相册

- 相册是 `pictures` 根下的一个目录，目录里有隐藏的清单 `.thinkos-album.json`：`{albumId, name, ownerClientId, rev, items: [{sha256, name, size}]}`。
- `GET /link/v1/albums` → `[{albumId, name, ownerClientId, rev, count, bytes}]`。
- `PUT /link/v1/albums/{albumId}`，请求体 `{"name", "items": [{sha256, name, size}], "rev"}`。设备删掉清单里已经没有的照片，回 `{"missing": [sha256…], "rev"}`；伙伴再把 `missing` 逐个传上来（`POST /transfers` 带 `albumId`）。
- 每个相册最多 300 张（gallery 一个目录读 300 张），超了回 413 `too_many_items`。
- 只有建这个相册的伙伴能 `PUT` 它，别的伙伴回 409 `album_owned_by_other`。任何 `owner` 都可以 `DELETE /link/v1/albums/{albumId}` 删掉整个相册。
- 照片在伙伴上先处理好（`49` §7.5），文件名是 `<sha256 前 16 位>.jpg`，不会重名。

### 16.5 指令（P2 新增）

| target | args | 说明 |
|---|---|---|
| `display.brightness` | `{"level": 0–100}` | 与操作栏的亮度相同；睡眠模式里只记住，不亮屏 |
| `display.wake` | — | 唤醒到 AWAKE；睡眠模式里回 409 `not_applicable` |
| `mode.set` | `{"mode": "day"、"redshift"、"sleep" 或 "auto"}` | 手动切换，规则同 `45` 的手动覆盖；`auto` 取消覆盖 |
| `page.go` | `{"page": "<插件>.<页面>"}` | 翻到这一页；不在翻页序列里回 404 `not_found` |
| `alert.show` | `{"title", "body", "level": "info" 或 "urgent"}` | 标题最多 80 字节，正文最多 400 字节。醒着时显示横幅，待机时显示大图标，`urgent` 可以唤醒；睡眠模式里只记录，不亮屏、不出声（ADR-048）。每个伙伴 2 秒最多 1 条 |
| `media.queue` | `{"items": [{"root", "path"}], "start": 1}` | 用媒体库里的文件替换播放队列并开始播放，最多 200 项 |
| `plugin.<id>.<指令>` | 由插件定义 | 走插件公开指令（ADR-027），冷却照旧 |

### 16.6 截屏与日志

- `GET /link/v1/screenshot` → PNG，只截 ThinkOS 自己的界面；前台是别的安卓应用时回 409 `not_applicable`。
- `GET /link/v1/logs?since=…&limit=…` → 最近的应用日志（环形缓冲，最多 500 条）。日志本来就不含令牌、secret 和完整地址。

### 16.7 事件（P2 新增）

- `{"type": "transfer", "id", "state", "received", "size"}`：每个传输每秒最多 2 条。
- `{"type": "library", "root"}`：这个根变了，伙伴自己重新拉。
- `{"type": "album", "albumId", "rev"}`。
- 状态新增 `storage: {freeBytes, reserveBytes}`，变化超过 1% 才推送。

### 16.8 角色

`control` 可以用 §12 和 §16.5 的全部指令。传输、媒体库、相册、截屏和日志只给 `owner`。

### 16.9 新增错误码

| HTTP | code |
|---|---|
| 409 | `range_mismatch`、`too_many_transfers`、`album_owned_by_other` |
| 413 | `too_many_items` |
| 415 | `unsupported_type` |
| 422 | `hash_mismatch` |
| 503 | `busy` |
| 507 | `no_space` |

## 17. P3：设置（LINK-3a）

> 2026-11-25 定，ADR-050，计划见 `49` §8。桌面布局（LINK-3b）另写。完成后 `features` 增加 `settings`、`location`。

### 17.1 原则

- 伙伴拿到的字段描述，和设备设置页用的是同一份：`SettingsDescriber` 按请求语言解析好的结果，也就是 `tos.settings.get(scope)` 返回的数据。伙伴不带 schema，也不带翻译表，新装插件的设置不用更新伙伴就能显示。
- 写入和设备设置页走同一条路：设置存储的 `setMany` 和 `reset`，写的是“设备上修改”层。写入值等于下层值时覆盖会被删掉，和设备上一样。生效方式也一样：模式、主题等立即生效，插件收到 `config` 事件。
- 只给 `owner`，`control` 回 403 `forbidden`。

### 17.2 端点

| 方法与路径 | 说明 |
|---|---|
| `GET /link/v1/settings` | `{"scopes": [{scope, name, count}]}`，同 `tos.settings.list()`：`system` 和每个有可见设置的插件 |
| `GET /link/v1/settings/{scope}` | `{scope, name, rev, sections?, fields}`。`fields` 同 `tos.settings.get(scope)`；`sections`（`[{id, label, icon}]`）只有 `system` 有 |
| `PATCH /link/v1/settings/{scope}` | 头 `If-Match: "<rev>"`，体 `{"values": {key: value}}`。原子校验并写入，任何一项不合法就什么都不写。200，内容和 `GET` 一样，是整个范围的最新描述：改了一项，别的字段因为 `depends` 出现或消失，都直接反映出来 |
| `POST /link/v1/settings/{scope}/reset` | 头 `If-Match`，体 `{"keys": […]}`，省略 `keys` 指这个范围里 Link 能写的全部字段（见下）。200，内容同 `GET` |

- 语言：请求头 `Accept-Language`。设备从自己支持的语言里挑最接近的，没有就用设备当前语言；响应带 `Content-Language`。
- 字段描述就是设备设置页用的那一份（`SettingsDescriber` 的输出），规则和设备上完全一样：`depends` 不满足的字段不出现，`warn` 只在开关打开时出现。常见的有 `key`、`type`（`bool`、`choice`、`number`、`text`、`time`）、`level`（`normal` 或 `advanced`）、`label`、`value`、`default`、`overridden`，以及 `group`、`section`、`warn`、`placeholder`、`choices`（`[{value, label}]`）、`min`、`max`、`step`、`unit`、`presets`、`format`、`maxLength`、`source`。`time` 的值是 `HH:mm`，5 分钟一档。Link 只另加三样：`deviceOnly`、`scope`（插件页上引用的系统字段）和 `secret` 字段的 `set`。伙伴照设备的样子显示，不另加确认步骤。
- 隐藏字段（`level: hidden` 或 `hidden: true`）不导出，也不能写，回 404 `not_found`。地点的几个隐藏字段只能经 §17.3 写。设备描述里由隐藏字段带出的值也不导出：目前只有 `location.name` 的 `searchUrl`（取自 `location.search_url`），Link 输出里去掉它，保留地点的复合值 `place`。设备上的 `tos.settings.get` 不变。
- 插件页上引用的系统字段（manifest 的 `related`）出现在插件范围的描述里，带 `"scope": "system"`。改它们要发到 `system` 范围、带 `system` 的 `rev`；发到插件范围回 400，`reason` 为 `scope`。
- 整个范围的 `reset` 只动这个范围里 Link 能写的字段：不动隐藏字段和只能在设备上改的字段，也不动插件页上引用的系统字段。`keys` 里列了这类字段，整个请求被拒，什么都不重置。`location.name` 代表整个地点，重置它就像设备的地点选择器那样把地点各部分一起恢复；时区也只改 ThinkOS 自己的，同 §17.3。
- 写入前做和设备设置页一样的检查，但远程写入不在设备屏幕上弹出任何界面：需要在设备上走流程的，直接拒绝，由用户到设备上去做。目前只有一处：Miracast 的系统组件没就绪时打开 `cast.miracast`，回 503 `unavailable`，`fields` 里 `reason` 为 `module`。
- `secret` 字段：`value` 和 `default` 永远是空串，另带 `"set": true` 或 `false`。只能写，它的值不出现在任何响应、事件和日志里。
- 只能在设备上改的：`link.enabled`、`link.port`。照常导出，另带 `"deviceOnly": true`；写它们回 403 `device_only`。远程关掉 Link 或换端口会切断当前连接，只能回到设备前恢复。
- `rev`：每个范围一个不透明字符串，最长 64 个字符。这个范围里任何生效值变了（设备上改、别的伙伴改、升级换了默认值），它一定变；值没变时它也可以变。实现自定，例如用这个范围覆盖值的摘要加上 APK 版本。
- 冲突：没带 `If-Match` 回 428 `rev_required`；`rev` 对不上回 412 `rev_mismatch`，带当前的 `rev`。伙伴重新读取：用户改的那几项在设备上没变，就自动重放；变了，就让用户选。
- 校验以设备为准，失败回 400：`{"error": {"code": "invalid_settings", "fields": [{"key", "reason"}]}}`。`reason` 取 `type`、`range`、`step`、`choice`、`length`、`format`、`constraint`、`scope`、`unknown`；跨字段约束不满足时，两个键都列出来。

### 17.3 地点、时区和地区

设备设置页里这几种值用原生选择器：`location.name`（`source: "place"`）、`location.timezone`（`source: "timezone"`），以及插件设置里 `source: "region"` 的字段。伙伴经下面几个端点做同样的事：

| 方法与路径 | 说明 |
|---|---|
| `POST /link/v1/location/search` | 体 `{"query": "…"}`，1–80 字节。走设备原生的地点搜索：系统 `location.search_url`，同样的 DNS、HTTP 限制和中文市县区重试，最多 20 项。200 `{"items": [{id, name, detail?}], "offline": bool}`。`id` 只对发起搜索的伙伴有效，10 分钟过期。每个伙伴每秒最多 1 次 |
| `POST /link/v1/location` | 头 `If-Match`（`system` 的 `rev`），体 `{"placeId": "…"}` 或 `{"manual": {name, latitude, longitude, elevation?, timezone}}`。手填的值按设备离线手填的规则校验。设备像自己的地点选择器那样原子写入地点各字段，然后让 ThinkOS 自己的时间（时钟、日出日落、红移）跟随这个地点的时区。Android 系统时区不改：经更新器改它要求设备上 5 秒内的真实点按，只能在设备的地点选择器里做（§13）。200 `{rev}` |
| `GET /link/v1/choices/{source}` | `source` 是 `timezone` 或 `region`。200 `{"items": [{value, label, detail?}]}`，和设备上选择器的列表相同，按请求语言 |

### 17.4 事件

`{"type": "settings", "scope", "rev"}`：这个范围有变化，伙伴自己重新读取。每个范围每秒最多 1 条，最后一次变化之后一定会发。

### 17.5 不包括

- 设置页里的动作行（`type: link`，比如关机、打开安卓设置）不是设置，不导出。关机、重启这类系统操作放在 P4。
- 不改 APK 默认值层，不下载 schema，不管没装的插件。

### 17.6 新增错误码

| HTTP | code |
|---|---|
| 400 | `invalid_settings` |
| 403 | `device_only` |
| 412 | `rev_mismatch` |
| 428 | `rev_required` |

### 17.7 测试要求

- 全部可见的系统字段和全部内置插件字段：经 Link 读到的描述，与同一语言下 `tos.settings.get` 的结果逐项一致；经 Link 写入后，设备设置页显示同一个值；`reset` 后回到默认。
- `secret` 只写，任何响应、事件、日志里都没有它的值。隐藏字段和只能在设备上改的字段写不进去。
- 隐藏字段的值不出现在 Link 的任何输出里：主机测试对每个取值为非空字符串的隐藏字段，检查它不出现在所有 `GET /link/v1/settings/*` 的响应里。
- 跨字段约束失败时两个键都报出来，而且什么都没写。两个伙伴同时改同一个范围，后到的收到 412。
- 地点：离线时搜索返回 `offline: true`；经 Link 设地点后，设备设置页和时钟与在设备上选的结果一致。经 Link 设地点或重置地点都不改 Android 系统时区，主机测试覆盖“装了更新器也不调用”；真机验证 ThinkOS 自己的时区跟随。
- 整个范围的 `reset` 之后，隐藏字段、`link.enabled`、`link.port` 和插件页引用的系统字段都没变；重置 `location.name` 与在设备上恢复地点的结果一致。
- Miracast 组件没就绪时远程打开 `cast.miracast` 回 503，设备屏幕上没有出现任何界面。
- 设备设置页的外观和行为不变，原有测试照过。

## 18. P3：桌面布局（LINK-3b）

> 2026-11-25 定，ADR-050，计划见 `49` §8。完成后 `features` 增加 `deck`。

### 18.1 管什么

- 布局只管两件事：左右翻页时经过哪些页面、按什么顺序；首页、待机、睡眠各用哪一页（`home`、`ambient`、`sleep` 三个角色）。
- 不管：页面里面的排列（磁贴位置、首页卡片，由各插件自己管）；外观（ADR-017）；系统角色 `settings`、`panel`、`launcher`、`onboarding`；`live` 页面和应用。

### 18.2 存放与默认

- 存在设备本地文件 `deck.json`（应用私有目录，原子写入）。格式定义在 `shared/schema/deck/`，两端数据类由脚本生成。它不是设置项（`05` §3.2 的定义不变），也不用 SharedPreferences。
- 内容：`{"order": [页面键…], "hidden": [页面键…], "roles": {"home": 页面键, "ambient": 页面键, "sleep": 页面键}}`，各项都可以省略。页面键是 `<插件 id>.<页面 id>`。
- 出厂默认显式写在仓库里（`shared/deck/defaults.json`，打进 APK），必须和改动前设备上实际生效的一样：翻页顺序取插件目录顺序，三个角色取改动前实际落到的那三页。开工前先在参考机上读出现状，再写默认值。
- 没有文件、文件损坏或处于安全模式时，一律按出厂默认。
- 应用配置时：`order` 和 `hidden` 里都没有的页面（比如从目录装的插件、或以后出厂新增的页面）接在翻页末尾；配置里提到但已经不存在的页面忽略；角色指向的页面不在了，或者不再声明这个角色，退回默认。

### 18.3 规则

- `order` 和 `hidden` 里只能放可以进翻页的页面：不是 `live`，也不带 `settings`、`panel`、`onboarding` 这几个系统角色。`launcher` 例外：它的页面（现在是 `tiles.apps`）和改动前一样在翻页里，可以排序和隐藏；但 `launcher` 角色本身只由内核按声明分配，不能改。同一页不能两处都有。
- 角色只能给声明了它的页面（manifest 的 `pages[].roles`）。这次新增三个候选：`tiles.main`、`aero.main` 声明 `home`，`clock.face` 声明 `ambient`。默认分配不变。
- 角色只按配置或出厂默认分配。新装的插件即使声明了角色，也不会自动占用，要在伙伴里选。第三方插件仍不能声明任何角色（registry 的现行规则，不变）。
- **从仓库装的插件，页面都是“应用”**（`PluginRuntime` 里 registry 来源的页面一律标为应用，ADR-035、ADR-040）：不在翻页序列里，从应用磁贴页打开，所以不出现在 `order`、`hidden` 和 `pages` 里，也不能选作角色。只有出厂自带的、以及从目录装的（`local` 来源）插件，页面才可能进翻页。这是现有的隔离，布局不改它。
- 首页不能隐藏，翻页里至少有首页这一页。
- 红移和睡眠的规则照旧，比如夜里隐藏待机页、换成睡眠页（ADR-048）。默认配置下，夜里哪些页被隐藏、怎么切换，和改动前逐项一致。分配为 `sleep` 的那一页夜里永远不隐藏，即使它也声明了 `ambient`；同一页同时分配为 `ambient` 和 `sleep` 时按 `sleep` 处理，不做从待机到睡眠的切换。
- 远程改布局不立刻换屏幕：当前页照旧，下一次翻页、按 Home、进入待机或睡眠时才按新布局走（§13）。

### 18.4 端点

| 方法与路径 | 说明 |
|---|---|
| `GET /link/v1/deck` | `{rev, order, hidden, roles, defaults: {order, roles}, pages: [{key, plugin, title, roles, inDeck}]}`。`pages` 是全部可以进翻页的页面；`title` 按请求语言；`roles` 是这一页声明的角色 |
| `PUT /link/v1/deck` | 头 `If-Match`，体 `{order, hidden, roles}`。校验后原子写入，回 200，内容同 `GET`。不合法回 400 `invalid_deck`，带 `problems: [{key?, reason}]`，`reason` 取 `unknown_page`、`not_navigable`、`role_not_declared`、`home_hidden`、`duplicate` |
| `DELETE /link/v1/deck` | 头 `If-Match`。删掉配置，回到出厂默认。200，内容同 `GET` |

- 只给 `owner`。`rev` 的规则同 §17.2，412 和 428 也一样。`order` 加 `hidden` 最多 64 项。
- 事件 `{"type": "deck", "rev"}`：布局变了（伙伴改、设备上恢复默认、装卸插件）。

### 18.5 设备上

- 设置的“系统”分区加一行“恢复默认布局”（动作行，带确认），只在存有布局配置时出现。伙伴不在身边时，也能在设备上撤销布局改动（ADR-015）。按 ADR-044，不加说明文字。
- 安全模式忽略布局配置。

### 18.6 测试要求

- 没有配置时，翻页顺序和三个角色与改动前逐项一致（在参考机上对比改动前后）。
- 改顺序、隐藏页面、把首页换成 `tiles.main` 或 `aero.main`、换待机页之后，设备上翻页、按 Home、进入待机和睡眠的结果都对；改的那一刻屏幕不跳。
- 从目录装一个临时插件（`local` 来源），它的页面接在翻页末尾；卸掉它，配置里它的条目被忽略，角色退回默认。从仓库装的插件，页面是应用，翻页顺序和当前页都不变。
- 配置文件损坏或处于安全模式时，按默认运行，不崩。
- `tiles.apps` 可以排序和隐藏，`launcher` 改不了。默认配置下，白天和夜里的翻页、隐藏和切换，与改动前的记录（`artifacts/link/LINK-3b/reference-layout.json`、`before-role-transitions.log`）一致。`clock.face` 同时设为待机和睡眠时，夜里不隐藏它，也不会在它自己身上反复切换。
- 在设备上“恢复默认布局”，结果与 `DELETE` 一致，伙伴收到 `deck` 事件。

## 19. P4：插件、更新、诊断、备份（LINK-4）

> 2026-11-25 定，ADR-050，计划见 `49` §13 P4。完成后 `features` 增加 `plugins`、`update`、`diagnostics`、`backup`。

### 19.1 原则与不做的事

- 全部只给 `owner`，`control` 回 403。
- 遵守 §13：远程请求不在设备屏幕上弹界面，也不做要求设备上真实点按的操作。所以 P4 **不做**：
  - 立即安装系统更新（会重启应用，只能在设备上做，或等“自动安装更新”在安静时段做）；
  - 关机、重启（`thinkos-power` 的关机要真实点按，重启没有现成命令）；
  - 开发推送（把没签名的插件推到设备上，需要在设备上确认，等以后单独设计）；
  - 停用某个插件（设备上没有这个概念，卸载就是停用）。
- 安装和更新插件的确认由伙伴上的用户给出（D4、ADR-050），见 §19.2，设备屏幕上不出现确认框。只有签名仓库里的插件走这条路；`system.*` 权限的插件仓库本来就不收，这里也装不了。

### 19.2 插件

| 方法与路径 | 说明 |
|---|---|
| `GET /link/v1/plugins` | `{rev, items: [{id, name, version, source, removable, autoUpdate?, pages: [页面键], permissions: [], update?: {version}}]}`。`source`：`builtin`（出厂自带）、`registry`（从签名仓库装的）、`local`（从目录装的，只读）。`autoUpdate` 只有 `registry` 的有 |
| `GET /link/v1/plugins/catalog` | 查询参数 `query`、`tag`、`offset`、`limit`（最多 50）、`refresh`。返回设备签名目录的一页，字段和 `tos.plugins.catalog()` 一样：`{items: [{id, name, summary, author, repo, license, tier, version, commit, digest, size, permissions, why, tags, installed, update, revoked, error}], total, offset, configured, refreshing, error, expired}`。文字按请求语言 |
| `POST /link/v1/plugins/{id}/install`、`…/update` | 体 `{"consent": {"repo": "…", "commit": "…", "tier": "…", "permissions": ["…"]}}`。设备本来要用户确认的情况（第一次安装、权限变多、来源仓库变了）必须带 `consent`，其余可省略。成功受理回 202 `{"state": "installing"}` |
| `PUT /link/v1/plugins/{id}/auto` | 体 `{"on": true}`，开关这个插件的自动更新 |
| `DELETE /link/v1/plugins/{id}` | 卸载。只有 `source` 为 `registry` 的可以，其它回 409 `not_removable`。回 200，内容同 `GET /link/v1/plugins` |

- **确认怎么给**：伙伴先从 `catalog` 拿到这个插件现在的 `commit` 和 `permissions`，给用户看来源、权限和原因（`why`），用户确认后，原样带回 `consent`。设备拿自己刚验过签名的目录再算一遍：`repo`、`commit`、`tier` 和权限列表一个字都不能差，不然回 409 `consent_mismatch`，带当前的 `offer`（含这四项），伙伴重新给用户看。`consent` 必须覆盖设备上原生确认框拿来让用户做决定的每一项（来源仓库、提交、层级、权限），所以以后确认框再多显示一项，这里也要同步加。`consent` 里的四项缺一项，回 400 `invalid_args`。这样即使新旧版本同一个提交、同样的权限，只是来源仓库换了，设备也能核实伙伴展示过新仓库。需要确认但没带 `consent`，回 428 `consent_required`，也带 `offer`。设备上不弹任何东西。
- 安装是后台任务：同一时间只有一个，再来回 409 `busy`。进度和结果经事件 `plugin` 发出，也可以 `GET /link/v1/plugins` 看。设备此刻不能装（正在放视频或投屏、插件数达到上限、目录暂不可用）回 503 `unavailable`；目录里把这个版本撤销了、版本不比已装的新等，回 422 `plugin_rejected`，`reason` 取设备给出的原因。
- 从仓库装的插件，页面都是应用（§18.3）：不进翻页，装、卸、更新都不改变翻页顺序、三个角色和当前页，设备屏幕上什么都不跳。伙伴的插件列表照常列出它的页面（`pages`），它们在设备的应用磁贴页里出现或消失。只有当“可以进翻页的页面”的集合真的变了（目前只会因为出厂或 `local` 来源的变化发生），才按 §18 更新布局的 `rev` 并发 `deck` 事件。
- 设备断网、目录过期或没配置时：`catalog` 回 `configured` 和 `expired` 的真实状态，安装回 503。已装插件照常运行。

### 19.3 系统更新

| 方法与路径 | 说明 |
|---|---|
| `GET /link/v1/update` | 设备公开的更新状态，就是 `shared/schema/update/status.json` 的文档，原样返回（版本、通道、阶段、能否检查和下载、系统组件清单等） |
| `POST /link/v1/update/check` | 检查更新。回 202，结果看事件和 `GET`。`can_check` 为假时回 409 `not_applicable` |
| `POST /link/v1/update/download` | 下载已经找到的新版本（只下载，不安装）。回 202。`can_download` 为假、或者设备正在放视频或投屏时回 409 `not_applicable` |

- 没有安装的路由，`POST …/update/install` 回 404。伙伴在 `can_install` 为真时只提示“新版已下载，请在设备上安装，或等安静时段自动安装”。
- “自动安装更新”是普通设置（`update.auto_install`），可以经 §17 改。
- 事件 `{"type": "update"}`：状态变了，伙伴自己重新读 `GET`。每秒最多 1 条，最后一次变化之后一定会发。

### 19.4 诊断

`GET /link/v1/diagnostics` 返回一份给人看的诊断包，不超过 256 KiB：

```json
{
  "generatedAt": 1795600000000,
  "app": {"version": "0.1.47", "code": 1047, "api": 15},
  "device": {"model": "starfire", "sdk": 27, "abi": "armeabi-v7a", "locale": "zh-Hans", "timezone": {"thinkos": "Asia/Shanghai", "android": "Asia/Hong_Kong"}},
  "modules": [{"id": "timesync", "version": "v1.1"}],
  "link": {"enabled": true, "port": 8766, "clients": 1},
  "plugins": [{"id": "weather", "version": "0.1.0", "source": "builtin", "state": "running"}],
  "overrides": {"system": ["units.system", "location.name"], "plugins": {"weather": ["interval"]}},
  "crashes": {"count": 0, "last": null},
  "storage": {"freeBytes": 3221225472, "reserveBytes": 1073741824},
  "update": {}
}
```

- `plugins[].state`：`running`、`stopped` 或 `error`（带 `error`，是设备给出的简短原因）。`update` 取 §19.3 的状态里设备自己生成的结构化字段（版本、通道、阶段、各项能否、组件清单的 id 与版本）。**设备从网络或插件拿到的自由文本一律不进诊断包**：更新说明 `notes`、结果里的 `message`、`notes`、`reason` 整个去掉（schema 里必填的文字置为空串），`plugins[].error` 只给设备自己的原因代码，`crashes.last` 只有时间和类型代码，不含异常消息。`GET /link/v1/update` 本身照原样返回，只有诊断包里的副本是这样处理的。诊断包里每个字符串字段，要么是设备自己生成的枚举、版本号、id，要么不出现。
- **不含**：令牌、密钥、`secret` 字段、任何设置的值（`overrides` 只列改过的键名，因为地点等设置涉及隐私）、完整的网络地址、别的应用的信息。
- 查询参数 `logs=1` 时另加 `logs`：最近最多 500 条应用日志，同 `GET /link/v1/logs`。
- 日志和截屏仍用 §16.6 的端点。

### 19.5 备份与恢复

备份是一份 JSON（`thinkos-backup`），不超过 1 MiB：

```json
{
  "format": "thinkos-backup", "version": 1, "model": "starfire", "api": 15,
  "settings": {"system": {"units.system": "metric"}, "plugins": {"weather": {"interval": 30}}},
  "deck": {"order": [], "hidden": [], "roles": {}},
  "plugins": [{"id": "radio2", "version": "1.0.0", "repo": "owner/repo", "commit": "…"}]
}
```

- `GET /link/v1/backup`，查询参数 `location=1` 时才带地点（`location.*` 各项），默认不带：地点是隐私，由伙伴问了用户再要。
- **只含**：设备上改过的系统设置和插件设置（“设备上修改”层）、布局配置（没有就是 `null`）、从仓库装的插件清单（`source` 为 `registry`，只记来源，不含文件）。
- **永不含**：`secret` 字段、`link.*` 和其它只能在设备上改的字段、`onboarding.*` 这类内部进度、令牌和配对记录、设备身份和证书、媒体库里的文件和相册（照片、音乐在 `library` 里单独取，相册由伙伴按自己的同步来源重新同步）。
- **恢复是合并，不是替换**：只改备份里明确列出的键，备份里没有的键一律保持设备现状，不删、不重置。这样把一台设备的备份恢复到另一台，不会意外删掉目标设备上自己的设置。具体规则：
  - 设置：每个范围只写备份里列出的键，每个范围全成或全拒；插件范围对应的插件没装，这个范围整体被拒，`reason` 为 `not_installed`；
  - 布局：备份里 `deck` 是对象就按 §18 写入；是 `null`（源设备没有改过布局）就把目标设备恢复成出厂布局；没有 `deck` 这个键（手写的备份）就不动；
  - 地点：备份没带地点（默认）时，目标设备的地点原样保留，一个字不动；带了才按 §17.3 整体写入。
- 恢复分两步，让用户先看到会改什么：
  1. `POST /link/v1/restore/preview`，体是备份。设备逐项按 §17、§18 的规则校验，回 `{planId, settings: {changes: [{scope, key, from, to}], rejected: [{scope, key, reason}]}, deck: {change: bool, problems: [{key?, reason}]}, plugins: {missing: [{id, version, offer}], installed: [id]}}`。`planId` 是这份计划的摘要。`rejected` 的原因同 §17.2（`unknown`、`type`、`range` 等），另有 `not_installed`，备份来自别的型号时，这里的键可能不认识。`offer` 为真表示设备的目录里现在有它，可以按 §19.2 去装。
  2. `POST /link/v1/restore`，体 `{"planId": "…", "backup": {…}}`。设备重新算一遍计划，摘要不同回 409 `plan_changed`（这中间设备上有人改过设置）。相同就应用：每个范围的设置原子写入（有一项不合法，这个范围一项都不写，并在回应里列出），布局按 §18 写，不立刻换屏幕。回 200，内容同 preview 的 `settings`、`deck`，另有 `applied`。
- 恢复不装插件。`plugins.missing` 交给伙伴，让用户逐个按 §19.2 确认安装。不碰 `link.*`、不碰令牌和配对。
- 这两个请求的体最大 1 MiB（§8 的 64 KiB 上限对它们放宽）。
- 备份不加密。伙伴把它当作普通文件交给用户，提示里要写明含不含地点。

### 19.6 事件

| 事件 | 说明 |
|---|---|
| `{"type": "plugins", "rev"}` | 已装插件变了（装、卸、更新、自动更新）。伙伴重新读 `GET /link/v1/plugins`。每秒最多 1 条，最后一次变化之后一定会发 |
| `{"type": "plugin", "id", "state", "error"?}` | 一次安装的进度：`installing`、`installed`、`failed`。每个插件每秒最多 2 条 |
| `{"type": "update"}` | 见 §19.3 |

### 19.7 新增错误码

| HTTP | code |
|---|---|
| 400 | `invalid_backup`（带 `problems`） |
| 409 | `not_removable`、`consent_mismatch`、`plan_changed` |
| 422 | `plugin_rejected` |
| 428 | `consent_required` |

### 19.8 测试要求

- 插件列表和目录与同一语言下的 `tos.plugins.catalog()` 一致。目录用现有的本地签名夹具和局域网镜像（REG-2、REG-2b 的做法）；夹具用不上时，主机和 JVM 测试照做，真机项标“待人工”，不用别的办法冒充。
- 安装：缺 `consent` 回 428；`consent` 缺 `repo`、`commit`、`tier`、`permissions` 任一项回 400；`consent` 和目录对不上回 409（四项分别改一个字都要失败，包括只换来源仓库、提交和权限都不变的那种）；对上了才装；这几步设备屏幕上都没有出现界面。权限变多的更新也一样。卸载后布局和 `deck` 事件正确，设备上显示的页面不跳。
- 更新：设备已是最新时，`check` 后状态是“已是最新”；没有安装路由；视频或投屏时 `download` 被拒。
- 诊断：往设备里写几个哨兵值（`secret`、地点、完整地址），诊断包里一个都找不到。再把哨兵值放进更新说明、更新结果的各个文字字段、插件错误和崩溃消息，`GET /link/v1/update` 原样返回它们，诊断包里一个都找不到。
- 备份：往返一致（备份，改几项设置，恢复，备份里列出的键和备份一致）；备份里没有的键，恢复后保持恢复前的值；备份没带地点时，目标地点不变；`deck` 为 `null` 时恢复成出厂布局，没有 `deck` 键时布局不动；默认不含地点；`secret`、`link.*`、`onboarding.*`、令牌不在包里；备份里放进不认识的键，只被报告、不被写；`planId` 不符回 409；用别的型号的备份（模拟器）恢复，不认识的键被拒绝，其余成功；恢复前后设备状态按 §11H 的规矩存档和核对。
