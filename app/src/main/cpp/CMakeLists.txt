cmake_minimum_required(VERSION 3.22.1)
project(mobile_harness_native C CXX ASM)

if(NOT ANDROID_ABI STREQUAL "arm64-v8a")
    message(FATAL_ERROR "Mobile Harness currently supports only arm64-v8a")
endif()

set(PROJECT_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/../../../..")
set(PROOT_ROOT "${PROJECT_ROOT}/third_party/proot/src")
set(SHM_ROOT "${PROJECT_ROOT}/third_party/libandroid-shmem")
set(TALLOC_ROOT "${PROJECT_ROOT}/third_party/talloc")

add_library(pocketspawn SHARED pocket_spawn.c)

add_library(talloc SHARED "${TALLOC_ROOT}/talloc.c")
target_include_directories(talloc PUBLIC "${TALLOC_ROOT}")
target_compile_definitions(talloc PRIVATE
    _GNU_SOURCE
    __STDC_WANT_LIB_EXT1__=1
    TALLOC_BUILD_VERSION_MAJOR=2
    TALLOC_BUILD_VERSION_MINOR=4
    TALLOC_BUILD_VERSION_RELEASE=3
)
set_target_properties(talloc PROPERTIES OUTPUT_NAME talloc SOVERSION 2)

# android_shmem_wrap.c #includes shmem.c and rewrites its ashv_key_*
# registry-symlink path at runtime (PROOT_TMP_DIR/TMPDIR/...), so the
# library works for any applicationId (online + .gguf clone). _PATH_TMP
# below is only the legacy fallback candidate; see the wrapper for details.
add_library(android-shmem SHARED android_shmem_wrap.c)
target_include_directories(android-shmem PUBLIC "${SHM_ROOT}")
target_compile_definitions(android-shmem PRIVATE _PATH_TMP="/data/data/com.jarves.mh/cache/")
target_link_libraries(android-shmem PRIVATE log android)

set(PROOT_SOURCES
    cli/cli.c cli/proot.c cli/note.c
    execve/enter.c execve/exit.c execve/shebang.c execve/elf.c
    execve/ldso.c execve/auxv.c execve/aoxp.c
    path/binding.c path/glue.c path/canon.c path/f2fs-bug.c
    path/path.c path/proc.c path/temp.c
    syscall/seccomp.c syscall/syscall.c syscall/chain.c syscall/enter.c
    syscall/exit.c syscall/sysnum.c syscall/socket.c syscall/heap.c
    syscall/rlimit.c syscall/pipe_shadow.c
    tracee/tracee.c tracee/mem.c tracee/reg.c tracee/event.c
    tracee/seccomp.c tracee/statx.c
    ptrace/ptrace.c ptrace/user.c ptrace/wait.c
    extension/extension.c extension/ashmem_memfd/ashmem_memfd.c
    extension/kompat/kompat.c
    extension/fake_id0/chown.c extension/fake_id0/chroot.c
    extension/fake_id0/getsockopt.c extension/fake_id0/sendmsg.c
    extension/fake_id0/socket.c extension/fake_id0/open.c
    extension/fake_id0/unlink.c extension/fake_id0/rename.c
    extension/fake_id0/chmod.c extension/fake_id0/utimensat.c
    extension/fake_id0/access.c extension/fake_id0/exec.c
    extension/fake_id0/link.c extension/fake_id0/symlink.c
    extension/fake_id0/mk.c extension/fake_id0/stat.c
    extension/fake_id0/helper_functions.c extension/fake_id0/fake_id0.c
    extension/hidden_files/hidden_files.c extension/mountinfo/mountinfo.c
    extension/port_switch/port_switch.c extension/sysvipc/sysvipc.c
    extension/sysvipc/sysvipc_msg.c extension/sysvipc/sysvipc_sem.c
    extension/sysvipc/sysvipc_shm.c extension/link2symlink/link2symlink.c
    extension/fix_symlink_size/fix_symlink_size.c
)
list(TRANSFORM PROOT_SOURCES PREPEND "${PROOT_ROOT}/")

file(WRITE "${CMAKE_CURRENT_BINARY_DIR}/build.h" [=[
#ifndef BUILD_H
#define BUILD_H
#define VERSION "5.1.107.91"
#define HAVE_PROCESS_VM 1
#define HAVE_SECCOMP_FILTER 1
#endif
]=])

add_executable(prootloader
    "${PROOT_ROOT}/loader/loader.c"
    "${PROOT_ROOT}/loader/assembly.S"
)
target_include_directories(prootloader PRIVATE "${PROOT_ROOT}")
target_compile_options(prootloader PRIVATE -fPIC -ffreestanding)
target_link_options(prootloader PRIVATE
    -static -nostdlib
    "-Wl,--build-id=none,--rosegment,-Ttext=0x2000000000,-z,noexecstack,-u,pokedata_workaround"
)
set_target_properties(prootloader PROPERTIES OUTPUT_NAME "prootloader-bin" SUFFIX "")

add_custom_command(
    OUTPUT "${CMAKE_CURRENT_BINARY_DIR}/loader-info.c"
    COMMAND "${CMAKE_COMMAND}"
        "-DREADELF=${CMAKE_READELF}"
        "-DLOADER=$<TARGET_FILE:prootloader>"
        "-DOUTPUT=${CMAKE_CURRENT_BINARY_DIR}/loader-info.c"
        -P "${CMAKE_CURRENT_SOURCE_DIR}/GenerateLoaderInfo.cmake"
    DEPENDS prootloader "${CMAKE_CURRENT_SOURCE_DIR}/GenerateLoaderInfo.cmake"
    VERBATIM
)

add_executable(proot ${PROOT_SOURCES} "${CMAKE_CURRENT_BINARY_DIR}/loader-info.c")
target_include_directories(proot PRIVATE
    "${PROOT_ROOT}"
    "${CMAKE_CURRENT_BINARY_DIR}"
    "${TALLOC_ROOT}"
    "${SHM_ROOT}"
)
target_compile_definitions(proot PRIVATE
    _FILE_OFFSET_BITS=64
    _GNU_SOURCE
    ARG_MAX=131072
    WITH_LIBANDROID_SHMEM
    PROOT_UNBUNDLE_LOADER="."
)
target_compile_options(proot PRIVATE
    -Wall -Wextra -O2
    "SHELL:-include string.h"
    "SHELL:-include ${SHM_ROOT}/shm.h"
)
target_link_options(proot PRIVATE "-Wl,-z,noexecstack")
target_link_libraries(proot PRIVATE talloc android-shmem)
set_target_properties(proot PROPERTIES OUTPUT_NAME "proot-bin" SUFFIX "")

# AGP packages shared-library targets but not executable targets. Each carrier
# advertises the APK entry, then is replaced by the real executable after link.
add_library(proot-carrier SHARED executable_carrier.c)
set_target_properties(proot-carrier PROPERTIES OUTPUT_NAME proot)
add_dependencies(proot-carrier proot)
add_custom_command(TARGET proot-carrier POST_BUILD
    COMMAND "${CMAKE_COMMAND}" -E copy "$<TARGET_FILE:proot>" "$<TARGET_FILE:proot-carrier>"
)

add_library(prootloader-carrier SHARED executable_carrier.c)
set_target_properties(prootloader-carrier PROPERTIES OUTPUT_NAME prootloader)
add_dependencies(prootloader-carrier prootloader)
add_custom_command(TARGET prootloader-carrier POST_BUILD
    COMMAND "${CMAKE_COMMAND}" -E copy "$<TARGET_FILE:prootloader>" "$<TARGET_FILE:prootloader-carrier>"
)

# The loader is copied verbatim into libprootloader.so, so it needs the same
# flexible-page-size alignment as the shared-library carrier targets.
foreach(target pocketspawn talloc android-shmem prootloader proot proot-carrier prootloader-carrier)
    target_link_options(${target} PRIVATE "-Wl,-z,max-page-size=16384")
endforeach()

# --- llama.cpp: local GGUF inference (libshellverse_llama.so) -----------------
# Pinned submodule: third_party/llama.cpp at tag v1.2.0. llama + ggml are
# linked statically into the single JNI shared library; no extra .so files
# are packaged and no libomp is required at runtime.
set(LLAMA_ROOT "${PROJECT_ROOT}/third_party/llama.cpp")
if(NOT EXISTS "${LLAMA_ROOT}/CMakeLists.txt")
    message(FATAL_ERROR
        "llama.cpp submodule is not checked out. Run: "
        "git submodule update --init third_party/llama.cpp")
endif()

set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TOOLS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_SERVER OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_APP OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_COMMON OFF CACHE BOOL "" FORCE)
set(LLAMA_OPENSSL OFF CACHE BOOL "" FORCE)
# LLAMA_CURL is a deprecated no-op in v1.2.0; kept explicit so a future pin
# bump cannot silently pull curl in.
set(LLAMA_CURL OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
set(GGML_BACKEND_DL OFF CACHE BOOL "" FORCE)
set(GGML_LLAMAFILE OFF CACHE BOOL "" FORCE)
set(GGML_CPU_ARM_ARCH "armv8.2-a+dotprod+fp16" CACHE STRING "" FORCE)
# armv8.2-a+dotprod+fp16 enables the dotprod kernels that make quantized
# inference noticeably faster on modern phones. Devices without dotprod
# (Cortex-A53/A72/A73 class) must never execute this code: LocalGgufBridge
# checks /proc/cpuinfo for asimddp before the first native call and refuses
# with a message instead of SIGILL.

# Static llama/ggml archives are linked into a shared library, so they must
# be position-independent. The NDK clang defaults to PIC, but do not rely
# on it.
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

# EXCLUDE_FROM_ALL: AGP builds the ALL target, so only the llama/ggml
# libraries shellverse_llama actually links get compiled (llama.cpp's
# vendor/ helpers and anything else stay out of the build).
add_subdirectory("${LLAMA_ROOT}" "${CMAKE_CURRENT_BINARY_DIR}/llama.cpp" EXCLUDE_FROM_ALL)

add_library(shellverse_llama SHARED llama_jni.cpp)
target_compile_features(shellverse_llama PRIVATE cxx_std_17)
target_link_libraries(shellverse_llama PRIVATE llama log android)
# Keep llama/ggml symbols out of the dynamic symbol table; only the JNI
# entry points (in llama_jni.cpp itself) stay exported.
target_link_options(shellverse_llama PRIVATE
    "-Wl,--exclude-libs,ALL"
    "-Wl,-z,max-page-size=16384")
