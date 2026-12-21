function(open592_configure_warnings target_name)
    if(MSVC)
        target_compile_options(${target_name} PRIVATE /W4 /WX /permissive-)
    else()
        target_compile_options(${target_name} PRIVATE -Wall -Wextra -Wpedantic -Werror)
    endif()
endfunction()

function(open592_add_platform_sources target_name)
    cmake_parse_arguments(ARG "" "" "WIN32;LINUX;MACOS" ${ARGN})
    if(WIN32)
        if(ARG_WIN32)
            target_sources(${target_name} PRIVATE ${ARG_WIN32})
        endif()
    elseif(APPLE)
        if(ARG_MACOS)
            target_sources(${target_name} PRIVATE ${ARG_MACOS})
        endif()
    elseif(UNIX)
        if(ARG_LINUX)
            target_sources(${target_name} PRIVATE ${ARG_LINUX})
        endif()
    else()
        message(FATAL_ERROR "Unsupported target operating system for ${target_name}.")
    endif()
endfunction()

function(open592_stage_shared_library target_name)
    if(WIN32)
        set(_os_id "windows")
    elseif(APPLE)
        set(_os_id "macos")
    elseif(UNIX)
        set(_os_id "linux")
    else()
        message(FATAL_ERROR "Unsupported target operating system for ${target_name}.")
    endif()

    string(TOLOWER "${CMAKE_SYSTEM_PROCESSOR}" _raw_arch)
    if(_raw_arch MATCHES "^(amd64|x86_64|x64)$")
        set(_arch_id "x86_64")
    elseif(_raw_arch MATCHES "^(aarch64|arm64)$")
        set(_arch_id "aarch64")
    else()
        message(FATAL_ERROR "Unsupported CPU architecture '${CMAKE_SYSTEM_PROCESSOR}' for ${target_name}.")
    endif()

    set(_stage_dir "${CMAKE_BINARY_DIR}/dist/${_os_id}-${_arch_id}")
    set_target_properties(${target_name} PROPERTIES
        RUNTIME_OUTPUT_DIRECTORY "${_stage_dir}"
        RUNTIME_OUTPUT_DIRECTORY_DEBUG "${_stage_dir}"
        RUNTIME_OUTPUT_DIRECTORY_RELEASE "${_stage_dir}"
        RUNTIME_OUTPUT_DIRECTORY_RELWITHDEBINFO "${_stage_dir}"
        RUNTIME_OUTPUT_DIRECTORY_MINSIZEREL "${_stage_dir}"
        LIBRARY_OUTPUT_DIRECTORY "${_stage_dir}"
        LIBRARY_OUTPUT_DIRECTORY_DEBUG "${_stage_dir}"
        LIBRARY_OUTPUT_DIRECTORY_RELEASE "${_stage_dir}"
        LIBRARY_OUTPUT_DIRECTORY_RELWITHDEBINFO "${_stage_dir}"
        LIBRARY_OUTPUT_DIRECTORY_MINSIZEREL "${_stage_dir}"
    )
endfunction()
