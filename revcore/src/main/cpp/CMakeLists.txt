cmake_minimum_required(VERSION 3.22.1)
project(revbackup_native LANGUAGES C)

set(CMAKE_C_STANDARD 11)
set(CMAKE_C_FLAGS "${CMAKE_C_FLAGS} -O2 -fvisibility=hidden -Wall -Wno-unused-function")

set(TP_DIR "${CMAKE_CURRENT_SOURCE_DIR}/third_party")

# --- zstd (multi-threaded) ---
set(ZSTD_DIR "${TP_DIR}/zstd/lib")
file(GLOB ZSTD_COMMON_SRCS "${ZSTD_DIR}/common/*.c")
file(GLOB ZSTD_COMPRESS_SRCS "${ZSTD_DIR}/compress/*.c")
file(GLOB ZSTD_DECOMPRESS_SRCS "${ZSTD_DIR}/decompress/*.c")

# --- libaegis (AEGIS-256 only for small APK size) ---
set(AEGIS_DIR "${TP_DIR}/libaegis/src")
set(AEGIS_SRCS
    "${AEGIS_DIR}/aegis256/aegis256.c"
    "${AEGIS_DIR}/aegis256/aegis256_soft.c"
    "${AEGIS_DIR}/aegis256/aegis256_neon_aes.c"
    "${AEGIS_DIR}/common/common.c"
    "${AEGIS_DIR}/common/cpu.c"
    "${AEGIS_DIR}/common/keccak.c"
    "${AEGIS_DIR}/common/softaes.c"
)

# --- phc-winner-argon2 (reference portable C for both arm64-v8a & armeabi-v7a) ---
set(ARGON2_DIR "${TP_DIR}/argon2")
set(ARGON2_SRCS
    "${ARGON2_DIR}/src/argon2.c"
    "${ARGON2_DIR}/src/core.c"
    "${ARGON2_DIR}/src/encoding.c"
    "${ARGON2_DIR}/src/thread.c"
    "${ARGON2_DIR}/src/ref.c"
    "${ARGON2_DIR}/src/blake2/blake2b.c"
)

add_library(revbackup_native SHARED
    sba_crypto.c
    sba_tar_fd.c
    revbackup_native_jni.c
    ${ZSTD_COMMON_SRCS}
    ${ZSTD_COMPRESS_SRCS}
    ${ZSTD_DECOMPRESS_SRCS}
    ${AEGIS_SRCS}
    ${ARGON2_SRCS}
)

target_include_directories(revbackup_native PRIVATE
    "${CMAKE_CURRENT_SOURCE_DIR}"
    "${ZSTD_DIR}"
    "${ZSTD_DIR}/common"
    "${AEGIS_DIR}/include"
    "${AEGIS_DIR}/common"
    "${AEGIS_DIR}/aegis256"
    "${ARGON2_DIR}/include"
    "${ARGON2_DIR}/src"
)

target_compile_definitions(revbackup_native PRIVATE
    ZSTD_MULTITHREAD=1
    ARGON2_NO_THREADS=0
    _GNU_SOURCE=1
)

if(ANDROID_ABI STREQUAL "arm64-v8a")
    target_compile_options(revbackup_native PRIVATE -march=armv8-a+crypto)
endif()

find_library(log-lib log)
target_link_libraries(revbackup_native
    ${log-lib}
    m
)
