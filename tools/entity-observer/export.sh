#!/usr/bin/env bash
# Export the browser collector by executing the app's actual Kotlin builder.
set -euo pipefail
observer_root=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../.." && pwd)
observer_output=${1:?Usage: export.sh ABSOLUTE_OUTPUT_DIRECTORY}
[[ "$observer_output" = /* ]] || { printf '%s\n' 'Output directory must be absolute.' >&2; exit 2; }
cd -- "$observer_root"
exec ./gradlew --console=plain --max-workers=8 --init-script tools/entity-observer/export.init.gradle.kts \
  -PentityObserverOutput="$observer_output" :app:testDebugUnitTest \
  --tests io.panelassistant.android.dashboard.EntityObserverExportTest
