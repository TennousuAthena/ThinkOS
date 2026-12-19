# 51 · LocalSend 接收

> 2026-12-16，ADR-051（提议，待所有者确认）。设备只做**接收**：手机、电脑上装了 LocalSend 的人，把照片、音乐、视频和别的文件发到设备，设备上什么都不用装。
> 与伙伴的 Link（`50`）是两条独立的路：Link 是配对后的管理通道，LocalSend 是当场同意的投递。两边可以单独开关，互不依赖。
> 协议原文：[localsend/protocol](https://github.com/localsend/protocol)（v2.2，线上版本号写 `2.0`）。本文只写 ThinkOS 讲的那一半和它的取舍。

## 1. 一页纸

- **做**：被发现；收任何文件（照片、音乐、视频进各自的库，其余进“下载”文件夹）；每一次都由设备前的人在屏幕上点“接收”；设备自己拒绝时，在屏幕上说明原因。
- **不做**：发送；下载接口（`prepare-download`、`download`，让浏览器取文件）；PIN；收文字消息；历史、收藏、联系人；`http` 明文模式。
- **默认关**（`localsend.enabled`）。睡眠模式里不回应（DEC-10：睡眠没有例外）。
- **没装任何东西就能用**：别人手机上的 LocalSend 在“附近设备”里看到设备名，点选、发送。

## 2. 协议：我们讲的那一半

端口默认 53317（`localsend.port`，被占用时依次试到 +4），TLS 上跑 HTTP/1.1，只绑 Wi-Fi 或以太网的 IPv4 地址；每个连接一个请求。

| 请求 | 回应 |
|---|---|
| `GET /api/localsend/v2/info` | 200，设备自述（别名、型号、`mobile`、证书指纹、`download:false`） |
| `POST …/register` | 200，同上；体不是合法的对端自述 400 |
| `POST …/prepare-upload` | 见 §3 |
| `POST …/upload?sessionId&fileId&token` | 200；403 会话、文件、令牌或来源地址不对；409 另有会话或文件已收；400 缺参数或长度不等于声明的大小；411 没有 Content-Length；413 声明的长度超过 4 GiB（各类型的上限在 `prepare-upload` 就把文件排除了）；422 SHA-256 或文件头不符；500 空间不够 |
| `POST …/cancel?sessionId` | 200（只有发起这次会话的地址能真正取消） |
| 其它 | 路径不存在 404；方法不对 405；v1 路径、下载接口 404 |

**发现**：UDP 多播 `224.0.0.167:<端口>`。启动时连发三次公告（`announce:true`）。听到别人的公告（`announce:true`，指纹不是自己、端口 ≥ 1024、来源是私网）就自我介绍：先向对方的服务器 `POST register`（TLS 只信公告里写的那个指纹），不行再用多播回一条 `announce:false`。每个来源每 10 秒最多回 4 次，总共 20 次，最多记 64 个来源。多播绑不上时服务器照常工作，对方走 LocalSend 的“扫描局域网”也找得到。

**证书与指纹**：设备自己的 P-256 密钥（AndroidKeyStore，不可导出）加自签名证书，指纹是证书 DER 的 SHA-256（小写十六进制）。别名 `thinkos-localsend-identity-v1`，与 Link 的身份分开：关掉一个不影响另一个，清除一个不牵连另一个。

## 3. `prepare-upload`：当场问一次

1. 解析（§5 的上限）。设备在睡眠、已有会话或正在问别人 → 403 或 409；刚被这个地址拒绝过 → 429。
2. 每个文件按扩展名分到图片、音乐、视频三个库（与 Link 同一套规则：`LinkMediaType`，大小不超过该库的上限）；**其余一律进“下载”文件夹**：文档、压缩包、程序，还有 API 27 解不了的 HEIC 照片。只有空文件和超过 4 GB 的文件不收，它们不出现在回答里，并在确认窗里计为“N 个文件不支持”。**一个都不能收，或者空间不够，直接 403，并在屏幕上写明原因**（见 §6），日志里留一行原因（不含文件名）；这种自动拒绝不算“被拒绝过”，发送者马上重发不会被 429。
3. 屏幕上弹出确认：发送者别名、文件数、总大小；“接收”“拒绝”。60 秒没人点算拒绝。
4. 接收：回 `sessionId` 和每个文件各一个令牌；拒绝或超时：403，同一地址 10 秒内不再被问（429）。

## 4. 收一个文件

- 写在目标目录里的隐藏文件 `.thinkos-ls-<随机>.part`，边写边算 SHA-256，读满声明的大小为止，多一个字节也不读。
- 写完：`fsync`；核对文件头（与扩展名相符）；核对对方给的 SHA-256；在同一目录里原子改名；`fsync` 目录；记入媒体库并通知插件刷新。**不覆盖已有文件**：重名加 ` (2)`、` (3)`，大小写不同也算重名；名字很长时先让主干让位，序号不会被截掉。
- 名字只是建议：取最后一段，去掉分隔符、控制字符和 `\/:*?"<>|`，去掉开头的点，不超过 255 字节并保留扩展名。`../../x.png` 收成 `x.png`。
- 落点：图片 `Pictures/`（应用私有），音乐 `/sdcard/Music`，视频 `/sdcard/Movies`，与 Link 共用 `linkMediaPaths`；其余 `/sdcard/Download`（“文件”应用里的“下载”），收完通知媒体扫描。写 `Download` 要写存储权限，正式包是 Device Owner，自己授予。
- **时钟优先**（ADR-029）：写文件的线程是后台优先级；读写 64 KiB 一块；写到每 8 MiB 再看一次保留空间。
- 被取消、断开、超时、哈希不符：part 文件立即删除；崩溃留下的在下次启动时清掉（超过 10 分钟的）。
- 会话两分钟没有任何字节就作废；发送方取消、设备上点“取消”、关掉设置，都会让正在写的文件在下一块读之前停下。

## 5. 安全模型

这是第一个对局域网里任何人开放、不需要先配对的入口。所以接收靠三层：**默认关；每一次人当场点；其余全部有界**。

| 威胁 | 对策 |
|---|---|
| 陌生人刷屏式地发请求 | 同时只有一个问题或一个会话（409）；被拒绝的地址 10 秒内回 429；60 秒无人应答自动算拒绝 |
| 没点接收就写盘 | 令牌在 `open` 时才生成；`upload` 在读请求体之前先核对会话、文件、令牌（`preflight`），不对就不读 |
| 别的地址冒用会话 | `upload` 还要核对来源地址等于开会话的地址；令牌用定时比较 |
| 无限长的请求体 | 流式请求体必须带 Content-Length（411），不超过 4 GiB 且不超过该类型上限；只读声明的长度；整个请求体不进内存；每次读最多静默 20 秒 |
| 超大 JSON、深嵌套、重复键、坏 UTF-8 | 请求 1 MiB，多播包 4 KiB；解析器深度 ≤ 16、节点 ≤ 16384、重复键直接拒绝、整数溢出拒绝；文件 ≤ 100 个；id ≤ 128 字符；名字 ≤ 1024 字符 |
| 用名字逃出目录、写隐藏文件、覆盖 | §4 |
| 改了扩展名的图片、音乐、视频 | 这三类的文件头必须与扩展名相符；“下载”里的文件按原样收，不看内容，也不会被系统当成媒体 |
| 用别名冒充别人 | 别名里的控制、格式、双向、零宽字符去掉，折叠空白，最多 64 字符；确认框里只显示这个别名 |
| 把设备当放大器或扫描器 | 多播回复限速（§2）；只回私网来源；对方写的端口必须 ≥ 1024；出站 TLS 只信公告里的那一个指纹 |
| 外网或移动网络 | 只绑 Wi-Fi 或以太网的 IPv4 地址；只接受私网来源（调试版额外允许回环） |
| 点击劫持 | 确认窗是原生整屏窗口；“接收”走和插件安装同一个 `NativeTouchGate`：只认触摸屏上一次新的、未被遮挡的单指抬起，点击回调、无障碍调用、注入的事件都不算；窗口出现后的前 0.7 秒不接受；返回手势等于拒绝 |
| 填满存储 | 开始前和写到每 8 MiB 时都核对保留空间（`link.storage_reserve_mb`，默认 1024 MiB） |

## 6. 设置与界面

- `localsend.enabled`（“媒体与投屏”里，默认关，打开时提示“同一网络里的任何人都能发起文件传输”）；`localsend.port`（进阶，默认 53317）。别名沿用 `cast.name`，空则 `ThinkOS-XXXX`。
- 确认窗（`LocalSendDialog`）按 OS 其它原生窗口的做法画：整屏主题底色，不压暗、不画阴影和边框，只用 72、32、18、14sp 四档。提问时：发送者别名（32sp）；“N 个文件”和总大小同一行；文件卡片里列前 5 个文件（保存时的名字，中间省略，右边是各自的大小），多的写“另有 N 个”，被排除的写“N 个文件不支持”（警告色）；卡片下一根 4dp 的倒计时条表示还剩多少时间；底部两个大按钮“拒绝”“接收”（接收用强调色）。短内容垂直居中，长内容滚动。接收后同一个窗变成 72sp 的百分比、4dp 进度条、正在写的文件名、“已收 / 总量 MB”，多个文件时前面加“第几个/共几个”，只剩“取消”。没有任何说明文字（ADR-044）。
- 前台不是 ThinkOS（例如在安卓应用里）、睡眠、别的对话框占着焦点：不弹，直接算拒绝。
- 收完：用现有的提示条显示“已收到 N 个文件”。
- **设备自己拒绝时不沉默**：屏幕上用 OS 的提示条写发送者的名字和原因（ThinkOS 不在前台时改用系统提示），日志里留一行原因，从不写文件名。原因四种：文件为空或超过 4 GB；存储空间不足（或写不进）；60 秒没有回应；ThinkOS 不在前台。睡眠模式里仍然完全沉默（DEC-10）。只有人点“拒绝”或没有回应才让同一地址 10 秒内不再被问，自动拒绝不会。
- **文件大小不随语言变**：一律 `B`、`KB`、`MB`、`GB` 和半角数字（`LocalSendSize`，1000 进位，小于 100 保留一位小数，不写 `.0`），不用安卓自带的 `Formatter`（它把单位译成“千字节”“兆字节”，其他语言也各写各的）。
- 文案 11 种语言：`setting_localsend_*`、`localsend_*`（10 个键，不含大小单位）。

## 7. 代码

`android/app/src/main/java/moe/kiwi/thinkos/localsend/`

| 文件 | 内容 |
|---|---|
| `LocalSendModels.kt` | 协议数据、严格解析、查询串、设备自述；所有来自网络的 JSON 只在这里读 |
| `LocalSendSessions.kt` | 唯一的会话、令牌、冷却、超时；不碰磁盘和网络 |
| `LocalSendNames.kt` | 名字清理、选库、重名 |
| `LocalSendLanding.kt` | 流式写入、校验、原子改名、登记、清理 |
| `LocalSendDiscovery.kt` | 多播收发、回复限速、对对方的 `register` |
| `LocalSendHost.kt` | 生命周期、路由、确认与上传的串联 |
| `LocalSendDialog.kt` | 确认窗与进度（整屏原生窗口，真实触摸才能接收） |
| `LocalSendSize.kt` | 文件大小的写法（所有语言一样） |

对既有代码的改动：`net/HttpServer.kt` 新增流式请求体（`streamBody`、`BodyStream`，默认关，既有调用不变）；`LinkIdentity.load` 多一个别名参数；`link/LinkMediaRoots.kt` 把媒体库根目录抽成共用函数；`RuntimeHost`、`RuntimeObservers`、`MainActivity` 各接一个钩子；设置项与文案。

## 8. 验证

**已通过（2026-12-16，主机）：**

- 新增 43 个单元测试：协议畸形输入、名字、会话状态机、落盘（真实文件系统）、`HttpServer` 流式请求体（真实套接字）。
- 变异检查：分别去掉“来源地址核对”“哈希核对”“必须带长度”，对应测试各自变红；已还原。
- 全套门禁：1300 个单元测试 0 失败，`lintDebug` 0 错误，APK 只含 `armeabi-v7a`，`gen_android_strings.py --check`、`package_plugins.py --validate-only`、`go test`、ADR-044 界面克制测试通过。
- 生成物：`PluginSchema.kt` 的 `relatedKeys` 随新设置项更新。

**设备实测（2026-12-16，联想 StarView HUA0BWUT，Android 8.1，真触摸）：**

- **做法**：同源码的独立夹具包 `moe.kiwi.thinkos.lstest`，不动正式 ThinkOS：

  ```bash
  cd android && ./gradlew --offline -PregistryFixtureProbe=true -PregistryFixturePublic=<一次性公钥> \
    -PfixtureIdSuffix=.lstest -PfixtureLabel="LocalSend 测试" assembleRegFixture
  ```

  公钥文件用 `tools/tests/registry_fixture_origin.py prepare` 在 `/private/tmp/reg2b-<run>` 生成，测完删除。不直接装到正式包上，有三个原因：设备在**锁定任务模式**，`am start` 别的包返回 101，只能像人一样从“安卓应用”网格点开；已装的 0.2.1 版本号高于这个工作树的 0.1.47，`install -r` 是降级；设备上还有 REG-2b 留下的旧夹具 `moe.kiwi.thinkos.regfixture`（0.1.30，带它的账本和缓存），不能覆盖也不能卸，所以给 `regFixture` 加了两个默认值不变的构建参数 `fixtureIdSuffix`、`fixtureLabel`。
- **正式 ThinkOS 没有被动**：没装、没更新、没停、没改设置；结束时仍是 0.2.1，PID 不变，锁定任务仍在，旧夹具原样。夹具包测完卸载，只带走自己的数据。
- **结果**：`python3 -I tools/tests/localsend_device.py --discovery --shots <目录>` 连跑两轮，各 **49 项通过，0 失败**（`artifacts/localsend/LS-2/device-run4.log`、`device-run5.log`，截图在 `screens/`）。此前三轮失败都是测试自己的问题，不是产品的：`am start` 被锁定任务拒绝；检查里 `adb shell -T` 把 `ls` 的报错放进 stderr，数出 0；20 MB 在 1.3 秒内传完，取消点按赶不上（改成先发 2 MB 暂停，点了取消再发剩下的）。
- **覆盖**：`info`、`register`、v1 路径与下载接口 404、畸形请求体；只有不能用的文件时直接 403、不打扰人；屏幕上点“拒绝”→403，同一地址马上再问→429；点“接受”→会话，只有能用的文件有令牌；第二个发送者→409；错误令牌、错误会话、未知文件→403/409；没有长度→411；长度与声明不符→400；SHA-256 不符→422 且不留文件；`../../x.png` 收成 `x.png` 且整个 `/sdcard` 里只有这一份；20 MB FLAC 流式收完，哈希一致（16 MB/s，功能检查，不是性能数据）；不留 part 文件；发送者 `cancel`→会话作废；传输中在屏幕上点“取消”→设备拒收剩下的部分，不留半截文件；关设置→端口关闭。
- **多播发现**（设备上用 root `tcpdump` 旁听设备自己发出的包，Mac 只发不收，不碰防火墙）：设备启动时在 `224.0.0.167:53317` 发出 `announce:true` 的公告（端口、https、版本 2.0、`download:false` 都对）；收到别人的公告后先向对方 `register`（看到发往 Mac 的 TCP SYN），不通再用多播回一条 `announce:false`。
- **对话框**：截图见 `artifacts/localsend/LS-2/screens/`。提问时显示发送者别名、“1 个文件（1.2千字节）”、“拒绝”“接收”；接受后同一个框变成进度条和“取消”。它是标准的白色 AlertDialog，和配对框一样，没有跟深色主题配色。

**装到设备上的正式包（2026-12-16，所有者说明这是测试机、可以任意调整）：**

- **做法**：Link 分支基线是 0.1.47、设备是 0.2.1，所以没有降级安装，而是在一棵一次性的工作树 `ThinkOS-localsend-install`（分支 `localsend/install-test`，从 Link 分支的 `6a1a6ed8` 分出）里把 main 合进来（`git merge --no-commit`，**没有提交**，合并还停在进行中），再叠上本分支的改动，用所有者的签名构建（`keystore.properties` 是指向主树那份的软链接，没有读、没有复制），`tools/deploy.sh --no-build` 覆盖安装。结果是 0.2.1（versionCode 2001）、debug 变体、同一个签名，数据保留。
- **合并冲突**（273 个文件里 7 个）：`AGENTS.md`、`README.md`、`testNative/run.sh` 取 main 的版本（所以 Link 在 `run.sh` 里新增的原生测试调用没有带过来，真合并时要补）；`RuntimeHost.kt` 保留 Link 的 `deck` 块并补上 main 的 `locationProvider`；`LuaBootstrap.kt` 采用 main 的惰性命名空间，再把 Link 的 `settings.layoutConfigured`、`resetLayout` 和整个 `tos.link` 放进去；`SettingsStore.kt` 保留 Link 的 `validateMany`，让它和 `resetKeys` 都调用 main 的 `checkPair`，并把 Link 要的 `first`、`second` 放进 `checkPair` 的错误详情；`SystemSettingsVisibilityTest.kt` 按合并后的 schema 补上 `sleep.tap_reset_s`。这是给 Link 开发会话的参考，不是定稿。
- **门禁（合并后的树）**：1356 个单元测试 0 失败，lint 0 错误，APK 只含 armv7。
- **回滚**：`adb install -r -d artifacts/localsend/LS-2/rollback/base-0.2.1.apk`（原来那版 0.2.1 发布包，SHA-256 前 16 位 `1a8898a8823f605e`；数据不动）。
- **正式包上的真机测试**：`python3 -I tools/tests/localsend_device.py --installed --package moe.kiwi.thinkos --discovery --leave-on`，**64 项通过，0 失败**（`artifacts/localsend/LS-3/device-installed-plain.log`）。其中新增：空文件被拒时屏幕上写明“文件为空或超过 4 GB”、日志里有 `refused: nothing`、发送者马上重发不被 429；PDF 和 HEIC 照常弹出确认窗；`.exe` 和 `.HEIC` 收进 `/sdcard/Download`、哈希一致、不进相册。在锁定任务模式下，确认窗能显示、能点按；新增检查：文件名显示、大小写成 KB/MB 而不是汉字、7 个文件时只列 5 个并写“另有 2 个”、被排除的文件另外计数、传输中有百分比和 “MB” 进度。截图在 `artifacts/localsend/LS-3/screens-ui/`。结束时 LocalSend 保持开启，设备名 `ThinkOS-725E`。（第一版确认窗是窄的白色 AlertDialog，48 项通过，见 `screens/`。）

**没有被这次实测覆盖的：**

- **真实的 LocalSend 客户端**（§9 的 1、2、4、5、6）。这里的发送端是我按协议文本写的；没有手机，`AGENTS.md` 也不让我下载并运行别人的程序，Mac 窗口不能由 Agent 点。
- **睡眠不回应、模式切换、关设置后多播锁释放**：只在夹具上验证了关设置后端口关闭。
- **性能**：待机 10 分钟、传输期间钟面、峰值内存都没跑（要先告知所有者；而且夹具下是双运行时，数据不能当产品指标，见 `tools/REGISTRY-FIXTURE.md`）。
- **基线**：这个工作树是 0.1.47（Link 分支的基线）。设备上现在装的是在一次性的合并树里构建的 0.2.1；Link 分支本身还没有跟上 main，合并没有提交。

## 9. 没验证的兼容性风险

1. **官方客户端是否接受 P-256 证书。** 协议说客户端不校验证书，只记指纹；官方应用自己用 RSA。没有用真实的 LocalSend（iOS、安卓、Mac、Windows）测过。
2. **指纹格式。** 我们的指纹是小写十六进制 SHA-256；协议没规定大小写或分隔符。
3. **iPhone 的照片常是 HEIC。** API 27 解不了，所以 HEIC 不进相册，按原样进“下载”，在“文件”应用里能看到，但设备上打不开。要让照片出现在相册，需要发送方发 JPEG（iPhone：设置，相机，格式，选“兼容性最佳”），或以后由伙伴转换（`49` §7.5）。
4. **每个请求一个连接。** 我们回 `Connection: close`，协议允许；官方客户端应能重连，没测。
5. **上传必须带 Content-Length。** 如果某个客户端用分块传输，会得到 411。
6. **iOS 的 LocalSend 能不能收多播。** 收不到时靠它的“扫描局域网”：它对设备地址 `POST register`，我们回自述，设备仍会出现，只是慢一点。
7. **多播耗电。** 开着时持有 Wi-Fi 多播锁；关掉设置就释放。待机耗电没测。

## 10. 交给所有者

1. **真实客户端。** 手机上的 LocalSend（安卓和 iPhone 各一次）：在“附近设备”里看到设备名；发一张 JPEG、一首 FLAC；记下 §9 各项的结果。设备测试脚本要在设备上有一个能收的包才行，见第 2 条。
2. **装到正式包上。** Link 分支（`link/p0-probes`）基线是 0.1.47，main 已到 0.2.1，设备上是 0.2.1。要么 Link 分支先合上 main，再把本分支叠上去，用你本机的签名构建；要么只在夹具上继续测。我没有动 Link 分支，也没有合并 main。
3. **性能。** 在最终要装的包上按 `36` §0.4 做待机 10 分钟和时钟精度；传输期间的钟面单独看一次。要先告知你，我不会在夹具上跑。
4. **构建参数的去留。** `android/app/build.gradle.kts` 的 `fixtureIdSuffix`、`fixtureLabel` 和 `src/regFixture/AndroidManifest.xml` 里的 `${fixtureLabel}` 是为了不撞 REG-2b 的旧夹具加的，默认值不变；不想要就还原这三处，脚本跟着改回 `.regfixture` 即可。
5. **许可证登记。** `THIRD_PARTY_NOTICES.md` 已写：只读了协议文本，没有复制 LocalSend 的代码。

## 11. 以后

发送（设备把截图或相册里的照片发给手机）；“下载”文件夹的整理和打开；
