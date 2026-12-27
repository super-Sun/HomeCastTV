#!/bin/bash
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
NDK_ROOT="${ANDROID_NDK_HOME:-$HOME/Library/Android/sdk/ndk/26.1.10909125}"
TOOLCHAIN="$(find "$NDK_ROOT/toolchains/llvm/prebuilt" -mindepth 1 -maxdepth 1 -type d | head -1)/bin"
export PATH="$TOOLCHAIN:$PATH"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
mkdir -p "$WORK/source"
tar xf "$HERE/ffmpeg-source/ffmpeg-7.1.1.tar.xz" --strip-components=1 -C "$WORK/source"
for ABI in armeabi-v7a arm64-v8a; do
    case "$ABI" in
        armeabi-v7a) ARCH=arm; TRIPLE=armv7a-linux-androideabi ;;
        arm64-v8a) ARCH=aarch64; TRIPLE=aarch64-linux-android ;;
    esac
    mkdir -p "$WORK/$ABI"
    (
        cd "$WORK/$ABI"
        "$WORK/source/configure" --prefix=/usr/local --target-os=android --arch="$ARCH" \
            --enable-cross-compile --cc="${TRIPLE}24-clang" --ar=llvm-ar \
            --nm=llvm-nm --ranlib=llvm-ranlib --strip=llvm-strip \
            --disable-everything --enable-decoder=aac,alac --disable-programs --disable-doc --disable-network \
            --disable-autodetect --disable-avformat --disable-avdevice --disable-avfilter --disable-swscale \
            --disable-swresample --disable-postproc --disable-asm --enable-pic --disable-shared --enable-static --disable-debug
        make -j6
        make install DESTDIR="$WORK/install/$ABI"
        mkdir -p "$HERE/ffmpeg-build/$ABI"
        cp -R "$WORK/install/$ABI/usr/local/." "$HERE/ffmpeg-build/$ABI/"
    )
done
