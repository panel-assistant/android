#!/usr/bin/env bash
# Exercise the verifier's process status with real binary manifests and APK signatures.
set -euo pipefail
repo=$(cd "$(dirname "$0")/../.." && pwd)
sdk=${ANDROID_SDK_ROOT:-${ANDROID_HOME:-/opt/android-sdk}}
build_tools="$sdk/build-tools/36.0.0"
apksig=${APKSIG_JAR:-$build_tools/lib/apksigner.jar}
android_jar=${ANDROID_JAR:-$(find "$sdk/platforms" -name android.jar | sort -V | tail -1)}
dispatcher=
if [[ $# == 1 ]]; then dispatcher=$(realpath "$1"); fi
dir=$(mktemp -d)
trap 'rm -rf "$dir"' EXIT
cd "$dir"

for signer in trusted other; do
    keytool -genkeypair -keystore "$signer.p12" -storetype PKCS12 -storepass testing \
        -alias signer -keyalg RSA -keysize 2048 -validity 365 -dname "CN=$signer" >/dev/null 2>&1
done
fingerprint=$(keytool -exportcert -keystore trusted.p12 -storepass testing -alias signer | sha256sum | cut -d' ' -f1)
# Test keys never enter a production artifact. Substitute the app and Companion pins only in
# this temporary directory, so signing the fixtures needs no release secret.
sed -E -e "/APP_CERT_SHA256 =/{n;s/[0-9a-f]{64}/$fingerprint/;}" \
    -e "/COMPANION_CERT_SHA256 =/{n;s/[0-9a-f]{64}/$fingerprint/;}" \
    "$repo/app/src/main/java/io/panelassistant/android/util/InstallPins.java" > InstallPins.java
mkdir classes
javac --release 8 -cp "$apksig" -d classes InstallPins.java "$repo/helper/verifier/VerifyApk.java"

mkdir assets
printf 'verifier-fixture-content' > assets/payload
for package in io.panelassistant.android io.homeassistant.companion.android.minimal io.test.other; do
    cat > AndroidManifest.xml <<XML
<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="$package">
    <uses-sdk android:minSdkVersion="26" android:targetSdkVersion="26"/>
    <application android:hasCode="false"/>
</manifest>
XML
    "$build_tools/aapt2" link -I "$android_jar" --manifest AndroidManifest.xml \
        -A assets -0 '' -o "$package.apk"
done
sign() {
    local output=$1 input=$2 v1=$3 v2=$4 v3=$5 cert=$6
    shift 6
    "$build_tools/apksigner" sign --min-sdk-version 26 --v1-signing-enabled "$v1" \
        --v2-signing-enabled "$v2" --v3-signing-enabled "$v3" --v4-signing-enabled false \
        --ks "$cert.p12" --ks-pass pass:testing "$@" --out "$output.apk" "$input.apk"
}
app=io.panelassistant.android
sign v2 "$app" false true false trusted
sign v3 "$app" false false true trusted
sign v1 "$app" true false false trusted
sign wrong-package io.test.other false true false trusted
sign wrong-signer "$app" false true false other
sign multiple "$app" false true false trusted --next-signer --ks other.p12 --ks-pass pass:testing
sign companion io.homeassistant.companion.android.minimal false true false trusted
sign companion-wrong-signer io.homeassistant.companion.android.minimal false true false other
# A legitimate rotation to the pinned key is still outside the helper's single-key policy.
"$build_tools/apksigner" rotate --out lineage --old-signer --ks other.p12 --ks-pass pass:testing \
    --new-signer --ks trusted.p12 --ks-pass pass:testing
for target in 28 33; do
    sign "rotation-$target" "$app" false true true other --next-signer --ks trusted.p12 \
        --ks-pass pass:testing --lineage lineage --rotation-min-sdk-version "$target"
    "$build_tools/apksigner" verify --min-sdk-version "$target" --max-sdk-version "$target" "rotation-$target.apk"
done
python3 - <<'PY'
from pathlib import Path
original = Path("v2.apk").read_bytes()
marker = b"verifier-fixture-content"
assert original.count(marker) == 1
Path("modified.apk").write_bytes(original.replace(marker, marker.upper()))
PY
expect() {
    local expected=$1 expected_out=$2 actual=0 out=
    shift 2
    java -cp "classes:$apksig" io.panelassistant.android.helper.VerifyApk "$@" > "$dir/out.txt" || actual=$?
    out=$(cat "$dir/out.txt"; printf x)
    out=${out%x}
    if [[ $actual != "$expected" || $out != "$expected_out" ]]; then
        echo "expected status=$expected out='$expected_out', got status=$actual out='$out' for $*" >&2
        exit 1
    fi
    echo "PASS $* -> $actual"
}
if [[ -n $dispatcher ]]; then
    java_bin=$(command -v java)
    cp="$dir/classes:$apksig"
    # Each call uploads binary APK bytes over the helper socket. The child maps app_process to
    # the host JVM; only the PackageManager endpoint is an observation-only actuator.
    for verb in INSTALLSTREAM INSTALLSTREAM2 INSTALLSTREAMUPGRADE INSTALLSTREAMUPGRADE2; do
        "$dispatcher" "$java_bin" "$cp" "$verb" $'OK\n' < v2.apk
        "$dispatcher" "$java_bin" "$cp" "$verb" $'FAIL APK_REJECTED\n' < wrong-package.apk
    done
    for file in wrong-signer modified v1 multiple; do
        "$dispatcher" "$java_bin" "$cp" INSTALLSTREAM2 $'FAIL APK_REJECTED\n' < "$file.apk"
    done
    "$dispatcher" "$java_bin" "$cp" INSTALLSTREAM2 $'OK\n' companion < companion.apk
    "$dispatcher" "$java_bin" "$cp" INSTALLSTREAMUPGRADE2 $'OK\n' companion < companion.apk
    "$dispatcher" "$java_bin" "$cp" INSTALLSTREAM2 $'FAIL APK_REJECTED\n' < companion-wrong-signer.apk
    "$dispatcher" "$dir/unavailable-java" "$cp" INSTALLSTREAM2 $'FAIL VERIFY_UNAVAILABLE\n' < v2.apk
fi

expect 0 $'HAPANELD_APK_VERIFIED ALLOW\n' 26 "$dir/v2.apk"
expect 11 $'HAPANELD_APK_VERIFIED COMPANION\n' 26 "$dir/companion.apk"
expect 0 $'HAPANELD_APK_VERIFIED ALLOW\n' 28 "$dir/v3.apk"
expect 10 '' 28 "$dir/rotation-28.apk"
expect 10 '' 33 "$dir/rotation-33.apk"
expect 10 '' 26 "$dir/v3.apk"
for file in v1 wrong-package wrong-signer modified multiple companion-wrong-signer "$app"; do
    expect 10 '' 26 "$dir/$file.apk"
done
expect 20 '' 26 "$dir/missing.apk"
expect 20 '' 26 v2.apk
expect 20 '' invalid "$dir/v2.apk"
