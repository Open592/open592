#include "jawt_bridge.hpp"

#include <cstdint>
#include <expected>
#include <jawt_md.h>

namespace open592::sw3d::jni {

namespace {

void clear_jni_exception(JNIEnv* env) noexcept {
    if (env != nullptr && env->ExceptionCheck() == JNI_TRUE) {
        env->ExceptionClear();
    }
}

void resolve_window_content_origin(JNIEnv* env, jobject canvas, std::int32_t& out_x,
                                   std::int32_t& out_y) noexcept {
    out_x = 0;
    out_y = 0;
    if (env == nullptr || canvas == nullptr) {
        return;
    }

    jclass component_cls = env->FindClass("java/awt/Component");
    jclass window_cls = env->FindClass("java/awt/Window");
    jclass insets_cls = env->FindClass("java/awt/Insets");
    if (component_cls == nullptr || window_cls == nullptr || insets_cls == nullptr) {
        clear_jni_exception(env);
        if (component_cls != nullptr) {
            env->DeleteLocalRef(component_cls);
        }
        if (window_cls != nullptr) {
            env->DeleteLocalRef(window_cls);
        }
        if (insets_cls != nullptr) {
            env->DeleteLocalRef(insets_cls);
        }
        return;
    }

    jmethodID get_x = env->GetMethodID(component_cls, "getX", "()I");
    jmethodID get_y = env->GetMethodID(component_cls, "getY", "()I");
    jmethodID get_parent = env->GetMethodID(component_cls, "getParent", "()Ljava/awt/Container;");
    jmethodID get_insets = env->GetMethodID(window_cls, "getInsets", "()Ljava/awt/Insets;");
    jfieldID insets_left = env->GetFieldID(insets_cls, "left", "I");
    jfieldID insets_top = env->GetFieldID(insets_cls, "top", "I");

    if (get_x != nullptr && get_y != nullptr && get_parent != nullptr && get_insets != nullptr &&
        insets_left != nullptr && insets_top != nullptr) {
        jobject current = env->NewLocalRef(canvas);
        std::int32_t acc_x = 0;
        std::int32_t acc_y = 0;
        while (current != nullptr && env->IsInstanceOf(current, window_cls) == JNI_FALSE) {
            acc_x += static_cast<std::int32_t>(env->CallIntMethod(current, get_x));
            acc_y += static_cast<std::int32_t>(env->CallIntMethod(current, get_y));
            jobject parent = env->CallObjectMethod(current, get_parent);
            env->DeleteLocalRef(current);
            current = parent;
            if (env->ExceptionCheck() == JNI_TRUE) {
                env->ExceptionClear();
                if (current != nullptr) {
                    env->DeleteLocalRef(current);
                    current = nullptr;
                }
                break;
            }
        }
        if (current != nullptr) {
            jobject insets = env->CallObjectMethod(current, get_insets);
            if (env->ExceptionCheck() == JNI_TRUE) {
                env->ExceptionClear();
            } else if (insets != nullptr) {
                acc_x -= static_cast<std::int32_t>(env->GetIntField(insets, insets_left));
                acc_y -= static_cast<std::int32_t>(env->GetIntField(insets, insets_top));
                env->DeleteLocalRef(insets);
            }
            env->DeleteLocalRef(current);
        }
        out_x = acc_x;
        out_y = acc_y;
    } else {
        clear_jni_exception(env);
    }

    env->DeleteLocalRef(insets_cls);
    env->DeleteLocalRef(window_cls);
    env->DeleteLocalRef(component_cls);
}

}

std::expected<void, SurfaceError> present_canvas_locked(JNIEnv* env, jobject canvas,
                                                        SoftwareSurface& surface, std::int32_t x,
                                                        std::int32_t y, std::int32_t width,
                                                        std::int32_t height) noexcept {
    if (env == nullptr || canvas == nullptr) {
        return std::unexpected(SurfaceError::InvalidHandle);
    }

    JAWT awt{};
    awt.version = JAWT_VERSION_1_4 | JAWT_MACOSX_USE_CALAYER;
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

    NativeSurfaceTarget target{};
    target.layer_host = reinterpret_cast<std::uintptr_t>(dsi->platformInfo);
    resolve_window_content_origin(env, canvas, target.x, target.y);
    target.width = static_cast<std::int32_t>(dsi->bounds.width);
    target.height = static_cast<std::int32_t>(dsi->bounds.height);

    std::expected<void, SurfaceError> result{};
    if (target.layer_host != 0U) {
        result = surface.present(target, x, y, width, height);
    }

    ds->FreeDrawingSurfaceInfo(dsi);
    ds->Unlock(ds);
    awt.FreeDrawingSurface(ds);
    return result;
}

}
