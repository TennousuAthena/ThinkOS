# 文档索引

项目简介见 [English](../README.md) · [简体中文](../README.zh-CN.md)。给开发 Agent 的工作说明与红线见 [AGENTS.md](../AGENTS.md)。

| 文档 | 内容 |
|---|---|
| [01-vision.md](01-vision.md) | 产品定位与功能范围（v0.3） |
| [02-device.md](02-device.md) | 设备事实、系统状态、刷机与救援 |
| [03-architecture.md](03-architecture.md) | 总体架构：设备自主 OS、Lua 插件运行时、Server 下发与管理 |
| [04-ui-spec.md](04-ui-spec.md) | 视觉与动效规范、性能预算 |
| [05-protocol.md](05-protocol.md) | 设备 ↔ Server 通讯：期望状态同步、回报、可选实时通道 |
| [06-plugins.md](06-plugins.md) | 插件模型：声明式视图 + Lua、`tos.*` API、示例 |
| [07-build-deploy.md](07-build-deploy.md) | 构建、安装、Kiosk 接管、调试命令 |
| [08-decisions.md](08-decisions.md) | 已定决策与理由（ADR） |
| [09-roadmap.md](09-roadmap.md) | 里程碑与验收标准 |
| [10-known-issues.md](10-known-issues.md) | 已知坑与规避方案 |
| [11-repo-layout.md](11-repo-layout.md) | **Monorepo 架构**：android / server / shared / plugins 划分 |
| [12-m0-validation.md](12-m0-validation.md) | M0 历史真机结果 |
| [13-pre-m1-hardening.md](13-pre-m1-hardening.md) | M1 前运行时、交互与性能加固 |
| [14-handoff.md](14-handoff.md) | **开发交接**：目标、真实进度、待办与设计草案、环境命令 |
| [15-location.md](15-location.md) | 位置设置、城市/区县查询与离线手填 |
| [16-plugin-directory-validation.md](16-plugin-directory-validation.md) | 目录安装的校验、热更新与回归记录 |
| [17-ui-validation.md](17-ui-validation.md) | 组件、设置交互、横竖屏、主题与模拟通知真机截图 |
| [18-notification-http-proposal.md](18-notification-http-proposal.md) | HTTP 通知候选方案，当前仅做 UI 预览 |
| [19-provisioning-for-agent.md](19-provisioning-for-agent.md) | **新机刷机与设置**：Agent 全自动手册（EDL → LineageOS → Magisk → 系统设置 → ThinkOS） |
| [20-weather-handoff.md](20-weather-handoff.md) | 天气插件交接与验收 |
| [21-gallery-handoff.md](21-gallery-handoff.md) | 相册插件：接口、实现与开发交接 |
| [22-player-plan.md](22-player-plan.md) | 播放器规划：媒体接口、player 系统插件与页面 |
| [23-tiles-plan.md](23-tiles-plan.md) | 磁贴规划：`tiles` 版式、`tile` 卡片模板与 `tiles` 插件 |
| [24-tiles-validation.md](24-tiles-validation.md) | 磁贴实现与真机验收 |
| [25-windows-design.md](25-windows-design.md) | Windows 设计参考与原生 Aero 主页 |
| [26-public-data.md](26-public-data.md) | 插件公开数据：设计取舍与真机验收 |
| [27-streaming.md](27-streaming.md) | 流媒体播放：实现、验收与已知限制 |
| [28-casting.md](28-casting.md) | 投屏接收（DLNA / AirPlay / Miracast）：计划与验证记录 |
| [29-panel-and-apps.md](29-panel-and-apps.md) | 操作栏与应用：策划 |
| [30-player-ui.md](30-player-ui.md) | 播放器界面：音频页、资料库与首页卡片 |
| [31-iptv.md](31-iptv.md) | 电视直播：iptv 插件与 tv 组件 |
| [32-open-ui.md](32-open-ui.md) | 开放界面：系统 UI 与组件也是插件 |
| [33-apps-and-back.md](33-apps-and-back.md) | 应用与全局返回手势 |
| [34-ota-and-plugin-registry.md](34-ota-and-plugin-registry.md) | OTA 更新与插件仓库：策划 |
| [35-onboarding.md](35-onboarding.md) | 新用户启用引导：策划 |
| [36-task-list.md](36-task-list.md) | 未完成工作：任务清单与验收计划 |
| [37-android-apps-and-up-gesture.md](37-android-apps-and-up-gesture.md) | 安卓应用页与底边上滑：计划 |
| [38-global-gestures.md](38-global-gestures.md) | 全系统的系统栏与边缘手势 |
| [39-radio-directory.md](39-radio-directory.md) | 电台目录 radio-browser：评估与风险 |
| [40-power-loss.md](40-power-loss.md) | 断电保护：拔电源线时怎么不伤分区 |
| [41-ca-trust.md](41-ca-trust.md) | 系统根证书更新：设备的 CA 库是 2015 年的，怎么换成 Mozilla 当前的 |
| [42-feature-rules.md](42-feature-rules.md) | 按功能的规则：插件交互、磁贴动画、外观、媒体、投屏、电视、应用与返回（原在 AGENTS.md） |
| [43-video-call.md](43-video-call.md) | 设备到设备的音视频通话：决定、实测、STUN 列表、会合渠道 |
| [44-call-plan.md](44-call-plan.md) | 通话实施方案（局域网版）：架构、决定、发现与信令、阶段与门槛、风险 |
| [45-modes.md](45-modes.md) | 模式：白天、红移、睡眠，以及怎么切换 |
| [46-bluetooth-speaker.md](46-bluetooth-speaker.md) | 蓝牙音箱：手机连上设备，用它的扬声器播放 |
| [47-music-ui-plan.md](47-music-ui-plan.md) | 音乐界面改版计划 |
| [48-responsiveness-plan.md](48-responsiveness-plan.md) | 跟手性：真机延迟基线、优化计划和验收 |
| [installation-guide.md](installation-guide.md) | 安装 ThinkOS（所有者操作） |
| [golden-image-guide.md](golden-image-guide.md) | 金镜像与批量装机（人工刷写） |
| [sparrowprc.md](sparrowprc.md) | Sparrow 原厂系统适配与验收 |
