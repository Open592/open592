add_library(open592_logging STATIC
    src/json_encoder.cpp
    src/logger.cpp
    src/sinks.cpp
)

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
