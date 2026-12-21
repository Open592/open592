#pragma once

#include "open592/sw3d/surface.hpp"
#include "open592/sw3d/toolkit.hpp"

#include <cstdint>
#include <expected>
#include <jni.h>

namespace open592::sw3d::jni {

[[nodiscard]] std::expected<void, SurfaceError>
present_canvas_locked(JNIEnv* env, jobject canvas, SoftwareSurface& surface, std::int32_t x,
                      std::int32_t y, std::int32_t width, std::int32_t height) noexcept;

}
