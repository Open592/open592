#include "jawt_bridge.hpp"

#include <cstdint>
#include <expected>

#define WIN32_LEAN_AND_MEAN
#define NOMINMAX
#include <jawt_md.h>

namespace open592::jaggl::jni {

std::expected<NativeSurfaceTarget, SurfaceError> extract_canvas_target(JNIEnv* env,
                                                                       jobject canvas) noexcept {
    if (env == nullptr || canvas == nullptr) {
        return std::unexpected(SurfaceError::InvalidHandle);
    }

    JAWT awt{};
    awt.version = JAWT_VERSION_1_4;
    if (JAWT_GetAWT(env, &awt) == JNI_FALSE) {
        return std::unexpected(SurfaceError::PlatformError);
    }

    JAWT_DrawingSurface* ds = awt.GetDrawingSurface(env, canvas);
    if (ds == nullptr) {
        return std::unexpected(SurfaceError::SurfaceCreationFailed);
    }

    const jint lock_result = ds->Lock(ds);
    if ((lock_result & JAWT_LOCK_ERROR) != 0) {
        awt.FreeDrawingSurface(ds);
        return std::unexpected(SurfaceError::PlatformError);
    }

    JAWT_DrawingSurfaceInfo* dsi = ds->GetDrawingSurfaceInfo(ds);
    if (dsi == nullptr || dsi->platformInfo == nullptr) {
        if (dsi != nullptr) {
            ds->FreeDrawingSurfaceInfo(dsi);
        }
        ds->Unlock(ds);
        awt.FreeDrawingSurface(ds);
        return std::unexpected(SurfaceError::SurfaceCreationFailed);
    }

    const auto* win_info = static_cast<const JAWT_Win32DrawingSurfaceInfo*>(dsi->platformInfo);
    NativeSurfaceTarget target{};
    target.window = reinterpret_cast<std::uintptr_t>(win_info->hwnd);
    target.device = reinterpret_cast<std::uintptr_t>(win_info->hdc);
    target.width = static_cast<std::int32_t>(dsi->bounds.width);
    target.height = static_cast<std::int32_t>(dsi->bounds.height);

    ds->FreeDrawingSurfaceInfo(dsi);
    ds->Unlock(ds);
    awt.FreeDrawingSurface(ds);

    if (target.window == 0U) {
        return std::unexpected(SurfaceError::InvalidHandle);
    }
    return target;
}

}
