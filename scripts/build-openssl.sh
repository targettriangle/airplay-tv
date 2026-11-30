#!/usr/bin/env bash
# Cross-compiles a static libcrypto for each Android ABI into native/openssl/<abi>/.
# Run inside the android-builder image (see scripts/docker-build.sh):
#   scripts/docker-build.sh scripts/build-openssl.sh
set -euo pipefail
VER=3.0.15
SHA256=23c666d0edf20f14249b3d8f0368acaee9ab585b09e1de82107c66e1f3ec9533
API=24
ROOT=$(cd "$(dirname "$0")/.." && pwd)
OUT=$ROOT/native/openssl
WORK=${TMPDIR:-/tmp}/openssl-build
mkdir -p "$WORK" && cd "$WORK"
[ -f openssl-$VER.tar.gz ] || curl -sSLO https://github.com/openssl/openssl/releases/download/openssl-$VER/openssl-$VER.tar.gz
echo "$SHA256  openssl-$VER.tar.gz" | sha256sum -c - >/dev/null || { echo "openssl-$VER.tar.gz checksum mismatch" >&2; exit 1; }
export ANDROID_NDK_ROOT=${ANDROID_NDK_HOME:?}
export PATH=$ANDROID_NDK_ROOT/toolchains/llvm/prebuilt/linux-x86_64/bin:$PATH
for pair in armeabi-v7a:android-arm arm64-v8a:android-arm64; do
  abi=${pair%%:*}; target=${pair##*:}
  rm -rf src-$abi && mkdir src-$abi && tar xzf openssl-$VER.tar.gz -C src-$abi --strip-components=1
  (cd src-$abi && ./Configure $target -D__ANDROID_API__=$API no-shared no-tests no-engine no-dso >/dev/null \
     && make -j"$(nproc)" build_generated libcrypto.a >/dev/null)
  rm -rf "$OUT/$abi" && mkdir -p "$OUT/$abi/lib" "$OUT/$abi/include"
  cp src-$abi/libcrypto.a "$OUT/$abi/lib/"
  cp -r src-$abi/include/openssl "$OUT/$abi/include/"
  echo "built $abi"
done
