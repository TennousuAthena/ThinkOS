# 20 · 天气插件交接与验收

> 2026-10-30 续作。用户明确选择：**解除天气的数据接线暂缓，完成 W0–W2，同时接入实时天气、缓存和断网恢复**。本条优先于原交接文档的“仅测试 UI”；媒体、相册等其它功能仍沿用原有暂缓指示。
> **W0–W2 已完成开发、调试与真机验收，APK 已安装。** 汇总见 [`artifacts/weather/validation.json`](../artifacts/weather/validation.json)。

## 1. 已实现范围

- `weather.now`：首页天气卡片，点击进入 `weather.detail`。
- `weather.detail`：实时温度、体感、湿度、风速、地点与更新时间，小时条（现在起每 3 小时一格，共 8 格）、可滚动的 5 日预报，每天一根范围条。2026-12-17 改版前是 24 小时温度曲线，见本文第 9 节。
- 10 个天气图标：`clear-day`、`clear-night`、`partly-day`、`partly-night`、`cloud`、`fog`、`rain`、`shower`、`snow`、`thunder`。未知 WMO 代码使用明确占位（`unknown`，一个带问号的圆）。
  > **2026-11-02 更新**：最初是 Canvas 手画的零件（太阳、射线、云、雨滴……）拼成，再预渲染成帧表播动画；现在全部换成取自 Iconfont 的 Lucide 矢量图标（`assets/README.md`），一个名字一条路径，按显示的实际大小直接画，不再从位图缩小，帧表（`WeatherAtlas`）随之删除。对应：clear-day→sun、clear-night→moon、partly-day→cloud-sun、partly-night→cloud-moon、cloud→cloudy、fog→cloud-fog、rain→cloud-rain、shower→cloud-rain-wind、snow→cloud-snow、thunder→cloud-lightning、unknown→circle-question-mark。**动画的变化**：太阳整体来回摆 ±9°（圆形的太阳整体转动就只有射线在动，和原来一样）、带云的图标左右轻飘 ±2/128 的图标宽度，保留；原来雨滴、雪花的逐粒下落和多云里太阳射线的单独摆动没有了，因为现在一个图标是一整条路径，拆不开。月相图标（`moon-phase-*`）按亮面比例画，不是固定图形，仍由代码绘制。
- Open-Meteo 直连、完整数据校验、原始数据持久缓存、失败重试、断网显示旧数据、恢复联网后自动更新。
- 温度与风速单位跟随系统设置 `units.system` / `units.wind`（`tos.units`），本地换算。单位和语言变化不产生请求。`heat` / `cold` / `high_wind` 阈值固定按 °C、km/h 填写。
- 11 种语言、阿拉伯语 RTL、横竖屏、LIGHT / DARK / NIGHT，自动生成的插件设置页。

天气仅通过公开 `tos.*` 获取能力，Lua 不在主线程执行。无 Server、GMS、WebView、设备 Git 或新原生依赖；不修改设备系统层。

W3 / W4 未纳入本次：数字滚动与图标交叉淡入、`weather.sky`、降雨通知、独立风速单位、备用供应商和插件私有地点覆盖。位置统一来自系统设置。

## 2. 文件与接线

```text
plugins/weather/
├── manifest.json                 API 2，network / location
├── main.lua                      事件、调度、缓存与状态派生
├── forecast.lua                  严格校验、URL、位置与单位换算
├── codes.lua                     WMO → 图标 / 翻译键 / mood
├── i18n/{11 种语言}.json           每种 56 键
└── views/{now,detail}.json         glance / split，原生 chart / list
```

- `plugins/home/views/main.json` 将 `weather.now` 放在右栈首位，日历保留在其后。
- `tools/package_plugins.py` 默认打包 `home / clock / weather / settings`。
- `IconView.kt` 增加天气词汇与共享的 256px ALPHA_8 图层；主题只改变 tint，几何图像不反复生成。alpha 位图合计低于 1MiB。
- `PageView.kt` 在高度有限的组件组内使用更紧凑的原生排版，避免竖屏 lead 区截断。
- `MotionClock / FrameGovernor` 驱动太阳、云、雨、雪的小幅运动，AWAKE / ENGAGED 为 30fps；AMBIENT / ASLEEP 静止，遵循系统减少动画设置。静态晴夜图标不持续请求帧。
- `ThinkStage.localeChanged()` 更新布局方向；debug locale 输入只改变进程语言，不修改 Android 已保存的语言。

`icon.name` 在现有 schema 中是字符串而非枚举，因此未新增或手改生成协议。`relevance` / `mood` 已按契约发布；OS 尚未消费它们做智能轮换、降权或背景染色，这些调度/视觉能力仍待实现，见 `06-plugins.md` §4.4。

## 3. 数据与时间语义

默认数据源：[Open-Meteo Forecast API](https://open-meteo.com/en/docs)（2026-12-17 起可换，见第 10 节）。署名处理见第 10 节；使用条件见[条款](https://open-meteo.com/en/terms)与[许可](https://open-meteo.com/en/licence)。

请求始终使用摄氏度和 km/h：

```text
/v1/forecast?latitude=…&longitude=…
  &current=temperature_2m,apparent_temperature,relative_humidity_2m,weather_code,is_day,wind_speed_10m
  &hourly=temperature_2m,precipitation_probability,weather_code,is_day
  &daily=weather_code,temperature_2m_max,temperature_2m_min,precipitation_probability_max
  &temperature_unit=celsius&wind_speed_unit=kmh
  &forecast_days=5&timezone=auto&timeformat=unixtime
```

- JSON 必须同时包含有效的 current / hourly / daily。验证有限数值、字段类型、数组长度、时间步长、日温度上下限；任一部分错误就丢弃整次响应。
- 缓存保存摄氏原始数据、WMO 代码、位置与成功取数时间，不保存翻译或显示单位。
- `tos.store` 内的 `forecast` 为 JSON 字符串，由 C/yyjson 编解码，避免上百个原始标量反复经过 typed JNI；兼容读取旧对象形式，损坏缓存被忽略。
- API 的 Unix 时间戳本身为 UTC。小时和更新时间将原始时间戳交给 `tos.time.format(ms, "@time", timezone)`，保留真实时区。日预报边界采用响应中固定的 `utc_offset_seconds`；先加该偏移还原名义当地日期，再在 UTC 用 `@weekday` 格式化，避免跨 DST 时日标签退回前一天。当前小时/日期分桶也沿用响应固定偏移。
- 未校时不显示相对年龄、不据此计算过期；校时后最迟在下个分钟 tick 发起刷新。

## 4. 刷新与恢复

- `start` 只读缓存并发布状态，1 秒后发起网络请求，不让热替换等待 HTTP。
- 默认每 15 分钟刷新；每分钟对齐更新年龄。数据超过默认 180 分钟标记“已过期”，继续保留数值。
- 5xx、超时、非 JSON、缺失字段都保留完整旧数据，显示离线/重试信息，退避默认 1 → 2 → 5 → 15 分钟。成功后重置退避。
- 未校时期间默认 30 秒重试，避免因证书日期失败进入长退避。
- ASLEEP 不发起请求；唤醒时缓存仍新鲜就等待剩余间隔，过期或有待处理请求才立即补拉。
- 同时只允许一个请求；后续刷新合并。位置/endpoint 变化通过 generation 丢弃迟到结果，随后请求最新位置。停止后不允许迟到写入。
- 降水、雷暴、大风、冷热阈值升高相关度；同值不重复写入。日期/天气/单位的重复文本有缓存，locale 变化会清理。

manifest 声明的设置：

| 设置 | 默认值 | 作用 |
|---|---|---|
| `interval` | `15` | `10 / 15 / 30 / 60` 分钟 |
| `stale_after` | 180 min | 标注数据过期 |
| `endpoint` | Open-Meteo HTTPS URL | 兼容接口，不能含查询串或 fragment |
| `retry_initial` / `retry_max` | 60s / 900s | 正常失败退避 |
| `clock_retry` | 30s | 未校时短重试 |
| `high_wind` | 40 km/h | 大风关注阈值 |
| `heat` / `cold` | 35°C / 0°C | 冷热关注阈值 |

这些值统一由 OS 设置 schema 校验、持久化。天气插件只读；长按卡片或详情进入同一个设置页，选回默认值时本地覆盖会被删除。

## 5. 调试中修复的问题

1. C 的文本 `load` 在三参数调用时，把编译后压入 slot 4 的函数误认为显式 `_ENV`，导致 `require("codes")` 无法访问 `math`。现于编译前记录是否真正传入第四参数，覆盖无第四参数、显式环境与显式 nil 的回归。
2. 原始 forecast 对象经过 JNI 的成本导致缓存写入/冷启动超限，改用上述 JSON 文本缓存，未放宽 50ms CPU / 200ms 墙钟预算。
3. 多语言格式化反复建立 NumberFormat，在冷进程天气渲染中出现预算错误。StringTable 按线程和 locale 复用格式器，仅数字参数建立格式器；天气同时复用重复单位/温度文案。
4. 晴夜静态图标不再持续唤醒 30fps；短暂休眠后不重复拉取新鲜数据。
5. 热替换实例原先不会继承已发生的 attention 事件，休眠中安装后可能仍联网。运行时现在向新实例重发当前注意力状态；集成测试验证睡眠中替换、唤醒补拉。
6. RTL 时间区间通过 Unicode isolate 保留与曲线一致的顺序，并保留本地 AM/PM 格式。
7. Open-Meteo 日预报边界跨 DST 仍沿用请求时的固定偏移。实测纽约 2026-10-30 起的五天，原 IANA 格式化会重复星期日；改为按响应偏移还原名义日期，以 UTC 命名格式输出。主机、armv7 与实际 JNI 日期格式器均覆盖该样例。
8. UI 测试将“选择默认值后覆盖项不存在”误判为单位未保存，现按设置存储语义检查。

已有工作区中的时钟动效设置和翻译修改被保留。JVM 的系统设置可见项断言同步了已有 `motion.clock` 设置。

## 6. 验收记录（2026-10-30，HUA0BWUT / API 27 / armv7）

| 项目 | 结果与证据 |
|---|---|
| Android 构建、JVM、lint | `testDebugUnitTest lintDebug assembleDebug` 通过，195 项 JVM 测试；最终摘要见 `artifacts/weather/build.json` |
| ABI / SDK | APK 仅 `lib/armeabi-v7a/libtos.so`，minSdk / targetSdk 均 27；无新增依赖 |
| Python / 打包 / 国际化 | 30 项 Python 测试；4 个默认插件校验；11 张系统翻译表一致；天气 11 × 56 键与占位参数一致 |
| 真实 armv7 Lua 预算 | 15 组通过，首次刷新 4.96ms、缓存读取加渲染 9.54ms；整组最大 28.37ms，观测分配峰值 370,614 bytes（约 362KiB）；`artifacts/weather/armv7-native-tests.txt` |
| 公共 HTTP / JNI 集成 | 19 项通过，含 API 27 真实 TLS、坏响应、自动恢复、位置竞态、休眠中热替换与纽约 DST 日期；`artifacts/weather/data/results.json` |
| 原生 UI / 单位 / 冷启动 | 主题/方向/RTL/第 5 日见 `artifacts/weather/ui/`；单位、冷启动、图标与性能续跑见 `artifacts/weather/ui-final/`（同一 APK） |
| 天气/时钟各 120s AWAKE / 600s AMBIENT | 全部通过，三段采样 PID 均为 31599；`artifacts/weather/{weather-awake,awake,ambient}/` 与 `performance.json` |

| 场景（DARK / 横屏） | 时长 | 单核平均 CPU | janky | PSS |
|---|---:|---:|---:|---:|
| 天气详情 / AWAKE | 120.08s | 29.255% | 2/3625（0.055%） | 70.54MiB |
| 数字时钟 / AWAKE | 120.08s | 32.095% | 2/7214（0.028%） | 67.41MiB |
| 首页天气 / AMBIENT | 600.07s | 2.916% | 17/2172（0.783%） | 73.64MiB |

时钟与待机 CPU 相对 `13-pre-m1-hardening.md` 基线分别为 −0.053% / −0.239%，未超过 20% 增长限制；这些小差异视为采样波动。待机掉帧率由基线 0.63% 到 0.783%，仍低于 5% 门槛。采样日志没有当前进程的预算错误或崩溃。

断网、无 Server 连续三次冷启动：Activity **701 / 689 / 713ms**；包含启动命令和调试读取开销的缓存就绪确认 **2483 / 2444 / 2455ms**，均小于 3 秒。华氏设置与缓存跨重启保留，详情页切回摄氏即时生效；恢复 Wi-Fi 后生产插件自动刷新。

最终 APK SHA-256：`96c9b48b8f0dc87fdb3f40bac98abedd95394df4e4ef7937c8c5648d947bc9d0`，7,397,507 bytes。安装包与本地构建哈希一致；设置原始字节、Wi-Fi=1、ThinkOS HOME 均已恢复，临时插件、测试 KV 与 adb reverse 已清除，见 `artifacts/weather/restored.json`。原有时钟设置/翻译修改未被回退。

预算测试包括首次渲染、缓存读取、单位与语言、四类坏响应、退避、睡眠与唤醒、未校时、旧缓存、位置竞态、并发合并、停止、坏数组、全部 WMO 组、非整点时区、跨 DST 日预报和睡眠中请求完成。固定样例不包含 JVM/JNI 宿主耗时；实际 PluginHttp / JNI 另由实机集成与冷启动回归覆盖。

未校时和位置竞态通过测试插件对公开 `tos.time.now` / `tos.location.get` 的测试替身注入，不改设备时钟或用户位置。主题、方向、语言使用 debug 输入；实体遮光/旋转不列为此次已验证项。

## 7. 复现

```bash
# 构建与主机回归（JDK 17）
cd android
JAVA_HOME=$(/usr/libexec/java_home -v 17) ./gradlew --offline testDebugUnitTest lintDebug assembleDebug
cd ..
JAVA_HOME=$(/usr/libexec/java_home -v 17) android/app/src/testNative/run.sh
python3 -I -m unittest discover -s tools/tests -v
python3 -I tools/package_plugins.py --validate-only
python3 -I tools/gen_android_strings.py --check

# 真机：按顺序运行；UI 脚本含 14 分钟性能采样
bash tools/tests/weather_native_device.sh
bash tools/deploy.sh --no-build
python3 -I tools/tests/weather_device.py
python3 -I tools/tests/weather_ui.py --bench
python3 -I tools/tests/weather_perf.py
```

数据测试使用临时 localhost fixture 与 adb reverse，最后删除测试插件、KV 与反向端口。一次冷启动后的 UIAutomator dump 返回成功但未生成 XML；应用截图仍显示缓存华氏数据。脚本现在对界面树读取最多重试三次，必要时暂用 AMBIENT 暂停图标运动，读取后恢复 AWAKE。已通过的主题/RTL 矩阵保留原始记录，续跑使用 `--skip-matrix --output artifacts/weather/ui-final --bench`。

UI 脚本先私下备份设置，在 finally 恢复 local/server 的原始字节、Wi-Fi 与 HOME，测试期间不修改设备系统分区。

## 8. 已同步文档

`05-protocol.md` 的卡片/设置示例、`06-plugins.md` 的完整天气实现说明、`07-build-deploy.md` 的内置包、`09-roadmap.md` 的天气交付、`14-handoff.md` 的后续授权、`shared/schema/plugin/README.md` 的当前词汇与范围。

## 9. 详情页改版：小时条与范围条（2026-12-17，插件 0.5.0，API 16）

**为什么改**：24 小时曲线没有刻度、没有轴，看不出哪一点是几点、几度，也不知道“现在”在哪，读起来意义不明。参照苹果天气、谷歌天气，把“接下来几小时”和“这几天的范围”分开回答，曲线去掉。所有者看过第一版后的两条意见：图标太密、今天和之后分不出；又说体感、湿度、风速不要写文字，要用图标。第二版据此改成下面这样。

**调研所见**（网上报道，没有逐屏截图，三星、小米的版面细节没有查到）：苹果 10 日预报每天一行、有图标，范围条用 10 天共用刻度，条上的圆点是现在的温度；谷歌新版搜索天气依次是当前天气、逐小时、可点的 10 日列表；华为是卡片式加动态背景；有设计文章指出逐小时列表连着几小时是同一个天气就看不出“什么时候变”。结论：每天的图标保留，密度靠“一天一行”和留白解决，不靠去图标。

**详情页**（`views/detail.json`，`split` 版式：竖屏上 40% 下 60%，横屏左 40% 右 60%）：

- 上半（主体）：大图标、当前温度、一句天气概述（含今天的最高最低）、三项读数、地点与数据来源。三项读数是 `strip`（`inline` 样式）：温度计加体感温度，水滴加湿度，风加风速，只写数值，没有“体感 / 湿度 / 风速”字样；字样留给读屏软件（`label`）。
- 下半，两块，各有一行 14sp 的小标题（“逐小时”“逐日”，不带数字，十一种语言各一个词）：
  - **逐小时**：`strip`（`stack` 样式），6 格，现在起每 4 小时一格（覆盖约 20 小时），第一格写“现在”。每格 `@hour` 小时、天气图标、温度，降水概率不低于 20% 时在下面小字显示。夜间用夜间图标（来自逐小时 `is_day`；缓存里没有这个字段的旧数据按白天处理）。不滚动，横向滑动仍然翻页。
  - **逐日**：5 天，每天一行：星期（今天写“今天”）、天气图标、降水概率（≥20% 才写）、最低温、范围条、最高温。所有行共用同一个刻度，不窄于 8 °C（华氏 14 °F）。今天那一行有底色、强调色标题，并在条上多一个圆点表示现在的温度。当天的天气文字（“毛毛雨”）不再画出来，由图标和降水概率表达，读屏软件仍会读。
- 五天在竖屏和横屏都一屏放下，不用滚动（第一版只露出 4 天）。

**首页预报卡**（`views/forecast.json`）：左上写“今天”，下面是今天最低到最高的范围条，同样带“现在”的圆点；`detail` 仍是一句天气概述。磁贴里的轨道是前景色的淡化色，所以能分出整周范围和今天范围。

**状态**（`main.lua`）：删除 `hourly`、`highlight`、`hourlyTitle`、`metrics`；新增 `hours`（最多 6 格，每格 `time` / `icon` / `temp` / `rain`）、`hourNow`、`facts`（三格，每格 `icon` / `value` / `label`）、`days[i].title / low / high / from / to / now / note / subtitle`（`subtitle` 只给读屏）、`dayNow`、`rangeMin` / `rangeMax`、`todayLow` / `todayHigh` / `nowValue`。所有新值在没有数据时是空字符串或空数组，不是 0。刻度、范围与现在的位置都在 Lua 里按用户单位算好，原生层只画。新增翻译键 `percent`、`speed`、`today`、`hours_title`、`days_title`（十一种语言）。

**平台**：新增 API 16（`strip`、`progress` 的 `min` / `from` / `marker`、`list` 的 `range`、`@hour`）和三个图标 `thermometer`、`droplet`、`wind`，细则见 [06-plugins.md](06-plugins.md) 的 API 16 一节。ADR-044 的限制照旧：只用 72 / 32 / 18 / 14sp、无分隔线与阴影、无装饰符号，图表一根线、无基线、无网格、无坐标轴。

**磁贴上的范围条**：磁贴把前景、强调、分隔线全部映射成同一种前景色，轨道和填充看起来是同一条线（真机第一次装上时就是这样）。现在磁贴的分隔线用同一前景色的约 30% 透明度（`Palette.faded`），轨道比填充淡，与模拟器里 `#ffffff44` 的画法一致。普通进度条的轨道在磁贴里也一并变淡。

**百分比**：降水概率与湿度走翻译键 `percent`（`{value}%`），数字随语言显示（阿拉伯语为阿拉伯-印度数字）。

**待办（合并时）**：`link/p0-probes` 把 API 16–15 另作它用，两条线合并前要重新编号，见 06-plugins.md 同节末尾。

**验证**：JVM 单测（范围几何、`@hour`、schema 的 API 门槛和新字段、磁贴淡化色、图标名单）；`android/app/src/testNative/run.sh` 里天气的 Lua 测试（6 格小时条、夜间图标与旧缓存、时钟前进后的小时格、共用刻度的日条、平稳一周的最小跨度含华氏、三项读数、今天的名字与降水提示），并对三条规则（最小跨度、`is_day`、降水 20% 门槛）各做过一次变异确认会被测试抓到；模拟器类型检查。真机（HUA0BWUT）截图见 `artifacts/weather/redesign/`：开始页磁贴、详情页竖屏、横屏、深色、阿拉伯语从右到左；用 UI Automator 看过读屏文字。真机上未做横滑翻页、性能采样（`weather_perf.py`、`bench.sh` 需先告知所有者）。

**测试时的坑**：所有者开着睡眠模式（00:00 到 08:20）。这段时间屏幕按设计是黑的，`screencap` 和录屏也是全黑，LocalSend 与 AirPlay 同时停止应答。要看画面，用调试接收器临时切白天：`am broadcast -n moe.kiwi.thinkos/.DebugReceiver --es command mode --es value day`，测完用不带 `value` 的 `mode` 清掉，同样方式清 `theme`、`lux`、`hold_attention`、`orientation`（10）和 `locale`。

## 10. 多个数据源与 Key（2026-12-17，插件 0.6.0）

**为什么**：Open-Meteo 免费接口只限非商业使用，署名又要写在页面上；所有者要求更多接口可选，Key 放在 ThinkOS 伙伴里设置，页面上的署名要低调。

**设置**（`plugins/weather/manifest.json`，`provider` 是普通选项，Key 一类是 `remote`，设备上不能输入）：

| 设置 | 说明 |
|---|---|
| `provider` | `open-meteo`（默认）、`weatherapi`、`qweather`、`metno` |
| `openmeteo_key` | Open-Meteo 付费 Key，加在查询串 `apikey=`；商用时同时把 `endpoint` 改成 `customer-api.open-meteo.com` |
| `weatherapi_key` | WeatherAPI.com 的 Key，放在查询串 `key=`（它只认这一种） |
| `qweather_key`、`qweather_host` | 和风的 Key（放在请求头 `X-QW-Api-Key`）与自己的 API Host；Host 只接受 `*.qweatherapi.com` 与 `*.qweather.com`，别的域名直接拒绝，Key 不会发到别处 |
| `metno_contact` | MET Norway 要求请求头标明应用和可联系的地址；默认是本项目的公开地址 `github.com/TennousuAthena/ThinkOS`，清空后会提示 |

每项只在对应的 `provider` 选中时出现（`depends`）。Key 是 `secret`：只写不读，不进日志、诊断和导出；设备上显示“已设置 / 在伙伴里设置”。**这条路依赖 Link**：伙伴经 Link 写设置，Link 目前不在 main 上，所以带 Key 的源要装带 Link 的版本才设得了。

**结构**：每个源一个模块（`provider_openmeteo.lua`、`provider_weatherapi.lua`、`provider_qweather.lua`、`provider_metno.lua`），注册在 `providers.lua`。模块把各家的回答统一成 Open-Meteo 的形状（摄氏、km/h、WMO 天气码、Unix 秒）再交给 `forecast.validate`，页面和缓存不知道有几个源。缓存里记着是哪个源的：换源时旧数据立刻不显示，旧缓存（没有这个字段）按 Open-Meteo 的算。`calendar.lua` 用纯算术读 ISO 时间和 HTTP 日期，没有宿主调用。缺 Key 或缺主机时不发请求，位置行写出缺什么；Key 被拒、请求太频繁、MET 拒绝请求头，位置行各有一句话，按原来的 1、2、5、15 分钟退避，日志里不含 Key。

**各源的事实与没验证过的部分**（2026-12-17 查的官方文档与一次真实请求）：

| 源 | 已核对 | 没核对或有限制 |
|---|---|---|
| Open-Meteo | 沿用原来的实现与测试 | 免费版只限非商业 |
| MET Norway | 用真实的香港回答（2026-12-16，保存在 `tools/tests/fixtures/weather/metno_compact.json`）测过；坐标截成 4 位小数；`Expires` 之前不再请求；全应用每秒不超过 20 次 | 没有体感温度（按气温、湿度、风速估算）；非北欧没有降水概率（不写）；今天的最高最低只含还没过去的时段；条款说移动应用“不应直接访问 API，建议经缓存代理”，设备多了要重新考虑 |
| WeatherAPI.com | 文档的字段、错误码（401/403/429，2009 表示套餐不含）、61 个天气码 | **没用真 Key 试过**；样本是按文档做的仿真数据（`synthetic.py`），不是真实回答；免费版预报天数没查实，先要 5 天，被拒就退到 3 天并记住；是否强制回链没查到 |
| 和风天气 | v1 的 current、hourly、daily 字段与天气码；`X-QW-Api-Key` 请求头 | **没用真 Key 试过**，样本同样是仿真；文档在从 v7 迁到 v1，免费额度没查到；**2027-01-01 起 API KEY 方式会限每日请求量，官方推荐 JWT**（需要 Ed25519 签名，插件里没有密码学接口，要么限量内用，要么以后由伙伴代签）；响应里的 `attributions` 要求随数据展示，现在只写短名，完整署名在许可页 |

**署名**：详情页和首页卡片都只在位置行末尾写数据源的短名（“香港  Open-Meteo”；首页卡片 2026-12-17 补改，之前它还是单独一行），不再单独占一行，也不再写“.com”和“CC BY 4.0”；完整署名（许可、官网、数据经过换算）在 `THIRD_PARTY_NOTICES.md` 的“天气数据来源”，即设备的“关于 / 许可”页。这是对 CC BY 4.0“在显示数据的地方附近注明来源并给出许可链接”的一种较轻的读法，不是法律意见；设备上没有浏览器，链接放不进页面。要不要在页面上再多一点，所有者决定。

**不变量**：不同的源给同一份天气，页面要一样（测试里 WeatherAPI、和风的仿真样本由 Open-Meteo 的样本换算而来，逐项比对）。小时条第一格永远是“现在”，哪怕某个源的小时数据从下一个整点开始。

**验证**：原生 Lua 测试 34 项（日历、注册表、各源的缺 Key、被拒、限流、换源、缓存、Key 不进日志）；对 QWeather 主机检查、MET 的 `Expires`、换源丢弃旧数据、Key 变化触发刷新、WeatherAPI 的 3 天退让各做过一次破坏性修改，都被测试抓到；JVM 单测覆盖 `remote` 字段与描述器；共享设置向量让 Kotlin 与 Python 的校验一致。真机（HUA0BWUT，装在带 Link 与 LocalSend 的安装树上，2026-12-17）：MET Norway 取到真实的香港数据并正常显示（位置行“香港  MET Norway”，体感温度是估算，所以会和 Open-Meteo 差几度）；选了 WeatherAPI 而没有 Key 时位置行写“在伙伴里设置 Key”、不发请求；设置页的 Key 行显示“在伙伴里设置”，点它没有键盘也没有对话框；改回 Open-Meteo 后设置恢复原样（没有留下天气的本地覆盖）。WeatherAPI 与和风要所有者给 Key（经伙伴写入）才能真机验证；伙伴真实写入 `remote` 字段也没有试过。

**顺带发现的已有缺陷**（不是这次改的）：真机上 03:06 应用崩溃一次，`NetworkOnMainThreadException`，栈在 `PluginHttp.onNetworkChanged()`（`net/PluginHttp.kt`）里 `connectionPool.evictAll()` 在主线程关 TLS 连接。它由 `DeviceControl` 的网络变化回调在主线程触发，main 上就是这样。Wi-Fi 一变、连接池里有 HTTPS 连接就会崩，应用被拉起后恢复。修法是把清连接池挪到网络线程，需要所有者点头，这次没有动。
