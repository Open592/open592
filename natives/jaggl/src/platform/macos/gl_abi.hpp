#pragma once

#include <cstdint>

namespace open592::jaggl::platform {

using GlHandleArb = void*;

[[nodiscard]] inline GlHandleArb to_gl_handle(std::uint64_t handle) noexcept {
    return reinterpret_cast<GlHandleArb>(static_cast<std::uintptr_t>(handle));
}

[[nodiscard]] inline std::uint64_t from_gl_handle(GlHandleArb handle) noexcept {
    return static_cast<std::uint64_t>(reinterpret_cast<std::uintptr_t>(handle));
}

}
