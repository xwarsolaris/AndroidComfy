cmake_minimum_required(VERSION 3.22.1)

project(sd_jni LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

if(ANDROID AND CMAKE_ANDROID_ARCH_ABI STREQUAL "arm64-v8a")
    set(SD_ARM64_OPT_FLAGS "-O3 -DNDEBUG -march=armv9-a+fp16+dotprod+i8mm+sve2")
    set(CMAKE_C_FLAGS "${CMAKE_C_FLAGS} ${SD_ARM64_OPT_FLAGS}")
    set(CMAKE_CXX_FLAGS "${CMAKE_CXX_FLAGS} ${SD_ARM64_OPT_FLAGS}")
    set(CMAKE_C_FLAGS_DEBUG "${SD_ARM64_OPT_FLAGS}" CACHE STRING "" FORCE)
    set(CMAKE_CXX_FLAGS_DEBUG "${SD_ARM64_OPT_FLAGS}" CACHE STRING "" FORCE)
    set(GGML_CPU_KLEIDIAI ON CACHE BOOL "" FORCE)
endif()

set(SD_VENDOR_DIR "${CMAKE_CURRENT_LIST_DIR}/vendor")
set(SD_UPSTREAM_DIR "${SD_VENDOR_DIR}/stable-diffusion.cpp")
set(SD_VULKAN_HEADERS_DIR "${SD_VENDOR_DIR}/Vulkan-Headers")
set(SD_SPIRV_HEADERS_DIR "${SD_VENDOR_DIR}/SPIRV-Headers")

# Build options for stable-diffusion.cpp (Vulkan-only static library)
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(SD_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(SD_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(SD_BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(SD_BUILD_SHARED_GGML_LIB OFF CACHE BOOL "" FORCE)
set(SD_WEBP OFF CACHE BOOL "" FORCE)
set(SD_WEBM OFF CACHE BOOL "" FORCE)
set(SD_OPENCL OFF CACHE BOOL "" FORCE)
set(SD_VULKAN ON CACHE BOOL "" FORCE)
set(GGML_VULKAN ON CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
set(GGML_CCACHE OFF CACHE BOOL "" FORCE)

# Locate modern shaderc glslc first (supports GL_EXT_integer_dot_product & bfloat16), else NDK glslc
get_filename_component(SD_REPO_ROOT "${CMAKE_CURRENT_LIST_DIR}/../../../.." ABSOLUTE)
set(_modern_glslc "${SD_REPO_ROOT}/tools/shaderc/bin/glslc.exe")
if(EXISTS "${_modern_glslc}")
    set(Vulkan_GLSLC_EXECUTABLE "${_modern_glslc}" CACHE FILEPATH "" FORCE)
elseif(DEFINED ANDROID_NDK)
    file(GLOB _ndk_glslc_candidates
        "${ANDROID_NDK}/shader-tools/*/glslc.exe"
        "${ANDROID_NDK}/shader-tools/*/glslc"
    )
    list(LENGTH _ndk_glslc_candidates _ndk_glslc_count)
    if(_ndk_glslc_count GREATER 0)
        list(GET _ndk_glslc_candidates 0 _ndk_glslc)
        set(Vulkan_GLSLC_EXECUTABLE "${_ndk_glslc}" CACHE FILEPATH "" FORCE)
    endif()
endif()

if(NOT Vulkan_GLSLC_EXECUTABLE)
    message(FATAL_ERROR "glslc not found in Android NDK shader-tools.")
endif()

# Provide vendored Vulkan-Headers & SPIRV-Headers to FindVulkan / find_package(SPIRV-Headers)
include_directories(SYSTEM "${SD_VULKAN_HEADERS_DIR}/include")
include_directories(SYSTEM "${SD_SPIRV_HEADERS_DIR}/include")
set(Vulkan_INCLUDE_DIR "${SD_VULKAN_HEADERS_DIR}/include" CACHE PATH "" FORCE)

set(_spirv_cfg_dir "${CMAKE_CURRENT_BINARY_DIR}/cmake/SPIRV-Headers")
file(MAKE_DIRECTORY "${_spirv_cfg_dir}")
file(WRITE "${_spirv_cfg_dir}/SPIRV-HeadersConfig.cmake"
    "if(NOT TARGET SPIRV-Headers::SPIRV-Headers)\n"
    "    add_library(SPIRV-Headers::SPIRV-Headers INTERFACE IMPORTED)\n"
    "    set_target_properties(SPIRV-Headers::SPIRV-Headers PROPERTIES\n"
    "        INTERFACE_INCLUDE_DIRECTORIES \"${SD_SPIRV_HEADERS_DIR}/include\"\n"
    "    )\n"
    "endif()\n"
)
list(APPEND CMAKE_PREFIX_PATH "${CMAKE_CURRENT_BINARY_DIR}/cmake")
set(SPIRV-Headers_DIR "${_spirv_cfg_dir}" CACHE PATH "" FORCE)
list(APPEND CMAKE_FIND_ROOT_PATH "${CMAKE_CURRENT_BINARY_DIR}/cmake")

# Copy stable-diffusion.cpp into build-local dir so upstream vendor stays clean
set(SD_LOCAL_SRC_DIR "${CMAKE_CURRENT_BINARY_DIR}/sd-src")
set(SD_LOCAL_BIN_DIR "${CMAKE_CURRENT_BINARY_DIR}/sd-build")
file(REMOVE_RECURSE "${SD_LOCAL_SRC_DIR}")
file(
    COPY "${SD_UPSTREAM_DIR}/"
    DESTINATION "${SD_LOCAL_SRC_DIR}"
    PATTERN ".git" EXCLUDE
    PATTERN "examples/server/frontend" EXCLUDE
    PATTERN "thirdparty/cutlass" EXCLUDE
)

# Patch 1: Quote empty glslc_error in ggml-vulkan/CMakeLists.txt
set(_ggml_vk_cmake "${SD_LOCAL_SRC_DIR}/ggml/src/ggml-vulkan/CMakeLists.txt")
if(EXISTS "${_ggml_vk_cmake}")
    file(READ "${_ggml_vk_cmake}" _vk_cmake_txt)
    string(
        REPLACE
        "if (\${glslc_error} MATCHES"
        "if (\"\${glslc_error}\" MATCHES"
        _vk_cmake_patched
        "${_vk_cmake_txt}"
    )
    if(NOT _vk_cmake_patched STREQUAL _vk_cmake_txt)
        file(WRITE "${_ggml_vk_cmake}" "${_vk_cmake_patched}")
    endif()
endif()

# Patch 2: Use dynamic dispatcher for vkGetPhysicalDeviceFeatures2 on Android API 29
set(_ggml_vk_cpp "${SD_LOCAL_SRC_DIR}/ggml/src/ggml-vulkan/ggml-vulkan.cpp")
if(EXISTS "${_ggml_vk_cpp}")
    file(READ "${_ggml_vk_cpp}" _vk_cpp_txt)
    string(
        REPLACE
        "vkGetPhysicalDeviceFeatures2("
        "VULKAN_HPP_DEFAULT_DISPATCHER.vkGetPhysicalDeviceFeatures2("
        _vk_cpp_patched
        "${_vk_cpp_txt}"
    )
    if(NOT _vk_cpp_patched STREQUAL _vk_cpp_txt)
        file(WRITE "${_ggml_vk_cpp}" "${_vk_cpp_patched}")
    endif()
endif()

# Provide a host compiler toolchain for ggml-vulkan's ExternalProject (vulkan-shaders-gen)
if(CMAKE_HOST_SYSTEM_NAME STREQUAL "Windows")
    file(GLOB _vs_cl_candidates
        "C:/Program Files/Microsoft Visual Studio/2022/*/VC/Tools/MSVC/*/bin/Hostx64/x64/cl.exe"
    )
    if(_vs_cl_candidates)
        list(SORT _vs_cl_candidates ORDER DESCENDING)
        list(GET _vs_cl_candidates 0 _host_cl)
        # Extract MSVC root and Windows SDK paths for cl.exe when invoked from Gradle
        get_filename_component(_cl_dir "${_host_cl}" DIRECTORY)
        get_filename_component(_msvc_ver_dir "${_cl_dir}/../../.." ABSOLUTE)
        file(GLOB _winsdk_inc_candidates "C:/Program Files (x86)/Windows Kits/10/Include/10.*")
        list(SORT _winsdk_inc_candidates ORDER DESCENDING)
        list(GET _winsdk_inc_candidates 0 _winsdk_inc)
        get_filename_component(_winsdk_ver "${_winsdk_inc}" NAME)
        set(_winsdk_lib "C:/Program Files (x86)/Windows Kits/10/Lib/${_winsdk_ver}")

        file(TO_CMAKE_PATH "${CMAKE_RUNTIME_OUTPUT_DIRECTORY}" _host_rt_out)
        file(TO_CMAKE_PATH "${CMAKE_MAKE_PROGRAM}" _host_ninja)
        set(_host_tc "${CMAKE_CURRENT_BINARY_DIR}/win-host-toolchain.cmake")
        file(WRITE "${_host_tc}"
            "set(CMAKE_SYSTEM_NAME Windows)\n"
            "set(CMAKE_MAKE_PROGRAM \"${_host_ninja}\" CACHE FILEPATH \"\" FORCE)\n"
            "set(CMAKE_C_COMPILER \"${_host_cl}\")\n"
            "set(CMAKE_CXX_COMPILER \"${_host_cl}\")\n"
            "set(CMAKE_LINKER \"${_cl_dir}/link.exe\")\n"
            "set(CMAKE_BUILD_TYPE Release)\n"
            "set(CMAKE_FIND_ROOT_PATH_MODE_PROGRAM NEVER)\n"
            "set(CMAKE_FIND_ROOT_PATH_MODE_LIBRARY NEVER)\n"
            "set(CMAKE_FIND_ROOT_PATH_MODE_INCLUDE NEVER)\n"
            "set(ENV{INCLUDE} \"${_msvc_ver_dir}/include;${_winsdk_inc}/ucrt;${_winsdk_inc}/um;${_winsdk_inc}/shared\")\n"
            "set(ENV{LIB} \"${_msvc_ver_dir}/lib/x64;${_winsdk_lib}/ucrt/x64;${_winsdk_lib}/um/x64\")\n"
            "set(CMAKE_C_FLAGS_INIT \"/I\\\"${_msvc_ver_dir}/include\\\" /I\\\"${_winsdk_inc}/ucrt\\\" /I\\\"${_winsdk_inc}/um\\\" /I\\\"${_winsdk_inc}/shared\\\"\")\n"
            "set(CMAKE_CXX_FLAGS_INIT \"/EHsc /I\\\"${_msvc_ver_dir}/include\\\" /I\\\"${_winsdk_inc}/ucrt\\\" /I\\\"${_winsdk_inc}/um\\\" /I\\\"${_winsdk_inc}/shared\\\"\")\n"
            "set(CMAKE_EXE_LINKER_FLAGS_INIT \"/MANIFEST:NO /LIBPATH:\\\"${_msvc_ver_dir}/lib/x64\\\" /LIBPATH:\\\"${_winsdk_lib}/ucrt/x64\\\" /LIBPATH:\\\"${_winsdk_lib}/um/x64\\\"\")\n"
            "set(CMAKE_RUNTIME_OUTPUT_DIRECTORY \"${_host_rt_out}\")\n"
            "foreach(_cfg IN ITEMS DEBUG RELEASE MINSIZEREL RELWITHDEBINFO)\n"
            "    set(CMAKE_RUNTIME_OUTPUT_DIRECTORY_\${_cfg} \"${_host_rt_out}\")\n"
            "endforeach()\n"
        )
        set(GGML_VULKAN_SHADERS_GEN_TOOLCHAIN "${_host_tc}" CACHE FILEPATH "" FORCE)
    endif()
endif()

add_subdirectory("${SD_LOCAL_SRC_DIR}" "${SD_LOCAL_BIN_DIR}")

# Ensure shader output directory exists before parallel shader gen
set(_ggml_vk_spv_dir "${SD_LOCAL_BIN_DIR}/ggml/src/ggml-vulkan/vulkan-shaders.spv")
add_custom_target(
    sd_prepare_vulkan_shaders
    COMMAND ${CMAKE_COMMAND} -E make_directory "${_ggml_vk_spv_dir}"
)
if(TARGET ggml-vulkan)
    add_dependencies(ggml-vulkan sd_prepare_vulkan_shaders)
endif()

add_library(sd_jni SHARED sd_jni.cpp)

target_link_libraries(
    sd_jni
    PRIVATE
    stable-diffusion
    android
    log
)

# 16 KB page alignment for Android 15-17
target_link_options(
    sd_jni
    PRIVATE
    "-Wl,-z,max-page-size=16384"
    "-Wl,-z,common-page-size=16384"
)

target_compile_options(
    sd_jni
    PRIVATE
    -Wall
    -Wextra
    -Wno-unused-parameter
)
