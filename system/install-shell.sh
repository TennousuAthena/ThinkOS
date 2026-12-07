#!/bin/bash
# HUMAN ONLY: persistent Magisk installation. Does not reboot automatically.
set -euo pipefail
cd "$(dirname "$0")"
serial="${1:-${ANDROID_SERIAL:-HUA0BWUT}}"
export ADB_MDNS=0
./build-shell.sh
zip="thinkos-shell-$(sed -n 's/^version=//p' thinkos-shell/module.prop).zip"
adb -s "$serial" push "build/$zip" "/sdcard/Download/$zip"
adb -s "$serial" shell "su -c 'magisk --install-module /sdcard/Download/$zip'"
echo "模块已安装。请人工重启；不重启不会启用外部应用下拉。"
