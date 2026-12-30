# Standalone entry point for building libhapaneld_apm.so outside Gradle. The app packages the stripped
# result from app/src/main/jniLibs; see tools/voiceprocessing/build-prebuilt.sh.
cmake_minimum_required(VERSION 3.22.1)
project(hapaneld_apm_prebuilt C CXX)
add_subdirectory("${CMAKE_CURRENT_SOURCE_DIR}/../../../app/src/main/cpp/voiceprocessing" voiceprocessing)

# Build ID from the recorded source digest rather than the linker's content hash, which also covers
# symbol-table entries naming the build directory; see tools/wakeword/prebuilt/CMakeLists.txt.
string(LENGTH "${APM_BUILD_ID}" APM_BUILD_ID_LENGTH)
if(NOT APM_BUILD_ID MATCHES "^[0-9a-f]+$" OR NOT APM_BUILD_ID_LENGTH EQUAL 40)
    message(FATAL_ERROR "APM_BUILD_ID must be 40 lowercase hex digits")
endif()
target_link_options(hapaneld_apm PRIVATE "-Wl,--build-id=0x${APM_BUILD_ID}")
