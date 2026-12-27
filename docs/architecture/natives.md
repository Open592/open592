---
title: Native Libraries
description: Modern C++23 native libraries with strict interface and per-platform implementation separation for Windows 11 x64, Ubuntu Linux x64, and macOS Apple Silicon.
---

## Architecture: Pure C++23 and Zero Platform `#ifdef`s

All native modules under `natives/` are written in **modern C++23** (`CMAKE_CXX_STANDARD 23`, no C sources) favoring immutable value types, `std::expected`, `std::optional`, `std::chrono`, and `[[nodiscard]]` for clarity and maintainability (see [Graphics Architecture](/architecture/graphics/) and [Client Pipeline Architecture](/architecture/client-pipeline/)). A shared `natives/logging` (`open592::logging`) static helper provides unified NDJSON structured logging and compile-time build provenance across every native module.

Every native module follows the same three-layer layout so platform-specific OS calls never pollute shared logic with `#ifdef` branches:

```text
natives/
├── cmake/Open592Platform.cmake          # Shared open592_add_platform_sources() & warning helpers
└── <module>/
    ├── CMakeLists.txt                   # Declares shared sources + WIN32 / LINUX / MACOS files
    ├── include/open592/<module>/*.hpp   # Pure C++23 public interface (zero OS headers, Doxygen only)
    ├── src/*.cpp                        # Cross-platform C++23 logic and JNI entry points
    ├── src/platform/
    │   ├── win32/*.cpp                  # Windows 11 x64 implementation
    │   ├── linux/*.cpp                  # Ubuntu Linux x64 implementation
    │   └── macos/*.{cpp,mm}             # macOS Apple Silicon implementation
    └── test/*_test.cpp                  # CTest unit tests run by `just test`
```

CMake selects the active platform files at configure time via `open592_add_platform_sources(...)` and stages compiled shared libraries into `natives/build/dist/<os>-<arch>/` via `open592_stage_shared_library(...)`, matching `HostPlatform.targetKey()` (`windows-x86_64`, `linux-x86_64`, `macos-aarch64`). The policy linter (`scripts/lint-natives.ts`) rejects C files (`.c`/`.h`), inline/non-doc comments, Objective-C++ outside `src/platform/macos/`, and platform `#ifdef` directives (`_WIN32`, `__APPLE__`, `__linux__`, etc.) across `natives/`.

## Native Rewrite Tiers

Revision 592 originally depended on 32-bit Windows native libraries. Open592 replaces them with clean-room 64-bit C++23 libraries:

| Tier              | Library          | JNI Surface               | Status & Platform Backend                                                                                                                                                              |
| ----------------- | ---------------- | ------------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Tier 0            | _(None)_         | Pure Java (`toolkit 0`)   | Active — Safe Mode software rasterizer; runs immediately on all targets                                                                                                                |
| Tier 1            | `jagmisc`        | 6 methods                 | Implemented & verified on Windows 11 x64 and macOS Apple Silicon (`arm64`) — monotonic time, physical RAM (`win32`, `linux`, `macos`), ICMP ping, NDJSON logging                       |
| Tier 1            | `jaggl`          | 175 methods               | Implemented & verified live on Windows 11 x64 and macOS Apple Silicon (`arm64`) — OpenGL 1.2–2.1 + `NativeHeap` + JAWT (`win32` WGL, `linux` GLX, `macos` CGL/IOSurface/CALayer)       |
| Tier 1 (optional) | `browsercontrol` | 4 methods                 | Planned — viewer advert container capability stub                                                                                                                                      |
| Tier 2            | `sw3d`           | 182 methods + 4 callbacks | Implemented & verified live on Windows 11 x64 and macOS Apple Silicon (`arm64`) — Standard Detail software 3D rasterizer (`toolkit 2`), 14 JNI classes + 4 `qa` callbacks, JAWT output |

## Pointer Safety

Java handle fields (`peer` and `nativeid`) are 64-bit `jlong`. Native implementations convert handles strictly through `std::intptr_t` / `std::uintptr_t` rather than `long` (which is 32-bit on Windows x64 LLP64) while keeping logical GL IDs and indices as 32-bit `jint`.
