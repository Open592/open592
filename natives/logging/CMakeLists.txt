find_program(OPEN592_NODE_EXECUTABLE NAMES node REQUIRED)

set(OPEN592_BUILD_INFO_SCRIPT "${CMAKE_SOURCE_DIR}/../scripts/build-info.ts")
set(OPEN592_BUILD_INFO_SOURCE "${CMAKE_CURRENT_BINARY_DIR}/generated/open592_build_info.cpp")

execute_process(
    COMMAND "${OPEN592_NODE_EXECUTABLE}" "${OPEN592_BUILD_INFO_SCRIPT}"
        --format cpp
        --out "${OPEN592_BUILD_INFO_SOURCE}"
    WORKING_DIRECTORY "${CMAKE_SOURCE_DIR}/.."
    RESULT_VARIABLE OPEN592_BUILD_INFO_RC
)
if(NOT OPEN592_BUILD_INFO_RC EQUAL 0)
    message(FATAL_ERROR "Failed to generate open592_build_info.cpp via scripts/build-info.ts.")
endif()

add_custom_target(open592_generate_build_info ALL
    COMMAND "${OPEN592_NODE_EXECUTABLE}" "${OPEN592_BUILD_INFO_SCRIPT}"
        --format cpp
        --out "${OPEN592_BUILD_INFO_SOURCE}"
    WORKING_DIRECTORY "${CMAKE_SOURCE_DIR}/.."
    BYPRODUCTS "${OPEN592_BUILD_INFO_SOURCE}"
)

add_library(open592_logging STATIC
    src/json_encoder.cpp
    src/logger.cpp
    src/sinks.cpp
    "${OPEN592_BUILD_INFO_SOURCE}"
)

add_dependencies(open592_logging open592_generate_build_info)

open592_add_platform_sources(open592_logging
    WIN32
        src/platform/win32/host.cpp
    LINUX
        src/platform/linux/host.cpp
    MACOS
        src/platform/macos/host.cpp
)

target_include_directories(open592_logging
    PUBLIC
        ${CMAKE_CURRENT_SOURCE_DIR}/include
    PRIVATE
        ${CMAKE_CURRENT_SOURCE_DIR}/src
)

open592_configure_warnings(open592_logging)

if(BUILD_TESTING)
    add_executable(open592_logging_test
        test/logging_test.cpp
    )
    target_link_libraries(open592_logging_test PRIVATE open592_logging)
    open592_configure_warnings(open592_logging_test)
    add_test(NAME open592_logging_test COMMAND open592_logging_test)
endif()
