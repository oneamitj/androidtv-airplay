#!/bin/bash
# Cross-compile OpenSSL 3.3.2 (android-arm, API 24, static) into deps/openssl-build/armeabi-v7a.
# Gradle runs this on the first build. NDK: $NDK_HOME or $ANDROID_NDK_HOME, else the usual install paths.
set -e

VER=3.3.2
API=24
HERE="$(cd "$(dirname "$0")" && pwd)"
OUT="$HERE/openssl-build/armeabi-v7a"

# --- find the NDK ---
if [ -z "$NDK_HOME" ] && [ -n "$ANDROID_NDK_HOME" ]; then NDK_HOME="$ANDROID_NDK_HOME"; fi
if [ -z "$NDK_HOME" ]; then
  for d in "$ANDROID_HOME/ndk"/* "$HOME/Library/Android/sdk/ndk"/* "$HOME/Android/Sdk/ndk"/* "$HOME/Android/Sdk/ndk-bundle"; do
    [ -d "$d" ] && NDK_HOME="$d" && break
  done
fi
[ -z "$NDK_HOME" ] && { echo "error: Android NDK not found, set NDK_HOME=<path to ndk>"; exit 1; }
echo "NDK: $NDK_HOME"

# --- OpenSSL source (downloaded when missing) ---
if [ ! -f "$HERE/openssl/Configure" ]; then
  echo "downloading openssl-$VER source..."
  mkdir -p "$HERE/openssl"
  curl -L "https://github.com/openssl/openssl/releases/download/openssl-$VER/openssl-$VER.tar.gz" \
    | tar xz --strip-components=1 -C "$HERE/openssl"
fi

export ANDROID_NDK_ROOT="$NDK_HOME"
export PATH="$(echo "$NDK_HOME"/toolchains/llvm/prebuilt/*/bin):$PATH"

cd "$HERE/openssl"
make clean >/dev/null 2>&1 || true
./Configure android-arm -D__ANDROID_API__=$API \
    no-shared no-tests no-docs no-legacy no-comp no-asm \
    --prefix="$OUT"
make build_generated
make -j"$(sysctl -n hw.ncpu 2>/dev/null || nproc)" libcrypto.a libssl.a
mkdir -p "$OUT/lib" "$OUT/include"
cp libcrypto.a libssl.a "$OUT/lib/"
cp -r include/* "$OUT/include/"
echo "=== OpenSSL built: $OUT ==="
ls -la "$OUT/lib"
