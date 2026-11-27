cmake_minimum_required(VERSION 3.22)
project(runtime_benchmark_native LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

set(QNN_HEADERS_ROOT "${CMAKE_CURRENT_LIST_DIR}/include")
if (NOT EXISTS "${QNN_HEADERS_ROOT}/QNN/QnnInterface.h")
    message(FATAL_ERROR "Bundled QNN headers not found under ${QNN_HEADERS_ROOT}/QNN")
endif()

add_library(qnn_direct SHARED qnn_direct_jni.cpp)
target_include_directories(qnn_direct PRIVATE "${QNN_HEADERS_ROOT}" "${QNN_HEADERS_ROOT}/QNN")
target_compile_options(qnn_direct PRIVATE -Wall -Wextra -Werror=return-type)
find_library(log-lib log REQUIRED)
find_library(dl-lib dl REQUIRED)
target_link_libraries(qnn_direct PRIVATE ${log-lib} ${dl-lib})

set(BUILD_CXXLIBS OFF CACHE BOOL "" FORCE)
set(BUILD_PROGRAMS OFF CACHE BOOL "" FORCE)
set(BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(BUILD_TESTING OFF CACHE BOOL "" FORCE)
set(BUILD_DOCS OFF CACHE BOOL "" FORCE)
set(BUILD_UTILS OFF CACHE BOOL "" FORCE)
set(WITH_OGG OFF CACHE BOOL "" FORCE)
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(ENABLE_MULTITHREADING OFF CACHE BOOL "" FORCE)
set(INSTALL_MANPAGES OFF CACHE BOOL "" FORCE)
set(INSTALL_PKGCONFIG_MODULES OFF CACHE BOOL "" FORCE)
set(INSTALL_CMAKE_CONFIG_MODULE OFF CACHE BOOL "" FORCE)
add_subdirectory(third_party/flac-1.5.0 flac-build EXCLUDE_FROM_ALL)

set(LAME_ROOT "${CMAKE_CURRENT_LIST_DIR}/third_party/lame-4.0")
set(LAME_SOURCES
    "${LAME_ROOT}/libmp3lame/VbrTag.c"
    "${LAME_ROOT}/libmp3lame/bitstream.c"
    "${LAME_ROOT}/libmp3lame/encoder.c"
    "${LAME_ROOT}/libmp3lame/fft.c"
    "${LAME_ROOT}/libmp3lame/gain_analysis.c"
    "${LAME_ROOT}/libmp3lame/id3tag.c"
    "${LAME_ROOT}/libmp3lame/lame.c"
    "${LAME_ROOT}/libmp3lame/newmdct.c"
    "${LAME_ROOT}/libmp3lame/presets.c"
    "${LAME_ROOT}/libmp3lame/psymodel.c"
    "${LAME_ROOT}/libmp3lame/quantize.c"
    "${LAME_ROOT}/libmp3lame/quantize_pvt.c"
    "${LAME_ROOT}/libmp3lame/reservoir.c"
    "${LAME_ROOT}/libmp3lame/set_get.c"
    "${LAME_ROOT}/libmp3lame/tables.c"
    "${LAME_ROOT}/libmp3lame/takehiro.c"
    "${LAME_ROOT}/libmp3lame/util.c"
    "${LAME_ROOT}/libmp3lame/vbrquantize.c"
    "${LAME_ROOT}/libmp3lame/version.c"
)
add_library(audio_codecs SHARED mp3_writer_jni.cpp flac_writer_jni.cpp ${LAME_SOURCES})
target_compile_definitions(audio_codecs PRIVATE HAVE_CONFIG_H=1)
target_include_directories(audio_codecs PRIVATE
    "${LAME_ROOT}/android"
    "${LAME_ROOT}/include"
    "${LAME_ROOT}/libmp3lame")
target_link_libraries(audio_codecs PRIVATE FLAC m)
