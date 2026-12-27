#!/bin/bash
# 交叉编译 OpenSSL 3.3.2（android-arm API 24 静态库），输出到 deps/openssl-build/armeabi-v7a
# 仓库已附带预编译产物，仅在需要重编时运行本脚本。
# NDK 路径：优先读环境变量 NDK_HOME / ANDROID_NDK_HOME，否则探测常见安装位置。
set -e

VER=3.3.2
API=24
HERE="$(cd "$(dirname "$0")" && pwd)"
ABI="${1:-armeabi-v7a}"
case "$ABI" in
  armeabi-v7a) TARGET=android-arm ;;
  arm64-v8a) TARGET=android-arm64 ;;
  *) echo "Unsupported ABI: $ABI"; exit 1 ;;
esac
OUT="$HERE/openssl-build/$ABI"

# --- NDK 探测 ---
if [ -z "$NDK_HOME" ] && [ -n "$ANDROID_NDK_HOME" ]; then NDK_HOME="$ANDROID_NDK_HOME"; fi
if [ -z "$NDK_HOME" ]; then
  for d in "$HOME/Library/Android/sdk/ndk"/* "$HOME/Android/Sdk/ndk"/* "$HOME/Android/Sdk/ndk-bundle"; do
    [ -d "$d" ] && NDK_HOME="$d" && break
  done
fi
[ -z "$NDK_HOME" ] && { echo "错误: 未找到 Android NDK，请设置 NDK_HOME=<ndk路径>"; exit 1; }
echo "NDK: $NDK_HOME"

# --- OpenSSL 源码（缺失则下载） ---
if [ ! -f "$HERE/openssl/Configure" ]; then
  echo "下载 openssl-$VER 源码..."
  mkdir -p "$HERE/openssl"
  ARCHIVE="$HERE/openssl-source/openssl-$VER.tar.gz"
  if [ -f "$ARCHIVE" ]; then
    tar xzf "$ARCHIVE" --strip-components=1 -C "$HERE/openssl"
  else
    curl -fL "https://github.com/openssl/openssl/releases/download/openssl-$VER/openssl-$VER.tar.gz" \
      | tar xz --strip-components=1 -C "$HERE/openssl"
  fi
fi

export ANDROID_NDK_ROOT="$NDK_HOME"
for host in "$NDK_HOME"/toolchains/llvm/prebuilt/*/bin; do
  export PATH="$host:$PATH"
  break
done

cd "$HERE/openssl"
make clean >/dev/null 2>&1 || true
./Configure "$TARGET" -D__ANDROID_API__=$API \
    no-shared no-tests no-docs no-legacy no-comp no-asm \
    --prefix="$OUT"
make build_generated
make -j"$(sysctl -n hw.ncpu 2>/dev/null || nproc)" libcrypto.a libssl.a
mkdir -p "$OUT/lib" "$OUT/include"
cp libcrypto.a libssl.a "$OUT/lib/"
cp -r include/* "$OUT/include/"
echo "=== OpenSSL 构建完成: $OUT ==="
ls -la "$OUT/lib"
