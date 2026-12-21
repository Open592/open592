#pragma once

#include "open592/jaggl/surface.hpp"

#include <expected>
#include <jni.h>

namespace open592::jaggl::jni {

[[nodiscard]] std::expected<NativeSurfaceTarget, SurfaceError>
extract_canvas_target(JNIEnv* env, jobject canvas) noexcept;

}
