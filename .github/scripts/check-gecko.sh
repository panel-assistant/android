#!/usr/bin/env bash
# Exercise both ABI-specific dependency locks in one workspace and Gradle home.
# Accepts -Phapaneld.testShard=K/N; when sharded, only shard 1 compiles ARMv7.
set -euo pipefail
shard=""
compile_args=()
for arg in "$@"; do
  case "$arg" in
    -Phapaneld.testShard=*) shard="${arg#-Phapaneld.testShard=}" ;;
    *) compile_args+=("$arg") ;;
  esac
done
./gradlew -Phapaneld.renderer=gecko -Phapaneld.abi=arm64-v8a :app:testDebugUnitTest "$@"
if [[ -z "$shard" || "${shard%%/*}" == "1" ]]; then
  ./gradlew -Phapaneld.renderer=gecko -Phapaneld.abi=armeabi-v7a :app:compileDebugKotlin "${compile_args[@]+"${compile_args[@]}"}"
fi
