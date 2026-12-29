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

# Run the small parser tests natively before cross-compiling the engine.
cargo test --manifest-path "$src/Cargo.toml" --lib

# ARM64 covers current Android phones. ARMv7 adds older 32-bit-only phones.
build_one "aarch64-linux-android" "aarch64-linux-android23-clang" "arm64-v8a"
build_one "armv7-linux-androideabi" "armv7a-linux-androideabi23-clang" "armeabi-v7a"

assets="$root/app/src/full/assets/models"
mkdir -p "$assets"
gzip -t "$src/models/en-fa.tzf.gz"
gzip -t "$src/models/silero_vad.onnx.gz"
gzip -dc "$src/models/en-fa.tzf.gz" > "$assets/en-fa.tzf"
gzip -dc "$src/models/silero_vad.onnx.gz" > "$assets/silero_vad.onnx"

# Verify the uncompressed model files against the hashes documented for this
# pinned engine revision; fail early rather than shipping corrupt model assets.
echo "9611cbc97a151a205038d7dbb8062d1ad0c7844084706cd4eed804db2305422b  $assets/en-fa.tzf" | sha256sum -c -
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
