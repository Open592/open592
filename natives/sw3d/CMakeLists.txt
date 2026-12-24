add_library(open592_sw3d_core STATIC
    src/clip_mask.cpp
    src/floor.cpp
    src/font.cpp
    src/heap.cpp
    src/math.cpp
    src/model.cpp
    src/rasterizer.cpp
    src/shadow.cpp
    src/sprite.cpp
    src/toolkit.cpp
)

open592_add_platform_sources(open592_sw3d_core
    WIN32
        src/platform/win32/gdi_presenter.cpp
    LINUX
        src/platform/linux/x11_presenter.cpp
    MACOS
        src/platform/macos/calayer_presenter.mm
)

target_include_directories(open592_sw3d_core
    PUBLIC
        ${CMAKE_CURRENT_SOURCE_DIR}/include
    PRIVATE
        ${CMAKE_CURRENT_SOURCE_DIR}/src
)

if(WIN32)
    target_include_directories(open592_sw3d_core PRIVATE ${CMAKE_CURRENT_SOURCE_DIR}/src/platform/win32)
    target_link_libraries(open592_sw3d_core PUBLIC open592_logging PRIVATE gdi32 user32)
elseif(APPLE)
    target_include_directories(open592_sw3d_core PRIVATE ${CMAKE_CURRENT_SOURCE_DIR}/src/platform/macos ${JNI_INCLUDE_DIRS})
    target_link_libraries(open592_sw3d_core PUBLIC open592_logging PRIVATE "-framework Cocoa" "-framework QuartzCore" "-framework CoreGraphics" "-framework IOSurface")
elseif(UNIX)
    find_package(X11 REQUIRED)
    target_include_directories(open592_sw3d_core PRIVATE ${CMAKE_CURRENT_SOURCE_DIR}/src/platform/linux)
    target_link_libraries(open592_sw3d_core PUBLIC open592_logging PRIVATE X11::X11)
endif()

open592_configure_warnings(open592_sw3d_core)

add_library(sw3d SHARED
    src/jni_2d.cpp
    src/jni_3d.cpp
    src/jni_toolkit.cpp
)

open592_add_platform_sources(sw3d
    WIN32
        src/platform/win32/jawt_win32.cpp
    LINUX
        src/platform/linux/jawt_linux.cpp
    MACOS
        src/platform/macos/jawt_macos.mm
)

target_include_directories(sw3d
    PRIVATE
        ${CMAKE_CURRENT_SOURCE_DIR}/src
)

target_link_libraries(sw3d
    PRIVATE
        open592_sw3d_core
        open592_logging
        JNI::JNI
        JNI::AWT
)

set_target_properties(sw3d PROPERTIES
    OUTPUT_NAME "sw3d"
)

open592_stage_shared_library(sw3d)
open592_configure_warnings(sw3d)

if(BUILD_TESTING)
    add_executable(open592_sw3d_test
        test/sw3d_test.cpp
    )
    target_link_libraries(open592_sw3d_test PRIVATE open592_sw3d_core)
    open592_configure_warnings(open592_sw3d_test)
    add_test(NAME open592_sw3d_test COMMAND open592_sw3d_test)

    if(APPLE)
        add_executable(open592_sw3d_macos_presenter_test
            src/platform/macos/calayer_presenter_test.mm
        )
        target_include_directories(open592_sw3d_macos_presenter_test PRIVATE ${JNI_INCLUDE_DIRS})
        target_link_libraries(open592_sw3d_macos_presenter_test PRIVATE
            open592_sw3d_core
            "-framework Cocoa"
            "-framework QuartzCore"
            "-framework IOSurface"
            "-framework Metal"
        )
        open592_configure_warnings(open592_sw3d_macos_presenter_test)
        add_test(NAME open592_sw3d_macos_presenter_test COMMAND open592_sw3d_macos_presenter_test)
    endif()
endif()
