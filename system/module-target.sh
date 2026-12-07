# MIT. Used by Magisk installers and their boot services. Keep the ARMv7
# payload on the one ARM64 build whose Android 8.1 compat ABI was verified.
thinkos_module_target() {
  case "$1" in
    arm) echo arm ;;
    arm64)
      [ "$2" = 27 ] &&
        [ "$(getprop ro.build.version.sdk)" = 27 ] &&
        [ "$(getprop ro.build.version.incremental)" = SPARROWPRC_USRD_S00147_1809060125_Q_ ] &&
        [ "$(getprop ro.product.device)" = msm8953_64 ] &&
        [ "$(getprop ro.product.board)" = msm8953 ] &&
        [ "$(getprop ro.board.platform)" = msm8953 ] &&
        [ "$(getprop ro.product.cpu.abi)" = arm64-v8a ] || return 1
      case ",$(getprop ro.product.cpu.abilist32)," in
        *,armeabi-v7a,*) echo sparrowprc ;;
        *) return 1 ;;
      esac ;;
    *) return 1 ;;
  esac
}

thinkos_runtime_target() {
  case "$(getprop ro.product.cpu.abi)" in
    armeabi-v7a) echo arm ;;
    arm64-v8a) thinkos_module_target arm64 "$(getprop ro.build.version.sdk)" ;;
    *) return 1 ;;
  esac
}
