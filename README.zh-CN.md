<div align="center">

# ThinkOS

**把 Lenovo ThinkSmart View 变成一块开放、好看的桌面屏幕。**

[English](README.md) · **简体中文**

[![Release](https://img.shields.io/github/v/release/TennousuAthena/ThinkOS)](https://github.com/TennousuAthena/ThinkOS/releases/latest)
[![Source: MIT](https://img.shields.io/badge/source-MIT-blue)](LICENSE)
[![APK: GPL-3.0](https://img.shields.io/badge/APK-GPL--3.0-blue)](LICENSE-GPL-3.0.md)
![Android 8.1 · armv7](https://img.shields.io/badge/Android%208.1-armv7-3DDC84?logo=android&logoColor=white)

<img src="docs/figures/start-screen.png" width="720" alt="ThinkOS 开始屏：时钟、天气、日历与照片磁贴">

</div>

ThinkOS 是接管整台设备的 Kiosk 桌面应用。它独立运行，不需要服务器、云账号或 Google 服务。

## 功能

- **一切皆插件**：页面和卡片由声明式 JSON 视图加可选的沙箱 Lua 5.4 脚本组成。
- **内置插件**：时钟、天气、相册、动态磁贴、Aero 风格桌面、媒体播放器、网络电视、网络电台、安卓应用。
- **流媒体播放**：本地文件、HLS、DASH、RTSP 和渐进式 HTTP。
- **投屏接收**：DLNA、AirPlay、Miracast（[验证进度](docs/28-casting.md)）。Miracast 需要 [`system/`](system/README.md) 里的 root 模块。
- **白天、红移、睡眠三种模式。**
- **签名校验的 OTA 更新**，界面支持 11 种语言。

## 支持的设备

| 设备 | 系统 | 状态 |
|---|---|---|
| Lenovo ThinkSmart View CD-18781Y（`starfire`） | LineageOS 15.1（Android 8.1） | 参考设备 |
| `sparrowprc` | 原厂 Android 8.1 | [验收中](docs/sparrowprc.md) |

## 安装

需要一台受支持且可用 `adb` 连接的设备。CD-18781Y 的准备步骤见[安装指南](docs/installation-guide.md)。**刷机会清空设备数据，风险自负。**

从 [Releases](https://github.com/TennousuAthena/ThinkOS/releases/latest) 下载 APK，然后执行：

```bash
adb install thinkos-<版本号>.apk
adb shell cmd package set-home-activity moe.kiwi.thinkos/.MainActivity
adb shell am start -n moe.kiwi.thinkos/.MainActivity
```

## 从源码构建

需要 JDK 17、Python 3、CMake 和 Android SDK（platform 35、build-tools 35.0.0、NDK 26.3.11579264）。

```bash
git clone https://github.com/TennousuAthena/ThinkOS.git
cd ThinkOS/android
./gradlew assembleDebug    # app/build/outputs/apk/debug/app-debug.apk
```

加上 `-Pthinkos.fairplay=false -Pthinkos.ffmpeg=false` 可构建不含 GPL 组件的版本（没有 AirPlay 屏幕镜像，支持的音频编码更少）。测试与部署见[构建与部署](docs/07-build-deploy.md)。

## 开发

| 内容 | 文档 |
|---|---|
| 插件格式与 `tos.*` API | [docs/06-plugins.md](docs/06-plugins.md) · [schema](shared/schema/plugin) |
| 设备 ↔ 服务器通讯协议（设计稿，服务器尚未实现） | [docs/05-protocol.md](docs/05-protocol.md) |
| 总体架构 | [docs/03-architecture.md](docs/03-architecture.md) |
| 视觉与动效规范 | [docs/04-ui-spec.md](docs/04-ui-spec.md) |
| 设计决策（ADR） | [docs/08-decisions.md](docs/08-decisions.md) |
| 开发 Agent 的工作规则 | [AGENTS.md](AGENTS.md) |
| 全部文档 | [docs/README.md](docs/README.md) |

```
android/    设备端应用：外壳、渲染、Lua 运行时、媒体、投屏
plugins/    内置插件
system/     可选的 Magisk / Vector 模块
shared/     Schema、多语言文案、时区数据
server/     可选的管理服务器（Go，尚未实现）
simulator/  浏览器插件模拟器
tools/      开发、测试与发布脚本
```

## 项目状态

ThinkOS 尚未到 1.0，仍在积极开发。管理服务器还没有实现，部分功能还有待真实硬件验收，见[任务清单](docs/36-task-list.md)。

## 许可证

| 适用范围 | 协议 |
|---|---|
| ThinkOS 自己的源码和文档 | [MIT](LICENSE) |
| 完整版 APK 整体（包含 FairPlay 代码和 FFmpeg） | [GPL-3.0](LICENSE-GPL-3.0.md) |
| AndroidX、OkHttp、Kotlin 等运行时库 | [Apache-2.0](LICENSE-APACHE-2.0.txt) |
| Mozilla CA 根证书数据 | [MPL-2.0](LICENSE-MPL-2.0.txt) |

全部组件和例外情况见[第三方声明](THIRD_PARTY_NOTICES.md)。对应源码包随 [Releases](https://github.com/TennousuAthena/ThinkOS/releases) 提供。

ThinkOS 是独立项目，与 Lenovo、Apple 及其他商标所有者没有关联，也未获其背书。
