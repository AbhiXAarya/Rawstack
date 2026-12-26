cmake_minimum_required(VERSION 3.22.1)
project(rawstack_hdr_native LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

# OpenCV Android SDK (pass -DOpenCV_DIR=/path/to/OpenCV-android-sdk/sdk/native/jni)
if(DEFINED OpenCV_DIR AND NOT "${OpenCV_DIR}" STREQUAL "")
    find_package(OpenCV REQUIRED COMPONENTS core imgproc features2d video calib3d)
    set(HAVE_OPENCV 1)
    add_compile_definitions(HAVE_OPENCV=1)
    message(STATUS "RawStack HDR: Linking OpenCV ${OpenCV_VERSION}")
else()
    set(HAVE_OPENCV 0)
    message(WARNING "RawStack HDR: OpenCV_DIR not set; building with fallback pure C++ kernels.")
endif()

add_library(rawstack_hdr_native SHARED
    raw_hdr_stacker.cpp
    lj92_codec.cpp
    dng_exporter.cpp
    jni_bridge.cpp
)

target_include_directories(rawstack_hdr_native PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}
)

if(HAVE_OPENCV)
    target_include_directories(rawstack_hdr_native PRIVATE ${OpenCV_INCLUDE_DIRS})
endif()

# Android platform libraries: Logging, OpenGL ES 3.2, EGL, AndroidBitmap, NDK Media/NativeWindow
find_library(log-lib log)
find_library(gles3-lib GLESv3)
find_library(egl-lib EGL)
find_library(android-lib android)

target_compile_options(rawstack_hdr_native PRIVATE
    -O3
    -ffast-math
    -fvisibility=hidden
    -Wall
    -Wextra
    -Wno-unused-parameter
)

target_link_libraries(rawstack_hdr_native
    ${log-lib}
    ${gles3-lib}
    ${egl-lib}
    ${android-lib}
)

if(HAVE_OPENCV)
    target_link_libraries(rawstack_hdr_native ${OpenCV_LIBS})
endif()
