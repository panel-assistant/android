#!/usr/bin/env bash
# Exercise both ABI-specific dependency locks in one workspace and Gradle home.
# Accepts -Phapaneld.testShard=K/N; when sharded, only shard 1 compiles ARMv7.
# --engine-tests compiles and runs only the bundled engine's own tests (tools/engine_tests.py says which). The private
# runner uses this mode on ordinary runs; its nightly and release runs take the whole suite.
set -euo pipefail
shard=""
tests=()
args=()
for arg in "$@"; do
  case "$arg" in
    --engine-tests)
      # A failed choice fails this assignment, so the check never runs fewer tests in silence.
      classes=$(python3 "$(dirname "$0")/../../tools/engine_tests.py" app/build/skipped-test-sources.txt)
      tests=(-Phapaneld.skipTestSources=app/build/skipped-test-sources.txt)
      while IFS= read -r class; do tests+=(--tests "$class"); done <<<"$classes"
      ;;
    -Phapaneld.testShard=*) shard="${arg#-Phapaneld.testShard=}" ;;
    *) args+=("$arg") ;;
  esac
done
./gradlew -Phapaneld.renderer=gecko -Phapaneld.abi=arm64-v8a :app:testDebugUnitTest \
  "${tests[@]+"${tests[@]}"}" ${shard:+"-Phapaneld.testShard=$shard"} "${args[@]+"${args[@]}"}"
if [[ -z "$shard" || "${shard%%/*}" == "1" ]]; then
  ./gradlew -Phapaneld.renderer=gecko -Phapaneld.abi=armeabi-v7a :app:compileDebugKotlin "${args[@]+"${args[@]}"}"
fi
