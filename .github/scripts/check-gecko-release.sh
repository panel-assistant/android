#!/usr/bin/env bash
# One matrix leg per architecture so the two release outputs cannot overwrite each other.
set -euo pipefail
abi=$1
shift
./gradlew -Phapaneld.renderer=gecko "-Phapaneld.abi=$abi" :app:assembleRelease -x lintVitalRelease "$@"
python3 tools/check_gecko_apk.py app/build/outputs/apk/release/*-unsigned.apk "$abi"
