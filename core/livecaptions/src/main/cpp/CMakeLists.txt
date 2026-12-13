# Live captions JNI bridges. The tinyasr Rust static library gets its own shared library (a Rust
# staticlib carries a Rust runtime and must not be linked twice into one .so).
#
# Optional: LIVECAPTIONS_CT2=ON adds livecaptions_ct2, the CTranslate2 translator bridge, linked
# against a CTranslate2 + SentencePiece build for Android (see native/build-ctranslate2-android.sh
# and docs/LIVE_CAPTIONS_LATENCY.md). Off by default; the default build does not need CTranslate2.
cmake_minimum_required(VERSION 3.22.1)
project(livecaptions C CXX)

# Built by core/livecaptions/native/build-rust-libs.sh into <dir>/<ABI>/lib*.a
set(TINY_LIBS_DIR "" CACHE PATH "Directory with <ABI>/libtinyasr.a")
set(TINY_INCLUDE_DIR "" CACHE PATH "Directory with tinyasr.h")
option(LIVECAPTIONS_CT2 "Build the optional CTranslate2 translator bridge" OFF)
set(CT2_ROOT "" CACHE PATH "Directory with <ABI>/include and <ABI>/lib of CTranslate2 + SentencePiece")
option(CT2_OPENMP "CTranslate2 was built with OPENMP_RUNTIME=COMP (link the NDK's libomp)" ON)
if(NOT TINY_ABI)
  set(TINY_ABI ${ANDROID_ABI})
endif()

add_library(tinyasr_static STATIC IMPORTED)
set_target_properties(tinyasr_static PROPERTIES IMPORTED_LOCATION ${TINY_LIBS_DIR}/${TINY_ABI}/libtinyasr.a)

set(COMMON_FLAGS -Wall -Wextra -fvisibility=hidden)

add_library(livecaptions_asr SHARED tinyasr_jni.cpp jni_util.h)
target_include_directories(livecaptions_asr PRIVATE ${TINY_INCLUDE_DIR})
target_compile_options(livecaptions_asr PRIVATE ${COMMON_FLAGS})
target_link_libraries(livecaptions_asr PRIVATE tinyasr_static)
target_link_options(livecaptions_asr PRIVATE -Wl,--exclude-libs,ALL -Wl,--gc-sections)

if(ANDROID)
  find_library(log-lib log)
  target_link_libraries(livecaptions_asr PRIVATE ${log-lib} dl m)
  # 16 KB page size support (Android 15+ devices)
  target_link_options(livecaptions_asr PRIVATE -Wl,-z,max-page-size=16384)
else()
  # host build (JVM tests): jni.h comes from the JDK (set JAVA_HOME if CMake does not find it)
  find_package(JNI REQUIRED)
  target_include_directories(livecaptions_asr PRIVATE ${JNI_INCLUDE_DIRS})
  target_link_libraries(livecaptions_asr PRIVATE pthread dl m)
endif()

set(CT2_DIR "${CT2_ROOT}/${TINY_ABI}")
if(LIVECAPTIONS_CT2 AND NOT EXISTS "${CT2_DIR}/include/ctranslate2/translator.h")
  # only arm64-v8a is built by native/build-ctranslate2-android.sh; other ABIs go without it
  message(WARNING "CTranslate2 not found in ${CT2_DIR}: livecaptions_ct2 is not built for ${TINY_ABI}")
  set(LIVECAPTIONS_CT2 OFF)
endif()

if(LIVECAPTIONS_CT2)
  # static CTranslate2 + its static dependencies (ruy, cpu_features, ...) + SentencePiece, as
  # installed by native/build-ctranslate2-android.sh; linked as a group so their order is free
  if(NOT EXISTS "${CT2_DIR}/lib/libctranslate2.a")
    message(FATAL_ERROR "${CT2_DIR}/lib/libctranslate2.a not found")
  endif()
  file(GLOB CT2_STATIC_LIBS ${CT2_DIR}/lib/*.a)
  list(FILTER CT2_STATIC_LIBS EXCLUDE REGEX "sentencepiece_train")

  add_library(livecaptions_ct2 SHARED ctranslate2_jni.cpp jni_util.h)
  target_include_directories(livecaptions_ct2 PRIVATE ${CT2_DIR}/include)
  target_compile_features(livecaptions_ct2 PRIVATE cxx_std_17)
  target_compile_options(livecaptions_ct2 PRIVATE ${COMMON_FLAGS} -fexceptions -frtti)
  target_link_libraries(livecaptions_ct2 PRIVATE -Wl,--start-group ${CT2_STATIC_LIBS} -Wl,--end-group)
  target_link_options(livecaptions_ct2 PRIVATE -Wl,--exclude-libs,ALL -Wl,--gc-sections)
  if(ANDROID)
    target_link_libraries(livecaptions_ct2 PRIVATE ${log-lib} dl m)
    target_link_options(livecaptions_ct2 PRIVATE -Wl,-z,max-page-size=16384)
    # CTranslate2 built with OPENMP_RUNTIME=COMP uses the NDK's libomp (linked statically)
    if(CT2_OPENMP)
      target_link_options(livecaptions_ct2 PRIVATE -fopenmp -static-openmp)
    endif()
  else()
    target_include_directories(livecaptions_ct2 PRIVATE ${JNI_INCLUDE_DIRS})
    target_link_libraries(livecaptions_ct2 PRIVATE pthread dl m)
  endif()
endif()

# VoxNexus-sherpa-mnn bridge (VoxNexus-ASR-en-24M on MNN). The prebuilt libMNN.so and
# libsherpa-mnn-c-api.so are packaged from native/prebuilt/jniLibs (fetch-prebuilt-asr.sh).
set(VOX_SDK_DIR "" CACHE PATH "VoxNexus-sherpa-mnn SDK (include/)")
set(VOX_LIBS_DIR "" CACHE PATH "Directory with libMNN.so and libsherpa-mnn-c-api.so for this ABI")
if(VOX_SDK_DIR AND VOX_LIBS_DIR AND EXISTS "${VOX_LIBS_DIR}/libsherpa-mnn-c-api.so")
  add_library(vox_mnn SHARED IMPORTED)
  set_target_properties(vox_mnn PROPERTIES IMPORTED_LOCATION ${VOX_LIBS_DIR}/libMNN.so)
  add_library(vox_sherpa_mnn SHARED IMPORTED)
  set_target_properties(vox_sherpa_mnn PROPERTIES IMPORTED_LOCATION ${VOX_LIBS_DIR}/libsherpa-mnn-c-api.so)
  add_library(livecaptions_vox SHARED voxnexus_mnn_jni.cpp jni_util.h)
  target_include_directories(livecaptions_vox PRIVATE ${VOX_SDK_DIR}/include)
  target_compile_options(livecaptions_vox PRIVATE ${COMMON_FLAGS})
  target_link_libraries(livecaptions_vox PRIVATE vox_sherpa_mnn vox_mnn)
  if(ANDROID)
    target_link_libraries(livecaptions_vox PRIVATE ${log-lib})
    target_link_options(livecaptions_vox PRIVATE -Wl,-z,max-page-size=16384)
  else()
    target_include_directories(livecaptions_vox PRIVATE ${JNI_INCLUDE_DIRS})
  endif()
endif()
