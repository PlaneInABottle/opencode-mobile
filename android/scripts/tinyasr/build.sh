#!/usr/bin/env bash
# Rebuild the checked-in JNI libraries. Linux x64, Rust 1.101.0 with both Android
# targets, NDK 28.2.13676358. Pass a clean dkaraush/tinyasr checkout at the pin.
set -euo pipefail
root=$(cd "$(dirname "$0")/../.." && pwd)
src=$(realpath "${1:?path to https://github.com/dkaraush/tinyasr}")
test "$(git -C "$src" rev-parse HEAD)" = c2e03f26442ab2e4b9e14c3919a85eede2f86d84
test -z "$(git -C "$src" status --porcelain)"
bin="${ANDROID_HOME:?}/ndk/28.2.13676358/toolchains/llvm/prebuilt/linux-x86_64/bin"
main="$root/feature/composer/src/main"
for model in tr-az.tzf.gz silero_vad.onnx.gz; do
    cmp "$src/models/$model" "$main/assets/tinyasr/$model"
done
for target in aarch64-linux-android x86_64-linux-android; do
    abi=x86_64
    if [[ $target == aarch64-* ]]; then abi=arm64-v8a; fi
    out="$main/jniLibs/$abi"
    mkdir -p "$out"
    cargo build --manifest-path "$src/Cargo.toml" --offline --release --features c-api --target "$target"
    "$bin/${target}31-clang" -shared -fPIC -O2 -I"$src/include" "$root/scripts/tinyasr/bridge.c" \
        "$src/target/$target/release/libtinyasr.a" -Wl,--exclude-libs,ALL,-z,defs,-z,max-page-size=16384 \
        -Wl,-soname,libtinyasr.so -ldl -lm -llog -s -o "$out/libtinyasr.so"
done
