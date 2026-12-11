#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
#
# Rebuilds the FFmpeg audio decoder module (ffmpeg-decoder/) from pinned upstream sources:
#   - FFmpeg 6.0.1 (LGPL-2.1-or-later build: no --enable-gpl, no --enable-nonfree)
#   - AndroidX Media3 1.9.4's FFmpeg extension (libraries/decoder_ffmpeg, Apache-2.0)
# and writes the Java sources, libffmpegJNI.so for every ABI, and BUILD-INFO.txt into ffmpeg-decoder/.
#
# Needs: bash, git, curl, tar (xz), sha256sum, and in $ANDROID_HOME (default ~/Android/Sdk):
#   sdkmanager --install "ndk;26.1.10909125" "cmake;3.31.6"
# Run from anywhere: bash tools/build-ffmpeg-decoder.sh   (takes a few minutes)
set -euo pipefail

FFMPEG_VERSION=6.0.1
FFMPEG_SHA256=9b16b8731d78e596b4be0d720428ca42df642bb2d78342881ff7f5bc29fc9623
FFMPEG_URL="https://ffmpeg.org/releases/ffmpeg-${FFMPEG_VERSION}.tar.xz"
MEDIA3_TAG=1.9.4
MEDIA3_COMMIT=75ccb55ec085d76cbbf12e2f1af8241d378a753a
NDK_VERSION=26.1.10909125
CMAKE_VERSION=3.31.6
API=29 # = minSdk
# Same decoder set as before (AC3/EAC3/DTS/TrueHD plus the common lossless/lossy fallbacks).
# All of these are LGPL in FFmpeg; the configure check below fails the build otherwise.
DECODERS=(flac alac pcm_mulaw pcm_alaw mp3 aac ac3 eac3 dca mlp truehd)
ABIS=(armeabi-v7a arm64-v8a x86 x86_64)

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
OUT="$ROOT/ffmpeg-decoder"
WORK="$ROOT/build/ffmpeg-decoder"
SDK="${ANDROID_HOME:-$HOME/Android/Sdk}"
NDK="$SDK/ndk/$NDK_VERSION"
CMAKE_BIN="$SDK/cmake/$CMAKE_VERSION/bin"
case "$(uname -s)" in
  Linux) HOST=linux-x86_64 ;;
  Darwin) HOST=darwin-x86_64 ;;
  *) echo "Run this on Linux or macOS." >&2; exit 1 ;;
esac
for d in "$NDK" "$CMAKE_BIN"; do
  [[ -d "$d" ]] || { echo "Missing $d. Install: sdkmanager --install \"ndk;$NDK_VERSION\" \"cmake;$CMAKE_VERSION\"" >&2; exit 1; }
done

rm -rf "$WORK"
mkdir -p "$WORK/dl"

echo "== FFmpeg $FFMPEG_VERSION"
curl -fsSL -o "$WORK/dl/ffmpeg.tar.xz" "$FFMPEG_URL"
echo "$FFMPEG_SHA256  $WORK/dl/ffmpeg.tar.xz" | sha256sum -c -
mkdir -p "$WORK/ffmpeg"
tar -xJf "$WORK/dl/ffmpeg.tar.xz" -C "$WORK/ffmpeg" --strip-components=1

echo "== Media3 $MEDIA3_TAG (decoder_ffmpeg)"
git clone -q --depth 1 --branch "$MEDIA3_TAG" --filter=blob:none --sparse https://github.com/androidx/media.git "$WORK/media"
git -C "$WORK/media" sparse-checkout set libraries/decoder_ffmpeg
got="$(git -C "$WORK/media" rev-parse HEAD)"
[[ "$got" == "$MEDIA3_COMMIT" ]] || { echo "Media3 tag $MEDIA3_TAG is $got, expected $MEDIA3_COMMIT" >&2; exit 1; }
EXT="$WORK/media/libraries/decoder_ffmpeg/src/main"
ln -s "$WORK/ffmpeg" "$EXT/jni/ffmpeg"

echo "== FFmpeg static libraries (Media3's build_ffmpeg.sh, unmodified)"
(cd "$EXT/jni" && ./build_ffmpeg.sh "$EXT" "$NDK" "$HOST" "$API" "${DECODERS[@]}") > "$WORK/ffmpeg-build.log" 2>&1 \
  || { tail -40 "$WORK/ffmpeg-build.log" >&2; exit 1; }

# The configure result must be LGPL with exactly the decoders asked for (configure silently drops
# components that would need --enable-gpl, so check both).
cfg="$WORK/ffmpeg/config.h"
grep -q '^#define CONFIG_GPL 0$' "$cfg" || { echo "FFmpeg was configured with GPL parts" >&2; exit 1; }
grep -q '^#define CONFIG_NONFREE 0$' "$cfg" || { echo "FFmpeg was configured with nonfree parts" >&2; exit 1; }
grep -q '^#define CONFIG_VERSION3 0$' "$cfg" || { echo "FFmpeg was configured as (L)GPLv3" >&2; exit 1; }
license="$(sed -n 's/^#define FFMPEG_LICENSE "\(.*\)"$/\1/p' "$cfg")"
[[ "$license" == "LGPL version 2.1 or later" ]] || { echo "Unexpected FFmpeg license: $license" >&2; exit 1; }
for d in "${DECODERS[@]}"; do
  u="$(echo "$d" | tr '[:lower:]' '[:upper:]')"
  grep -q "^#define CONFIG_${u}_DECODER 1$" "$WORK/ffmpeg/config_components.h" || { echo "Decoder $d is not enabled" >&2; exit 1; }
done
enabled="$(grep -c '_DECODER 1$' "$WORK/ffmpeg/config_components.h")"
[[ "$enabled" == "${#DECODERS[@]}" ]] || { echo "Expected ${#DECODERS[@]} decoders, FFmpeg enabled $enabled" >&2; exit 1; }
# Recorded with the SDK path shortened (no machine-specific paths in the repo).
configuration="$(sed -n 's/^#define FFMPEG_CONFIGURATION "\(.*\)"$/\1/p' "$cfg" | sed "s|$SDK|\$ANDROID_HOME|g")"

echo "== libffmpegJNI.so"
rm -rf "$OUT/src/main/jniLibs"
for abi in "${ABIS[@]}"; do
  "$CMAKE_BIN/cmake" -S "$EXT/jni" -B "$WORK/cmake/$abi" -G Ninja \
    -DCMAKE_MAKE_PROGRAM="$CMAKE_BIN/ninja" \
    -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI="$abi" -DANDROID_PLATFORM="android-$API" -DCMAKE_BUILD_TYPE=Release \
    -DCMAKE_CXX_FLAGS="-ffile-prefix-map=$WORK=." -DCMAKE_SHARED_LINKER_FLAGS="-Wl,--build-id=none" \
    > "$WORK/cmake-$abi.log" 2>&1 || { tail -40 "$WORK/cmake-$abi.log" >&2; exit 1; }
  "$CMAKE_BIN/cmake" --build "$WORK/cmake/$abi" >> "$WORK/cmake-$abi.log" 2>&1 || { tail -40 "$WORK/cmake-$abi.log" >&2; exit 1; }
  mkdir -p "$OUT/src/main/jniLibs/$abi"
  "$NDK/toolchains/llvm/prebuilt/$HOST/bin/llvm-strip" --strip-unneeded \
    -o "$OUT/src/main/jniLibs/$abi/libffmpegJNI.so" "$WORK/cmake/$abi/libffmpegJNI.so"
done

echo "== Sources (verbatim copies, so the module's source is in this repository)"
rm -rf "$OUT/src/main/java" "$OUT/jni"
mkdir -p "$OUT/src/main/java" "$OUT/jni"
cp -R "$EXT/java/." "$OUT/src/main/java/"
cp "$EXT/jni/ffmpeg_jni.cc" "$EXT/jni/CMakeLists.txt" "$EXT/jni/build_ffmpeg.sh" "$OUT/jni/"

{
  echo "Generated by tools/build-ffmpeg-decoder.sh — do not edit by hand."
  echo
  echo "FFmpeg:   $FFMPEG_VERSION  $FFMPEG_URL"
  echo "          sha256 $FFMPEG_SHA256"
  echo "          license: $license"
  echo "          configure: $configuration"
  echo "Media3:   $MEDIA3_TAG  https://github.com/androidx/media (commit $MEDIA3_COMMIT)"
  echo "          libraries/decoder_ffmpeg, Apache-2.0"
  echo "NDK:      $NDK_VERSION   CMake: $CMAKE_VERSION   API: $API"
  echo "Decoders: ${DECODERS[*]}"
  echo
  echo "Outputs (sha256):"
  (cd "$OUT/src/main" && sha256sum jniLibs/*/libffmpegJNI.so)
} > "$OUT/BUILD-INFO.txt"

echo "Done. See $OUT/BUILD-INFO.txt"
