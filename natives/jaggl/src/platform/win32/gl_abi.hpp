#pragma once

#include <cstdint>

namespace open592::jaggl::platform {

using GlHandleArb = std::uint32_t;

[[nodiscard]] inline constexpr GlHandleArb to_gl_handle(std::uint64_t handle) noexcept {
    return static_cast<GlHandleArb>(handle);
}

[[nodiscard]] inline constexpr std::uint64_t from_gl_handle(GlHandleArb handle) noexcept {
    return static_cast<std::uint64_t>(handle);
}

}
