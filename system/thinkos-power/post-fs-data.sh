#!/system/bin/sh
# 开机后尽早启动断电保护守护进程（Magisk post-fs-data，/data 已挂载）。
#
# 不放在 late_start 里，是因为开机的前一两分钟 eMMC 读写最多，这时断电最危险。后台起，脚本本身立刻返回，不拖慢开机。
# 守护进程退出后 2 秒拉起；退出码 3 表示读不到供电轨（不是这块板子），那就不再起。
# 日志走 logcat，标签 ThinkOS-powerd。

MODDIR=${0%/*}
. "$MODDIR/module-target.sh" || exit 1
case "$(thinkos_runtime_target)" in
  arm) set -- ;;
  sparrowprc)
    profile=/data/adb/thinkos-power/sparrowprc.profile
    set -- --manual-only
    if [ -f "$profile" ] && "$MODDIR/bin/powerd" --sparrow-profile "$profile" --check-profile; then
      set -- --sparrow-profile "$profile"
    fi ;;
  *) exit 0 ;;
esac

(
  while true; do
    "$MODDIR/bin/powerd" "$@" >/dev/null 2>&1
    case $? in
      2|3)
        if [ "$1" = --sparrow-profile ]; then set -- --manual-only; else exit 0; fi ;;
    esac
    sleep 2
  done
) &
