#!/usr/bin/env bash
# Exercise both ABI-specific dependency locks in one workspace and Gradle home.
set -euo pipefail
./gradlew -Phapaneld.renderer=gecko -Phapaneld.abi=arm64-v8a :app:testDebugUnitTest "$@"
./gradlew -Phapaneld.renderer=gecko -Phapaneld.abi=armeabi-v7a :app:compileDebugKotlin "$@"
