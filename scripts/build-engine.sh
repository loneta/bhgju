#!/usr/bin/env bash
# Fetch a clean, pinned TinyASR checkout, build its Android ARM libraries,
# and stage only the Persian/English pack plus Silero VAD for the full APK.
set -euo pipefail

REV="e034289132667fa8e87dd8d474a4dc59d447b2dc"
REPO="https://github.com/dkaraush/tinyasr.git"
root="$(cd "$(dirname "$0")/.." && pwd)"
src="$root/third_party/tinyasr"

# The source ZIP may include a source snapshot without .git. Remove it before
# checkout so Git never aborts because untracked files would be overwritten.
if [ ! -d "$src/.git" ]; then
    rm -rf "$src"
    mkdir -p "$src"
    git -C "$src" init -q
    git -C "$src" remote add origin "$REPO"
fi

current="$(git -C "$src" rev-parse -q --verify HEAD 2>/dev/null || true)"
if [ "$current" != "$REV" ]; then
    git -C "$src" fetch -q --depth 1 origin "$REV"
    git -C "$src" checkout -q --detach FETCH_HEAD
fi

# Add the lightweight Persian task parser to the same Rust static library.
cp "$root/rust/ahramit_parser.rs" "$src/src/ahramit_parser.rs"
if ! grep -q '^\#\[allow(unsafe_code)\] mod ahramit_parser;' "$src/src/lib.rs"; then
    printf '\n#[allow(unsafe_code)] mod ahramit_parser;\n' >> "$src/src/lib.rs"
fi

NDK_VERSION="27.0.12077973"
NDK_ROOT="${ANDROID_NDK_HOME:-${ANDROID_HOME:-}/ndk/$NDK_VERSION}"
NDK_BIN="$NDK_ROOT/toolchains/llvm/prebuilt/linux-x86_64/bin"

build_one() {
    local target="$1" linker="$2" abi="$3"
    if [ ! -x "$NDK_BIN/$linker" ]; then
        echo "Android NDK linker not found: $NDK_BIN/$linker" >&2
        exit 1
    fi
    rustup target add "$target"
    local linker_env
    linker_env="CARGO_TARGET_$(printf '%s' "$target" | tr '[:lower:]-' '[:upper:]_')_LINKER"
    env "$linker_env=$NDK_BIN/$linker" cargo build \
        --manifest-path "$src/Cargo.toml" \
        --release --features c-api --target "$target"
    mkdir -p "$root/app/src/main/cpp/prebuilt/$abi"
    cp "$src/target/$target/release/libtinyasr.a" \
       "$root/app/src/main/cpp/prebuilt/$abi/libtinyasr.a"
    echo "Built TinyASR for $abi ($target)."
}

# TinyASR's AArch64 kernel test appends NEON/i8mm paths only on ARM.
# Keep `mut` for ARM runners while avoiding a false-positive lint on x86 CI.
python3 - "$src/src/kernels.rs" <<'PYKERNEL'
from pathlib import Path
import sys

kernel_file = Path(sys.argv[1])
source = kernel_file.read_text(encoding="utf-8")
old_line = "            let mut paths = vec![Path::Scalar];"
new_line = '''            #[allow(unused_mut)] // ARM tests append NEON/i8mm paths below.
            let mut paths = vec![Path::Scalar];'''
if new_line in source:
    print("TinyASR kernel lint patch already present.")
elif old_line in source:
    kernel_file.write_text(source.replace(old_line, new_line, 1), encoding="utf-8")
    print("Applied targeted unused_mut allowance for cross-architecture tests.")
else:
    raise SystemExit("Expected TinyASR kernel test line was not found; stopping safely.")
PYKERNEL

# Test the same C-API feature used by the Android engine build. This also
# makes LangInfo.code0 reachable through ffi.rs, avoiding a false dead_code lint.
cargo test --manifest-path "$src/Cargo.toml" --lib --features c-api

# ARM64 covers current Android phones. ARMv7 adds older 32-bit-only phones.
build_one "aarch64-linux-android" "aarch64-linux-android23-clang" "arm64-v8a"
build_one "armv7-linux-androideabi" "armv7a-linux-androideabi23-clang" "armeabi-v7a"


# Build the independent Ahramit decision engine; TinyASR source stays untouched.
build_planner_one() {
    local target="$1" linker="$2" abi="$3"
    local linker_env
    linker_env="CARGO_TARGET_$(printf '%s' "$target" | tr '[:lower:]-' '[:upper:]_')_LINKER"

    env "$linker_env=$NDK_BIN/$linker" cargo build \
        --manifest-path "$root/ai/planner-runner/Cargo.toml" \
        --release --lib --target "$target"

    mkdir -p "$root/app/src/main/cpp/prebuilt/$abi"
    cp "$root/ai/planner-runner/target/$target/release/libahramit_planner_runner.a" \
       "$root/app/src/main/cpp/prebuilt/$abi/libahramit_planner.a"

    echo "Built Ahramit planner for $abi ($target)."
}

build_planner_one "aarch64-linux-android" "aarch64-linux-android23-clang" "arm64-v8a"
build_planner_one "armv7-linux-androideabi" "armv7a-linux-androideabi23-clang" "armeabi-v7a"

assets="$root/app/src/full/assets/models"
mkdir -p "$assets"
gzip -t "$src/models/en-fa.tzf.gz"
# Verify the SHA-256 of the downloaded GZIP artifact before unpacking it.
echo "Actual downloaded en-fa.tzf.gz SHA-256:"
sha256sum "$src/models/en-fa.tzf.gz"
echo "026ec5da9f9eede7619f2c18e1fe2766a389dd6368f998572d2edc7cb9e36411  $src/models/en-fa.tzf.gz" | sha256sum -c -
gzip -t "$src/models/silero_vad.onnx.gz"
gzip -dc "$src/models/en-fa.tzf.gz" > "$assets/en-fa.tzf"
test "$(head -c 3 "$assets/en-fa.tzf")" = "TZF" || { echo "Invalid Persian TZF model header" >&2; exit 1; }
gzip -dc "$src/models/silero_vad.onnx.gz" > "$assets/silero_vad.onnx"

# Verify the uncompressed model files against the upstream TinyASR runtime
# manifest. The Telegram fa.tzf catalogue hash is for a different distribution.
echo "1a153a22f4509e292a94e67d6f9b85e8deb25b4988682b7e174c65279d8788e3  $assets/silero_vad.onnx" | sha256sum -c -

# Download the two static Vazirmatn weights at build time. The font binaries
# are deliberately not stored in the source ZIP; the APK bundles them offline.
font_dir="$root/app/src/main/assets/fonts"
mkdir -p "$font_dir"
curl --fail --location --retry 3 --silent --show-error \
    "https://fonts.gstatic.com/s/vazirmatn/v16/Dxx78j6PP2D_kU2muijPEe1n2vVbfJRklWgzOReZ72DF_QY.ttf" \
    -o "$font_dir/Vazirmatn-Regular.ttf"
curl --fail --location --retry 3 --silent --show-error \
    "https://fonts.gstatic.com/s/vazirmatn/v16/Dxx78j6PP2D_kU2muijPEe1n2vVbfJRklY80OReZ72DF_QY.ttf" \
    -o "$font_dir/Vazirmatn-Bold.ttf"
python3 - "$font_dir" <<'PYFONT'
import pathlib, sys
folder = pathlib.Path(sys.argv[1])
for name in ("Vazirmatn-Regular.ttf", "Vazirmatn-Bold.ttf"):
    data = (folder / name).read_bytes()
    if len(data) < 10_000 or data[:4] not in (b"\x00\x01\x00\x00", b"OTTO", b"true"):
        raise SystemExit(f"Invalid font file: {name}")
PYFONT

echo "TinyASR $REV ready."
echo "Engine ARM64: $root/app/src/main/cpp/prebuilt/arm64-v8a/libtinyasr.a"
echo "Engine ARMv7: $root/app/src/main/cpp/prebuilt/armeabi-v7a/libtinyasr.a"
echo "Persian/English model and VAD: $assets"
echo "Vazirmatn regular and bold fonts: $font_dir"
