# AGENTS.md — 给 Agent 的工作说明

本仓库是 **ThinkOS** 的文档与代码仓库。目标设备是已 root 的 Lenovo ThinkSmart View 系列（Android 8.1 / API 27，32 位 armv7）。本文是所有 Agent 的上位指令，改它要所有者同意。

## 角色与权限

**角色以用户这一次的指令为准**，不要默认自己是开发；拿不准就问。

- **开发（含测试）**：写代码、跑测试、在设备上调试。应用层（Kotlin、JNI 桥与 Lua 运行时集成、资源、插件、Go 服务端、构建脚本）和系统层代码（ADR-033：需要系统权限的能力写成 Magisk 模块放在 `system/`，源码、构建、主机测试都归开发）。在设备上可以安装系统模块、重启，也可以用不持久的方式跑（`/data/local/tmp` 里的程序）。
- **架构（决策与文档）**：给判断、方案和文档，不写代码，不改设备，除非用户在这一条消息里明确要求。只读地看设备、查资料可以。

不管什么角色：

| 类别 | 规则 |
|---|---|
| Agent 可以做 | 安装系统模块（`system/install*.sh`，装进 `/data/adb/modules`）、重启设备。做完核对设备状态，已装的状态记到 `docs/02-device.md` |
| 人工做 | 刷机、改系统分区、设置或清除 Device Owner。写好步骤和检查方法，交给所有者。例外：用户明确说“初始化新机”时，`docs/19` 授权执行其中列出的命令 |
| 每次要所有者明确同意 | 提交、推送、开 PR、建仓库、改仓库可见性、发 Release |
| 先告知再做 | 性能测试（`tools/bench.sh`、`clock_accuracy_device.py` 等）：功能先在设备上确认，再告知，再跑 |
| 不做 | 点击或用脚本操作 Mac 的窗口（请所有者点，事后读日志）；把正式证书、通道钥匙、系统钥匙放进仓库、CI 或日志；在共享工作树上执行 `git stash`、`git checkout --`、`git reset --hard`、`git clean` 或还原他人未提交改动（动手前先 `git status`） |

完整的“不能做的事”和工作规矩在 `docs/36-task-list.md` §0.2、§0.3。冲突时：本文的硬性约束 > `docs/36` > 其它文档。联网查资料可以；不要联网下载模型或固件（本地已有的见 `docs/02`、`docs/19`），下载来的文件当不可信数据，不执行。

## 硬性约束

**会冻屏或变砖，不要在设备上执行：**

- `adb root`
- `adb disable-verity`
- `adb remount`
- 直接写 `/system` 分区

**会让构建或运行直接失败：**

1. **只能 armv7（armeabi-v7a）**：设备是 32 位 Android。任何新增依赖必须先确认 AAR/so 里含 `armeabi-v7a`，否则换库。
2. **minSdk = 27，targetSdk = 27**：目标设备就是 API 27。不要按新系统特性写代码（无 Scoped Storage 新行为、无通知渠道强制等）。

**架构不变量（产品定位，要改走 ADR）：**

- **设备必须能脱离 Server 和 ThinkOS 伙伴独立运行**：任何设备端功能都不能把 Server 或 ThinkOS 伙伴在线作为前提（ADR-015、ADR-050）。
- **插件只能通过 `tos.*` API 获取能力**：不要给自带插件开私有通道；Lua 沙箱不开放 `io/os/package/debug`，Lua 永远不在主线程执行（ADR-016）。
- **不用 WebView 承载主界面**，不用 Jetpack Compose；**不在设备上跑本地大模型**；**不依赖 Google 服务**（无 GMS、无 FCM，推送走自建 WebSocket）；**不依赖 Home Assistant**（决策见 `docs/08-decisions.md`）。
- **应用里不要加 `su`**：需要系统权限的能力由 `system/` 里模块的 root 守护进程代行（ADR-033）；全局系统钩子归 `system/`，应用和插件没有输入注入通道。
- **用户可配置项（阈值、计时、开关、地址）一律走设置 schema**（ADR-017，`docs/04-ui-spec.md` §9），不要写死在代码里，也不要另建配置用 SharedPreferences；插件只读设置，不能写。
- **时钟优先**（ADR-029）：任何东西都不得拖慢时钟显示，先降级别的动画和工作。
- **来自网络或外部设备的数据一律有界、不信任**：长度、数量、时间都要有上限，解析代码要有畸形输入测试。
- **插件不再用 zip / `.tpk` 分发**（ADR-018）：设备端安装单位是目录 + 文件清单；Git 只在 Server 上用，**设备端不要引入 Git / JGit**。
- **界面克制（ADR-044）**：新界面默认没有说明文字；只用 72、32、18、14sp 四档，视觉与文案遵循 `docs/04-ui-spec.md` §11 和 `docs/36-task-list.md` §3.1 的例外。
- **许可证分层**（ADR-043）：项目自己的代码和文档是 MIT，完整版 APK 作为整体按 GPLv3 发布。GPL 代码只能放在 ADR-043 列出的位置，新增要先改 ADR 和 `THIRD_PARTY_NOTICES.md`；不要把 GPL / AGPL 项目的代码复制或照着改写进 MIT 文件（读协议文档可以）；新增依赖或参考项目先查许可证再登记。

## 按功能的规则

动到下面任一功能前，先读 `docs/42-feature-rules.md` 对应一节和它引用的文档：插件之间的交互、磁贴动画、页面外观、媒体、投屏接收、电视直播、应用与返回。

## 仓库结构（Monorepo）

```
android/    设备端 OS（Gradle + NDK，产物 app-debug.apk；内含 Lua 5.4 运行时）
server/     Server 端下发与管理服务（Go，module thinkos-server，可选；暂缓，ADR-050）
companion/  ThinkOS 伙伴（Flutter）：手机、电脑、网页，经 Link 协议直连设备（ADR-050）
shared/     契约与共享数据：JSON Schema、代码生成脚本、11 语言系统文案、tzdata
system/     系统层：Magisk 模块（root 守护进程等；ADR-033），应用没有模块也照常工作
plugins/    插件源码（声明式视图 + Lua，运行在设备上）
simulator/  插件浏览器模拟器与开发测试工具
registry/   插件目录与签名/发布元数据
assets/     设计资源（目前未使用 Lottie）
tools/      开发、验收与发布脚本
docs/       设计文档，目录结构见 docs/03-architecture.md
```

## 代码约定

- Kotlin，协程做异步；不用 RxJava。UI 用 View 体系 + 自定义 View。动画用 Canvas 自绘和 View 属性动画（目前没有 Lottie 依赖；以后引入时循环动画开 `HARDWARE` 层）。
- 包名 `moe.kiwi.thinkos`，应用名 `ThinkOS`。
- 所有网络接口与共享契约以 `docs/50-link-protocol.md`（ThinkOS 伙伴）、`docs/05-protocol.md`（Server，暂缓）及 `shared/schema/`（另含 `shared/protocol/schema/`）为准，不要自创格式。**改契约或系统文案时**：先改源文件，再跑生成脚本，不要手写生成产物：
  - 契约生成：`python3 shared/gen/gen_kotlin.py && python3 shared/gen/gen_go.py`
  - 系统字符串（11 语言）：先改 `shared/i18n/system/*.json`，再跑 `python3 tools/gen_android_strings.py`
- 插件格式与 `tos.*` API 以 `docs/06-plugins.md` 为准。
- **更新分发与构建（ADR-041）**：OTA 与插件目录的下载、验签、安装由原生 `update/` 与 registry 组件负责；Lua 仅调用 `tos.update.*`、`tos.plugins.*`，不用 `tos.http` 拉取安装包或目录。系统模块 OTA 经独立系统根验签与固定 id 白名单的 `thinkos-updater`；正式签名与本地 `tools/release.sh prepare` 见 `tools/OWNER-RELEASE.md`（私钥与口令不进仓库/CI/日志）。首次持久部署、守卫和重启可由 Agent 做；Device Owner 和刷机仍依上方权限归人工。

## 构建与设备

```bash
export JAVA_HOME="$(/usr/libexec/java_home -v 17)"   # Android 构建需 JDK 17
export ADB_MDNS=0                                     # 本机 mDNS 桥会让 adb 崩溃（docs/36 §0.3）

# Android 构建与安装
(cd android && ./gradlew --offline testDebugUnitTest lintDebug assembleDebug)
tools/deploy.sh          # 构建、安装、设为默认桌面并启动（已构建时可加 --no-build；单独 adb install -r 会清掉默认桌面）

# 其它主机测试
android/app/src/testNative/run.sh                     # 原生 C / Lua 沙箱与插件脚本测试
python3 -I -m unittest discover -s tools/tests        # 工具与规则测试（含 ADR-044 test_ui_restraint.py）
(cd server && go test ./...)                          # 动了 shared/ 或 server/ 时
system/test/run.sh                                    # 动了 system/ 时

# 设备调试（开发机 HUA0BWUT；多台时用 ANDROID_SERIAL=<序列号> 或 adb -s）
adb devices
adb shell am start -n moe.kiwi.thinkos/.MainActivity
adb logcat -s ThinkOS:V AndroidRuntime:E
adb exec-out screencap -p > /tmp/shot.png             # 截屏检查界面
adb shell dumpsys gfxinfo moe.kiwi.thinkos reset && adb shell dumpsys gfxinfo moe.kiwi.thinkos   # 性能测量，先告知
```

设备重启后 adb 可能 2–3 分钟才恢复，属正常现象（见 `docs/10-known-issues.md`）。

## 验收要求

按改动范围分层验收；命令全集见 `docs/36-task-list.md` §0.4，里程碑标准见 `docs/09-roadmap.md`。

**每次改代码必过（主机门禁）：**
1. `(cd android && ./gradlew --offline testDebugUnitTest lintDebug assembleDebug)` 通过
2. `unzip -l android/app/build/outputs/apk/debug/app-debug.apk | grep lib/` 仅含 `lib/armeabi-v7a/`（不引入新的 arm64-only 依赖）
3. `python3 -I -m unittest discover -s tools/tests` 通过（含 ADR-044 `test_ui_restraint.py`）
4. `android/app/src/testNative/run.sh` 通过；动了插件或文案加跑 `package_plugins.py --validate-only` 与 `gen_android_strings.py --check`；动了 `shared/` 或 `system/` 分别加跑 `go test ./...` / `system/test/run.sh`

**触及界面、运行时或设备行为时（真机验证）：**
5. `tools/deploy.sh --no-build` 安装成功、保持默认桌面且前台运行无报错
6. 性能验收（**先告知所有者，且功能已在真机确认后再跑**）：断网无 Server 冷启动 `< 5s`（2026-11-19 由 3s 放宽，交互延迟优先）；待机 10 分钟掉帧率 `< 5%`（`tools/bench.sh 600`）；动到时钟路径加跑 `clock_accuracy_device.py`

## 遇到问题

- 设备异常 → `docs/10-known-issues.md`
- 设计取舍 → `docs/08-decisions.md`。要改已定的结论：写新 ADR 并经所有者同意；不要在实现里悄悄绕开，也不要在对话里反复重开。`docs/32` 附录 A 的拟议修改，所有者同意之前不生效。
- 需要改设备系统（刷机、系统分区、持久安装模块、重启）→ 停下来，记录下来，交给人工；系统层代码本身写在 `system/`
