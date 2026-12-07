# Sparrow 原厂系统适配与验收

目标是在第二台设备上提供与 ThinkSmart View 相同的 ThinkOS 功能。本页记录 2026-11-23 在序列号 `4587c06d` 上的结果。`sparrowprc` 是 ThinkOS 的发行目标名。机器报告 Android 8.1 / API 27，分辨率 1200 × 1920，主 ABI 为 ARM64，同时支持 ARMv7。ThinkOS 的 APK 和设备端原生程序继续使用 ARMv7。

## 应用和发行

在仓库根目录运行以下只读检查，要求它匹配实测的设备、板型、系统构建和 ABI。两种机型继续独立校验。

```sh
python3 tools/provision.py verify --target sparrowprc --serial 4587c06d
```

实机使用的原厂构建是 `SPARROWPRC_USRD_S00147_1809060125_Q_`。正式 APK 0.1.47（1047）已保留数据升级并启动，HOME 指向 ThinkOS。1200 × 1920、240 dpi 的实屏可正常显示时钟；系统常亮值为 7，屏幕超时为 2147483647。当前没有 Device Owner，完整受管理桌面和实体外设仍需验收。原有的 `starfire` LineageOS 包用于 CD-18781Y，其金镜像的 system 需要 1536 MiB，本机分区为 1336 MiB。

新目标首次应用部署可用 `install --target sparrowprc`。传入审核过的正式 APK、APK SHA-256、签名证书 SHA-256、串号、语言权限和设备管理选择。默认输出计划，`--check-host` 核对实际 APK，`--apply-app` 才执行应用阶段。此目标沿用现有系统及本机备份。更新器材料可以单独审核，不是首次装 APK 的依赖。原来的 `install`、`batch` 和 `verify` 默认目标仍是 `starfire`。

适配后的应用只接收签名目录中明确包含本机目标的版本。现网 0.1.47 稳定目录只声明 `starfire`。本轮在 Sparrow 的真实 32 位进程中运行了新构建的设备识别与目录检查，成功验签并返回 `DEVICE`。正式发行时由所有者在准备命令中选择 `--target-device sparrowprc`；两台均完成同一组 APK 和模块验收时，分别传两个 `--target-device`。选择适用于整个发行目录。

## 系统模块

| 功能 | Sparrow 现有证据 | 完成整机验收还需要 |
| --- | --- | --- |
| 蓝牙接收 | 原厂两个蓝牙配置均已开启，系统服务已运行 A2DP Sink。已核对原厂 APK 签名、哈希与资源；可省去蓝牙覆盖模块 | 真实手机配对、扬声器播放、AVRCP 遥控以及重连 |
| Miracast | v1.2 ARMv7 `wfdd` 在真实 P2P 端点成功开启和关闭投屏广播；原厂开关、WFD 元素和设备名均恢复，本次未创建 P2P 群组 | Magisk 开机加载、真实无线发送端发现、音画和断开后恢复 |
| 全局系统栏 | Shell 模块识别此构建，已有状态保存和恢复测试 | 先有可用的手势退出路径，再验证权限、系统栏和卸载恢复 |
| 全局手势 | 原厂框架反射检查通过，左缘/底缘回调、窗口和输入法相关接口与现有钩子匹配；本地 Vector 2.2 的 Zygisk 库有两个 ARM ABI | 激活 Zygisk、Vector 以及 Immersive 后，在外部应用和输入法上验证真实手势 |
| 电源保护 | ARMv7 程序取得本机通电电压，7 次样本为 3.962–4.015 V。临时手动服务返回 `poweroff=true`、`automatic=false`；模拟请求走到了正常关机分支 | 实际手动关机；在场采集断电曲线、校准自动保护并验证动作 |
| 系统更新器 | 临时测试版在独立目录内用真实客户端 UID 完成 HELLO、STATUS；初始设置模式拒绝 BEGIN，事务状态保持空闲。完整路径有独立的备用机守卫验收入口 | Magisk 开机阶段、模块外守卫、真实签名 APK/模块更新、断电及失败恢复 |
| 系统证书 | 原厂 135 个根证书与旧机基线逐文件一致。原厂 curl 临时加载项目 117 张根，三个测试站验证成功，只保留错误根时验证失败 | 重启后在应用 UID 下核对系统 CAStore 和实际 TLS 链 |
| 开机校时 | 原厂 curl 取得真实网络 Date 响应，模块实际脚本成功解析；本次拦截了写时钟调用 | 真正断电重启后离线等待、再联网校时 |

本地实测记录在 `artifacts/device/sparrowprc/`。蓝牙见 [蓝牙接收适配](46-bluetooth-speaker.md)，手势见 [系统框架检查](37-android-apps-and-up-gesture.md#37-安卓-app-里的手势系统模块)，电源见 [掉电保护](40-power-loss.md)。临时进程及测试目录已清理。

### 待机基线

0.1.47 正式版在原厂系统的时钟页连续运行 600.1 秒。采样前后进程相同，`gfxinfo` 记录 619 帧，其中 14 帧卡顿（2.26%），p95 为 13 ms，低于项目的 5% 卡顿率门槛。平均 CPU 为单个核心的 2.48%。证据在 `artifacts/device/sparrowprc/standby-stock-0.1.47/`。

同一正式版在 Wi-Fi 关闭、Android 活动网络为零且没有 ADB reverse 的条件下，从新进程启动。Android 记录首屏显示为 1.549 秒，完整绘制为 2.700 秒，低于 5 秒门槛。实屏显示首页时钟与缓存天气。随后 Wi-Fi 已恢复连接，默认桌面仍在前台。原始计时和截图在 `artifacts/device/sparrowprc/offline-cold-start-0.1.47/`。两项基线均在首次加载 Magisk 模块前取得，持久部署后应在相同条件下复测。

## 所有者首次验证 Magisk

这台机器的原厂 `/system/xbin/su 0 id` 已能取得 root。Magisk 27.0 管理器已安装；当前 boot 仍为原厂备份，尚无 Magisk 守护进程。**本节只针对标识和下列摘要均匹配的这台机器。** 机型间不能混用 boot、GPT、vendor 或 userdata。

本机材料位于仓库外的 `/Volumes/macdata/Workspace/ThinkOS/ThinkSmartView/`。原始整分区备份的 52 项校验已通过。以下 SHA-256 用于再次核对。

| 材料 | SHA-256 |
| --- | --- |
| `backup-4587c06d-20261113-0123/dump/boot.bin`，完整 64 MiB 原厂 boot | `c1d8d3cb8db32b58a569becad150651e104d72028edd82bb908c48f8d34a35c8` |
| `linux-lab/out/boot-magisk.img`，由该机原厂内核和 ramdisk 派生的试启动镜像 | `dd38055ce66981d6b6dbfc29800f09528ca6f7018737d378a39e07a628abf89c` |

1. 在正常开机状态选择这一台 USB 设备，核对 `ro.serialno`、`ro.boot.flash.locked`（本机读到 0）和当前 boot。只读命令为 `ADB_MDNS=0 adb -s 4587c06d shell 'su 0 sha256sum /dev/block/bootdevice/by-name/boot'`。如摘要已变化，重新辨认现场状态。备份里的完整 `boot.bin` 是回退材料，`linux-lab/out/boot-stock.img` 是截短的补丁输入。
2. 所有者在场、备份可读且能操作电源时，可先试 bootloader 提供的**内存启动**。这台机尚无成功记录。由所有者执行 `ADB_MDNS=0 adb -s 4587c06d reboot bootloader`，检查 `fastboot devices` 并辨认同一台机器。仅当它确实进入 fastboot 且目标唯一时，在材料目录内用 `fastboot -s <实际-fastboot-序列号> boot linux-lab/out/boot-magisk.img` 测试。枚举不到或返回 unsupported 时记录结果；这条路径到此为止。内存启动不写 boot 分区，启动的系统仍可能写入用户数据。
3. 恢复 ADB 后核对前台、触控、音频、系统版本与 `pidof magiskd`，再从获准的 root shell 核对 `magisk -V`（预期 27000）。需要能启动原厂桌面并由内存镜像实际运行 Magisk。普通 `su` 返回 0 仅证明原厂 root。
4. 若临时启动失败，先由所有者正常复位回到原 boot，重新做第 1 步；若没有回到原系统，先保留 USB 状态及日志，对照本机专属备份的恢复记录。等临时启动和回退都经实机验证，再决定持久部署。任何持久写入、重启与 Device Owner 操作沿用仓库的所有者流程。

Magisk 的打补丁过程见 [v27.0 上游安装文档](https://github.com/topjohnwu/Magisk/blob/v27.0/docs/install.md#patching-images)。本机镜像针对当前固件，换固件后需从新机上对应的 boot 重新核对。
