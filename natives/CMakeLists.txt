cmake_minimum_required(VERSION 3.28)
file(READ "${CMAKE_CURRENT_SOURCE_DIR}/../VERSION" OPEN592_RAW_VERSION)
string(STRIP "${OPEN592_RAW_VERSION}" OPEN592_VERSION)
string(REGEX MATCH "^[0-9]+\\.[0-9]+\\.[0-9]+" OPEN592_CMAKE_VERSION "${OPEN592_VERSION}")
if(NOT OPEN592_CMAKE_VERSION)
    set(OPEN592_CMAKE_VERSION "0.0.0")
endif()
project(open592_natives VERSION ${OPEN592_CMAKE_VERSION} LANGUAGES CXX)

if(NOT CMAKE_CONFIGURATION_TYPES AND NOT CMAKE_BUILD_TYPE)
    set(CMAKE_BUILD_TYPE "Release" CACHE STRING "Choose the type of build." FORCE)
endif()

set(CMAKE_CXX_STANDARD 23)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
set(CMAKE_EXPORT_COMPILE_COMMANDS ON)

if(APPLE)
    enable_language(OBJCXX)
    add_compile_options($<$<COMPILE_LANGUAGE:OBJCXX>:-fobjc-arc>)
endif()

list(APPEND CMAKE_MODULE_PATH "${CMAKE_CURRENT_SOURCE_DIR}/cmake")
include(CTest)
include(Open592Platform)

find_package(JNI REQUIRED COMPONENTS AWT)

add_subdirectory(logging)
add_subdirectory(jagmisc)
add_subdirectory(jaggl)
add_subdirectory(sw3d)
