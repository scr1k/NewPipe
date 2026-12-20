# SPDX-FileCopyrightText: 2026 NewPipe contributors <https://newpipe.net>
# SPDX-License-Identifier: GPL-3.0-or-later
#
# On-device subtitle translation: thin JNI wrapper around the vendored llama.cpp
# (MIT, v1.2.0, commit 7b923e60af99239b876f33c192b736623ab573cf, see llama.cpp/).
#
# Single output: libllama_jni.so (llama + ggml linked statically, C++ static STL).
# Target ABIs: arm64-v8a (release) and x86_64 (debug / emulator) - abiFilters are
# set from app/build.gradle.kts.
#
# 16 KB page sizes (Android 15+): Gradle passes
#   -DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON
# and this file also adds explicit linker flags below, so every PT_LOAD segment of
# libllama_jni.so is 16 KB aligned (verify with llvm-readelf -l: Align 0x4000).

cmake_minimum_required(VERSION 3.22...4.4)
project(newpipe_llama_jni C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

# AGP passes CMAKE_BUILD_TYPE=Debug for the debug variant. An -O0 llama.cpp is roughly an order
# of magnitude slower, which makes emulator smoke tests (and debug installs) impractically slow.
# Compile the native library optimised in debug builds as well, keeping debug info.
if(CMAKE_BUILD_TYPE STREQUAL "Debug")
    set(CMAKE_C_FLAGS_DEBUG "-O2 -g")
    set(CMAKE_CXX_FLAGS_DEBUG "-O2 -g")
endif()

# --- llama.cpp: CPU-only, static libraries, no tools/examples/tests/server ----
set(BUILD_SHARED_LIBS       OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_COMMON      OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TESTS       OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TOOLS       OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_EXAMPLES    OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_SERVER      OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_APP         OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_MTMD        OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_IS_DEV      OFF CACHE BOOL "" FORCE)
set(LLAMA_OPENSSL           OFF CACHE BOOL "" FORCE)
set(LLAMA_ALL_WARNINGS      OFF CACHE BOOL "" FORCE)
set(GGML_ALL_WARNINGS       OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE             OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP             OFF CACHE BOOL "" FORCE)
set(GGML_BACKEND_DL         OFF CACHE BOOL "" FORCE)
set(GGML_CCACHE             OFF CACHE BOOL "" FORCE)
set(GGML_BUILD_TESTS        OFF CACHE BOOL "" FORCE)
set(GGML_BUILD_EXAMPLES     OFF CACHE BOOL "" FORCE)
set(GGML_RPC                OFF CACHE BOOL "" FORCE)

add_subdirectory(llama.cpp)

# --- thin JNI bridge ----------------------------------------------------------
add_library(llama_jni SHARED llama_jni.cpp)

target_include_directories(llama_jni PRIVATE llama.cpp/include)

# `llama` is a static archive; ggml / ggml-base / ggml-cpu are pulled in through
# its PUBLIC link interface. All of them end up inside libllama_jni.so.
target_link_libraries(llama_jni PRIVATE llama log)

target_compile_definitions(llama_jni PRIVATE
        NP_LLAMA_VERSION="v1.2.0"
        NP_LLAMA_COMMIT="7b923e60af99239b876f33c192b736623ab573cf")

target_compile_options(llama_jni PRIVATE
        -Wall -Wextra -Wno-unused-parameter -Wno-deprecated-declarations)

# Android 15+ 16 KB page size compatibility (NDK r28+). NDK's own
# ANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON removes the legacy 4 KB max-page-size
# flag; the explicit flags below make the 16 KB alignment unconditional.
target_link_options(llama_jni PRIVATE
        "-Wl,-z,max-page-size=16384"
        "-Wl,-z,common-page-size=16384")
