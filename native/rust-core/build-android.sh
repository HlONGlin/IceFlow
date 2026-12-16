#!/usr/bin/env bash
# Build the three Android ABIs into app/src/dual/jniLibs.
set -euo pipefail
cd "$(dirname "$0")"
: "${ANDROID_NDK_HOME:?Set ANDROID_NDK_HOME to the Android NDK directory}"

cargo ndk -t arm64-v8a -t armeabi-v7a -t x86_64 -P 26 \
  build --locked --release --target-dir target/ndk

while read -r abi target; do
  install -D -m 755 "target/ndk/$target/release/libiceflow_core.so" \
    "../../app/src/dual/jniLibs/$abi/libiceflow_core.so"
done <<'TARGETS'
arm64-v8a aarch64-linux-android
armeabi-v7a armv7-linux-androideabi
x86_64 x86_64-linux-android
TARGETS
