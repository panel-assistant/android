# libhapaneld_apm.so — the WebRTC audio processing module (echo cancellation, noise suppression, gain)
# over the shared microphone. Loaded by audio/NativeVoiceProcessing.kt via System.loadLibrary("hapaneld_apm").
#
# Built only through tools/voiceprocessing/build-prebuilt.sh; the stripped result is committed under
# app/src/main/jniLibs/. Every source under third_party/ is a vendored, pinned subset (THIRD_PARTY.md,
# tools/voiceprocessing/vendor-upstream.sh); nothing is fetched at build time. sources.txt names the
# translation units, so the vendoring script and this file read one list.

set(APM_THIRD_PARTY "${CMAKE_CURRENT_SOURCE_DIR}/third_party")
set(APM_WEBRTC "${APM_THIRD_PARTY}/webrtc-audio-processing")

if(CMAKE_SYSTEM_PROCESSOR MATCHES "^(aarch64|arm64)")
    set(APM_ARCH arm)
    set(APM_ARCH_DEFINES WEBRTC_ARCH_ARM64 WEBRTC_HAS_NEON)
    set(APM_ARCH_OPTIONS)
elseif(CMAKE_SYSTEM_PROCESSOR MATCHES "^arm")
    set(APM_ARCH arm)
    set(APM_ARCH_DEFINES WEBRTC_ARCH_ARM WEBRTC_ARCH_ARM_V7 WEBRTC_HAS_NEON)
    set(APM_ARCH_OPTIONS -mfpu=neon)
elseif(CMAKE_SYSTEM_PROCESSOR MATCHES "^x86_64")
    # Selected at run time by WebRTC's own CPU detection; only the *_avx2 units are built with AVX2.
    set(APM_ARCH x86)
    set(APM_ARCH_DEFINES WEBRTC_ENABLE_AVX2)
    set(APM_ARCH_OPTIONS)
else()
    message(FATAL_ERROR "libhapaneld_apm.so has no source set for ${CMAKE_SYSTEM_PROCESSOR}")
endif()

file(STRINGS "${CMAKE_CURRENT_SOURCE_DIR}/sources.txt" APM_SOURCE_LINES REGEX "^(all|arm|x86) ")
set(APM_SOURCES)
foreach(line IN LISTS APM_SOURCE_LINES)
    string(REGEX MATCH "^([a-z0-9]+) (.+)$" _ "${line}")
    if(CMAKE_MATCH_1 STREQUAL "all" OR CMAKE_MATCH_1 STREQUAL APM_ARCH)
        list(APPEND APM_SOURCES "${APM_THIRD_PARTY}/${CMAKE_MATCH_2}")
    endif()
endforeach()

add_library(hapaneld_apm SHARED VoiceProcessing_jni.cpp ${APM_SOURCES})
target_include_directories(hapaneld_apm PRIVATE
    ${APM_WEBRTC}
    ${APM_WEBRTC}/webrtc
    ${APM_THIRD_PARTY}/abseil-cpp
)
target_compile_definitions(hapaneld_apm PRIVATE
    NDEBUG WEBRTC_ANDROID WEBRTC_LINUX WEBRTC_POSIX WEBRTC_APM_DEBUG_DUMP=0 WEBRTC_LIBRARY_IMPL
    ${APM_ARCH_DEFINES}
)
set_source_files_properties(${APM_SOURCES} PROPERTIES COMPILE_OPTIONS "-w")
set_source_files_properties(VoiceProcessing_jni.cpp PROPERTIES COMPILE_OPTIONS "-Wall;-Wextra")
foreach(source IN LISTS APM_SOURCES)
    if(source MATCHES "_avx2\\.cc$")
        set_source_files_properties(${source} PROPERTIES COMPILE_OPTIONS "-w;-mavx2;-mfma")
    endif()
endforeach()
target_compile_options(hapaneld_apm PRIVATE
    -O3 -ffunction-sections -fdata-sections -fvisibility=hidden -fvisibility-inlines-hidden ${APM_ARCH_OPTIONS}
)
set_property(TARGET hapaneld_apm PROPERTY CXX_STANDARD 17)
set_property(TARGET hapaneld_apm PROPERTY C_STANDARD 11)
# Same link shape as libhapaneld_mww.so: unused code dropped, static libc++ kept out of the export table so
# JNI_OnLoad is the only exported symbol, and 16 KB pages for Android 15+ arm64 devices.
target_link_libraries(hapaneld_apm PRIVATE log m)
target_link_options(hapaneld_apm PRIVATE -Wl,--gc-sections -Wl,--exclude-libs,ALL -Wl,-z,max-page-size=16384)
