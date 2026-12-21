add_library(open592_jagmisc_core STATIC
    src/clock.cpp
)

open592_add_platform_sources(open592_jagmisc_core
    WIN32
        src/platform/win32/memory.cpp
    LINUX
        src/platform/linux/memory.cpp
    MACOS
        src/platform/macos/memory.cpp
)

target_include_directories(open592_jagmisc_core
    PUBLIC
        ${CMAKE_CURRENT_SOURCE_DIR}/include
)

open592_configure_warnings(open592_jagmisc_core)

if(BUILD_TESTING)
    add_executable(open592_jagmisc_test
        test/system_info_test.cpp
    )
    target_link_libraries(open592_jagmisc_test PRIVATE open592_jagmisc_core)
    open592_configure_warnings(open592_jagmisc_test)
    add_test(NAME open592_jagmisc_test COMMAND open592_jagmisc_test)
endif()
