#include "jawt_bridge.hpp"

#include <cstdint>
#include <expected>
#include <jawt_md.h>

namespace open592::sw3d::jni {

std::expected<void, SurfaceError> present_canvas_locked(JNIEnv* env, jobject canvas,
                                                        SoftwareSurface& surface, std::int32_t x,
                                                        std::int32_t y, std::int32_t width,
                                                        std::int32_t height) noexcept {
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
        return std::unexpected(SurfaceError::SurfaceNotReady);
    }

    const jint lock_result = ds->Lock(ds);
    if ((lock_result & JAWT_LOCK_ERROR) != 0) {
        awt.FreeDrawingSurface(ds);
        return std::unexpected(SurfaceError::SurfaceNotReady);
    }

    JAWT_DrawingSurfaceInfo* dsi = ds->GetDrawingSurfaceInfo(ds);
    if (dsi == nullptr || dsi->platformInfo == nullptr) {
        if (dsi != nullptr) {
            ds->FreeDrawingSurfaceInfo(dsi);
        }
        ds->Unlock(ds);
        awt.FreeDrawingSurface(ds);
        return std::unexpected(SurfaceError::SurfaceNotReady);
    }

    const auto* x11_info = static_cast<const JAWT_X11DrawingSurfaceInfo*>(dsi->platformInfo);
    NativeSurfaceTarget target{};
    target.display = reinterpret_cast<std::uintptr_t>(x11_info->display);
    target.window = static_cast<std::uintptr_t>(x11_info->drawable);
    target.width = static_cast<std::int32_t>(dsi->bounds.width);
    target.height = static_cast<std::int32_t>(dsi->bounds.height);

    std::expected<void, SurfaceError> result{};
    if (target.display != 0U && target.window != 0U) {
        result = surface.present(target, x, y, width, height);
    }

    ds->FreeDrawingSurfaceInfo(dsi);
    ds->Unlock(ds);
    awt.FreeDrawingSurface(ds);
    return result;
}

}
