cmake_minimum_required(VERSION 3.28)
project(open592_natives LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 23)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
set(CMAKE_EXPORT_COMPILE_COMMANDS ON)

if(APPLE)
    enable_language(OBJCXX)
endif()

list(APPEND CMAKE_MODULE_PATH "${CMAKE_CURRENT_SOURCE_DIR}/cmake")
include(CTest)
include(Open592Platform)

find_package(JNI REQUIRED COMPONENTS AWT)

add_subdirectory(logging)
add_subdirectory(jagmisc)
add_subdirectory(jaggl)
add_subdirectory(sw3d)
