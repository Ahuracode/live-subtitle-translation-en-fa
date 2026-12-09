# Live captions JNI bridges. Each Rust static library (tinyasr, tinylid) gets its own shared
# library: both carry a Rust runtime, and linking two Rust staticlibs into one .so clashes.
cmake_minimum_required(VERSION 3.22.1)
project(livecaptions C CXX)

# Built by core/livecaptions/native/build-rust-libs.sh into <dir>/<ABI>/lib*.a
set(TINY_LIBS_DIR "" CACHE PATH "Directory with <ABI>/libtinyasr.a and <ABI>/libtinylid.a")
set(TINY_INCLUDE_DIR "" CACHE PATH "Directory with tinyasr.h and tinylid.h")
if(NOT TINY_ABI)
  set(TINY_ABI ${ANDROID_ABI})
endif()

add_library(tinyasr_static STATIC IMPORTED)
set_target_properties(tinyasr_static PROPERTIES IMPORTED_LOCATION ${TINY_LIBS_DIR}/${TINY_ABI}/libtinyasr.a)
add_library(tinylid_static STATIC IMPORTED)
set_target_properties(tinylid_static PROPERTIES IMPORTED_LOCATION ${TINY_LIBS_DIR}/${TINY_ABI}/libtinylid.a)

set(COMMON_FLAGS -Wall -Wextra -fvisibility=hidden)

add_library(livecaptions_asr SHARED tinyasr_jni.cpp jni_util.h)
target_include_directories(livecaptions_asr PRIVATE ${TINY_INCLUDE_DIR})
target_compile_options(livecaptions_asr PRIVATE ${COMMON_FLAGS})
target_link_libraries(livecaptions_asr PRIVATE tinyasr_static)
target_link_options(livecaptions_asr PRIVATE -Wl,--exclude-libs,ALL -Wl,--gc-sections)

add_library(livecaptions_lid SHARED tinylid_jni.cpp jni_util.h)
target_include_directories(livecaptions_lid PRIVATE ${TINY_INCLUDE_DIR})
target_compile_options(livecaptions_lid PRIVATE ${COMMON_FLAGS})
target_link_libraries(livecaptions_lid PRIVATE tinylid_static)
target_link_options(livecaptions_lid PRIVATE -Wl,--exclude-libs,ALL -Wl,--gc-sections)

if(ANDROID)
  find_library(log-lib log)
  target_link_libraries(livecaptions_asr PRIVATE ${log-lib} dl m)
  target_link_libraries(livecaptions_lid PRIVATE ${log-lib} dl m)
  # 16 KB page size support (Android 15+ devices)
  target_link_options(livecaptions_asr PRIVATE -Wl,-z,max-page-size=16384)
  target_link_options(livecaptions_lid PRIVATE -Wl,-z,max-page-size=16384)
else()
  # host build (JVM tests): jni.h comes from the JDK (set JAVA_HOME if CMake does not find it)
  find_package(JNI REQUIRED)
  target_include_directories(livecaptions_asr PRIVATE ${JNI_INCLUDE_DIRS})
  target_include_directories(livecaptions_lid PRIVATE ${JNI_INCLUDE_DIRS})
  target_link_libraries(livecaptions_asr PRIVATE pthread dl m)
  target_link_libraries(livecaptions_lid PRIVATE pthread dl m)
endif()
