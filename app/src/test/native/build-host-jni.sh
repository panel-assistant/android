#!/usr/bin/env bash
# Build the JNI libraries' binding code for the host JVM, so a unit test can load them against the
# real Kotlin classes: libhapaneld_mww and libhapaneld_apm register their natives by class name in
# JNI_OnLoad and libhapaneld_led exports Java_<package>_<class>_<method> symbols, and a package or class
# rename that misses one fails only at load time on a panel, where the wake word or voice processing
# silently reports unavailable.
#
#   build-host-jni.sh <output-directory>
#
# Only the binding is compiled. The wake-word engine and the WebRTC module stay unresolved: shared
# objects may leave symbols undefined, and lazy binding (-z lazy) resolves them at their first call,
# which JNI_OnLoad never makes. The shipped prebuilts are tied to these same sources by
# tools/wakeword/build-prebuilt.sh verify and tools/voiceprocessing/build-prebuilt.sh verify.
set -euo pipefail

out=${1:?usage: build-host-jni.sh <output-directory>}
here="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cpp="$here/../../main/cpp"
mww="$cpp/microwakeword"
java_home=${JAVA_HOME:-$(dirname "$(dirname "$(readlink -f "$(command -v javac)")")")}
jni=(-I"$java_home/include" -I"$java_home/include/linux")

mkdir -p "$out"
# The host has no /system. Use its immutable root-owned executable directory with the same C code.
cc -shared -fPIC -Wall -Werror "${jni[@]}" -DHOME_LOCK_PATH='"/usr/bin"' \
  "$cpp/home_lock_jni.c" -o "$out/libhapaneld_home.so"
cc -shared -fPIC -Wall -Werror "${jni[@]}" -I"$here/include" \
  "$cpp/led_jni.c" -o "$out/libhapaneld_led.so"
c++ -std=c++17 -shared -fPIC -Wall -Wno-write-strings "${jni[@]}" -I"$mww" \
  -I"$mww/third_party/tflite-micro" -I"$mww/third_party/kissfft" \
  -I"$mww/third_party/flatbuffers/include" -I"$mww/third_party/gemmlowp" -I"$mww/third_party/ruy" \
  -DFIXED_POINT=16 -DTF_LITE_STATIC_MEMORY -DTF_LITE_DISABLE_X86_NEON \
  "$mww/MicroWakeWord_jni.cpp" -Wl,-z,lazy -o "$out/libhapaneld_mww.so"
apm="$cpp/voiceprocessing"
c++ -std=c++17 -shared -fPIC -Wall -Wno-write-strings "${jni[@]}" -I"$here/include" -I"$apm/third_party/webrtc-audio-processing" \
  -I"$apm/third_party/webrtc-audio-processing/webrtc" -I"$apm/third_party/abseil-cpp" \
  -DWEBRTC_POSIX -DWEBRTC_LINUX -DWEBRTC_APM_DEBUG_DUMP=0 \
  "$apm/VoiceProcessing_jni.cpp" -Wl,-z,lazy -o "$out/libhapaneld_apm.so"
