#!/usr/bin/env bash
set -euo pipefail
TEST_DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
REPO_ROOT=$(CDPATH= cd -- "$TEST_DIR/../../../.." && pwd)
CPP_DIR="$TEST_DIR/../main/cpp"
CACHE_ROOT="$REPO_ROOT/android/app/build/testNative-cache"
JAVA_TEST_HOME=${JAVA_HOME:-$(/usr/libexec/java_home -v 17)}

# Keep host machine responsive while compiling and running native tests.
NICE_PREFIX=""
if command -v nice >/dev/null 2>&1; then
    NICE_PREFIX="nice -n 10"
fi
NCPU=$(sysctl -n hw.ncpu 2>/dev/null || nproc 2>/dev/null || echo 4)
MAX_JOBS=$(( NCPU / 2 ))
[ "$MAX_JOBS" -lt 2 ] && MAX_JOBS=2
[ "$MAX_JOBS" -gt 4 ] && MAX_JOBS=4

LUA_SOURCES=()
while IFS= read -r f; do
    LUA_SOURCES+=("$f")
done < <(find "$CPP_DIR/lua" -name '*.c' ! -name lua.c ! -name luac.c | sort)

# Level 1 cache key: compiler + Lua 5.4 + yyjson sources (rarely changes).
LUA_HASH=$({
    clang --version
    find "$CPP_DIR/lua" -maxdepth 1 \( -name '*.c' -o -name '*.h' \) | sort | xargs shasum -a 256
    shasum -a 256 "$CPP_DIR/json/yyjson.c" "$CPP_DIR/json/yyjson.h" "$TEST_DIR/feedback_cli.c"
} | shasum -a 256 | awk '{print substr($1, 1, 16)}')

# Level 2 cache key: Level 1 + tos_bridge.c + testNative harness + LuaBootstrap.kt.
HARNESS_HASH=$({
    printf '%s\n%s\n' "$LUA_HASH" "$JAVA_TEST_HOME"
    shasum -a 256 \
        "$CPP_DIR/tos_bridge.c" \
        "$TEST_DIR/budget_test.c" \
        "$TEST_DIR/weather_test.c" \
        "$TEST_DIR/player_test.c" \
        "$TEST_DIR/plugin_test.c" \
        "$TEST_DIR/NativeLua.java" \
        "$TEST_DIR/../main/java/moe/kiwi/thinkos/plugin/LuaBootstrap.kt"
} | shasum -a 256 | awk '{print substr($1, 1, 16)}')

LUA_CACHE="$CACHE_ROOT/lua-$LUA_HASH"
BIN_CACHE="$CACHE_ROOT/bin-$HARNESS_HASH"
mkdir -p "$CACHE_ROOT"

# Build Level 1 cached Lua archive + yyjson.o + standalone lua CLI once.
if [ ! -f "$LUA_CACHE/.ready" ]; then
    STAGE="$LUA_CACHE.tmp.$$"
    mkdir -p "$STAGE/obj"
    trap 'rm -rf "$STAGE"' EXIT
    # Bounded parallel compilation with low CPU priority.
    pids=()
    compile_one() {
        local src="$1" out="$2"
        $NICE_PREFIX clang -O2 -fPIC -I"$CPP_DIR/lua" -c "$src" -o "$out"
    }
    wait_slot() {
        while [ "${#pids[@]}" -ge "$MAX_JOBS" ]; do
            wait "${pids[0]}"
            pids=("${pids[@]:1}")
        done
    }
    for src in "${LUA_SOURCES[@]}"; do
        base=$(basename "$src" .c)
        wait_slot
        compile_one "$src" "$STAGE/obj/$base.o" &
        pids+=($!)
    done
    wait_slot
    $NICE_PREFIX clang -O2 -fPIC -I"$CPP_DIR/lua" -c "$CPP_DIR/json/yyjson.c" -o "$STAGE/yyjson.o" &
    pids+=($!)
    wait_slot
    $NICE_PREFIX clang -O2 -I"$CPP_DIR/lua" -c "$CPP_DIR/lua/lua.c" -o "$STAGE/lua_cli.o" &
    pids+=($!)
    wait_slot
    $NICE_PREFIX clang -O2 -I"$CPP_DIR/lua" -c "$TEST_DIR/feedback_cli.c" -o "$STAGE/feedback_cli.o" &
    pids+=($!)
    for pid in "${pids[@]}"; do wait "$pid"; done
    ar rcs "$STAGE/liblua_test.a" "$STAGE"/obj/*.o
    $NICE_PREFIX clang -O2 "$STAGE/lua_cli.o" "$STAGE/feedback_cli.o" "$STAGE/liblua_test.a" -lm -o "$STAGE/lua"
    rm -rf "$STAGE/obj" "$STAGE/lua_cli.o" "$STAGE/feedback_cli.o"
    touch "$STAGE/.ready"
    if mv "$STAGE" "$LUA_CACHE" 2>/dev/null; then
        :
    else
        rm -rf "$STAGE"
    fi
    trap - EXIT
fi

# Build Level 2 cached test binaries + libtos.dylib + NativeLua.class + bootstrap.lua.
if [ ! -f "$BIN_CACHE/.ready" ]; then
    STAGE="$BIN_CACHE.tmp.$$"
    mkdir -p "$STAGE"
    trap 'rm -rf "$STAGE"' EXIT
    JNI_FLAGS=(-I"$JAVA_TEST_HOME/include" -I"$JAVA_TEST_HOME/include/darwin" -I"$CPP_DIR/lua")
    pids=()
    $NICE_PREFIX clang -O2 "${JNI_FLAGS[@]}" "$TEST_DIR/budget_test.c" "$LUA_CACHE/liblua_test.a" "$LUA_CACHE/yyjson.o" -lm -o "$STAGE/budget-test" &
    pids+=($!)
    $NICE_PREFIX clang -O2 "${JNI_FLAGS[@]}" "$TEST_DIR/weather_test.c" "$LUA_CACHE/liblua_test.a" "$LUA_CACHE/yyjson.o" -lm -o "$STAGE/weather-test" &
    pids+=($!)
    $NICE_PREFIX clang -O2 "${JNI_FLAGS[@]}" "$TEST_DIR/player_test.c" "$LUA_CACHE/liblua_test.a" "$LUA_CACHE/yyjson.o" -lm -o "$STAGE/player-test" &
    pids+=($!)
    $NICE_PREFIX clang -O2 "${JNI_FLAGS[@]}" "$TEST_DIR/plugin_test.c" "$LUA_CACHE/liblua_test.a" "$LUA_CACHE/yyjson.o" -lm -o "$STAGE/plugin-test" &
    pids+=($!)
    for pid in "${pids[@]}"; do wait "$pid"; done
    pids=()
    $NICE_PREFIX clang -O2 -dynamiclib "${JNI_FLAGS[@]}" "$CPP_DIR/tos_bridge.c" "$LUA_CACHE/liblua_test.a" "$LUA_CACHE/yyjson.o" -lm -o "$STAGE/libtos.dylib" &
    pids+=($!)
    $NICE_PREFIX "$JAVA_TEST_HOME/bin/javac" -d "$STAGE" "$TEST_DIR/NativeLua.java" &
    pids+=($!)
    python3 - "$TEST_DIR/../main/java/moe/kiwi/thinkos/plugin/LuaBootstrap.kt" "$STAGE/bootstrap.lua" <<'PY' &
import pathlib,sys
source=pathlib.Path(sys.argv[1]).read_text()
pathlib.Path(sys.argv[2]).write_text(source.split('"""',2)[1].strip())
PY
    pids+=($!)
    for pid in "${pids[@]}"; do wait "$pid"; done
    touch "$STAGE/.ready"
    if mv "$STAGE" "$BIN_CACHE" 2>/dev/null; then
        :
    else
        rm -rf "$STAGE"
    fi
    trap - EXIT
    # Prune old cache entries, keeping the 2 newest of each kind.
    for prefix in lua- bin-; do
        old=$(ls -1dt "$CACHE_ROOT/${prefix}"* 2>/dev/null | grep -v '\.tmp\.' | tail -n +3 || true)
        if [ -n "$old" ]; then
            printf '%s\n' "$old" | xargs rm -rf
        fi
    done
fi

RUN_TMP=$(mktemp -d /tmp/thinkos-lua-run.XXXXXX)
trap 'rm -rf "$RUN_TMP"' EXIT

# Launch independent test suites with bounded concurrency and low CPU priority.
# Put NativeLua first since it includes real 470ms wall-clock sleep assertions.
run_slot() {
    local idx="$1"; shift
    (
        if $NICE_PREFIX "$@" >"$RUN_TMP/$idx.log" 2>&1; then
            echo 0 >"$RUN_TMP/$idx.rc"
        else
            echo $? >"$RUN_TMP/$idx.rc"
        fi
    ) &
}

pids=()
launch() {
    while [ "${#pids[@]}" -ge "$MAX_JOBS" ]; do
        wait "${pids[0]}" || true
        pids=("${pids[@]:1}")
    done
    run_slot "$@"
    pids+=($!)
}

export THINKOS_PLUGIN_TEST_BIN="$BIN_CACHE/plugin-test"

launch 01 "$JAVA_TEST_HOME/bin/java" -cp "$BIN_CACHE" moe.kiwi.thinkos.plugin.NativeLua "$BIN_CACHE/libtos.dylib" "$BIN_CACHE/bootstrap.lua" "$REPO_ROOT/plugins/gallery/main.lua" "$REPO_ROOT/plugins/gallery/sources/bing.lua"
launch 02 "$BIN_CACHE/budget-test"
launch 03 "$BIN_CACHE/weather-test" "$REPO_ROOT/tools/tests/weather_test.lua" "$REPO_ROOT/plugins/weather/main.lua" "$REPO_ROOT/plugins/weather/forecast.lua" "$REPO_ROOT/plugins/weather/codes.lua" "$REPO_ROOT/tools/tests/fixtures/weather/forecast.json" "$REPO_ROOT/plugins/weather/manifest.json" "$REPO_ROOT/plugins/weather/i18n/en.json"
launch 04 "$BIN_CACHE/player-test" "$REPO_ROOT/tools/tests/player_test.lua" "$REPO_ROOT/plugins/player/main.lua" "$REPO_ROOT/plugins/player/m3u.lua" "$REPO_ROOT/plugins/player/library.lua" "$REPO_ROOT/plugins/player/manifest.json" "$REPO_ROOT/plugins/player/i18n/en.json" "$REPO_ROOT/plugins/player/online.lua" "$REPO_ROOT/plugins/player/online_contract.lua" -
launch 05 "$BIN_CACHE/player-test" "$REPO_ROOT/tools/tests/radio_test.lua" "$REPO_ROOT/plugins/radio/main.lua" "$REPO_ROOT/plugins/radio/m3u.lua" "$REPO_ROOT/plugins/radio/playlist.lua" "$REPO_ROOT/plugins/radio/manifest.json" "$REPO_ROOT/plugins/radio/i18n/en.json" radio "$REPO_ROOT/plugins/radio/sources/radiobrowser.lua" "$REPO_ROOT/plugins/radio/categories.lua" "$REPO_ROOT/plugins/radio/health.lua"
launch 06 "$REPO_ROOT/tools/tests/iptv_native.sh"
launch 07 "$LUA_CACHE/lua" "$REPO_ROOT/tools/tests/settings_feedback_test.lua" "$REPO_ROOT/plugins/settings/main.lua"
launch 08 "$LUA_CACHE/lua" "$REPO_ROOT/tools/tests/settings_navigation_test.lua" "$REPO_ROOT/plugins/settings/main.lua"
launch 15 env JAVA_HOME="$JAVA_TEST_HOME" python3 "$TEST_DIR/link_place_timezone.py" "$LUA_CACHE/lua"
launch 09 "$LUA_CACHE/lua" "$REPO_ROOT/tools/tests/apps_test.lua" "$REPO_ROOT/plugins/apps/main.lua"
launch 10 "$LUA_CACHE/lua" "$REPO_ROOT/tools/tests/welcome_test.lua" "$REPO_ROOT/plugins/welcome/main.lua"
launch 11 "$LUA_CACHE/lua" "$REPO_ROOT/tools/tests/panel_test.lua" "$REPO_ROOT/plugins/panel/main.lua"
launch 12 "$LUA_CACHE/lua" "$REPO_ROOT/tools/tests/hub_test.lua" "$REPO_ROOT/plugins/hub/main.lua"
launch 13 "$LUA_CACHE/lua" "$REPO_ROOT/tools/tests/gallery_test.lua" "$REPO_ROOT/plugins/gallery/main.lua"
launch 14 "$LUA_CACHE/lua" "$REPO_ROOT/tools/tests/bing_test.lua" "$REPO_ROOT/plugins/gallery/sources/bing.lua" "$REPO_ROOT/plugins/gallery/main.lua"

for pid in "${pids[@]}"; do wait "$pid" || true; done

failed=0
for idx in 02 03 04 05 06 07 08 09 10 11 12 13 14 01; do
    cat "$RUN_TMP/$idx.log"
    rc=$(cat "$RUN_TMP/$idx.rc" 2>/dev/null || echo 1)
    if [ "$rc" != "0" ]; then
        failed=1
    fi
done
exit "$failed"
