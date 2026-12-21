add_library(open592_jagmisc_core STATIC
    src/clock.cpp
)

open592_add_platform_sources(open592_jagmisc_core
    WIN32
        src/platform/win32/memory.cpp
        src/platform/win32/ping.cpp
    LINUX
        src/platform/linux/memory.cpp
        src/platform/linux/ping.cpp
    MACOS
        src/platform/macos/memory.cpp
        src/platform/macos/ping.cpp
)

target_include_directories(open592_jagmisc_core
    PUBLIC
        ${CMAKE_CURRENT_SOURCE_DIR}/include
)

if(WIN32)
    target_link_libraries(open592_jagmisc_core PRIVATE iphlpapi ws2_32)
endif()

open592_configure_warnings(open592_jagmisc_core)

add_library(jagmisc SHARED
    src/jni_bridge.cpp
)

target_link_libraries(jagmisc
    PRIVATE
        open592_jagmisc_core
        open592_logging
        JNI::JNI
)

set_target_properties(jagmisc PROPERTIES
    OUTPUT_NAME "jagmisc"
)

open592_stage_shared_library(jagmisc)
open592_configure_warnings(jagmisc)

if(BUILD_TESTING)
    add_executable(open592_jagmisc_test
        test/system_info_test.cpp
    )
    target_link_libraries(open592_jagmisc_test PRIVATE open592_jagmisc_core)
    open592_configure_warnings(open592_jagmisc_test)
    add_test(NAME open592_jagmisc_test COMMAND open592_jagmisc_test)
endif()
