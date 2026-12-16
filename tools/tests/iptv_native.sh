#!/usr/bin/env bash
# The iptv plugin's Lua logic in the production sandbox (same allocator, hooks, 50 ms slice budget and JSON codec as the app),
# built for this Mac. `--device` builds the same test for armv7 and runs it on the device. Every module of the plugin is handed
# to the test as a global string `src_<module>` (dots become underscores); `manifest_json` and `strings_json` are its manifest
# and English strings.
set -euo pipefail
repo_root="$(cd "$(dirname "$0")/../.." && pwd)"
cpp="$repo_root/android/app/src/main/cpp"
plugin="$repo_root/plugins/iptv"
pairs=("manifest_json=$plugin/manifest.json" "strings_json=$plugin/i18n/en.json")
while IFS= read -r file; do
    module="${file#"$plugin"/}"; module="${module%.lua}"; module="${module//\//.}"
    pairs+=("src_${module//./_}=$file")
done < <(find "$plugin" -name '*.lua' | sort)
test_lua="$repo_root/tools/tests/iptv_test.lua"
if [ "${1:-}" = "--device" ]; then
    test_dir="$(mktemp -d /tmp/thinkos-iptv-native.XXXXXX)"
    trap 'rm -rf "$test_dir"' EXIT
    lua_sources=()
    for source in "$cpp"/lua/*.c; do
        case "$source" in */lua.c|*/luac.c) ;; *) lua_sources+=("$source");; esac
    done
    serial="${ANDROID_SERIAL:-HUA0BWUT}"
    sdk="${ANDROID_HOME:-$(sed -n 's/^sdk\.dir=//p' "$repo_root/android/local.properties" 2>/dev/null || true)}"
    ndk="${ANDROID_NDK_HOME:-$sdk/ndk/26.3.11579264}"
    compiler="$ndk/toolchains/llvm/prebuilt/darwin-x86_64/bin/armv7a-linux-androideabi27-clang"
    remote="/data/local/tmp/thinkos-iptv-native-$$"
    "$compiler" -O2 -I"$cpp/lua" "$repo_root/android/app/src/testNative/plugin_test.c" "${lua_sources[@]}" "$cpp/json/yyjson.c" -lm -o "$test_dir/plugin-test"
    adb -s "$serial" shell mkdir -p "$remote"
    args=()
    for pair in "${pairs[@]}"; do
        name="${pair%%=*}"; path="${pair#*=}"
        adb -s "$serial" push "$path" "$remote/$name" >/dev/null
        args+=("$name=$remote/$name")
    done
    adb -s "$serial" push "$test_dir/plugin-test" "$test_lua" "$remote/" >/dev/null
    adb -s "$serial" shell chmod 700 "$remote/plugin-test"
    adb -s "$serial" shell "cd $remote && ./plugin-test iptv iptv_test.lua ${args[*]}"
    adb -s "$serial" shell rm -rf "$remote"
else
    if [ -n "${THINKOS_PLUGIN_TEST_BIN:-}" ] && [ -x "$THINKOS_PLUGIN_TEST_BIN" ]; then
        "$THINKOS_PLUGIN_TEST_BIN" iptv "$test_lua" "${pairs[@]}"
        exit 0
    fi
    java_home="${JAVA_HOME:-$(/usr/libexec/java_home -v 17)}"   # tos_bridge.c includes jni.h
    cache_dir="$repo_root/android/app/build/testNative-cache"
    mkdir -p "$cache_dir"
    hash=$({
        clang --version
        find "$cpp/lua" -maxdepth 1 \( -name '*.c' -o -name '*.h' \) | sort | xargs shasum -a 256
        shasum -a 256 "$cpp/json/yyjson.c" "$cpp/json/yyjson.h" "$cpp/tos_bridge.c" "$repo_root/android/app/src/testNative/plugin_test.c"
    } | shasum -a 256 | awk '{print substr($1, 1, 16)}')
    cached_bin="$cache_dir/iptv-plugin-test-$hash"
    if [ ! -x "$cached_bin" ]; then
        lua_sources=()
        for source in "$cpp"/lua/*.c; do
            case "$source" in */lua.c|*/luac.c) ;; *) lua_sources+=("$source");; esac
        done
        tmp_bin="$cached_bin.tmp.$$"
        trap 'rm -f "$tmp_bin"' EXIT
        nice -n 10 clang -O2 -I"$java_home/include" -I"$java_home/include/darwin" -I"$cpp/lua" "$repo_root/android/app/src/testNative/plugin_test.c" "${lua_sources[@]}" "$cpp/json/yyjson.c" -lm -o "$tmp_bin"
        mv "$tmp_bin" "$cached_bin"
        trap - EXIT
    fi
    "$cached_bin" iptv "$test_lua" "${pairs[@]}"
fi
