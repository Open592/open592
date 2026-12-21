cmake_minimum_required(VERSION 3.28)
file(READ "${CMAKE_CURRENT_SOURCE_DIR}/../VERSION" OPEN592_RAW_VERSION)
string(STRIP "${OPEN592_RAW_VERSION}" OPEN592_VERSION)
string(REGEX MATCH "^[0-9]+\\.[0-9]+\\.[0-9]+" OPEN592_CMAKE_VERSION "${OPEN592_VERSION}")
if(NOT OPEN592_CMAKE_VERSION)
    set(OPEN592_CMAKE_VERSION "0.0.0")
endif()
project(open592_natives VERSION ${OPEN592_CMAKE_VERSION} LANGUAGES CXX)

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
