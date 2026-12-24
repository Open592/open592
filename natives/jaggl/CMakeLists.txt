add_library(open592_jaggl_core STATIC
    src/native_heap.cpp
    src/gl_dispatch.cpp
)

open592_add_platform_sources(open592_jaggl_core
    WIN32
        src/platform/win32/wgl_context.cpp
    LINUX
        src/platform/linux/glx_context.cpp
    MACOS
        src/platform/macos/calayer_context.mm
)

target_include_directories(open592_jaggl_core
    PUBLIC
        ${CMAKE_CURRENT_SOURCE_DIR}/include
    PRIVATE
        ${CMAKE_CURRENT_SOURCE_DIR}/src
)

if(WIN32)
    target_include_directories(open592_jaggl_core PRIVATE ${CMAKE_CURRENT_SOURCE_DIR}/src/platform/win32)
    target_link_libraries(open592_jaggl_core PUBLIC open592_logging PRIVATE opengl32 gdi32 user32)
elseif(APPLE)
    target_include_directories(open592_jaggl_core PRIVATE ${CMAKE_CURRENT_SOURCE_DIR}/src/platform/macos ${JNI_INCLUDE_DIRS})
    target_compile_definitions(open592_jaggl_core PRIVATE GL_SILENCE_DEPRECATION)
    target_link_libraries(open592_jaggl_core PUBLIC open592_logging PRIVATE "-framework OpenGL" "-framework Cocoa" "-framework QuartzCore" "-framework IOSurface")
elseif(UNIX)
    find_package(OpenGL REQUIRED COMPONENTS OpenGL GLX)
    find_package(X11 REQUIRED)
    target_include_directories(open592_jaggl_core PRIVATE ${CMAKE_CURRENT_SOURCE_DIR}/src/platform/linux)
    target_link_libraries(open592_jaggl_core PUBLIC open592_logging PRIVATE OpenGL::GL OpenGL::GLX X11::X11 ${CMAKE_DL_LIBS})
endif()

open592_configure_warnings(open592_jaggl_core)

add_library(jaggl SHARED
    src/jni_bridge.cpp
)

open592_add_platform_sources(jaggl
    WIN32
        src/platform/win32/jawt_win32.cpp
    LINUX
        src/platform/linux/jawt_linux.cpp
    MACOS
        src/platform/macos/jawt_macos.mm
)

target_include_directories(jaggl
    PRIVATE
        ${CMAKE_CURRENT_SOURCE_DIR}/src
)

target_link_libraries(jaggl
    PRIVATE
        open592_jaggl_core
        open592_logging
        JNI::JNI
        JNI::AWT
)

if(WIN32)
    target_link_libraries(jaggl PRIVATE opengl32)
endif()

set_target_properties(jaggl PROPERTIES
    OUTPUT_NAME "jaggl"
)

open592_stage_shared_library(jaggl)
open592_configure_warnings(jaggl)

if(BUILD_TESTING)
    add_executable(open592_jaggl_test
        test/native_heap_test.cpp
    )
    target_link_libraries(open592_jaggl_test PRIVATE open592_jaggl_core)
    open592_configure_warnings(open592_jaggl_test)
    add_test(NAME open592_jaggl_test COMMAND open592_jaggl_test)

    if(APPLE)
        add_executable(open592_jaggl_macos_context_test
            src/platform/macos/calayer_context_test.mm
        )
        target_include_directories(open592_jaggl_macos_context_test PRIVATE ${JNI_INCLUDE_DIRS})
        target_link_libraries(open592_jaggl_macos_context_test PRIVATE
            open592_jaggl_core
            "-framework Cocoa"
            "-framework QuartzCore"
            "-framework IOSurface"
            "-framework Metal"
        )
        open592_configure_warnings(open592_jaggl_macos_context_test)
        add_test(NAME open592_jaggl_macos_context_test COMMAND open592_jaggl_macos_context_test)
    endif()
endif()
