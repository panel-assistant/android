#!/usr/bin/env bash
# Prints, as step outputs, the cache paths and the key for the Android SDK packages this runner lacks.
#
# A package the runner image already ships is left out of the cache. The image's package directories
# belong to another user, and tar cannot set the time or mode of a directory it does not own: an entry
# that held such a package extracted every file and then exited 2 ("Cannot utime: Operation not
# permitted"), so actions/cache reported a miss, and the job archived the whole entry again without
# being able to save it. That happened on every Blacksmith job from 2026-11-10 to 2026-11-30, for
# platforms;android-37.0 and build-tools;36.0.0. Which packages an image ships changes with the image,
# so the list is read from the runner here, never written into a workflow.
#
# The key names the cached packages, so a runner image with a different set uses its own entry.
set -euo pipefail

[ "$#" -gt 0 ] || { echo "usage: android-sdk-cache-plan.sh PACKAGE..." >&2; exit 2; }
# Before setup-android has run the variables may be unset; this is where the hosted and Blacksmith
# images keep the SDK, and the path the workflows named until 2026-12-02.
sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-/usr/local/lib/android/sdk}}"

paths=()
names=()
for package in "$@"; do
  if [ -e "$sdk/${package//;//}" ]; then
    echo "Already on this runner, not cached: $package" >&2
  else
    paths+=("$sdk/${package//;//}")
    names+=("${package//;/-}")
  fi
done

echo "paths<<PATHS"
[ "${#paths[@]}" -eq 0 ] || printf '%s\n' "${paths[@]}"
echo "PATHS"
key=""
[ "${#names[@]}" -eq 0 ] || key="$(IFS=-; echo "${names[*]}")"
echo "key=$key"
