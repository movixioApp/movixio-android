#!/usr/bin/env bash
# Builds libmxvideo.so: FFmpeg's video decoders, with dav1d for AV1, for what the phone itself can't decode (MxSoftVideo.kt).
# LGPL configuration, video decoders only, nothing else of FFmpeg. Runs in Git Bash on Windows or on Linux, NDK 27.
#
#   dav1d.sh <dav1d source dir> <dav1d work dir>      first
#   DAV1D=<dav1d source dir> DAV1D_WORK=<dav1d work dir> build.sh <ffmpeg source dir> <work dir (no spaces, ASCII)> [abi...]
#
# The result goes to app/src/mxengine/jniLibs/<abi>/libmxvideo.so and is committed: the app's build needs no NDK.
set -euo pipefail
SRC=$(cd "$1" && pwd); WORK=$2; shift 2
HERE=$(cd "$(dirname "$0")" && pwd)
OUT=${OUT:-"$HERE/../../app/src/mxengine/jniLibs"}
NDK=${ANDROID_NDK:-${ANDROID_HOME:-$HOME/AppData/Local/Android/Sdk}/ndk/27.1.12297006}
case "$(uname -s)" in Linux) HOST=linux-x86_64; EXE= ;; *) HOST=windows-x86_64; EXE=.exe ;; esac
BIN="$NDK/toolchains/llvm/prebuilt/$HOST/bin"
MAKE="$NDK/prebuilt/$HOST/bin/make$EXE" # not the PATH's: on Windows that may be another program altogether
API=21
# FFmpeg's asserts carry the path of their file: without this the library tells who built it and where
case "$HOST" in windows*) WHERE=$(cd "$SRC" && pwd -W) ;; *) WHERE=$SRC ;; esac
JOBS=${JOBS:-4}
mkdir -p "$WORK/tmp"; export TMPDIR="$WORK/tmp" # configure's: a C:\... one breaks in Git Bash

for abi in "${@:-arm64-v8a armeabi-v7a x86_64 x86}"; do for abi in $abi; do
  case $abi in
    arm64-v8a)   arch=aarch64; t=aarch64-linux-android;     extra="--enable-neon"; cf="" ;;
    armeabi-v7a) arch=arm;     t=armv7a-linux-androideabi;  extra="--cpu=armv7-a --enable-neon"; cf="-mfpu=neon -mthumb" ;;
    x86_64)      arch=x86_64;  t=x86_64-linux-android;      extra="--disable-x86asm"; cf="" ;;
    x86)         arch=x86;     t=i686-linux-android;        extra="--disable-x86asm --disable-inline-asm"; cf="" ;;
  esac
  mkdir -p "$WORK/$abi"; cd "$WORK/$abi"
  [ -f config.h ] || "$SRC/configure" \
    --enable-cross-compile --target-os=android --arch=$arch $extra \
    --cc="$BIN/clang$EXE" --ar="$BIN/llvm-ar$EXE" --nm="$BIN/llvm-nm$EXE" --ranlib="$BIN/llvm-ranlib$EXE" --strip="$BIN/llvm-strip$EXE" \
    --extra-cflags="--target=$t$API -fPIC -fvisibility=hidden -ffunction-sections -fdata-sections -ffile-prefix-map=$WHERE=ffmpeg $cf" \
    --extra-ldflags="--target=$t$API" \
    --host-cc="$BIN/clang$EXE" --host-cflags="--target=$t$API" `# only asked for: these decoders build no host tools` \
    --enable-static --disable-shared --enable-pic --disable-everything --disable-programs --disable-doc --disable-debug \
    --disable-autodetect --disable-network --disable-avdevice --disable-avformat --disable-avfilter --disable-swscale \
    --disable-swresample --disable-postproc --enable-pthreads \
    --enable-decoder=h264,hevc,mpeg4,msmpeg4v1,msmpeg4v2,msmpeg4v3,h263,mpeg1video,mpeg2video,vc1,wmv3,vp8,vp9 \
    --enable-parser=mpeg4video > configure.log 2>&1 || { tail -30 configure.log; exit 1; }
  # the NDK's make on Windows doesn't know Git Bash's /c/... for C:/...
  if [ -n "$EXE" ]; then sed -i "s#$SRC#$(cd "$SRC" && pwd -W)#g" Makefile ffbuild/config.mak; fi
  "$MAKE" -j$JOBS libavcodec/libavcodec.a libavutil/libavutil.a > make.log 2>&1 || { tail -30 make.log; exit 1; }
  mkdir -p "$OUT/$abi"
  # -z max-page-size: phones with 16 KB memory pages; -Bsymbolic: the sound's FFmpeg (libmxffmpeg.so) is another build
  "$BIN/clang$EXE" --target=$t$API $cf -O3 -fPIC -fvisibility=hidden -shared -Wall -I. -I"$SRC" -I"$DAV1D/include" "$HERE/mxvideo.c" \
    "$DAV1D_WORK/$abi/b/src/libdav1d.a" libavcodec/libavcodec.a libavutil/libavutil.a -landroid -llog -lm \
    -Wl,-z,max-page-size=16384 -Wl,--gc-sections -Wl,-Bsymbolic -Wl,--exclude-libs,ALL -s -o libmxvideo.so
  cp libmxvideo.so "$OUT/$abi/"
  echo "$abi: $(stat -c %s libmxvideo.so) bytes"
done; done
