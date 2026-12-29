// JNI binding for io.panelassistant.android.audio.NativeVoiceProcessing: one WebRTC audio processing
// module (vendored from freedesktop webrtc-audio-processing, BSD-3; see THIRD_PARTY.md) per
// conversation, run on the microphone's capture thread over 10 ms frames of 16 kHz mono PCM16.
// Methods are registered from JNI_OnLoad, so JNI_OnLoad is the library's only exported symbol.
#include <android/log.h>
#include <jni.h>

#include <array>
#include <cmath>
#include <cstdint>
#include <memory>
#include <optional>

#include "api/audio/echo_canceller3_config.h"
#include "api/audio/echo_control.h"
#include "modules/audio_processing/aec3/echo_canceller3.h"
#include "modules/audio_processing/include/audio_processing.h"

namespace {

constexpr char LOG_TAG[] = "ha-paneld/apm-jni";
constexpr char KOTLIN_CLASS[] = "io/panelassistant/android/audio/NativeVoiceProcessing";
constexpr int kSampleRate = 16000;
constexpr int kFrameSamples = kSampleRate / 100;

// WebRTC's own echo canceller with four of its controls moved for a wall panel, whose speaker sits beside its
// microphone. At the defaults it silences the person at the panel whenever both sides talk. Over three live
// recordings from an NSPanel 86's microphones, 20 to 35 of 37 words survived; with these all 37 did, and at most
// 2 of the caller's 46 words could still be made out.
class PanelEchoControl : public webrtc::EchoControlFactory {
    std::unique_ptr<webrtc::EchoControl> Create(int sampleRate, int renderChannels, int captureChannels) override {
        webrtc::EchoCanceller3Config config;
        // How much louder than the voice the estimated leftover echo must be before it is turned down.
        for (auto* tuning : {&config.suppressor.normal_tuning, &config.suppressor.nearend_tuning}) {
            tuning->mask_lf.enr_transparent = 8.0f;
            tuning->mask_lf.enr_suppress = 12.8f;
            tuning->mask_hf.enr_transparent = 4.0f;
            tuning->mask_hf.enr_suppress = 8.0f;
        }
        // A steadier filter: 3 to 4 dB less echo reaches the step above. Ten times lower again, it was slow to
        // recover when the volume changed.
        config.filter.refined.leakage_diverged = 0.01f;
        return std::make_unique<webrtc::EchoCanceller3>(config, std::nullopt, sampleRate, renderChannels, captureChannels);
    }
};

struct Processor {
    rtc::scoped_refptr<webrtc::AudioProcessing> apm;
    // The reverse stream is fed every frame, silence when nothing
    // plays, so the canceller's render buffer never underruns and the echo path it has learned
    // survives the gaps between sounds.
    std::array<int16_t, kFrameSamples> silence{};
    // Microphone energy before and after processing, over frames where the speaker was playing, since
    // the last nativeStats call: what the processing actually removed while the panel made sound.
    double playingIn = 0.0;
    double playingOut = 0.0;
};

double energy(const int16_t* samples) {
    double sum = 0.0;
    for (int i = 0; i < kFrameSamples; i++) sum += static_cast<double>(samples[i]) * samples[i];
    return sum;
}

const webrtc::StreamConfig kStream(kSampleRate, 1);

jlong nativeCreate(JNIEnv* /*env*/, jclass /*clazz*/) {
    auto apm = webrtc::AudioProcessingBuilder().SetEchoControlFactory(std::make_unique<PanelEchoControl>()).Create();
    if (!apm) {
        __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, "AudioProcessingBuilder returned nothing");
        return 0;
    }
    webrtc::AudioProcessing::Config config;
    config.high_pass_filter.enabled = true;
    config.echo_canceller.enabled = true;
    config.noise_suppression.enabled = true;
    config.noise_suppression.level = webrtc::AudioProcessing::Config::NoiseSuppression::kModerate;
    apm->ApplyConfig(config);
    // Zero: the canceller's own delay estimator finds the speaker-to-microphone delay, and the
    // reference handed in is already placed at the moment the speaker played it.
    apm->set_stream_delay_ms(0);
    auto* processor = new Processor();
    processor->apm = apm;
    return reinterpret_cast<jlong>(processor);
}

// Processes one 10 ms capture frame in place. [reference] is what the speaker played during that
// frame, or null for silence. Returns the APM error code (0 on success); on any failure the frame is
// left as captured.
jint nativeProcess(JNIEnv* env, jclass /*clazz*/, jlong handle, jshortArray capture, jshortArray reference) {
    if (handle == 0 || capture == nullptr) return -1;
    auto* processor = reinterpret_cast<Processor*>(handle);
    if (env->GetArrayLength(capture) != kFrameSamples) return -2;
    if (reference != nullptr) {
        if (env->GetArrayLength(reference) != kFrameSamples) return -2;
        std::array<int16_t, kFrameSamples> render{};
        env->GetShortArrayRegion(reference, 0, kFrameSamples, render.data());
        processor->apm->ProcessReverseStream(render.data(), kStream, kStream, render.data());
    } else {
        processor->apm->ProcessReverseStream(processor->silence.data(), kStream, kStream, processor->silence.data());
    }
    std::array<int16_t, kFrameSamples> frame{};
    env->GetShortArrayRegion(capture, 0, kFrameSamples, frame.data());
    const double before = reference != nullptr ? energy(frame.data()) : 0.0;
    const int result = processor->apm->ProcessStream(frame.data(), kStream, kStream, frame.data());
    if (result != 0) return result;
    if (reference != nullptr) {
        processor->playingIn += before;
        processor->playingOut += energy(frame.data());
    }
    env->SetShortArrayRegion(capture, 0, kFrameSamples, frame.data());
    return 0;
}

// [canceller delay_ms, canceller ERLE dB, microphone level removed while playing dB], -1 where unknown.
// The third value covers the frames since the previous call and restarts its window.
jfloatArray nativeStats(JNIEnv* env, jclass /*clazz*/, jlong handle) {
    jfloatArray out = env->NewFloatArray(3);
    if (out == nullptr || handle == 0) return out;
    auto* processor = reinterpret_cast<Processor*>(handle);
    auto stats = processor->apm->GetStatistics();
    const jfloat values[3] = {
        stats.delay_ms ? static_cast<jfloat>(*stats.delay_ms) : -1.0f,
        stats.echo_return_loss_enhancement ? static_cast<jfloat>(*stats.echo_return_loss_enhancement) : -1.0f,
        processor->playingIn > 0.0
            ? static_cast<jfloat>(10.0 * std::log10((processor->playingIn + 1.0) / (processor->playingOut + 1.0)))
            : -1.0f,
    };
    processor->playingIn = 0.0;
    processor->playingOut = 0.0;
    env->SetFloatArrayRegion(out, 0, 3, values);
    return out;
}

void nativeDestroy(JNIEnv* /*env*/, jclass /*clazz*/, jlong handle) {
    delete reinterpret_cast<Processor*>(handle);
}

const JNINativeMethod kMethods[] = {
    {"nativeCreate", "()J", reinterpret_cast<void*>(nativeCreate)},
    {"nativeProcess", "(J[S[S)I", reinterpret_cast<void*>(nativeProcess)},
    {"nativeStats", "(J)[F", reinterpret_cast<void*>(nativeStats)},
    {"nativeDestroy", "(J)V", reinterpret_cast<void*>(nativeDestroy)},
};

}  // namespace

extern "C" JNIEXPORT jint JNI_OnLoad(JavaVM* vm, void* /*reserved*/) {
    JNIEnv* env = nullptr;
    if (vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;
    jclass clazz = env->FindClass(KOTLIN_CLASS);
    if (clazz == nullptr) return JNI_ERR;
    if (env->RegisterNatives(clazz, kMethods, sizeof(kMethods) / sizeof(kMethods[0])) != JNI_OK) return JNI_ERR;
    return JNI_VERSION_1_6;
}
