#!/usr/bin/env bash
# Exercise both ABI-specific dependency locks in one workspace and Gradle home.
# Accepts -Phapaneld.testShard=K/N; when sharded, only shard 1 compiles ARMv7.
# --engine-tests runs only the bundled engine's own tests: everything in geckoTest, and each shared test
# whose file names an engine, the dashboard surface or the code choosing between engines. Tests that reach
# that code only through something else, such as a status page, wait for the whole suite. The private runner
# uses this mode on ordinary runs; its nightly and release runs take the whole suite.
set -euo pipefail
engine='Gecko|DashboardEngine|DashboardSurface|DashboardRendererRig|DashboardActivity|DashboardWebView|DashboardEntityGate|WebViewFeature|WebViewUpdate|\bPanelInfo\b'
shard=""
tests=()
args=()
for arg in "$@"; do
  case "$arg" in
    --engine-tests)
      # Every class the chosen files declare. A moved source directory or a pattern that matches nothing fails
      # this assignment, so the check never runs fewer tests in silence.
      classes=$({ grep -rlE --include='*Test.kt' "$engine" app/src/test/kotlin && find app/src/geckoTest/kotlin -name '*Test.kt'; } |
        sort | xargs awk '/^((internal|open|private) )*class [A-Z]/ {
          name = FILENAME
          sub(/^app\/src\/[^\/]*\/kotlin\//, "", name); sub(/[^\/]*$/, "", name); gsub(/\//, ".", name)
          match($0, /class [A-Za-z0-9_]+/); print name substr($0, RSTART + 6, RLENGTH - 6)
        }')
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
