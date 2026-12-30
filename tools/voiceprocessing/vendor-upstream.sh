#!/usr/bin/env bash
# Re-vendor the WebRTC audio processing subset behind libhapaneld_apm.so.
#
# The Android build must not touch the network (the release build runs from a git archive), so the
# exact subset of webrtc-audio-processing and abseil-cpp that the library compiles is committed under
# app/src/main/cpp/voiceprocessing/third_party/. This script makes that subset reproducible:
#
#   vendor-upstream.sh derive   rebuild vendor-manifest.txt: preprocess every translation unit in
#                               sources.txt, plus the JNI binding, against the full upstream trees for
#                               each Android ABI and collect every file the preprocessor reads
#   vendor-upstream.sh apply    copy the files listed in vendor-manifest.txt from the pinned upstream
#                               tarballs (sha256-verified) into the repo
#   vendor-upstream.sh check    re-derive into a temp dir, then require the committed manifest and tree
#                               to match it byte for byte
#
# Bumping an upstream: change the pins below (webrtc-audio-processing names the abseil-cpp release it
# needs in meson.build), refresh sources.txt (see its header), run `derive`, then `apply`, then
# tools/voiceprocessing/build-prebuilt.sh build, then commit.
#
# Requires: curl, tar, xz, and the Android NDK named in app/build.gradle.kts under ANDROID_HOME.
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
APM_DIR="$REPO_ROOT/app/src/main/cpp/voiceprocessing"
THIRD_PARTY="$APM_DIR/third_party"
MANIFEST="$REPO_ROOT/tools/voiceprocessing/vendor-manifest.txt"
CACHE="${VENDOR_CACHE:-${TMPDIR:-/tmp}/ha-paneld-voiceprocessing-vendor}"
NDK_VERSION="$(sed -nE 's/^[[:space:]]*ndkVersion = "([^"]+)"$/\1/p' "$REPO_ROOT/app/build.gradle.kts")"

# ---- pins ----------------------------------------------------------------------------------
# name | URL | tarball sha256 | top-level directory inside the tarball
PINS=(
  "webrtc-audio-processing https://freedesktop.org/software/pulseaudio/webrtc-audio-processing/webrtc-audio-processing-2.1.tar.xz ae9302824b2038d394f10213cab05312c564a038434269f11dbf68f511f9f9fe webrtc-audio-processing-2.1"
  "abseil-cpp https://github.com/abseil/abseil-cpp/releases/download/20240722.0/abseil-cpp-20240722.0.tar.gz f50e5ac311a81382da7fa75b97310e4b9006474f9560ac46f54a9967f07d4ae3 abseil-cpp-20240722.0"
)
# Licence texts copied beside each subset, verbatim.
LICENCES=(
  "webrtc-audio-processing/COPYING"
  "webrtc-audio-processing/webrtc/LICENSE"
  "webrtc-audio-processing/webrtc/PATENTS"
  "webrtc-audio-processing/AUTHORS"
  "abseil-cpp/LICENSE"
)

die() { printf 'vendor-upstream: %s\n' "$*" >&2; exit 1; }

# Unpack every pin into $CACHE/trees/<name>, verifying the tarball first.
fetch() {
  mkdir -p "$CACHE/tarballs" "$CACHE/trees"
  local pin name url sha top tarball
  for pin in "${PINS[@]}"; do
    read -r name url sha top <<<"$pin"
    tarball="$CACHE/tarballs/${url##*/}"
    if [ ! -f "$tarball" ] || [ "$(sha256sum "$tarball" | cut -d' ' -f1)" != "$sha" ]; then
      curl -sfL --retry 3 -o "$tarball.part" "$url" || die "download failed: $url"
      mv "$tarball.part" "$tarball"
    fi
    [ "$(sha256sum "$tarball" | cut -d' ' -f1)" = "$sha" ] || die "sha256 mismatch for $url"
    if [ ! -f "$CACHE/trees/$name/.pinned-$sha" ]; then
      rm -rf "${CACHE:?}/trees/$name" "$CACHE/unpack"
      mkdir -p "$CACHE/unpack"
      tar -xf "$tarball" -C "$CACHE/unpack"
      mv "$CACHE/unpack/$top" "$CACHE/trees/$name"
      touch "$CACHE/trees/$name/.pinned-$sha"
    fi
  done
}

# Every upstream file the preprocessor reads for each ABI, relative to third_party/, plus the licences.
derive_into() {
  local out=$1 abi target defines line tag path work
  local ndk_bin="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}/ndk/$NDK_VERSION/toolchains/llvm/prebuilt/linux-x86_64/bin"
  [ -x "$ndk_bin/clang++" ] || die "NDK $NDK_VERSION is not installed under ANDROID_HOME"
  local trees="$CACHE/trees"
  work="$(mktemp -d)"
  trap 'rm -rf "$work"' RETURN
  for abi in arm64-v8a armeabi-v7a x86_64; do
    case $abi in
      arm64-v8a) target=aarch64-linux-android26; defines="-DWEBRTC_ARCH_ARM64 -DWEBRTC_HAS_NEON"; tag=arm ;;
      armeabi-v7a) target=armv7a-linux-androideabi26; defines="-DWEBRTC_ARCH_ARM -DWEBRTC_ARCH_ARM_V7 -DWEBRTC_HAS_NEON -mfpu=neon"; tag=arm ;;
      x86_64) target=x86_64-linux-android26; defines="-DWEBRTC_ENABLE_AVX2"; tag=x86 ;;
    esac
    while IFS= read -r line; do
      case $line in "all "*|"$tag "*) ;; *) continue ;; esac
      path="${line#* }"
      printf '%s\n' "$trees/$path"
    done < "$APM_DIR/sources.txt" > "$work/$abi.list"
    printf '%s\n' "$APM_DIR/VoiceProcessing_jni.cpp" >> "$work/$abi.list"
    local i=0 src lang
    while IFS= read -r src; do
      i=$((i + 1))
      case $src in *.c) lang="-x c -std=c11" ;; *) lang="-x c++ -std=c++17" ;; esac
      # shellcheck disable=SC2086 # word splitting of the flag groups is intended
      "$ndk_bin/clang" --target="$target" $lang -M -MF "$work/$abi.$i.d" -o /dev/null \
        -DNDEBUG -DWEBRTC_ANDROID -DWEBRTC_LINUX -DWEBRTC_POSIX -DWEBRTC_APM_DEBUG_DUMP=0 -DWEBRTC_LIBRARY_IMPL $defines \
        -I"$trees/webrtc-audio-processing" -I"$trees/webrtc-audio-processing/webrtc" -I"$trees/abseil-cpp" \
        "$src" || die "preprocessing failed for $abi: $src"
    done < "$work/$abi.list"
  done
  cat "$work"/*.d | tr ' \\' '\n\n' | sed -n "s|^$trees/||p" > "$work/files"
  printf '%s\n' "${LICENCES[@]}" >> "$work/files"
  LC_ALL=C sort -u "$work/files" > "$out"
}

apply_from() {
  local manifest=$1 dest=$2 path
  rm -rf "$dest"
  while IFS= read -r path; do
    [ -f "$CACHE/trees/$path" ] || die "pinned upstream lacks $path"
    mkdir -p "$dest/$(dirname "$path")"
    normalize_text "$CACHE/trees/$path" "$dest/$path"
  done < "$manifest"
}

# Every vendored file is source or licence text. Line endings become LF and trailing blanks are dropped,
# as tools/wakeword/vendor-upstream.sh does: the repository's admission gate rejects both and neither
# changes what the compiler sees. `check` normalises the same way before comparing.
normalize_text() {
  # The second sed collapses any run of blank lines at end of file (a "new blank line at EOF").
  sed -e 's/\r$//' -e 's/[[:blank:]]*$//' "$1" | sed -e :a -e '/^\n*$/{$d;N;ba' -e '}' >"$2"
}

case "${1:-}" in
  derive)
    fetch
    derive_into "$MANIFEST"
    printf 'vendor-upstream: %s files listed in %s\n' "$(wc -l < "$MANIFEST")" "${MANIFEST#"$REPO_ROOT"/}"
    ;;
  apply)
    fetch
    apply_from "$MANIFEST" "$THIRD_PARTY"
    printf 'vendor-upstream: applied %s files\n' "$(wc -l < "$MANIFEST")"
    ;;
  check)
    fetch
    tmp="$(mktemp -d)"
    trap 'rm -rf "$tmp"' EXIT
    derive_into "$tmp/manifest"
    diff -u "$MANIFEST" "$tmp/manifest" || die 'vendor-manifest.txt is stale; run derive and apply'
    apply_from "$tmp/manifest" "$tmp/third_party"
    diff -r "$THIRD_PARTY" "$tmp/third_party" || die 'third_party/ differs from the pinned upstreams; run apply'
    printf 'vendor-upstream: manifest and third_party/ match the pinned upstreams\n'
    ;;
  *)
    die 'usage: vendor-upstream.sh derive|apply|check'
    ;;
esac
