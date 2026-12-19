<div align="center">

# ThinkOS

**Turn a Lenovo ThinkSmart View into an open, good-looking desk display.**

**English** · [简体中文](README.zh-CN.md)

[![Release](https://img.shields.io/github/v/release/TennousuAthena/ThinkOS)](https://github.com/TennousuAthena/ThinkOS/releases/latest)
[![Source: MIT](https://img.shields.io/badge/source-MIT-blue)](LICENSE)
[![APK: GPL-3.0](https://img.shields.io/badge/APK-GPL--3.0-blue)](LICENSE-GPL-3.0.md)
![Android 8.1 · armv7](https://img.shields.io/badge/Android%208.1-armv7-3DDC84?logo=android&logoColor=white)

<img src="docs/figures/start-screen.png" width="720" alt="ThinkOS start screen with clock, weather, calendar and photo tiles">

</div>

ThinkOS is a kiosk launcher that takes over the whole device. It runs on its own: no server, cloud account or Google services required.

## Features

- **Everything is a plugin.** Pages and cards are declarative JSON views with optional sandboxed Lua 5.4.
- **Built-in plugins** for clock, weather, photo frame, live tiles, an Aero-style desktop, media player, IPTV, internet radio and Android apps.
- **Streaming playback** of local files, HLS, DASH, RTSP and progressive HTTP.
- **Cast receiver** for DLNA, AirPlay and Miracast ([verification status](docs/28-casting.md)). Miracast needs the root module in [`system/`](system/README.md).
- **Day, redshift and sleep modes.**
- **Signed over-the-air updates** and a UI in 11 languages.

## Supported devices

| Device | System | Status |
|---|---|---|
| Lenovo ThinkSmart View CD-18781Y (`starfire`) | LineageOS 15.1 (Android 8.1) | Reference device |
| `sparrowprc` | Stock Android 8.1 | [Validation in progress](docs/sparrowprc.md) |

## Install

You need a supported device with `adb` access. To prepare a CD-18781Y, follow the [installation guide](docs/installation-guide.md). **Flashing erases the device and is at your own risk.**

Download the APK from [Releases](https://github.com/TennousuAthena/ThinkOS/releases/latest), then:

```bash
adb install thinkos-<version>.apk
adb shell cmd package set-home-activity moe.kiwi.thinkos/.MainActivity
adb shell am start -n moe.kiwi.thinkos/.MainActivity
```

## Build from source

Requires JDK 17, Python 3, CMake and the Android SDK (platform 35, build-tools 35.0.0, NDK 26.3.11579264).

```bash
git clone https://github.com/TennousuAthena/ThinkOS.git
cd ThinkOS/android
./gradlew assembleDebug    # app/build/outputs/apk/debug/app-debug.apk
```

Add `-Pthinkos.fairplay=false -Pthinkos.ffmpeg=false` to build without the GPL components (no AirPlay screen mirroring, fewer audio codecs). Tests and deployment are covered in [Build & deploy](docs/07-build-deploy.md).

## Development

Design documents are written in Chinese.

| Topic | Document |
|---|---|
| Plugin format and `tos.*` API | [docs/06-plugins.md](docs/06-plugins.md) · [schemas](shared/schema/plugin) |
| Device ↔ server protocol (design; server not implemented yet) | [docs/05-protocol.md](docs/05-protocol.md) |
| ThinkOS Companion app and Link protocol | [docs/49-companion-plan.md](docs/49-companion-plan.md) · [docs/50-link-protocol.md](docs/50-link-protocol.md) |
| Architecture | [docs/03-architecture.md](docs/03-architecture.md) |
| UI and motion spec | [docs/04-ui-spec.md](docs/04-ui-spec.md) |
| Design decisions (ADR) | [docs/08-decisions.md](docs/08-decisions.md) |
| Contribution rules for coding agents | [AGENTS.md](AGENTS.md) |
| All documents | [docs/README.md](docs/README.md) |

```
android/    Device app: shell, renderer, Lua runtime, media, casting
plugins/    Built-in plugins
system/     Optional Magisk / Vector modules
shared/     Schemas, translations, time zone data
server/     Optional management server (Go, not implemented yet)
companion/  ThinkOS Companion app (Flutter): phones, desktops, web
simulator/  Browser-based plugin simulator
tools/      Development, test and release scripts
```

## Status

ThinkOS is pre-1.0 and under active development. The management server is not implemented yet, and some features still await testing with real hardware. See the [task list](docs/36-task-list.md).

## License

| Applies to | License |
|---|---|
| ThinkOS source code and documentation | [MIT](LICENSE) |
| The complete APK, as a whole (it bundles FairPlay code and FFmpeg) | [GPL-3.0](LICENSE-GPL-3.0.md) |
| AndroidX, OkHttp, Kotlin and other runtime libraries | [Apache-2.0](LICENSE-APACHE-2.0.txt) |
| Mozilla CA root certificate data | [MPL-2.0](LICENSE-MPL-2.0.txt) |

[Third-party notices](THIRD_PARTY_NOTICES.md) list every component and exception. Source archives are attached to the [releases](https://github.com/TennousuAthena/ThinkOS/releases).

ThinkOS is an independent project, not affiliated with or endorsed by Lenovo, Apple or any other trademark owner.
