#!/usr/bin/env bash
# Builds dav1d (AV1, BSD 2-clause) as a static library for build.sh, which puts it into libmxvideo.so.
# Needs meson; ninja and the compiler come from the Android SDK (cmake, NDK 27).
#
#   dav1d.sh <dav1d source dir> <work dir (no spaces, ASCII)> [abi...]
#
# The result: <work dir>/<abi>/b/src/libdav1d.a
set -euo pipefail
SRC=$(cd "$1" && pwd); WORK=$2; shift 2
SDK=${ANDROID_HOME:-$HOME/AppData/Local/Android/Sdk}
NDK=${ANDROID_NDK:-$SDK/ndk/27.1.12297006}
case "$(uname -s)" in Linux) HOST=linux-x86_64; EXE= ;; *) HOST=windows-x86_64; EXE=.exe ;; esac
native() { if [ -n "$EXE" ]; then cygpath -m "$1"; else echo "$1"; fi; }
BIN=$(native "$NDK/toolchains/llvm/prebuilt/$HOST/bin")
export NINJA; NINJA=${NINJA:-$(native "$(ls "$SDK"/cmake/*/bin/ninja$EXE | tail -1)")}
MESON=${MESON:-meson}
API=21

for abi in "${@:-arm64-v8a armeabi-v7a x86_64 x86}"; do for abi in $abi; do
  asm=true
  case $abi in
    arm64-v8a)   fam=aarch64; cpu=aarch64; t=aarch64-linux-android; more= ;;
    armeabi-v7a) fam=arm;     cpu=armv7a;  t=armv7a-linux-androideabi; more=", '-mfpu=neon'" ;;
    x86_64)      fam=x86_64;  cpu=x86_64;  t=x86_64-linux-android; more=; asm=false ;; # its assembler needs nasm, and phones are not x86
    x86)         fam=x86;     cpu=i686;    t=i686-linux-android; more=; asm=false ;;
  esac
  D="$WORK/$abi"; mkdir -p "$D"
  cat > "$D/cross.txt" <<C
[binaries]
c = ['$BIN/clang$EXE', '--target=$t$API']
ar = '$BIN/llvm-ar$EXE'
strip = '$BIN/llvm-strip$EXE'
[host_machine]
system = 'android'
cpu_family = '$fam'
cpu = '$cpu'
endian = 'little'
[built-in options]
c_args = ['-fPIC', '-fvisibility=hidden', '-ffunction-sections', '-fdata-sections'$more]
C
  [ -f "$D/b/build.ninja" ] || "$MESON" setup "$(native "$D")/b" "$(native "$SRC")" --cross-file "$(native "$D")/cross.txt" \
    --buildtype release -Db_ndebug=true --default-library static -Denable_asm=$asm -Denable_tools=false -Denable_tests=false -Dlogging=false > "$D/setup.log" 2>&1 || { tail -20 "$D/setup.log"; exit 1; }
  "$NINJA" -C "$(native "$D")/b" src/libdav1d.a > "$D/build.log" 2>&1 || { tail -20 "$D/build.log"; exit 1; }
  echo "$abi: $(stat -c %s "$D/b/src/libdav1d.a") bytes"
done; done
