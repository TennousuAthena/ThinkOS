#!/system/bin/sh
. "$MODPATH/module-target.sh" || abort "! Missing device checks"
target=$(thinkos_module_target "$ARCH" "$API") || abort "! Unsupported Android device or ABI"
[ "$API" = 27 ] || abort "! ThinkOS Updater is qualified only for Android API 27"
ui_print "- Installing ThinkOS Updater"
set_perm_recursive "$MODPATH" 0 0 0755 0644
set_perm "$MODPATH/bin/updaterd" 0 0 0755
set_perm "$MODPATH/service.sh" 0 0 0755
ROOT=/data/adb/thinkos
if [ -e "$MODPATH/qualify-spare" ] && [ "$target" != sparrowprc ]; then
  abort "! Qualification package is bound to a Sparrow spare"
fi
if [ "$target" = sparrowprc ]; then
  [ ! -L "$ROOT" ] && { [ ! -e "$ROOT" ] || [ "$(stat -c %u:%a "$ROOT")" = 0:700 ]; } ||
    abort "! Expected root-private updater state"
  serial=$(getprop ro.serialno)
  case "$serial" in ''|unknown|null|0|HUA0BWUT|*[!A-Za-z0-9_-]*) abort "! Unidentified spare" ;; esac
  # A normal update retains the serial-bound opt-in made by the owner.
  if [ -e "$ROOT/sparrow-spare" ]; then
    [ -f "$ROOT/sparrow-spare" ] && [ ! -L "$ROOT/sparrow-spare" ] &&
      [ "$(stat -c %u:%a "$ROOT/sparrow-spare")" = 0:600 ] &&
      [ "$(cat "$ROOT/sparrow-spare")" = "$serial" ] || abort "! Existing enrollment belongs to a different spare"
  elif [ -e "$ROOT/sparrow-spare.pending" ]; then
    [ -f "$MODPATH/qualify-spare" ] && [ ! -L "$ROOT/sparrow-spare.pending" ] &&
      [ "$(stat -c %u:%a "$ROOT/sparrow-spare.pending")" = 0:600 ] &&
      [ "$(cat "$ROOT/sparrow-spare.pending")" = "$serial" ] || abort "! Resume with the same qualification package"
  else
    # Never take over other boot hooks or an active legacy transaction.
    for previous in "$ROOT/transaction" "$ROOT/state.bin" "$ROOT/guard" /data/adb/post-fs-data.d/thinkos-guard.sh /data/adb/service.d/thinkos-guard.sh; do
      [ ! -e "$previous" ] && [ ! -L "$previous" ] || abort "! Existing guard or transaction needs owner review"
    done
    if [ ! -e "$MODPATH/qualify-spare" ]; then
      ui_print "- Sparrow: local setup and inventory only; guarded OTA needs explicit spare qualification"
      return 0
    fi
  fi
  if [ -e "$MODPATH/qualify-spare" ]; then
    [ -f "$MODPATH/qualify-spare" ] && [ ! -L "$MODPATH/qualify-spare" ] &&
      [ "$(cat "$MODPATH/qualify-spare")" = "$serial" ] || abort "! Qualification serial mismatch"
  fi
  # The updater executes the fixed /sbin/magisk entry. Require the target's
  # working Magisk 27 daemon, not the factory su or merely an installed APK.
  [ "$BOOTMODE" = true ] && [ -x /sbin/magisk ] &&
    [ "$(/sbin/magisk -V)" = 27000 ] &&
    [ "$(/sbin/magisk --sqlite 'SELECT 1 AS alive')" = 'alive=1' ] ||
    abort "! Magisk 27 daemon or boot-mode install not verified"
  "$MODPATH/bin/updaterd" --check-spare-keys || abort "! Owner system roots required"
fi
mkdir -p /data/adb/thinkos
set_perm /data/adb/thinkos 0 0 0700
if [ "$target" = sparrowprc ] && [ ! -e "$ROOT/sparrow-spare" ] && [ ! -e "$ROOT/sparrow-spare.pending" ]; then
  (umask 077; printf '%s' "$serial" > "$ROOT/sparrow-spare.pending.new") &&
    set_perm "$ROOT/sparrow-spare.pending.new" 0 0 0600 &&
    mv "$ROOT/sparrow-spare.pending.new" "$ROOT/sparrow-spare.pending" || abort "! Could not prepare enrollment"
fi

# The recovery guard lives outside every module so that a bad module cannot take it away. Two things are handled here:
# 1. A first install seeds the guard and its policy from this very package (a policy that is already there is the owner's). After that the updater rotates the copies itself (current/previous)
#    once a self-update has proven healthy, so nothing here touches them again.
# 2. The two boot launchers are tiny and versioned ("# thinkos-guard-launcher N"). They are installed when absent and replaced
#    only by a newer version, never downgraded; a file without a version line is the old launcher and counts as version 1.
GUARD=/data/adb/thinkos/guard
mkdir -p "$GUARD"
set_perm "$GUARD" 0 0 0700
if [ ! -x "$GUARD/current/updater-guard" ] && [ ! -x "$GUARD/updater-guard" ]; then
  mkdir -p "$GUARD/current"
  cp "$MODPATH/bin/updaterd" "$GUARD/current/updater-guard" && set_perm "$GUARD/current/updater-guard" 0 0 0755 && set_perm "$GUARD/current" 0 0 0700 \
    && ui_print "- Seeded the recovery guard" || ui_print "! Could not seed the recovery guard; install it by hand (system/README.md)"
fi
if [ -f "$MODPATH/guard/policy" ] && [ ! -e "$GUARD/policy" ]; then
  cp "$MODPATH/guard/policy" "$GUARD/policy" && set_perm "$GUARD/policy" 0 0 0600 && ui_print "- Placed the recovery guard policy" \
    || ui_print "! Could not place the recovery guard policy; the guard will not act without it"
fi
launcher_version() { sed -n 's/^# thinkos-guard-launcher \([0-9][0-9]*\)$/\1/p' "$1" 2>/dev/null | head -n 1; }
install_launcher() { # $1 directory under /data/adb, $2 file in this package
  DIR=/data/adb/$1; DEST=$DIR/thinkos-guard.sh; NEW=$MODPATH/$2
  [ -f "$NEW" ] || return 0
  WANT=$(launcher_version "$NEW"); [ -n "$WANT" ] || return 0
  if [ -e "$DEST" ]; then HAVE=$(launcher_version "$DEST"); HAVE=${HAVE:-1}; else HAVE=0; fi
  [ "$HAVE" -lt "$WANT" ] || return 0
  mkdir -p "$DIR" && cp "$NEW" "$DEST.new" && set_perm "$DEST.new" 0 0 0755 && mv "$DEST.new" "$DEST" \
    && ui_print "- Boot launcher $1: version $WANT" || ui_print "! Could not install the boot launcher in $1"
}
install_launcher post-fs-data.d guard/post-fs-data.sh
install_launcher service.d guard/service.sh
if [ "$target" = sparrowprc ]; then
  # Commit enrollment only when all boot pieces exist. On a fresh enrollment,
  # read back their exact bytes before allowing the first qualification boot.
  [ -x "$GUARD/current/updater-guard" ] && [ -s "$GUARD/policy" ] &&
    [ -x /data/adb/post-fs-data.d/thinkos-guard.sh ] && [ -x /data/adb/service.d/thinkos-guard.sh ] ||
    abort "! Incomplete guard installation"
  if [ ! -e "$ROOT/sparrow-spare" ]; then
    cmp -s "$MODPATH/bin/updaterd" "$GUARD/current/updater-guard" &&
      cmp -s "$MODPATH/guard/policy" "$GUARD/policy" &&
      cmp -s "$MODPATH/guard/post-fs-data.sh" /data/adb/post-fs-data.d/thinkos-guard.sh &&
      cmp -s "$MODPATH/guard/service.sh" /data/adb/service.d/thinkos-guard.sh ||
      abort "! Guard readback does not match the qualification package"
    mv "$ROOT/sparrow-spare.pending" "$ROOT/sparrow-spare" ||
      abort "! Could not enroll the spare"
  fi
  ui_print "- After manual reboot, verify early and live late guard before testing a signed update"
fi
ui_print "- A build without owner system public keys refuses all changes"
ui_print "- Restart manually to activate the service"
