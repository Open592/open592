#pragma once

#include "open592/sw3d/clip_mask.hpp"
#include "open592/sw3d/floor.hpp"
#include "open592/sw3d/font.hpp"
#include "open592/sw3d/heap.hpp"
#include "open592/sw3d/math.hpp"
#include "open592/sw3d/model.hpp"
#include "open592/sw3d/shadow.hpp"
#include "open592/sw3d/sprite.hpp"
#include "open592/sw3d/toolkit.hpp"

#include <atomic>
#include <cstddef>
#include <cstdint>
#include <jni.h>
#include <memory>
#include <mutex>
#include <span>
#include <vector>

namespace open592::sw3d::jni {

enum class PeerKind : std::size_t {
    Qa = 0U,
    Za = 1U,
    Na = 2U,
    I = 3U,
    Ia = 4U,
    Ra = 5U,
    K = 6U,
    Ka = 7U,
    S = 8U,
    Sa = 9U,
    P = 10U,
    Ha = 11U,
    Da = 12U,
    N = 13U,
    Count = 14U,
};

struct QaBridgeState final {
    std::mutex mutex;
    jweak qa_ref = nullptr;
    jmethodID mid_r = nullptr;
    jmethodID mid_sa = nullptr;
    jmethodID mid_ha = nullptr;
    jmethodID mid_alloc_p = nullptr;
    bool alive = true;

    [[nodiscard]] bool invoke_texture_meta(std::int16_t id) noexcept;
    [[nodiscard]] bool invoke_texture_pixels(std::int16_t id) noexcept;
    void invoke_gc() noexcept;
    [[nodiscard]] jobject allocate_shadow_wrapper(JNIEnv* env) noexcept;
    void invalidate(JNIEnv* env) noexcept;
};

struct ToolkitPeer final {
    std::shared_ptr<SoftwareToolkit> toolkit;
    std::shared_ptr<QaBridgeState> bridge;
};

struct SurfacePeer final {
    std::weak_ptr<SoftwareToolkit> toolkit_weak;
    std::unique_ptr<SoftwareSurface> surface;
    jweak canvas_ref = nullptr;
};

struct HeapPeer final {
    std::weak_ptr<SoftwareToolkit> toolkit_weak;
    std::unique_ptr<MemoryHeap> heap;
};

struct MatrixPeer final {
    std::shared_ptr<Matrix> matrix;
};

struct SpritePeer final {
    std::shared_ptr<SoftwareToolkit> toolkit_keepalive;
    std::unique_ptr<Sprite> sprite;
};

struct FontPeer final {
    std::shared_ptr<SoftwareToolkit> toolkit_keepalive;
    std::unique_ptr<Font> font;
};

struct ClipMaskPeer final {
    std::unique_ptr<ClipMask> mask;
};

struct ShadowPeer final {
    std::unique_ptr<ShadowMap> shadow;
};

struct FloorPeer final {
    std::shared_ptr<SoftwareToolkit> toolkit_keepalive;
    std::shared_ptr<QaBridgeState> bridge;
    std::unique_ptr<Floor> floor;
};

struct ModelPeer final {
    std::shared_ptr<SoftwareToolkit> toolkit_keepalive;
    std::shared_ptr<QaBridgeState> bridge;
    std::unique_ptr<Model> model;
};

struct RasterizerPeer final {
    std::shared_ptr<SoftwareToolkit> toolkit_keepalive;
    std::unique_ptr<RasterizerContext> ctx;
};

void set_cached_jvm(JavaVM* vm) noexcept;
[[nodiscard]] JavaVM* cached_jvm() noexcept;
void reset_cached_field_ids() noexcept;
[[nodiscard]] JNIEnv* current_thread_env() noexcept;

class ScopedActiveEnv final {
  public:
    explicit ScopedActiveEnv(JNIEnv* env) noexcept;
    ~ScopedActiveEnv() noexcept;

    ScopedActiveEnv(const ScopedActiveEnv&) = delete;
    ScopedActiveEnv& operator=(const ScopedActiveEnv&) = delete;

  private:
    JNIEnv* previous_ = nullptr;
};

[[nodiscard]] jfieldID resolve_nativeid_field(JNIEnv* env, jobject obj, PeerKind kind) noexcept;

template <typename T>
[[nodiscard]] T* read_peer(JNIEnv* env, jobject obj, PeerKind kind) noexcept {
    if (env == nullptr || obj == nullptr) {
        return nullptr;
    }
    const jfieldID fid = resolve_nativeid_field(env, obj, kind);
    if (fid == nullptr) {
        return nullptr;
    }
    const jlong raw = env->GetLongField(obj, fid);
    if (raw == 0) {
        return nullptr;
    }
    return reinterpret_cast<T*>(static_cast<std::intptr_t>(raw));
}

template <typename T>
void write_peer(JNIEnv* env, jobject obj, PeerKind kind, T* ptr) noexcept {
    if (env == nullptr || obj == nullptr) {
        return;
    }
    const jfieldID fid = resolve_nativeid_field(env, obj, kind);
    if (fid == nullptr) {
        return;
    }
    const auto raw = static_cast<jlong>(reinterpret_cast<std::intptr_t>(ptr));
    env->SetLongField(obj, fid, raw);
}

template <typename T>
void destroy_peer(JNIEnv* env, jobject obj, PeerKind kind) noexcept {
    T* peer = read_peer<T>(env, obj, kind);
    if (peer == nullptr) {
        return;
    }
    write_peer<T>(env, obj, kind, nullptr);
    delete peer;
}

class ScopedIntArray final {
  public:
    ScopedIntArray(JNIEnv* env, jintArray arr) noexcept : env_(env), arr_(arr) {
        if (env_ != nullptr && arr_ != nullptr) {
            len_ = static_cast<std::size_t>(std::max<jsize>(0, env_->GetArrayLength(arr_)));
            if (len_ > 0U) {
                data_ = env_->GetIntArrayElements(arr_, nullptr);
            }
        }
    }

    ~ScopedIntArray() noexcept {
        if (env_ != nullptr && arr_ != nullptr && data_ != nullptr) {
            env_->ReleaseIntArrayElements(arr_, data_, JNI_ABORT);
        }
    }

    ScopedIntArray(const ScopedIntArray&) = delete;
    ScopedIntArray& operator=(const ScopedIntArray&) = delete;

    [[nodiscard]] std::span<const std::int32_t> span() const noexcept {
        if (data_ == nullptr || len_ == 0U) {
            return {};
        }
        return {reinterpret_cast<const std::int32_t*>(data_), len_};
    }

  private:
    JNIEnv* env_ = nullptr;
    jintArray arr_ = nullptr;
    jint* data_ = nullptr;
    std::size_t len_ = 0U;
};

class ScopedShortArray final {
  public:
    ScopedShortArray(JNIEnv* env, jshortArray arr) noexcept : env_(env), arr_(arr) {
        if (env_ != nullptr && arr_ != nullptr) {
            len_ = static_cast<std::size_t>(std::max<jsize>(0, env_->GetArrayLength(arr_)));
            if (len_ > 0U) {
                data_ = env_->GetShortArrayElements(arr_, nullptr);
            }
        }
    }

    ~ScopedShortArray() noexcept {
        if (env_ != nullptr && arr_ != nullptr && data_ != nullptr) {
            env_->ReleaseShortArrayElements(arr_, data_, JNI_ABORT);
        }
    }

    ScopedShortArray(const ScopedShortArray&) = delete;
    ScopedShortArray& operator=(const ScopedShortArray&) = delete;

    [[nodiscard]] std::span<const std::int16_t> span() const noexcept {
        if (data_ == nullptr || len_ == 0U) {
            return {};
        }
        return {reinterpret_cast<const std::int16_t*>(data_), len_};
    }

  private:
    JNIEnv* env_ = nullptr;
    jshortArray arr_ = nullptr;
    jshort* data_ = nullptr;
    std::size_t len_ = 0U;
};

class ScopedByteArray final {
  public:
    ScopedByteArray(JNIEnv* env, jbyteArray arr) noexcept : env_(env), arr_(arr) {
        if (env_ != nullptr && arr_ != nullptr) {
            len_ = static_cast<std::size_t>(std::max<jsize>(0, env_->GetArrayLength(arr_)));
            if (len_ > 0U) {
                data_ = env_->GetByteArrayElements(arr_, nullptr);
            }
        }
    }

    ~ScopedByteArray() noexcept {
        if (env_ != nullptr && arr_ != nullptr && data_ != nullptr) {
            env_->ReleaseByteArrayElements(arr_, data_, JNI_ABORT);
        }
    }

    ScopedByteArray(const ScopedByteArray&) = delete;
    ScopedByteArray& operator=(const ScopedByteArray&) = delete;

    [[nodiscard]] std::span<const std::int8_t> span() const noexcept {
        if (data_ == nullptr || len_ == 0U) {
            return {};
        }
        return {reinterpret_cast<const std::int8_t*>(data_), len_};
    }

  private:
    JNIEnv* env_ = nullptr;
    jbyteArray arr_ = nullptr;
    jbyte* data_ = nullptr;
    std::size_t len_ = 0U;
};

class ScopedFloatArray final {
  public:
    ScopedFloatArray(JNIEnv* env, jfloatArray arr) noexcept : env_(env), arr_(arr) {
        if (env_ != nullptr && arr_ != nullptr) {
            len_ = static_cast<std::size_t>(std::max<jsize>(0, env_->GetArrayLength(arr_)));
            if (len_ > 0U) {
                data_ = env_->GetFloatArrayElements(arr_, nullptr);
            }
        }
    }

    ~ScopedFloatArray() noexcept {
        if (env_ != nullptr && arr_ != nullptr && data_ != nullptr) {
            env_->ReleaseFloatArrayElements(arr_, data_, JNI_ABORT);
        }
    }

    ScopedFloatArray(const ScopedFloatArray&) = delete;
    ScopedFloatArray& operator=(const ScopedFloatArray&) = delete;

    [[nodiscard]] std::span<const float> span() const noexcept {
        if (data_ == nullptr || len_ == 0U) {
            return {};
        }
        return {reinterpret_cast<const float*>(data_), len_};
    }

  private:
    JNIEnv* env_ = nullptr;
    jfloatArray arr_ = nullptr;
    jfloat* data_ = nullptr;
    std::size_t len_ = 0U;
};

}
