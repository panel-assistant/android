#!/usr/bin/env bash
# Exercise the same default goal as the host compile job, with no cached daemon or Android SDK.
set -euo pipefail
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
export ANDROID_SDK_ROOT="$work/no-sdk" ANDROID_HOME="$work/no-sdk"
cd "$(dirname "$0")/.."
make BUILD="$work/build"
test "$("$work/build/hapaneld-helper" --version)" = "HELPER version=1.20.0 proto=1.20"
