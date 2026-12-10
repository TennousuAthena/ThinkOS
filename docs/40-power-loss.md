# 40 · 断电保护：拔电源线时怎么不伤分区

> 2026-11-03。所有者：这台设备没有电源键，关机靠拔线，突然断电有小概率损坏启动分区，要在软件里做保护，“这很重要”。本文记录查到的事实、方案、实验和还没验证的东西。代码在 `system/thinkos-power`，任务是 `36` 号文档的 PWR-1 到 PWR-4。
> 状态：守护进程和主机测试（28 项）已经有；**拔线实验还没做，所以阈值是依据平时的电压定的临时值，不能当作已经验证的保护**。

## 1. 问题

设备靠一根圆口电源线供电，没有电池，没有 RTC，也没有电源键。拔线时 eMMC 可能正在写（日志、SQLite、插件存储、下载），闪存控制器内部也可能正在整理映射表。突然断电在这种便宜的 eMMC 上有小概率损坏分区。另一位开发者的做法是在设置页放一个“关机”按钮，点了以后黑屏，等 10 秒拔线，再等 30 秒让芯片放电。那是让人先关机再拔，**拔线本身还是不受保护的**。

所有者的想法：板子上电容不小，原厂设计很可能是检测到电源线被拔就自动触发关机。

## 2. 查到的事实

### 2.1 硬件

| 事实 | 来源 |
|---|---|
| 供电是一个圆口（barrel jack）；USB-C 在屏幕边缘的橡胶塞下，只当数据口。设备出厂不带电源适配器的 eBay 卖家也有 | Home Assistant 社区 ROM 开发帖（FelixKa：“plug in the barrel connector to power it up”）、`jethac/lenovo-thinksmart-view` 的 `CHIP.md` |
| 没有电池；电源键没接线：`kpdpwr` 在设备树里被禁用，只有音量下接在 PMIC 的 `resin` 上 | `jethac/thinksmart-view-hal`、`CHIP.md` |
| PMIC 是 PM8953 + PMI8950；板上的充电器“no battery fitted”，Type-C 块“stays inert”，CC 脚没有 Rd | `CHIP.md`、`devices/usb/ANALYSIS.md` 的摘要 |
| 原厂的“拔线就关机”**没有找到资料**。联想的快速入门只说接上电源会自动开机；没有任何文档、论坛帖提到断电检测。 | 搜索 `ThinkSmart View CD-18781Y power loss`，XDA、Tao of Mac、manualslib、awesome-thinksmart 都没有 |

### 2.2 这台设备上读到的（HUA0BWUT，Lineage 15.1，内核 3.18.71）

| 事实 | 读法 | 含义 |
|---|---|---|
| `power_supply/battery` 有，是假的：Li-ion、50%、3.95 V，状态 Discharging | `/sys/class/power_supply/battery/uevent` | 电池事件不会因为拔线变化，`ACTION_POWER_DISCONNECTED` 之类的广播靠不住 |
| `power_supply/usb` 在线，类型 USB，500 mA；`usbin` 通道读 5.12 V | 同上，`qpnp-vadc-16/usbin` | 应该是插在 Mac 上的 USB 线的 VBUS，不是电源线；没拔过 USB 线验证，见实验 E1 |
| `dcin` 通道只有约 0.15 V | `qpnp-vadc-16/dcin` | PMIC 的 DC 输入没接圆口电源线，读不到电源线本身 |
| 没有专门的断电中断或 GPIO：`/proc/interrupts` 里 GPIO 中断只有 `fts_ts`、`volume_up`、`mute`、`camera_switch`；充电器的各个中断计数全是 0 | `/proc/interrupts` | 没有“电源线被拔”的事件可订阅 |
| **可以读系统主供电轨 VPH_PWR**：`qpnp-vadc-6/vph_pwr`，内容 `Result:<µV> Raw:<hex>`，通电时约 3.97–4.05 V | sysfs | 唯一可用的信号 |
| VPH_PWR 在 8 核满载 10 秒时没有下陷：空闲 3.971–4.026 V，满载 3.970–4.050 V | 2026-11-03 Mac 上采样（约 46 次/秒） | 负载不会造成误触发 |
| 最快采样：一次读取约 1.3 ms（p50 1324 µs，p95 1667 µs，最长 4.5 ms），可到每秒约 670 次；高速采样时的噪声 3.939–4.085 V | `powerd --probe --interval-ms 1` | 阈值留 130 mV 以上余量够 |
| **空闲一小时基线**：电源线和 USB 线都接着，ThinkOS 在前台，每 2 ms 一个样本共 1,518,821 个：最低 3.933 V、第 0.1 百分位 3.942 V、中位 3.999 V、第 99 百分位 4.032 V、最高 4.089 V；低于 3.9 V 的 0 个，低于 3.8 V 的 0 个；逐分钟中位数在 3.952–4.013 V 之间漂 | 2026-11-03 21:23–22:23，`artifacts/power/e2-probe-20261103-212342/baseline-summary.json`（原始 65 MB 没留） | 3.80 V 的触发线离平时最低值 133 mV，离中位 200 mV；漂移说明“上膛”要求的 3.90 V 也有余量 |
| 50 Hz 采样（每 20 ms 一次）占约 1.9% 的一个核（10 秒用了 0.19 秒 CPU） | `time powerd --dry-run --duration 10` | 可接受 |
| 内核自带的低电压监视 BCL：`vph_low_thresh_uv` 3.2 V、`vph_high_thresh_uv` 3.5 V，当前 `vph_state=2` | `/sys/devices/soc/soc:qcom,bcl` | 阈值离 4.0 V 太远（到 3.2 V 时留给收尾的时间所剩无几），不用它 |
| `CONFIG_MAGIC_SYSRQ=y`；`/proc/sys/kernel/sysrq` 是 0，但**写 `/proc/sysrq-trigger` 不受这个开关限制**（写 `h` 后内核日志出现 SysRq : HELP） | `/proc/config.gz`、实测 | `u`（紧急只读重挂载）、`o`（立即关机）可用 |
| `/data` 是 ext4（`data=ordered`，在线 `discard`），无加密（`ro.crypto.state=unsupported`），另有 `/cache`、`/persist` 读写分区 | `mount` | 要转只读的不止 `/data` |
| 原厂 vendor 的 rc 脚本里只有通用的 `sys.shutdown.requested` 处理，没有断电相关 | `/vendor/etc/init/hw/*.rc` | 没有找到原厂的断电处理；**没有解开原厂 system 分区和 boot.img 来查**，所以“原厂没有”不能下结论 |

### 2.3 没有查到、也没法在软件里知道的

电源线一拔，**板子靠电容还能撑多久、VPH_PWR 先怎么掉**。VPH_PWR 是稳压后的 4.0 V 轨：输入电容放电时，稳压器会让它一直保持到输入掉到接近 4.0 V 才开始掉。如果是那样，轨上能看到的警告时间会比电容总共撑的时间短得多。这决定了软件“来不来得及”，只能实测（§5）。

### 2.4 查证（2026-11-06，所有者要求核对原帖）

**出处。**所有者 2026-11-03 发的是另一位博主的发布说明：客户端 0.1.2 加入“关机”按钮，称硬件没有开关机键、原厂只能插拔电源，“突然断电会小概率损坏启动分区，导致系统故障”，做法是点确认、黑屏后等 10 秒拔线、再等 30 秒放电。帖子没有给出哪个分区、什么机制，也没有测试数据。“电容大，原厂应该会检测拔线自动关机”是所有者自己的推断，不在原帖里。

**联网查。**没有找到任何资料把拔电源线和这台设备的启动分区损坏联系起来：Home Assistant 社区的 ROM 开发帖、XDA 两个 CD-18781Y 帖子、中文关键词搜索都没有；搜到的 GitHub issue 是刷错镜像，不是断电。原厂是否有断电检测，同样没有任何资料。

**本地原厂固件（`~/ThinkSmartView/image/`，只读，字符串级）。**
- `boot.img` 的 ramdisk 只有通用的 AOSP `init*.rc`，没有断电、VPH、DCIN 相关处理；`sbin/` 里只有 `charger`。
- `system_*.img`、`vendor_*.img` 的原始字节里，`sys.powerctl`、`sysrq-trigger`、`poweroff` 都只是 Android 通用的关机和调试入口；没有 `power_fail`、`brownout`、`low_battery_shutdown` 之类字符串。`dcin` 的命中是 GPU 指令名和 ffmpeg 的 `idcin` 解码器，与供电无关。
- 解压后的原厂内核有 `qcom,bcl`、`orderly_poweroff`、`dcin` 字符串，这些是高通内核通用的电池电流限制、热保护关机和充电驱动，不能说明有“拔线就关机”。设备树里有 `vph_pwr` 的 ADC 通道定义，和 §2.2 读到的是同一个通道。
- **没做到的：**没有把分区拼起来读 ext4，没有反汇编内核，也没有搜应用（APK 是压缩的，字符串搜不到）。所以结论是“没有找到证据”，不是“证明没有”。

**结论。**“原厂拔线自动关机”和“突然断电会损坏启动分区”目前都没有证据支持，也没有证据排除。DCIN 通道读数约 0.15 V（§2.2），说明板子上的 PMIC 本来就看不到电源线，原厂要做也只能靠 VPH_PWR，这和 `powerd` 是同一条路。§3 的保护方案不变，价值在于拔线时不留写入，不依赖这两条是否成立。

### 2.5 平时对闪存写得多频繁（2026-11-06，只读测量）

HUA0BWUT，0.1.32 引导页开着、联网，读 `/sys/block/mmcblk0/stat` 每秒一次共 90 秒，并在首尾各读一次每个进程的 `/proc/<pid>/io`：

- 90 秒里有 29 秒出现了至少一次写请求，共 150 次写、1.6 MB（平均约 18 KB/s）。写入基本每隔几秒一次，和 ext4 日志每 5 秒提交一次对得上。
- 按进程：`jbd2/mmcblk0p51`（`/data` 的日志线程）约 460 KB，ThinkOS 约 100 KB，`system_server` 约 98 KB，`init` 约 37 KB。
- 含义：随便一个瞬间拔线，正赶上写入的概率不是零，但每次写入只有几毫秒，所以大致是“小概率”，和原帖的说法不矛盾。真正的风险还包括闪存控制器内部的整理，那一块软件看不到。
- 没测的：更长时间（比如每 5 分钟一次的写入）、有下载或安装时的峰值、其它页面。原始数据没留，只有这里的数字。

## 3. 方案

守护进程 `powerd`（Magisk 模块 `thinkos-power`，C，armeabi-v7a，root），不放在应用里：要写 `/proc/sysrq-trigger`，而且应用崩了、卡了，保护也得在。

**盯什么**：VPH_PWR，默认每 20 ms 一次。

**什么时候触发**：连续 3 次低于 3.80 V，或者有一次低于 3.50 V。依据：平时 3.94–4.09 V（高速采样的极值），满载不下陷。这两个值是**临时值，等实验调**。

**触发以后（在剩下的时间里）**：

1. 提高自己的调度优先级；
2. 灭背光（`lcd-backlight`、`wled`）：一次写入，却是最大的负载之一，先做，让供电轨多撑一会儿给后面的刷盘，也让人看见“收到了”（2026-11-06 从最后一步提到第一步；效果多大要等 E2/E3 量，现在只是不会更差）；
3. `sync()`：把脏页刷下去；
4. 写 `u` 到 `/proc/sysrq-trigger`：内核强制把所有读写分区转成只读（先把日志刷完），之后没有任何写入，eMMC 在断电的那一刻是闲的；等 `/data` 在挂载表里变成 `ro`（最多 0.5 秒）。

**之后继续看电压**：

| 电压 | 动作 |
|---|---|
| 回到 3.90 V 以上并保持 1 秒 | 虚惊：干净重启，让分区回到可写 |
| 掉到 3.40 V 以下，或者连续 0.5 秒读不到 | 写 `o`：由 PMIC 有序关机，不等它自己跌落 |
| 触发 30 秒后还在中间 | 供电不健康，关机 |

**不上膛**：开始 10 个样本的中位数低于 3.90 V（触发线加 100 mV）时，说明不是我们认识的板子或状态，不动作，每分钟重测一次。

**进程自己**：`mlockall`（触发时不因缺页去读 eMMC）、`oom_score_adj=-1000`、提前打开所有要写的文件、持有一把唤醒锁（保证系统不进挂起而停止采样）。

**模块**：`post-fs-data.sh` 在开机早期后台起守护进程（开机前一两分钟读写最多，这时断电最危险），退出后 2 秒拉起，退出码 3（读不到供电轨）则不再起。安装时检查 `vph_pwr` 在不在，不在就中止。没有 sepolicy 规则（设备是 permissive，enforcing 下没有验证）。不改 `/system`。

**误触发的代价**：电压闪一下低于 3.8 V 超过 60 ms，会有一次紧急只读，然后约一秒后判定恢复，干净重启一次（60–90 秒）。不会让设备停在关机状态：关机只在电压确实掉到 3.4 V 以下或 30 秒仍不恢复时。

### 判断逻辑的测试

`system/test/run-power.sh`：28 项。17 项用样本文件回放判断逻辑（噪声、去抖、一次深跌、恢复后重启、闪一下不算恢复、继续掉就关机、读失败、卡在中间、状态用完以后不再动作、不认识的电压轨、阈值顺序错误、垃圾样本）；11 项对着假的 sysfs 文件跑完整流程（含真的 `sync`、等 `/data` 变只读、`--dry-run` 什么都不改、sysrq 文件不存在、读不到供电轨退出码 3、`--probe`、接收端断开后 `--probe`/`--trace` 自己退出、SIGTERM）。设备上用同一份源码的 armeabi-v7a 版跑过 `--probe` 和 `--dry-run`。

## 4. 不做的事

- **不用电池广播**：电池是假的，拔线时不变。
- **不在应用里做**：见上。
- **不改内核、不改设备树**：也不动 `/system`。要早一点收到警告（比如把 PMIC 的 ADC 门限比较器配成硬件中断），需要改内核，不在这一轮。
- ~~不关机按钮~~（2026-11-06 改）：拔线保护是兜底，有计划地搬动设备时先干净关机最稳。应用里没法关机（`DevicePolicyManager.reboot` 只能重启），所以守护进程多听一条命令：抽象 socket `@thinkos-power`，一行 `HELLO` / `STATUS` / `POWEROFF`，只认 root 和 ThinkOS 应用的 uid（读 `packages.list`），每行最多 64 字节、20 毫秒内读完，采样循环不被拖慢。`POWEROFF` 先做触发时的收尾（灭背光、sync、转只读）再关机。应用侧 `PowerClient`（固定三条命令、验对端是 root、2 秒上限、不重试），插件接口 `tos.device.canPowerOff()` / `powerOff()`（要真实点按），设置“系统”分类里在模块存在时出现“关机”行，原生确认框先问，没有模块时不出现。模块版本 v0.2（versionCode 2）。主机测试 34 项（新增 6 项：协议、拒绝、畸形和超长请求、空闲连接不拖慢触发、干跑不动作、uid 来自 `packages.list`），应用侧 JVM 3 项、Lua 1 组。**真机干跑（2026-11-06，HUA0BWUT，`--dry-run`、从 `/data/local/tmp` 临时以 root 跑，不持久、不真的关机）：**设置“系统”里出现“关机”行，点开是“现在关机？取消/确定”，点确定后守护进程收到命令，日志依次是灭背光 +112 µs、sync 完成 +21 ms（设备空闲时的实际耗时）、干跑的 sysrq u 和 o；设备没有关，测完已删除临时程序。证据 `artifacts/power/PWR-4/dry-run-20261106/`。**没验证：**装了模块以后的实际关机；关机后插着电源线设备是停在关机还是自己又开机（所以确认框和界面都不写“关机后要重新插拔”这类话）；SELinux enforcing 下 socket 的行为（设备是 permissive）。

## 5. 实验（要人拔线）

目的：量出拔线以后 VPH_PWR 怎么掉、设备还能撑多久，这决定阈值和能做多少收尾。工具：`tools/power_trace.py`。供电轨样本经 USB（adb）、其它通道经 Wi-Fi 实时传回 Mac（Wi-Fi 芯片在同一条供电轨上，拔线时比处理器先断电，所以供电轨不走 Wi-Fi），设备断电前最后几毫秒也有记录；不写设备的分区，设备上的东西在 `/data/local/tmp`：进程重启后就没了，文件还在，用完要删。

**E1（安全）USB 线给不给板子供电**：先拔 USB 数据线，看 `usbin` 是否掉到 0、设备是否继续运行。如果 `usbin` 掉到 0 而设备继续运行，说明 USB 线不供电，实验里不必管它。如果设备断了，说明 USB 线在供电，那接着做 E2 时必须先拔 USB 线。

**E2（会硬断电一次，和平时拔线一样）拔电源线**，不带保护，只记录：

1. `python3 -I tools/power_trace.py start`（probe 模式，每 2 ms 一个样本）；
2. USB 线保持插着（`--via usb`，默认；USB 线不给板子供电，2026-11-06 的 E1），等 20 秒以上；
3. 拔电源线（圆口那头，或者适配器插墙上的那头，记下是哪头），不用管它，约 10 秒后重新接上；
4. 脚本发现设备 4 秒没有数据，打印摘要：从多少伏、几毫秒掉到几伏，最后一个样本的时间。

**E3（硬断电第二次）带保护拔线**：`--mode guard`，同样的步骤，但这次守护进程是真的上膛，日志里有 `tripped`、`sync done +N us`、`/data is read-only +N us`、`flush finished +N us`，对照 E2 的掉电曲线就知道收尾来不来得及。开机后检查 `dmesg | grep EXT4-fs`：干净则没有 `recovery`/`orphan`。

每次拔线都是一次真实的突然断电，风险和平时拔线相同。实验前脚本会 `sync`；设备尽量闲着。

### 实验结果

**2026-11-06 11:43–11:46，HUA0BWUT，不带保护（`--mode probe`，2 ms 一个样本，经 Wi-Fi 传回）。**

- **E1：**11:43:46 拔掉 USB 数据线，`usb online` 变 0，设备又照常运行了 105 秒，供电轨一直是 3.96–4.00 V。USB 线不给这块板子供电。
- **E2：**11:45:32 数据中断，设备随后重启（按步骤是所有者拔了电源线，约 20 秒后插回；拔线的准确时刻没有单独记录）。共 82,431 个样本：平时中位 3.998 V，最后一个样本 3.965 V，最后 2 秒均值 3.967 V，和之前 18 秒的 3.968 V 一样，最低 3.954 V。**样本里没有任何下坡。**含义：下坡发生在最后一批样本（约每 10 ms 一批）之后；Wi-Fi 芯片也在这条轨上，它先断电，数据就发不出来，所以这个方法看不到下坡本身，只能说轨上从正常到失效的预警窗口很短，没有量出数字。**没量出的：**板子靠电容撑了多久，3.80 V 的触发线能不能先于死亡被看到（§2.3 担心的情形）。
- **重启后：**`dmesg` 里 `/data`（mmcblk0p51）“recovery required”，清理了 4 个孤立 inode，日志重放完成；`/cache`（mmcblk0p26）也重放完成；没有错误。系统正常起来，Device Owner、锁定、设置原样。这是不带保护的一次普通拔线的结果，只有一次，不能说明概率。
- 证据 `artifacts/power/PWR-1/e2-20261106/`（本地，不推送）。
- **E2b（12:07，同一台，USB 线保持插着，样本改经 USB 回传，拔圆口电源线）：**29,294 个样本，12:07:03 中断，最后一个样本 3.998 V（设备时间 69113.7 ms），最后 14 个样本在 3.966–3.998 V 之间，没有任何下坡；样本间隔 2.2 ms（最大一次 8.4 ms）。USB 线一直插着，`usb online` 到最后都是 1，设备照样断了，再次说明 USB 不供电。重启后 `/data`、`/cache` 日志重放完成，没有孤立 inode，没有错误。证据 `artifacts/power/PWR-1/e2b-20261106/`。
- **两次的共同结论（只有两次）：**拔圆口那一头时，供电轨在最后一个样本之前一直是正常的 4.0 V，样本里没有出现过低于 3.95 V 的值；从正常到处理器死亡不到一个样本间隔（约 2 ms，最多 8 ms）。**VPH_PWR 上没有可用的预警：现在的触发线（3.80 V，去抖 3 次 20 ms）、`sync`（21 ms）都来不及。**这条结论只对“拔圆口”成立；拔墙上插座那一头时，电源适配器自己的输出电容会让电压慢慢掉，还没试（E2c）。没排除的：ADC 读数有滞后，或最后几个样本还在传输途中。
- E3（带保护）：按上面的结论，现在做没有意义，等 E2c。

2026-11-03 21:23 启动过一次记录，等了 1 小时没有人拔线，到时间被后台任务上限停掉；E1、E2 都没做。副产品是上面表里的空闲一小时基线。

## 6. 没有验证的

- 拔线以后 VPH_PWR 的曲线和设备撑的时间（§2.3，实验 E2）。**在这之前，3.80 V 的触发线、20 ms 的间隔、各个收尾步骤是否来得及，都只是推测。**
- `sync()` 加 `sysrq u` 在触发后实际要多久（实验 E3 才有数字）。在设备上没有试过 `u`，因为它会让 `/data` 变成只读，要重启才能恢复。
- 触发后 `reboot` 路径、`o` 关机路径在真机上的行为（主机测试用假命令代替）。
- SELinux enforcing 下守护进程能否读 `vph_pwr`、写 `sysrq-trigger`（设备是 permissive）。
- 开机早期（`post-fs-data`）启动是否一切正常；Magisk 对这个阶段的脚本有超时，本脚本在后台起，立刻返回。
- 持有唤醒锁对待机功耗和 ThinkOS 注意力策略的影响（设备常插电，预期没有）。
- 50 Hz 采样对时钟（ADR-029）的影响：占约 2% 的一个核，没有跑 `clock_accuracy_device.py`；跑之前要先告知所有者。
- 原厂 system 分区和 boot.img 没有解开分析，不能排除原厂有我们没看到的断电处理。
- 另一位开发者说的“突然断电会损坏启动分区”：没有在本设备上复现过，也不知道是哪个分区、什么机制。守护进程保护的是“断电时没有写入”，不是针对某个分区。

## 7. 来源

- Home Assistant 社区：[Lenovo ThinkSmart View ROM/OS Development](https://community.home-assistant.io/t/lenovo-thinksmart-view-rom-os-development/676324)
- [jethac/thinksmart-view-hal](https://github.com/jethac/thinksmart-view-hal) 及其指向的 `jethac/lenovo-thinksmart-view`（`CHIP.md`）
- [awesome-thinksmart](https://github.com/r4ym0n/awesome-thinksmart)（内核源码 [Starfire-development/android_kernel_lenovo_apq8053](https://github.com/Starfire-development/android_kernel_lenovo_apq8053)）
- 联想快速入门：[manualslib](https://www.manualslib.com/manual/2182628/Lenovo-Thinksmart-View-Cd-18781y.html)

## 睡眠背光租约（2026-11-18）

`thinkos-power` v0.3 增加三条同一 socket、同一对端鉴权的固定命令。`DARK_BEGIN` 持有 20 秒租约并记住当前非零亮度。`DARK_KEEP` 仅在活动租约且仍为 0 时续约。`DARK_END` 在仍为 0 时还原原值。命令无参数，只操作 ThinkSmart 的固定背光节点。到期、正常守护进程退出时同样还原。掉压和关机仍走既有应急路径。应用在前台、有焦点且已降到最低亮度时才申请，经 MODE-0 后可从本地设置开启。

**v0.9（2026-12-10）。**守护进程在关着背光时被强杀或崩溃，节点会停在 0，重启后的新进程不记得原值。v0.9 起：没有租约而节点为 0 时，`DARK_BEGIN` 接管并以 10 作为恢复值，应用的 `DARK_END` 直接点亮到 10。HUA0BWUT 同日按所有者要求持久安装本模块，自动掉电保护阈值仍是临时值。

## Sparrow 原厂固件（2026-11-23）

适用对象为 `msm8953_64`、API 27、固件 `SPARROWPRC_USRD_S00147_1809060125_Q_`。本节的实机是 `4587c06d`。`thinkos-power` v0.8 在此固件上默认以 `--manual-only` 启动。ThinkOS 原生确认后，守护进程按原 socket 的对端 UID 鉴权，再执行 Android 的正常关机命令 `/system/bin/reboot -p`。此模式在命令 socket 上等待，支持原有的背光租约；空闲时不采样 VPH，也不持有保护用的唤醒锁。供电轨缺失仍可手动关机。

**真机记录。** 在独立的 `/data/local/tmp` 目录下以 root 启动了限时 32 位守护进程，向它指定了不存在的供电轨。只读查询分别返回 `OK thinkos-power 3` 和 `OK {"protocol":1,"poweroff":true,"automatic":false}`。另一独立进程加 `--dry-run` 后，收到 `POWEROFF` 并记录了正常关机调用；设备保持运行，临时目录已清理。设备上的 `/system/bin/reboot` 可执行，内容含 `usage: %s [-p] [rebootcommand]`、`shutdown` 和 `sys.powerctl`。真实关机、插电时是否自动再开机、持久模块的开机启动、熄屏与恢复亮度，均另由在场所有者验收。

**自动掉电保护的验收条件。** 本机可读 `/sys/devices/soc/qpnp-vadc-6/vph_pwr`。通电读数不包含掉压预警时长。所有者先核对恢复材料，在能承受硬断电的同一台样机上，按 §5 分别测圆口断开和墙端断开。使用 `powerd --probe --vph /sys/devices/soc/qpnp-vadc-6/vph_pwr` 将原始样本留在外部主机，并记录供电条件、负载、采样间隔和时间戳。USB 供电可能影响结果，单独记录。在同一机器测得最差情况下的预警时间，确认覆盖采样、去抖、同步和只读重挂载后，才决定是否启用自动保护。若采样到最后一直是正常电压，维持手动模式。Starfire 的两次圆口拔线已有这样的结果。

**校准文件。** 硬件所有者在本机测量后，将固件、序列号、供电轨和九项参数填入 JSON 记录。字段、单位、整型范围及必填项见 [Sparrow 电源校准 schema](../shared/schema/settings/sparrow-power-calibration.json)。这是 ADR-017 下供所有者离线使用的硬件设置 schema。每台设备必须有自己的实测值，九项均无默认值；该文件不进入应用设置，Lua 和普通应用不接触调参入口。

先运行 `python3 -I system/gen_power_profile.py --input measurements.json`。如检查通过，再加 `--output sparrowprc.profile` 写出新的 0600 文件。工具检查设备型号、固件、节点和电压次序，拒绝缺项、重名键和超范围值。以下是生成器写给守护进程的 v1 线格式，上限为 511 字节。

```text
sparrowprc-v1 SPARROWPRC_USRD_S00147_1809060125_Q_ SERIAL INTERVAL_MS DEBOUNCE TRIP_UV HARD_UV RECOVER_UV OFF_UV MARGIN_UV RECOVER_MS HOLD_MS
```

1. `SERIAL` 取该机 `ro.serialno`。供电轨绑定上述固定节点。电压必须满足 `OFF_UV < HARD_UV < TRIP_UV < RECOVER_UV`。上膛还需供电稳定时的样本中位数达到 `TRIP_UV + MARGIN_UV`。
2. 主机运行 `system/build-power.sh --host`，再用 `system/build/powerd-host --sparrow-profile PROFILE --expect-serial SERIAL --check-profile` 校验完整性。记录电压时同时保留时间戳；将样本按配置的采样周期重采样为每行一个 µV 值，读失败用 `x`。用同一组参数把 `--check-profile` 换成 `--replay SAMPLES`，核对正常负载、掉压和恢复的状态转移。回放使用虚拟时钟，实物保持时间须以原始曲线复核。
3. 对通过审核的文件，先在该机的私有临时目录里以 root 执行 `powerd --sparrow-profile PROFILE --check-profile`。该命令只验证文件、硬件和序列号，在读取供电轨或打开执行器前退出。正式启用时，由所有者将文件放在 `/data/adb/thinkos-power/sparrowprc.profile`（上级目录 root:root 0700，文件 root:root 0600），经现场确认后重新启动模块。保留校准参数、原始测量与审核日期。
4. 没有有效文件时，启动手动服务。有效文件启用监测后，通过 `STATUS` 看 `automatic`；只有实测启动样本满足上膛条件才为 `true`。物理断电和启动恢复的最终试验由所有者在场进行。停用校准时，所有者移走文件后重新启动模块。
