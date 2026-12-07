
# For more information about using CMake with Android Studio, read the
# documentation: https://d.android.com/studio/projects/add-native-code.html.
# For more examples on how to use CMake, see https://github.com/android/ndk-samples.

# Sets the minimum CMake version required for this project.
cmake_minimum_required(VERSION 3.22.1)

# Declares the project name. The project name can be accessed via ${ PROJECT_NAME},
# Since this is the top level CMakeLists.txt, the project name is also accessible
# with ${CMAKE_PROJECT_NAME} (both CMake variables are in-sync within the top level
# build script scope).
project("workspace")

# Creates and names a library, sets it as either STATIC
# or SHARED, and provides the relative paths to its source code.
# You can define multiple libraries, and CMake builds them for you.
# Gradle automatically packages shared libraries with your APK.
#
# In this top level CMakeLists.txt, ${CMAKE_PROJECT_NAME} is used to define
# the target library name; in the sub-module's CMakeLists.txt, ${PROJECT_NAME}
# is preferred for the same purpose.
#
# In order to load a library into your app from Java/Kotlin, you must call
# System.loadLibrary() and pass the name of the library defined here;
# for GameActivity/NativeActivity derived applications, the same library name must be
# used in the AndroidManifest.xml file.
add_library(${CMAKE_PROJECT_NAME} SHARED
        # List C/C++ source files with relative paths to this CMakeLists.txt.
        workspace.cpp
        rootfs_host_files.cpp)

add_library(termux SHARED
        termux_pty.cpp)

target_compile_options(${CMAKE_PROJECT_NAME} PRIVATE -Wall -Wextra -Werror)
target_compile_options(termux PRIVATE -Wall -Wextra -Werror)

# NDK r27 and lower otherwise emit 4 KiB-aligned LOAD segments. Both values are
# required so these JNI libraries can be loaded on Android devices using 16 KiB pages.
set(RIKKAHUB_PAGE_SIZE_LINK_OPTIONS
        "-Wl,-z,max-page-size=16384"
        "-Wl,-z,common-page-size=16384")
target_link_options(${CMAKE_PROJECT_NAME} PRIVATE ${RIKKAHUB_PAGE_SIZE_LINK_OPTIONS})
target_link_options(termux PRIVATE ${RIKKAHUB_PAGE_SIZE_LINK_OPTIONS})

# Specifies libraries CMake should link to your target library. You
# can link libraries from various origins, such as libraries defined in this
# build script, prebuilt third-party libraries, or Android system libraries.
target_link_libraries(${CMAKE_PROJECT_NAME}
        # List libraries link to the target library
        android
        log)

target_link_libraries(termux
        log)

set(P2P_OPENSSL_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../../../../rdp/build/native/${ANDROID_ABI}")
if(NOT EXISTS "${P2P_OPENSSL_DIR}/lib/libssl.a" OR NOT EXISTS "${P2P_OPENSSL_DIR}/lib/libcrypto.a")
    message(FATAL_ERROR "Missing prebuilt OpenSSL archives in ${P2P_OPENSSL_DIR}/lib; build :rdp native deps first.")
endif()
add_library(p2pquic SHARED
        p2p_quic_jni.cpp)
target_compile_features(p2pquic PRIVATE cxx_std_17)
target_include_directories(p2pquic PRIVATE
        "${P2P_OPENSSL_DIR}/include")
# Keep -O2 even in Debug builds: unoptimized (-O0) OpenSSL QUIC glue throttles Android Debug throughput to ~1 MB/s.
target_compile_options(p2pquic PRIVATE -O2 -Wall -Wextra -Werror)
target_link_options(p2pquic PRIVATE
        ${RIKKAHUB_PAGE_SIZE_LINK_OPTIONS}
        "-Wl,--exclude-libs,ALL")
target_link_libraries(p2pquic
        "${P2P_OPENSSL_DIR}/lib/libssl.a"
        "${P2P_OPENSSL_DIR}/lib/libcrypto.a"
        log)
