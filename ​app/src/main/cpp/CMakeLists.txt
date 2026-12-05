cmake_minimum_required(VERSION 3.22.1)
project(purevideo_native LANGUAGES CXX)

set(SDENGINE_JNI ON CACHE BOOL "" FORCE)
set(SDENGINE_JNI_CLASS "com/purevideo/offline/NativeEngine" CACHE STRING "" FORCE)
set(SDENGINE_TOOLS OFF CACHE BOOL "" FORCE)

if(NOT EXISTS "${CMAKE_CURRENT_SOURCE_DIR}/demucs-engine/CMakeLists.txt")
    message(FATAL_ERROR "Demucs Android engine was not downloaded by the build workflow.")
endif()

add_subdirectory(demucs-engine)
