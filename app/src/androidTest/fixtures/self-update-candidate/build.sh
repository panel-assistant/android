#!/usr/bin/env bash
# Build the self-update candidate fixture:
#   build.sh <build-tools dir> <android.jar> <min sdk> <target sdk> <version code> <output apk>
# It is signed with a key made for this build alone, so Android refuses it as an update of the app under test.
set -euo pipefail
tools=$1 jar=$2 min_sdk=$3 target_sdk=$4 version_code=$5 out=$6
here=$(cd "$(dirname "$0")" && pwd)
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
"$tools/aapt2" link -o "$work/unsigned.apk" -I "$jar" --manifest "$here/AndroidManifest.xml" \
    --min-sdk-version "$min_sdk" --target-sdk-version "$target_sdk" \
    --version-code "$version_code" --version-name fixture
"$tools/zipalign" -f 4 "$work/unsigned.apk" "$work/aligned.apk"
keytool -genkeypair -keystore "$work/fixture.p12" -storetype PKCS12 -storepass fixture -keypass fixture \
    -alias fixture -keyalg EC -groupname secp256r1 -validity 2 -dname "CN=Self-update candidate fixture" >/dev/null 2>&1
mkdir -p "$(dirname "$out")"
java -jar "$tools/lib/apksigner.jar" sign --ks "$work/fixture.p12" --ks-pass pass:fixture --key-pass pass:fixture \
    --out "$out" "$work/aligned.apk"
rm -f "$out.idsig"
