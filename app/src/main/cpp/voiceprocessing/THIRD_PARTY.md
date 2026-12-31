# Third-party code in the voice processing library

`libhapaneld_apm.so` runs the WebRTC audio processing module (echo cancellation and noise suppression) over the panel's microphone during a conversation. It is built from this directory only; nothing is fetched at build time, because the release build runs from a git archive without network access. Every upstream is pinned to an exact release tarball and SHA-256 in [`tools/voiceprocessing/vendor-upstream.sh`](../../../../../tools/voiceprocessing/vendor-upstream.sh), which re-derives the vendored subset by preprocessing every translation unit in [`sources.txt`](sources.txt) and the JNI binding against the full upstream trees for the `arm64-v8a`, `armeabi-v7a` and `x86_64` Android targets (`derive`), copies it (`apply`), and proves the committed tree still matches the pins (`check`). Only the subset is committed and the copies are unmodified apart from line-ending and trailing-whitespace normalisation, which the script applies identically in `apply` and `check`: run `vendor-upstream.sh apply` after a pin change rather than editing `third_party/` by hand.

## Binding (this directory)

`VoiceProcessing_jni.cpp` is Panel Assistant's own code: it creates one `webrtc::AudioProcessing` per conversation with the high-pass filter, the AEC3 echo canceller and moderate noise suppression, moves four of the canceller's own controls (`PanelEchoControl`), feeds the speaker's 10 ms as the reverse stream before each 10 ms capture frame, and reports the canceller's statistics.

## Vendored subsets (`third_party/`)

| Subset | Upstream | Release | Tarball SHA-256 | Licence |
| --- | --- | --- | --- | --- |
| `webrtc-audio-processing/` | https://gitlab.freedesktop.org/pulseaudio/webrtc-audio-processing (WebRTC M131) | 2.1 | `ae9302824b2038d394f10213cab05312c564a038434269f11dbf68f511f9f9fe` | BSD-3-Clause (`webrtc-audio-processing/COPYING`, `webrtc-audio-processing/webrtc/LICENSE`) with the WebRTC patent grant (`webrtc-audio-processing/webrtc/PATENTS`) |
| `abseil-cpp/` | https://github.com/abseil/abseil-cpp | 20240722.0 | `f50e5ac311a81382da7fa75b97310e4b9006474f9560ac46f54a9967f07d4ae3` | Apache-2.0 (`abseil-cpp/LICENSE`) |

What each subset contains:

- `webrtc-audio-processing/`: the audio processing module (`webrtc/modules/audio_processing/`: AEC3, the mobile canceller and legacy gain control that the module's implementation links, noise suppression, AGC2 and its voice activity detector, the high-pass filter and band splitting), the signal-processing helpers it uses (`webrtc/common_audio/`, the iSAC pitch and VAD filters under `webrtc/modules/audio_coding/`), `webrtc/rtc_base/`, `webrtc/system_wrappers/` and `webrtc/api/audio/` headers and sources it compiles, and `pffft` and `rnnoise` from `webrtc/third_party/`. ARM builds use the NEON variants; `x86_64`, packaged only for the debug emulator, uses the SSE2 and AVX2 variants chosen at run time.
- `abseil-cpp/`: the headers those sources include and nine translation units (`absl/base/internal/raw_logging.cc`, `absl/numeric/int128.cc`, and number conversion and matching under `absl/strings/`).
