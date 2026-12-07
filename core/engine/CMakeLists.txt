# =============================================================================
#  scribatic_core — the shared, platform-agnostic engine.
#
#  Built identically for both targets; only the toolchain file differs.
#    Android : $ANDROID_NDK/build/cmake/android.toolchain.cmake (arm64-v8a)
#    iOS     : -G Xcode -DCMAKE_SYSTEM_NAME=iOS (arm64 device + simulator)
#  Contains zero platform conditionals beyond SIMD dispatch.
# =============================================================================
cmake_minimum_required(VERSION 3.22.1)
project(scribatic_core LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

find_package(Threads REQUIRED)

add_library(scribatic_core STATIC
    src/AudioRingBuffer.cpp
    src/ComfortNoise.cpp
    src/ModelResidency.cpp
    src/EngineImpl.cpp
    src/LongPauses.cpp
    src/ModelCatalog.cpp
    src/NoteStore.cpp
    src/RecordingAudio.cpp
    src/SpeakerAttribution.cpp
    src/SpeakerDiarizer.cpp
    src/TranscriptFormat.cpp
)

target_include_directories(scribatic_core
    PUBLIC  ${CMAKE_CURRENT_SOURCE_DIR}/include
    PRIVATE ${CMAKE_CURRENT_SOURCE_DIR}/src
)

# Shared schema headers (SQLite-VSS DDL) live in a sibling module. The guard
# lets this CMakeLists configure standalone (host CI, `make build-core`) as well
# as from the Android app's CMakeLists, which adds the module itself.
if (NOT TARGET scribatic_database)
    add_subdirectory(${CMAKE_CURRENT_SOURCE_DIR}/../database
                     ${CMAKE_BINARY_DIR}/scribatic_database)
endif()
target_link_libraries(scribatic_core PUBLIC scribatic_database)
target_link_libraries(scribatic_core PRIVATE scribatic_sqlite Threads::Threads)

# --- Speaker diarization (sherpa-onnx, prebuilt) ----------------------------
# Optional by design. Without it the core compiles SpeakerDiarizer as a stub
# and canIdentifySpeakers() is false; transcription is unaffected. Staged by
# scripts/fetch_native_deps.sh. iOS links the framework from project.yml
# instead, because its Xcode target does not build through this file.
set(SCRIBATIC_SHERPA_DIR ${CMAKE_CURRENT_SOURCE_DIR}/vendor-bin/sherpa-onnx)
if (ANDROID)
    set(SCRIBATIC_SHERPA_LIB ${SCRIBATIC_SHERPA_DIR}/android/${ANDROID_ABI}/libsherpa-onnx-c-api.so)
elseif (APPLE AND NOT CMAKE_CROSSCOMPILING)
    set(SCRIBATIC_SHERPA_LIB ${SCRIBATIC_SHERPA_DIR}/host/lib/libsherpa-onnx-c-api.dylib)
elseif (NOT CMAKE_CROSSCOMPILING)
    set(SCRIBATIC_SHERPA_LIB ${SCRIBATIC_SHERPA_DIR}/host/lib/libsherpa-onnx-c-api.so)
endif()
if (DEFINED SCRIBATIC_SHERPA_LIB AND EXISTS ${SCRIBATIC_SHERPA_LIB}
        AND EXISTS ${SCRIBATIC_SHERPA_DIR}/include/sherpa-onnx/c-api/c-api.h)
    target_include_directories(scribatic_core PRIVATE ${SCRIBATIC_SHERPA_DIR}/include)
    target_link_libraries(scribatic_core PRIVATE ${SCRIBATIC_SHERPA_LIB})
    target_compile_definitions(scribatic_core PRIVATE SCRIBATIC_HAVE_SHERPA=1)
    message(STATUS "scribatic: speaker diarization enabled (${SCRIBATIC_SHERPA_LIB})")
else()
    message(STATUS "scribatic: sherpa-onnx not staged; speaker diarization disabled")
endif()

target_compile_options(scribatic_core PRIVATE
    -Wall -Wextra -Wpedantic
    # Exceptions stay ON. llama.cpp throws internally during model load and
    # catches at its own boundary; a -fno-exceptions frame anywhere in that call
    # chain turns a recoverable load failure into std::terminate. RTTI likewise
    # stays on because ggml-backend uses dynamic_cast in its dispatch path.
    -fexceptions
    -frtti
    -fvisibility=hidden        # only the module-mapped symbols are exported
)

target_compile_definitions(scribatic_core PUBLIC
    $<$<CONFIG:Release>:SCRIBATIC_RELEASE=1>
    $<$<CONFIG:Debug>:SCRIBATIC_DEBUG=1>
)

# --- Backend submodules --------------------------------------------------
# Vendored by `make setup-all`; guarded so the tree configures before fetch.
#
# ggml sizes each CPU thread's slice of its work buffer with CACHE_LINE_SIZE
# as its C code sees it (64), but its C++ ops index the slices with
# std::hardware_destructive_interference_size where the standard library has
# it: 128 on Apple Silicon. The last thread then writes past the buffer, which
# corrupted the heap at random during summaries and answers on iOS (found
# under AddressSanitizer; Android's library says 64, so it never showed).
# Undefining the predefines made libc++ before the Xcode 27.2 SDKs offer no
# interference size, so ggml's C++ fell back to 64 as its C does. Those SDKs'
# libc++ uses the macros unconditionally and fails to compile without them,
# so they are redefined to 64 instead: the same value either way. The
# undefine first keeps clang from warning about redefining a builtin macro.
add_compile_options($<$<COMPILE_LANGUAGE:CXX>:-U__GCC_DESTRUCTIVE_SIZE>
                    $<$<COMPILE_LANGUAGE:CXX>:-U__GCC_CONSTRUCTIVE_SIZE>
                    $<$<COMPILE_LANGUAGE:CXX>:-D__GCC_DESTRUCTIVE_SIZE=64>
                    $<$<COMPILE_LANGUAGE:CXX>:-D__GCC_CONSTRUCTIVE_SIZE=64>)

# ORDER IS LOAD-BEARING. Both backends vendor their own copy of ggml, and
# whichever is added first defines the `ggml` target for the whole build; the
# second one finds it already defined and compiles against those headers.
# llama.cpp tracks ggml far more closely than whisper.cpp does, so llama goes
# first. With whisper first, llama's sources compile against whisper's older
# ggml and fail on symbols it does not have yet (ggml_prec_set_acc).
if (EXISTS ${CMAKE_CURRENT_SOURCE_DIR}/vendor/llama.cpp/CMakeLists.txt)
    add_subdirectory(vendor/llama.cpp EXCLUDE_FROM_ALL)
    target_link_libraries(scribatic_core PRIVATE llama)
endif()

if (EXISTS ${CMAKE_CURRENT_SOURCE_DIR}/vendor/whisper.cpp/CMakeLists.txt)
    add_subdirectory(vendor/whisper.cpp EXCLUDE_FROM_ALL)
    target_link_libraries(scribatic_core PRIVATE whisper)
endif()

# --- Tests ----------------------------------------------------------------
# Host-only. Excluded from the Android/iOS builds by the cross-compile guard.
if (NOT CMAKE_CROSSCOMPILING)
    enable_testing()
    add_executable(scribatic_core_tests tests/RingBufferTests.cpp)
    add_executable(scribatic_transcription_tests tests/TranscriptionTests.cpp)
    add_executable(scribatic_store_tests tests/NoteStoreTests.cpp)
    add_executable(scribatic_speaker_tests tests/SpeakerTests.cpp)
    add_executable(scribatic_comfort_noise_tests tests/ComfortNoiseTests.cpp)
    add_executable(scribatic_long_pauses_tests tests/LongPausesTests.cpp)
    foreach(test_target scribatic_store_tests scribatic_speaker_tests)
        target_link_libraries(${test_target} PRIVATE scribatic_core scribatic_sqlite Threads::Threads)
        target_include_directories(${test_target} PRIVATE ${CMAKE_CURRENT_SOURCE_DIR}/src)
        add_test(NAME ${test_target} COMMAND ${test_target})
        set_tests_properties(${test_target} PROPERTIES
            ENVIRONMENT "SCRIBATIC_ROOT=${CMAKE_CURRENT_SOURCE_DIR}/../..")
    endforeach()
    target_link_libraries(scribatic_transcription_tests PRIVATE scribatic_core Threads::Threads)
    target_include_directories(scribatic_transcription_tests PRIVATE ${CMAKE_CURRENT_SOURCE_DIR}/src)
    # SCRIBATIC_ROOT lets the test find the uncommitted weights and the fixture
    # regardless of where the build tree sits.
    add_test(NAME scribatic_transcription_tests COMMAND scribatic_transcription_tests)
    set_tests_properties(scribatic_transcription_tests PROPERTIES
        ENVIRONMENT "SCRIBATIC_ROOT=${CMAKE_CURRENT_SOURCE_DIR}/../..")
    target_link_libraries(scribatic_core_tests PRIVATE scribatic_core Threads::Threads)
    target_include_directories(scribatic_core_tests PRIVATE ${CMAKE_CURRENT_SOURCE_DIR}/src)
    add_test(NAME scribatic_core_tests COMMAND scribatic_core_tests)
    target_link_libraries(scribatic_comfort_noise_tests PRIVATE scribatic_core)
    target_include_directories(scribatic_comfort_noise_tests PRIVATE ${CMAKE_CURRENT_SOURCE_DIR}/src)
    add_test(NAME scribatic_comfort_noise_tests COMMAND scribatic_comfort_noise_tests)
    target_link_libraries(scribatic_long_pauses_tests PRIVATE scribatic_core)
    target_include_directories(scribatic_long_pauses_tests PRIVATE ${CMAKE_CURRENT_SOURCE_DIR}/src)
    add_test(NAME scribatic_long_pauses_tests COMMAND scribatic_long_pauses_tests)

    # Both suites assert with <cassert>, and a Release build defines NDEBUG,
    # which compiles every assert() to nothing. `make test-core` defaults to
    # Release, so without this the tests ran and reported success while
    # checking absolutely nothing. Undefining it keeps assertions live in every
    # configuration; these binaries are never shipped.
    foreach(test_target scribatic_core_tests scribatic_transcription_tests
                        scribatic_store_tests scribatic_speaker_tests
                        scribatic_comfort_noise_tests scribatic_long_pauses_tests)
        target_compile_options(${test_target} PRIVATE -UNDEBUG)
    endforeach()

    # Replays a recording through the pipeline stage by stage (tools/Replay.cpp).
    if (TARGET whisper)
        add_executable(scribatic_replay tools/Replay.cpp)
        target_link_libraries(scribatic_replay PRIVATE scribatic_core whisper Threads::Threads)
        target_include_directories(scribatic_replay PRIVATE ${CMAKE_CURRENT_SOURCE_DIR}/src)
    endif()
endif()

# --- Scribatic Pro ----------------------------------------------------------
# The paid features live in a private repository, cloned into pro/ at the
# root of this one (gitignored). Without it — any public checkout — the app
# builds and runs without them; nothing here depends on their being there.
set(SCRIBATIC_PRO_DIR ${CMAKE_CURRENT_SOURCE_DIR}/../../pro CACHE PATH "Private pro tree, if cloned")
option(SCRIBATIC_WITH_PRO "Build the pro tree in when it is present (OFF: free edition)" ON)
if (SCRIBATIC_WITH_PRO AND EXISTS ${SCRIBATIC_PRO_DIR}/core/CMakeLists.txt)
    add_subdirectory(${SCRIBATIC_PRO_DIR}/core ${CMAKE_BINARY_DIR}/scribatic_pro)
    message(STATUS "scribatic: pro features included from ${SCRIBATIC_PRO_DIR}")
endif()
