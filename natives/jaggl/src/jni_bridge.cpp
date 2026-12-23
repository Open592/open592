#include "jawt_bridge.hpp"
#include "open592/jaggl/gl_dispatch.hpp"
#include "open592/jaggl/native_heap.hpp"
#include "open592/jaggl/surface.hpp"
#include "open592/logging/logger.hpp"

#include <algorithm>
#include <array>
#include <bit>
#include <cstddef>
#include <cstdint>
#include <cstring>
#include <jni.h>
#include <memory>
#include <mutex>
#include <span>
#include <vector>

namespace {

using open592::jaggl::ContextDescriptor;
using open592::jaggl::GlContext;
using open592::jaggl::GlDispatch;
using open592::jaggl::GlPbufferHandle;
using open592::jaggl::GlSurfaceHandle;
using open592::jaggl::NativeHeap;

std::mutex g_logger_mutex;
std::unique_ptr<open592::logging::Logger> g_logger;

open592::logging::Logger create_context_logger() {
    std::scoped_lock lock{g_logger_mutex};
    if (g_logger == nullptr) {
        const auto config = open592::logging::load_config_from_env("jaggl");
        g_logger = std::make_unique<open592::logging::Logger>(
            open592::logging::Logger::create(config, "jaggl"));
    }
    return g_logger->child("context");
}

struct OpenGlPeer {
    std::unique_ptr<GlContext> context;
    GlDispatch dispatch{};
    bool dispatch_loaded = false;
    std::uint32_t client_draw_fbo = 0U;
    std::uint32_t client_read_fbo = 0U;
};

thread_local OpenGlPeer* g_current_peer = nullptr;

constexpr std::uint32_t kGlFrontLeft = 0x0400U;
constexpr std::uint32_t kGlBackLeft = 0x0402U;
constexpr std::uint32_t kGlFront = 0x0404U;
constexpr std::uint32_t kGlBack = 0x0405U;
constexpr std::uint32_t kGlFrontAndBack = 0x0408U;
constexpr std::uint32_t kGlReadFramebuffer = 0x8CA8U;
constexpr std::uint32_t kGlDrawFramebuffer = 0x8CA9U;
constexpr std::uint32_t kGlFramebuffer = 0x8D40U;
constexpr std::uint32_t kGlFramebufferBinding = 0x8CA6U;
constexpr std::uint32_t kGlReadFramebufferBinding = 0x8CAAU;
constexpr std::uint32_t kGlColorAttachment0 = 0x8CE0U;

[[nodiscard]] std::uint32_t current_default_framebuffer() noexcept {
    if (g_current_peer == nullptr || g_current_peer->context == nullptr) {
        return 0U;
    }
    return g_current_peer->context->default_framebuffer();
}

[[nodiscard]] std::uint32_t remap_default_buffer_mode(std::uint32_t mode,
                                                      bool client_fbo_is_zero) noexcept {
    if (!client_fbo_is_zero || current_default_framebuffer() == 0U) {
        return mode;
    }
    if (mode == kGlBack || mode == kGlFront || mode == kGlFrontAndBack || mode == kGlBackLeft ||
        mode == kGlFrontLeft) {
        return kGlColorAttachment0;
    }
    return mode;
}

class ScopedDefaultReadResolve final {
  public:
    ScopedDefaultReadResolve() noexcept {
        if (g_current_peer != nullptr && g_current_peer->context != nullptr &&
            g_current_peer->client_read_fbo == 0U) {
            previous_fbo_ = g_current_peer->context->resolve_default_read_framebuffer();
            if (previous_fbo_ != 0U) {
                context_ = g_current_peer->context.get();
            }
        }
    }

    ~ScopedDefaultReadResolve() noexcept {
        if (context_ != nullptr && previous_fbo_ != 0U) {
            context_->restore_default_read_framebuffer(previous_fbo_);
        }
    }

    ScopedDefaultReadResolve(const ScopedDefaultReadResolve&) = delete;
    ScopedDefaultReadResolve& operator=(const ScopedDefaultReadResolve&) = delete;

  private:
    GlContext* context_ = nullptr;
    std::uint32_t previous_fbo_ = 0U;
};

[[nodiscard]] jfieldID lookup_peer_field(JNIEnv* env, jobject instance) noexcept {
    if (env == nullptr || instance == nullptr) {
        return nullptr;
    }
    jclass clazz = env->GetObjectClass(instance);
    if (clazz == nullptr) {
        return nullptr;
    }
    jfieldID field = env->GetFieldID(clazz, "peer", "J");
    env->DeleteLocalRef(clazz);
    return field;
}

template <typename T>
[[nodiscard]] T* read_peer(JNIEnv* env, jobject instance) noexcept {
    jfieldID field = lookup_peer_field(env, instance);
    if (field == nullptr) {
        return nullptr;
    }
    const jlong raw = env->GetLongField(instance, field);
    return reinterpret_cast<T*>(static_cast<std::intptr_t>(raw));
}

template <typename T>
void write_peer(JNIEnv* env, jobject instance, T* peer) noexcept {
    jfieldID field = lookup_peer_field(env, instance);
    if (field == nullptr) {
        return;
    }
    const auto raw = static_cast<jlong>(reinterpret_cast<std::intptr_t>(peer));
    env->SetLongField(instance, field, raw);
}

class JniByteArrayView final {
  public:
    JniByteArrayView(JNIEnv* env, jbyteArray array, jint release_mode) noexcept
        : env_(env), array_(array), release_mode_(release_mode) {
        if (env_ != nullptr && array_ != nullptr) {
            length_ = env_->GetArrayLength(array_);
            elements_ = env_->GetByteArrayElements(array_, nullptr);
        }
    }

    ~JniByteArrayView() noexcept {
        if (env_ != nullptr && array_ != nullptr && elements_ != nullptr) {
            env_->ReleaseByteArrayElements(array_, elements_, release_mode_);
        }
    }

    JniByteArrayView(const JniByteArrayView&) = delete;
    JniByteArrayView& operator=(const JniByteArrayView&) = delete;

    [[nodiscard]] bool valid() const noexcept {
        return elements_ != nullptr;
    }

    [[nodiscard]] jsize length() const noexcept {
        return length_;
    }

    [[nodiscard]] jbyte* data() const noexcept {
        return elements_;
    }

  private:
    JNIEnv* env_ = nullptr;
    jbyteArray array_ = nullptr;
    jint release_mode_ = JNI_ABORT;
    jsize length_ = 0;
    jbyte* elements_ = nullptr;
};

class JniIntArrayView final {
  public:
    JniIntArrayView(JNIEnv* env, jintArray array, jint release_mode) noexcept
        : env_(env), array_(array), release_mode_(release_mode) {
        if (env_ != nullptr && array_ != nullptr) {
            length_ = env_->GetArrayLength(array_);
            elements_ = env_->GetIntArrayElements(array_, nullptr);
        }
    }

    ~JniIntArrayView() noexcept {
        if (env_ != nullptr && array_ != nullptr && elements_ != nullptr) {
            env_->ReleaseIntArrayElements(array_, elements_, release_mode_);
        }
    }

    JniIntArrayView(const JniIntArrayView&) = delete;
    JniIntArrayView& operator=(const JniIntArrayView&) = delete;

    [[nodiscard]] bool valid() const noexcept {
        return elements_ != nullptr;
    }

    [[nodiscard]] jsize length() const noexcept {
        return length_;
    }

    [[nodiscard]] jint* data() const noexcept {
        return elements_;
    }

  private:
    JNIEnv* env_ = nullptr;
    jintArray array_ = nullptr;
    jint release_mode_ = JNI_ABORT;
    jsize length_ = 0;
    jint* elements_ = nullptr;
};

class JniFloatArrayView final {
  public:
    JniFloatArrayView(JNIEnv* env, jfloatArray array, jint release_mode) noexcept
        : env_(env), array_(array), release_mode_(release_mode) {
        if (env_ != nullptr && array_ != nullptr) {
            length_ = env_->GetArrayLength(array_);
            elements_ = env_->GetFloatArrayElements(array_, nullptr);
        }
    }

    ~JniFloatArrayView() noexcept {
        if (env_ != nullptr && array_ != nullptr && elements_ != nullptr) {
            env_->ReleaseFloatArrayElements(array_, elements_, release_mode_);
        }
    }

    JniFloatArrayView(const JniFloatArrayView&) = delete;
    JniFloatArrayView& operator=(const JniFloatArrayView&) = delete;

    [[nodiscard]] bool valid() const noexcept {
        return elements_ != nullptr;
    }

    [[nodiscard]] jsize length() const noexcept {
        return length_;
    }

    [[nodiscard]] jfloat* data() const noexcept {
        return elements_;
    }

  private:
    JNIEnv* env_ = nullptr;
    jfloatArray array_ = nullptr;
    jint release_mode_ = JNI_ABORT;
    jsize length_ = 0;
    jfloat* elements_ = nullptr;
};

class JniUtfString final {
  public:
    JniUtfString(JNIEnv* env, jstring value) noexcept : env_(env), string_(value) {
        if (env_ != nullptr && string_ != nullptr) {
            length_ = env_->GetStringUTFLength(string_);
            chars_ = env_->GetStringUTFChars(string_, nullptr);
        }
    }

    ~JniUtfString() noexcept {
        if (env_ != nullptr && string_ != nullptr && chars_ != nullptr) {
            env_->ReleaseStringUTFChars(string_, chars_);
        }
    }

    JniUtfString(const JniUtfString&) = delete;
    JniUtfString& operator=(const JniUtfString&) = delete;

    [[nodiscard]] bool valid() const noexcept {
        return chars_ != nullptr;
    }

    [[nodiscard]] const char* data() const noexcept {
        return chars_;
    }

    [[nodiscard]] jsize length() const noexcept {
        return length_;
    }

  private:
    JNIEnv* env_ = nullptr;
    jstring string_ = nullptr;
    const char* chars_ = nullptr;
    jsize length_ = 0;
};

[[nodiscard]] bool valid_offset(jsize length, jint offset) noexcept {
    return offset >= 0 && offset < length;
}

[[nodiscard]] bool valid_range(jsize length, jint offset, jint count) noexcept {
    if (offset < 0 || count < 0 || offset > length) {
        return false;
    }
    return count <= length - offset;
}

[[nodiscard]] const void* pointer_from_jlong(jlong value) noexcept {
    return reinterpret_cast<const void*>(static_cast<std::uintptr_t>(value));
}

}

extern "C" {

JNIEXPORT void JNICALL Java_jaggl_memory_NativeHeap_allocateHeap(JNIEnv* env, jobject self,
                                                                 jint size) {
    if (auto* existing = read_peer<NativeHeap>(env, self); existing != nullptr) {
        write_peer<NativeHeap>(env, self, nullptr);
        delete existing;
    }
    const std::size_t capacity = size > 0 ? static_cast<std::size_t>(size) : 0U;
    auto* heap = new (std::nothrow) NativeHeap(capacity);
    write_peer<NativeHeap>(env, self, heap);
}

JNIEXPORT void JNICALL Java_jaggl_memory_NativeHeap_deallocateHeap(JNIEnv* env, jobject self) {
    auto* heap = read_peer<NativeHeap>(env, self);
    write_peer<NativeHeap>(env, self, nullptr);
    delete heap;
}

JNIEXPORT jint JNICALL Java_jaggl_memory_NativeHeap_allocateBuffer(JNIEnv* env, jobject self,
                                                                   jint size) {
    auto* heap = read_peer<NativeHeap>(env, self);
    if (heap == nullptr || size < 0) {
        return -1;
    }
    const auto result = heap->allocate_buffer(static_cast<std::size_t>(size));
    if (!result.has_value()) {
        return -1;
    }
    return static_cast<jint>(*result);
}

JNIEXPORT void JNICALL Java_jaggl_memory_NativeHeap_deallocateBuffer(JNIEnv* env, jobject self,
                                                                     jint handle) {
    auto* heap = read_peer<NativeHeap>(env, self);
    if (heap == nullptr) {
        return;
    }
    static_cast<void>(heap->deallocate_buffer(static_cast<std::int32_t>(handle)));
}

JNIEXPORT jlong JNICALL Java_jaggl_memory_NativeHeap_getBufferAddress(JNIEnv* env, jobject self,
                                                                      jint handle) {
    const auto* heap = read_peer<NativeHeap>(env, self);
    if (heap == nullptr) {
        return 0;
    }
    const auto result = heap->buffer_address(static_cast<std::int32_t>(handle));
    if (!result.has_value()) {
        return 0;
    }
    return static_cast<jlong>(*result);
}

JNIEXPORT void JNICALL Java_jaggl_memory_NativeHeap_put(JNIEnv* env, jobject self, jint handle,
                                                        jbyteArray source, jint buffer_offset,
                                                        jint length) {
    auto* heap = read_peer<NativeHeap>(env, self);
    if (heap == nullptr || source == nullptr || buffer_offset < 0 || length < 0) {
        return;
    }
    JniByteArrayView view{env, source, JNI_ABORT};
    if (!view.valid() || length > view.length()) {
        return;
    }
    const auto bytes = std::span<const std::byte>{reinterpret_cast<const std::byte*>(view.data()),
                                                  static_cast<std::size_t>(length)};
    static_cast<void>(heap->put(static_cast<std::int32_t>(handle),
                                static_cast<std::size_t>(buffer_offset), bytes));
}

JNIEXPORT void JNICALL Java_jaggl_memory_NativeHeap_get(JNIEnv* env, jobject self, jint handle,
                                                        jbyteArray destination, jint buffer_offset,
                                                        jint length) {
    const auto* heap = read_peer<NativeHeap>(env, self);
    if (heap == nullptr || destination == nullptr || buffer_offset < 0 || length < 0) {
        return;
    }
    JniByteArrayView view{env, destination, 0};
    if (!view.valid() || length > view.length()) {
        return;
    }
    const auto bytes = std::span<std::byte>{reinterpret_cast<std::byte*>(view.data()),
                                            static_cast<std::size_t>(length)};
    static_cast<void>(heap->get(static_cast<std::int32_t>(handle),
                                static_cast<std::size_t>(buffer_offset), bytes));
}

JNIEXPORT jint JNICALL Java_jaggl_memory_NativeStream_floatToRawIntBits(JNIEnv*, jclass,
                                                                        jfloat value) {
    return std::bit_cast<jint>(value);
}

JNIEXPORT jbyte JNICALL Java_jaggl_memory_NativeStream_getLSB(JNIEnv*, jclass, jint value) {
    const auto bytes = std::bit_cast<std::array<jbyte, sizeof(jint)>>(value);
    return bytes[0];
}

JNIEXPORT jlong JNICALL Java_jaggl_OpenGL_init(JNIEnv* env, jobject self, jobject canvas,
                                               jint red_bits, jint green_bits, jint blue_bits,
                                               jint depth_bits, jint stencil_bits, jint samples) {
    const auto target = open592::jaggl::jni::extract_canvas_target(env, canvas);
    if (!target.has_value()) {
        return 0;
    }

    if (auto* existing = read_peer<OpenGlPeer>(env, self); existing != nullptr) {
        if (open592::jaggl::current_dispatch() == &existing->dispatch) {
            open592::jaggl::set_current_dispatch(nullptr);
        }
        if (g_current_peer == existing) {
            g_current_peer = nullptr;
        }
        existing->context->release();
        write_peer<OpenGlPeer>(env, self, nullptr);
        delete existing;
    }

    std::unique_ptr<OpenGlPeer> peer;
    try {
        peer = std::make_unique<OpenGlPeer>();
        peer->context = open592::jaggl::create_platform_context(create_context_logger());
    } catch (...) {
        return 0;
    }

    const ContextDescriptor descriptor{
        .red_bits = static_cast<std::int32_t>(red_bits),
        .green_bits = static_cast<std::int32_t>(green_bits),
        .blue_bits = static_cast<std::int32_t>(blue_bits),
        .depth_bits = static_cast<std::int32_t>(depth_bits),
        .stencil_bits = static_cast<std::int32_t>(stencil_bits),
        .samples = static_cast<std::int32_t>(samples),
    };

    const auto surface = peer->context->initialize(*target, descriptor);
    if (!surface.has_value()) {
        return 0;
    }

    write_peer<OpenGlPeer>(env, self, peer.release());
    return static_cast<jlong>(*surface);
}

JNIEXPORT jboolean JNICALL Java_jaggl_OpenGL_attachPeer(JNIEnv* env, jobject self) {
    auto* peer = read_peer<OpenGlPeer>(env, self);
    if (peer == nullptr || peer->context == nullptr) {
        return JNI_FALSE;
    }
    const auto result = peer->context->make_current();
    if (!result.has_value()) {
        return JNI_FALSE;
    }
    if (!peer->dispatch_loaded) {
        static_cast<void>(peer->dispatch.load(*peer->context));
        peer->dispatch_loaded = true;
    }
    open592::jaggl::set_current_dispatch(&peer->dispatch);
    g_current_peer = peer;
    return JNI_TRUE;
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_detachPeer(JNIEnv* env, jobject self) {
    auto* peer = read_peer<OpenGlPeer>(env, self);
    if (peer == nullptr) {
        return;
    }
    if (peer->context != nullptr) {
        peer->context->detach();
    }
    if (open592::jaggl::current_dispatch() == &peer->dispatch) {
        open592::jaggl::set_current_dispatch(nullptr);
    }
    if (g_current_peer == peer) {
        g_current_peer = nullptr;
    }
}

JNIEXPORT jlong JNICALL Java_jaggl_OpenGL_prepareSurface(JNIEnv* env, jobject self,
                                                         jobject canvas) {
    auto* peer = read_peer<OpenGlPeer>(env, self);
    if (peer == nullptr || peer->context == nullptr) {
        return -1;
    }
    const auto target = open592::jaggl::jni::extract_canvas_target(env, canvas);
    if (!target.has_value()) {
        return -1;
    }
    const auto handle = peer->context->prepare_surface(*target);
    if (!handle.has_value()) {
        return -1;
    }
    return static_cast<jlong>(*handle);
}

JNIEXPORT jboolean JNICALL Java_jaggl_OpenGL_setSurface(JNIEnv* env, jobject self, jlong surface) {
    auto* peer = read_peer<OpenGlPeer>(env, self);
    if (peer == nullptr || peer->context == nullptr) {
        return JNI_FALSE;
    }
    const auto result = peer->context->set_surface(static_cast<GlSurfaceHandle>(surface));
    return result.has_value() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_releaseSurface(JNIEnv* env, jobject self, jobject,
                                                        jlong surface) {
    auto* peer = read_peer<OpenGlPeer>(env, self);
    if (peer == nullptr || peer->context == nullptr) {
        return;
    }
    peer->context->release_surface(static_cast<GlSurfaceHandle>(surface));
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_surfaceResized(JNIEnv* env, jobject self, jlong surface) {
    auto* peer = read_peer<OpenGlPeer>(env, self);
    if (peer == nullptr || peer->context == nullptr) {
        return;
    }
    peer->context->surface_resized(static_cast<GlSurfaceHandle>(surface));
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_swapBuffers(JNIEnv* env, jobject self) {
    auto* peer = read_peer<OpenGlPeer>(env, self);
    if (peer == nullptr || peer->context == nullptr) {
        return;
    }
    peer->context->swap_buffers();
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_setSwapInterval(JNIEnv* env, jobject self, jint interval) {
    auto* peer = read_peer<OpenGlPeer>(env, self);
    if (peer == nullptr || peer->context == nullptr) {
        return;
    }
    peer->context->set_swap_interval(static_cast<std::int32_t>(interval));
}

JNIEXPORT jboolean JNICALL Java_jaggl_OpenGL_arePbuffersAvailable(JNIEnv* env, jobject self) {
    const auto* peer = read_peer<OpenGlPeer>(env, self);
    if (peer == nullptr || peer->context == nullptr) {
        return JNI_FALSE;
    }
    return peer->context->pbuffers_available() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jlong JNICALL Java_jaggl_OpenGL_createPbuffer(JNIEnv* env, jobject self, jint width,
                                                        jint height) {
    auto* peer = read_peer<OpenGlPeer>(env, self);
    if (peer == nullptr || peer->context == nullptr) {
        return 0;
    }
    const auto handle = peer->context->create_pbuffer(static_cast<std::int32_t>(width),
                                                      static_cast<std::int32_t>(height));
    if (!handle.has_value()) {
        return 0;
    }
    return static_cast<jlong>(*handle);
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_setPbuffer(JNIEnv* env, jobject self, jlong pbuffer) {
    auto* peer = read_peer<OpenGlPeer>(env, self);
    if (peer == nullptr || peer->context == nullptr) {
        return;
    }
    peer->context->set_pbuffer(static_cast<GlPbufferHandle>(pbuffer));
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_releasePbuffer(JNIEnv* env, jobject self, jlong pbuffer) {
    auto* peer = read_peer<OpenGlPeer>(env, self);
    if (peer == nullptr || peer->context == nullptr) {
        return;
    }
    peer->context->release_pbuffer(static_cast<GlPbufferHandle>(pbuffer));
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_release(JNIEnv* env, jobject self) {
    auto* peer = read_peer<OpenGlPeer>(env, self);
    write_peer<OpenGlPeer>(env, self, nullptr);
    if (peer == nullptr) {
        return;
    }
    if (open592::jaggl::current_dispatch() == &peer->dispatch) {
        open592::jaggl::set_current_dispatch(nullptr);
    }
    if (g_current_peer == peer) {
        g_current_peer = nullptr;
    }
    if (peer->context != nullptr) {
        peer->context->release();
    }
    delete peer;
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glActiveTexture(JNIEnv*, jclass, jint texture) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->active_texture != nullptr) {
        d->active_texture(static_cast<std::uint32_t>(texture));
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glAlphaFunc(JNIEnv*, jclass, jint func, jfloat ref) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->alpha_func != nullptr) {
        d->alpha_func(static_cast<std::uint32_t>(func), ref);
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glAttachObjectARB(JNIEnv*, jclass, jlong container,
                                                           jlong object) {
    if (const auto* d = open592::jaggl::current_dispatch(); d != nullptr) {
        d->attach_object_arb(static_cast<std::uint64_t>(container),
                             static_cast<std::uint64_t>(object));
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glBegin(JNIEnv*, jclass, jint mode) {
    if (const auto* d = open592::jaggl::current_dispatch(); d != nullptr && d->begin != nullptr) {
        d->begin(static_cast<std::uint32_t>(mode));
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glBindBufferARB(JNIEnv*, jclass, jint target,
                                                         jint buffer) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->bind_buffer_arb != nullptr) {
        d->bind_buffer_arb(static_cast<std::uint32_t>(target), static_cast<std::uint32_t>(buffer));
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glBindFramebufferEXT(JNIEnv*, jclass, jint target,
                                                              jint framebuffer) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->bind_framebuffer_ext != nullptr) {
        const auto target_u32 = static_cast<std::uint32_t>(target);
        const auto fb_u32 = static_cast<std::uint32_t>(framebuffer);
        if (g_current_peer != nullptr) {
            if (target_u32 == kGlFramebuffer || target_u32 == kGlDrawFramebuffer) {
                g_current_peer->client_draw_fbo = fb_u32;
            }
            if (target_u32 == kGlFramebuffer || target_u32 == kGlReadFramebuffer) {
                g_current_peer->client_read_fbo = fb_u32;
            }
        }
        const std::uint32_t effective_fb = fb_u32 == 0U ? current_default_framebuffer() : fb_u32;
        d->bind_framebuffer_ext(target_u32, effective_fb);
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glBindProgramARB(JNIEnv*, jclass, jint target,
                                                          jint program) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->bind_program_arb != nullptr) {
        d->bind_program_arb(static_cast<std::uint32_t>(target),
                            static_cast<std::uint32_t>(program));
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glBindRenderbufferEXT(JNIEnv*, jclass, jint target,
                                                               jint renderbuffer) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->bind_renderbuffer_ext != nullptr) {
        d->bind_renderbuffer_ext(static_cast<std::uint32_t>(target),
                                 static_cast<std::uint32_t>(renderbuffer));
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glBindTexture(JNIEnv*, jclass, jint target, jint texture) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->bind_texture != nullptr) {
        d->bind_texture(static_cast<std::uint32_t>(target), static_cast<std::uint32_t>(texture));
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glBlendFunc(JNIEnv*, jclass, jint sfactor, jint dfactor) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->blend_func != nullptr) {
        d->blend_func(static_cast<std::uint32_t>(sfactor), static_cast<std::uint32_t>(dfactor));
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glBlitFramebufferEXT(JNIEnv*, jclass, jint src_x0,
                                                              jint src_y0, jint src_x1, jint src_y1,
                                                              jint dst_x0, jint dst_y0, jint dst_x1,
                                                              jint dst_y1, jint mask, jint filter) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->blit_framebuffer_ext != nullptr) {
        d->blit_framebuffer_ext(src_x0, src_y0, src_x1, src_y1, dst_x0, dst_y0, dst_x1, dst_y1,
                                static_cast<std::uint32_t>(mask),
                                static_cast<std::uint32_t>(filter));
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glBufferDataARBa(JNIEnv*, jclass, jint target, jint size,
                                                          jlong address, jint usage) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->buffer_data_arb != nullptr && size >= 0) {
        d->buffer_data_arb(static_cast<std::uint32_t>(target), static_cast<std::ptrdiff_t>(size),
                           pointer_from_jlong(address), static_cast<std::uint32_t>(usage));
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glBufferDataARBub(JNIEnv* env, jclass, jint target,
                                                           jint size, jbyteArray data, jint offset,
                                                           jint usage) {
    const auto* d = open592::jaggl::current_dispatch();
    if (d == nullptr || d->buffer_data_arb == nullptr || size < 0) {
        return;
    }
    if (data == nullptr) {
        d->buffer_data_arb(static_cast<std::uint32_t>(target), static_cast<std::ptrdiff_t>(size),
                           nullptr, static_cast<std::uint32_t>(usage));
        return;
    }
    JniByteArrayView view{env, data, JNI_ABORT};
    if (!view.valid() || !valid_range(view.length(), offset, size)) {
        return;
    }
    d->buffer_data_arb(static_cast<std::uint32_t>(target), static_cast<std::ptrdiff_t>(size),
                       view.data() + offset, static_cast<std::uint32_t>(usage));
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glBufferSubDataARB(JNIEnv* env, jclass, jint target,
                                                            jint buffer_offset, jint size,
                                                            jbyteArray data, jint data_offset) {
    const auto* d = open592::jaggl::current_dispatch();
    if (d == nullptr || d->buffer_sub_data_arb == nullptr || data == nullptr || buffer_offset < 0 ||
        size < 0) {
        return;
    }
    JniByteArrayView view{env, data, JNI_ABORT};
    if (!view.valid() || !valid_range(view.length(), data_offset, size)) {
        return;
    }
    d->buffer_sub_data_arb(static_cast<std::uint32_t>(target),
                           static_cast<std::ptrdiff_t>(buffer_offset),
                           static_cast<std::ptrdiff_t>(size), view.data() + data_offset);
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glCallList(JNIEnv*, jclass, jint list) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->call_list != nullptr) {
        d->call_list(static_cast<std::uint32_t>(list));
    }
}

JNIEXPORT jint JNICALL Java_jaggl_OpenGL_glCheckFramebufferStatusEXT(JNIEnv*, jclass, jint target) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->check_framebuffer_status_ext != nullptr) {
        return static_cast<jint>(
            d->check_framebuffer_status_ext(static_cast<std::uint32_t>(target)));
    }
    return 0;
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glClear(JNIEnv*, jclass, jint mask) {
    if (const auto* d = open592::jaggl::current_dispatch(); d != nullptr && d->clear != nullptr) {
        d->clear(static_cast<std::uint32_t>(mask));
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glClearColor(JNIEnv*, jclass, jfloat red, jfloat green,
                                                      jfloat blue, jfloat alpha) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->clear_color != nullptr) {
        d->clear_color(red, green, blue, alpha);
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glClearDepth(JNIEnv*, jclass, jfloat depth) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->clear_depth != nullptr) {
        d->clear_depth(static_cast<double>(depth));
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glClientActiveTexture(JNIEnv*, jclass, jint texture) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->client_active_texture != nullptr) {
        d->client_active_texture(static_cast<std::uint32_t>(texture));
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glColor3f(JNIEnv*, jclass, jfloat red, jfloat green,
                                                   jfloat blue) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->color_3f != nullptr) {
        d->color_3f(red, green, blue);
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glColor3ub(JNIEnv*, jclass, jbyte red, jbyte green,
                                                    jbyte blue) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->color_3ub != nullptr) {
        d->color_3ub(static_cast<std::uint8_t>(red), static_cast<std::uint8_t>(green),
                     static_cast<std::uint8_t>(blue));
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glColor4f(JNIEnv*, jclass, jfloat red, jfloat green,
                                                   jfloat blue, jfloat alpha) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->color_4f != nullptr) {
        d->color_4f(red, green, blue, alpha);
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glColor4ub(JNIEnv*, jclass, jbyte red, jbyte green,
                                                    jbyte blue, jbyte alpha) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->color_4ub != nullptr) {
        d->color_4ub(static_cast<std::uint8_t>(red), static_cast<std::uint8_t>(green),
                     static_cast<std::uint8_t>(blue), static_cast<std::uint8_t>(alpha));
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glColorMask(JNIEnv*, jclass, jboolean red, jboolean green,
                                                     jboolean blue, jboolean alpha) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->color_mask != nullptr) {
        d->color_mask(static_cast<std::uint8_t>(red != JNI_FALSE ? 1U : 0U),
                      static_cast<std::uint8_t>(green != JNI_FALSE ? 1U : 0U),
                      static_cast<std::uint8_t>(blue != JNI_FALSE ? 1U : 0U),
                      static_cast<std::uint8_t>(alpha != JNI_FALSE ? 1U : 0U));
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glColorMaterial(JNIEnv*, jclass, jint face, jint mode) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->color_material != nullptr) {
        d->color_material(static_cast<std::uint32_t>(face), static_cast<std::uint32_t>(mode));
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glColorPointer(JNIEnv*, jclass, jint size, jint type,
                                                        jint stride, jlong pointer) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->color_pointer != nullptr) {
        d->color_pointer(size, static_cast<std::uint32_t>(type), stride,
                         pointer_from_jlong(pointer));
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glCompileShaderARB(JNIEnv*, jclass, jlong shader) {
    if (const auto* d = open592::jaggl::current_dispatch(); d != nullptr) {
        d->compile_shader_arb(static_cast<std::uint64_t>(shader));
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glCopyPixels(JNIEnv*, jclass, jint x, jint y, jint width,
                                                      jint height, jint type) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->copy_pixels != nullptr) {
        ScopedDefaultReadResolve resolve_guard{};
        d->copy_pixels(x, y, width, height, static_cast<std::uint32_t>(type));
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glCopyTexImage2D(JNIEnv*, jclass, jint target, jint level,
                                                          jint internal_format, jint x, jint y,
                                                          jint width, jint height, jint border) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->copy_tex_image_2d != nullptr) {
        ScopedDefaultReadResolve resolve_guard{};
        d->copy_tex_image_2d(static_cast<std::uint32_t>(target), level,
                             static_cast<std::uint32_t>(internal_format), x, y, width, height,
                             border);
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glCopyTexSubImage2D(JNIEnv*, jclass, jint target,
                                                             jint level, jint xoffset, jint yoffset,
                                                             jint x, jint y, jint width,
                                                             jint height) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->copy_tex_sub_image_2d != nullptr) {
        ScopedDefaultReadResolve resolve_guard{};
        d->copy_tex_sub_image_2d(static_cast<std::uint32_t>(target), level, xoffset, yoffset, x, y,
                                 width, height);
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glCopyTexSubImage3D(JNIEnv*, jclass, jint target,
                                                             jint level, jint xoffset, jint yoffset,
                                                             jint zoffset, jint x, jint y,
                                                             jint width, jint height) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->copy_tex_sub_image_3d != nullptr) {
        ScopedDefaultReadResolve resolve_guard{};
        d->copy_tex_sub_image_3d(static_cast<std::uint32_t>(target), level, xoffset, yoffset,
                                 zoffset, x, y, width, height);
    }
}

JNIEXPORT jlong JNICALL Java_jaggl_OpenGL_glCreateProgramObjectARB(JNIEnv*, jclass) {
    if (const auto* d = open592::jaggl::current_dispatch(); d != nullptr) {
        return static_cast<jlong>(d->create_program_object_arb());
    }
    return 0;
}

JNIEXPORT jlong JNICALL Java_jaggl_OpenGL_glCreateShaderObjectARB(JNIEnv*, jclass,
                                                                  jint shader_type) {
    if (const auto* d = open592::jaggl::current_dispatch(); d != nullptr) {
        return static_cast<jlong>(
            d->create_shader_object_arb(static_cast<std::uint32_t>(shader_type)));
    }
    return 0;
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glCullFace(JNIEnv*, jclass, jint mode) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->cull_face != nullptr) {
        d->cull_face(static_cast<std::uint32_t>(mode));
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glDeleteBuffersARB(JNIEnv* env, jclass, jint count,
                                                            jintArray buffers, jint offset) {
    const auto* d = open592::jaggl::current_dispatch();
    if (d == nullptr || d->delete_buffers_arb == nullptr || buffers == nullptr) {
        return;
    }
    JniIntArrayView view{env, buffers, JNI_ABORT};
    if (!view.valid() || !valid_range(view.length(), offset, count)) {
        return;
    }
    d->delete_buffers_arb(count, reinterpret_cast<const std::uint32_t*>(view.data() + offset));
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glDeleteFramebuffersEXT(JNIEnv* env, jclass, jint count,
                                                                 jintArray framebuffers,
                                                                 jint offset) {
    const auto* d = open592::jaggl::current_dispatch();
    if (d == nullptr || d->delete_framebuffers_ext == nullptr || framebuffers == nullptr) {
        return;
    }
    JniIntArrayView view{env, framebuffers, JNI_ABORT};
    if (!view.valid() || !valid_range(view.length(), offset, count)) {
        return;
    }
    d->delete_framebuffers_ext(count, reinterpret_cast<const std::uint32_t*>(view.data() + offset));
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glDeleteLists(JNIEnv*, jclass, jint list, jint range) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->delete_lists != nullptr) {
        d->delete_lists(static_cast<std::uint32_t>(list), range);
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glDeleteObjectARB(JNIEnv*, jclass, jlong object) {
    if (const auto* d = open592::jaggl::current_dispatch(); d != nullptr) {
        d->delete_object_arb(static_cast<std::uint64_t>(object));
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glDeleteProgramARB(JNIEnv*, jclass, jint program) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->delete_programs_arb != nullptr) {
        const auto id = static_cast<std::uint32_t>(program);
        d->delete_programs_arb(1, &id);
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glDeleteRenderbuffersEXT(JNIEnv* env, jclass, jint count,
                                                                  jintArray renderbuffers,
                                                                  jint offset) {
    const auto* d = open592::jaggl::current_dispatch();
    if (d == nullptr || d->delete_renderbuffers_ext == nullptr || renderbuffers == nullptr) {
        return;
    }
    JniIntArrayView view{env, renderbuffers, JNI_ABORT};
    if (!view.valid() || !valid_range(view.length(), offset, count)) {
        return;
    }
    d->delete_renderbuffers_ext(count,
                                reinterpret_cast<const std::uint32_t*>(view.data() + offset));
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glDeleteTextures(JNIEnv* env, jclass, jint count,
                                                          jintArray textures, jint offset) {
    const auto* d = open592::jaggl::current_dispatch();
    if (d == nullptr || d->delete_textures == nullptr || textures == nullptr) {
        return;
    }
    JniIntArrayView view{env, textures, JNI_ABORT};
    if (!view.valid() || !valid_range(view.length(), offset, count)) {
        return;
    }
    d->delete_textures(count, reinterpret_cast<const std::uint32_t*>(view.data() + offset));
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glDepthFunc(JNIEnv*, jclass, jint func) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->depth_func != nullptr) {
        d->depth_func(static_cast<std::uint32_t>(func));
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glDepthMask(JNIEnv*, jclass, jboolean flag) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->depth_mask != nullptr) {
        d->depth_mask(static_cast<std::uint8_t>(flag != JNI_FALSE ? 1U : 0U));
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glDetachObjectARB(JNIEnv*, jclass, jlong container,
                                                           jlong attached) {
    if (const auto* d = open592::jaggl::current_dispatch(); d != nullptr) {
        d->detach_object_arb(static_cast<std::uint64_t>(container),
                             static_cast<std::uint64_t>(attached));
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glDisable(JNIEnv*, jclass, jint cap) {
    if (const auto* d = open592::jaggl::current_dispatch(); d != nullptr && d->disable != nullptr) {
        d->disable(static_cast<std::uint32_t>(cap));
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glDisableClientState(JNIEnv*, jclass, jint array) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->disable_client_state != nullptr) {
        d->disable_client_state(static_cast<std::uint32_t>(array));
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glDrawArrays(JNIEnv*, jclass, jint mode, jint first,
                                                      jint count) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->draw_arrays != nullptr) {
        d->draw_arrays(static_cast<std::uint32_t>(mode), first, count);
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glDrawBuffer(JNIEnv*, jclass, jint mode) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->draw_buffer != nullptr) {
        const bool is_default = g_current_peer == nullptr || g_current_peer->client_draw_fbo == 0U;
        d->draw_buffer(remap_default_buffer_mode(static_cast<std::uint32_t>(mode), is_default));
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glDrawBuffersARB(JNIEnv* env, jclass, jint count,
                                                          jintArray bufs, jint offset) {
    const auto* d = open592::jaggl::current_dispatch();
    if (d == nullptr || d->draw_buffers_arb == nullptr || bufs == nullptr) {
        return;
    }
    JniIntArrayView view{env, bufs, JNI_ABORT};
    if (!view.valid() || !valid_range(view.length(), offset, count)) {
        return;
    }
    const bool is_default = g_current_peer == nullptr || g_current_peer->client_draw_fbo == 0U;
    if (is_default && current_default_framebuffer() != 0U && count > 0) {
        std::vector<std::uint32_t> remapped(static_cast<std::size_t>(count));
        for (jint i = 0; i < count; ++i) {
            remapped[static_cast<std::size_t>(i)] = remap_default_buffer_mode(
                static_cast<std::uint32_t>(view.data()[offset + i]), true);
        }
        d->draw_buffers_arb(count, remapped.data());
        return;
    }
    d->draw_buffers_arb(count, reinterpret_cast<const std::uint32_t*>(view.data() + offset));
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glDrawElements(JNIEnv*, jclass, jint mode, jint count,
                                                        jint type, jlong indices) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->draw_elements != nullptr) {
        d->draw_elements(static_cast<std::uint32_t>(mode), count, static_cast<std::uint32_t>(type),
                         pointer_from_jlong(indices));
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glDrawPixelsi(JNIEnv* env, jclass, jint width, jint height,
                                                       jint format, jint type, jintArray pixels,
                                                       jint offset) {
    const auto* d = open592::jaggl::current_dispatch();
    if (d == nullptr || d->draw_pixels == nullptr || pixels == nullptr) {
        return;
    }
    JniIntArrayView view{env, pixels, JNI_ABORT};
    if (!view.valid() || !valid_offset(view.length(), offset)) {
        return;
    }
    d->draw_pixels(width, height, static_cast<std::uint32_t>(format),
                   static_cast<std::uint32_t>(type), view.data() + offset);
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glDrawPixelsub(JNIEnv* env, jclass, jint width,
                                                        jint height, jint format, jint type,
                                                        jbyteArray pixels, jint offset) {
    const auto* d = open592::jaggl::current_dispatch();
    if (d == nullptr || d->draw_pixels == nullptr || pixels == nullptr) {
        return;
    }
    JniByteArrayView view{env, pixels, JNI_ABORT};
    if (!view.valid() || !valid_offset(view.length(), offset)) {
        return;
    }
    d->draw_pixels(width, height, static_cast<std::uint32_t>(format),
                   static_cast<std::uint32_t>(type), view.data() + offset);
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glEnable(JNIEnv*, jclass, jint cap) {
    if (const auto* d = open592::jaggl::current_dispatch(); d != nullptr && d->enable != nullptr) {
        d->enable(static_cast<std::uint32_t>(cap));
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glEnableClientState(JNIEnv*, jclass, jint array) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->enable_client_state != nullptr) {
        d->enable_client_state(static_cast<std::uint32_t>(array));
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glEnd(JNIEnv*, jclass) {
    if (const auto* d = open592::jaggl::current_dispatch(); d != nullptr && d->end != nullptr) {
        d->end();
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glEndList(JNIEnv*, jclass) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->end_list != nullptr) {
        d->end_list();
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glFinish(JNIEnv*, jclass) {
    if (const auto* d = open592::jaggl::current_dispatch(); d != nullptr && d->finish != nullptr) {
        d->finish();
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glFlush(JNIEnv*, jclass) {
    if (const auto* d = open592::jaggl::current_dispatch(); d != nullptr && d->flush != nullptr) {
        d->flush();
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glFogf(JNIEnv*, jclass, jint pname, jfloat param) {
    if (const auto* d = open592::jaggl::current_dispatch(); d != nullptr && d->fogf != nullptr) {
        d->fogf(static_cast<std::uint32_t>(pname), param);
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glFogfv(JNIEnv* env, jclass, jint pname,
                                                 jfloatArray params, jint offset) {
    const auto* d = open592::jaggl::current_dispatch();
    if (d == nullptr || d->fogfv == nullptr || params == nullptr) {
        return;
    }
    JniFloatArrayView view{env, params, JNI_ABORT};
    if (!view.valid() || !valid_offset(view.length(), offset)) {
        return;
    }
    d->fogfv(static_cast<std::uint32_t>(pname), view.data() + offset);
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glFogi(JNIEnv*, jclass, jint pname, jint param) {
    if (const auto* d = open592::jaggl::current_dispatch(); d != nullptr && d->fogi != nullptr) {
        d->fogi(static_cast<std::uint32_t>(pname), param);
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glFramebufferRenderbufferEXT(JNIEnv*, jclass, jint target,
                                                                      jint attachment,
                                                                      jint renderbuffer_target,
                                                                      jint renderbuffer) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->framebuffer_renderbuffer_ext != nullptr) {
        d->framebuffer_renderbuffer_ext(static_cast<std::uint32_t>(target),
                                        static_cast<std::uint32_t>(attachment),
                                        static_cast<std::uint32_t>(renderbuffer_target),
                                        static_cast<std::uint32_t>(renderbuffer));
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glFramebufferTexture2DEXT(JNIEnv*, jclass, jint target,
                                                                   jint attachment, jint textarget,
                                                                   jint texture, jint level) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->framebuffer_texture_2d_ext != nullptr) {
        d->framebuffer_texture_2d_ext(
            static_cast<std::uint32_t>(target), static_cast<std::uint32_t>(attachment),
            static_cast<std::uint32_t>(textarget), static_cast<std::uint32_t>(texture), level);
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glFramebufferTexture3DEXT(JNIEnv*, jclass, jint target,
                                                                   jint attachment, jint textarget,
                                                                   jint texture, jint level,
                                                                   jint zoffset) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->framebuffer_texture_3d_ext != nullptr) {
        d->framebuffer_texture_3d_ext(static_cast<std::uint32_t>(target),
                                      static_cast<std::uint32_t>(attachment),
                                      static_cast<std::uint32_t>(textarget),
                                      static_cast<std::uint32_t>(texture), level, zoffset);
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glFrustum(JNIEnv*, jclass, jdouble left, jdouble right,
                                                   jdouble bottom, jdouble top, jdouble z_near,
                                                   jdouble z_far) {
    if (const auto* d = open592::jaggl::current_dispatch(); d != nullptr && d->frustum != nullptr) {
        d->frustum(left, right, bottom, top, z_near, z_far);
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glGenBuffersARB(JNIEnv* env, jclass, jint count,
                                                         jintArray buffers, jint offset) {
    const auto* d = open592::jaggl::current_dispatch();
    if (d == nullptr || d->gen_buffers_arb == nullptr || buffers == nullptr) {
        return;
    }
    JniIntArrayView view{env, buffers, 0};
    if (!view.valid() || !valid_range(view.length(), offset, count)) {
        return;
    }
    d->gen_buffers_arb(count, reinterpret_cast<std::uint32_t*>(view.data() + offset));
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glGenerateMipmapEXT(JNIEnv*, jclass, jint target) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->generate_mipmap_ext != nullptr) {
        d->generate_mipmap_ext(static_cast<std::uint32_t>(target));
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glGenFramebuffersEXT(JNIEnv* env, jclass, jint count,
                                                              jintArray framebuffers, jint offset) {
    const auto* d = open592::jaggl::current_dispatch();
    if (d == nullptr || d->gen_framebuffers_ext == nullptr || framebuffers == nullptr) {
        return;
    }
    JniIntArrayView view{env, framebuffers, 0};
    if (!view.valid() || !valid_range(view.length(), offset, count)) {
        return;
    }
    d->gen_framebuffers_ext(count, reinterpret_cast<std::uint32_t*>(view.data() + offset));
}

JNIEXPORT jint JNICALL Java_jaggl_OpenGL_glGenLists(JNIEnv*, jclass, jint range) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->gen_lists != nullptr) {
        return static_cast<jint>(d->gen_lists(range));
    }
    return 0;
}

JNIEXPORT jint JNICALL Java_jaggl_OpenGL_glGenProgramARB(JNIEnv*, jclass) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->gen_programs_arb != nullptr) {
        std::uint32_t program = 0U;
        d->gen_programs_arb(1, &program);
        return static_cast<jint>(program);
    }
    return 0;
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glGenRenderbuffersEXT(JNIEnv* env, jclass, jint count,
                                                               jintArray renderbuffers,
                                                               jint offset) {
    const auto* d = open592::jaggl::current_dispatch();
    if (d == nullptr || d->gen_renderbuffers_ext == nullptr || renderbuffers == nullptr) {
        return;
    }
    JniIntArrayView view{env, renderbuffers, 0};
    if (!view.valid() || !valid_range(view.length(), offset, count)) {
        return;
    }
    d->gen_renderbuffers_ext(count, reinterpret_cast<std::uint32_t*>(view.data() + offset));
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glGenTextures(JNIEnv* env, jclass, jint count,
                                                       jintArray textures, jint offset) {
    const auto* d = open592::jaggl::current_dispatch();
    if (d == nullptr || d->gen_textures == nullptr || textures == nullptr) {
        return;
    }
    JniIntArrayView view{env, textures, 0};
    if (!view.valid() || !valid_range(view.length(), offset, count)) {
        return;
    }
    d->gen_textures(count, reinterpret_cast<std::uint32_t*>(view.data() + offset));
}

JNIEXPORT jint JNICALL Java_jaggl_OpenGL_glGetError(JNIEnv*, jclass) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->get_error != nullptr) {
        return static_cast<jint>(d->get_error());
    }
    return 0;
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glGetFloatv(JNIEnv* env, jclass, jint pname,
                                                     jfloatArray params, jint offset) {
    const auto* d = open592::jaggl::current_dispatch();
    if (d == nullptr || d->get_floatv == nullptr || params == nullptr) {
        return;
    }
    JniFloatArrayView view{env, params, 0};
    if (!view.valid() || !valid_offset(view.length(), offset)) {
        return;
    }
    d->get_floatv(static_cast<std::uint32_t>(pname), view.data() + offset);
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glGetInfoLogARB(JNIEnv* env, jclass, jlong object,
                                                         jint max_length, jintArray length_array,
                                                         jint length_offset, jbyteArray log_array,
                                                         jint log_offset) {
    const auto* d = open592::jaggl::current_dispatch();
    if (d == nullptr || log_array == nullptr || max_length <= 0) {
        return;
    }
    JniByteArrayView log_view{env, log_array, 0};
    if (!log_view.valid() || log_offset < 0 || log_offset >= log_view.length()) {
        return;
    }
    const jint bounded_max = std::min<jint>(max_length, log_view.length() - log_offset);
    if (length_array != nullptr) {
        JniIntArrayView length_view{env, length_array, 0};
        if (!length_view.valid() || !valid_offset(length_view.length(), length_offset)) {
            return;
        }
        d->get_info_log_arb(static_cast<std::uint64_t>(object), bounded_max,
                            reinterpret_cast<std::int32_t*>(length_view.data() + length_offset),
                            reinterpret_cast<char*>(log_view.data() + log_offset));
        return;
    }
    d->get_info_log_arb(static_cast<std::uint64_t>(object), bounded_max, nullptr,
                        reinterpret_cast<char*>(log_view.data() + log_offset));
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glGetIntegerv(JNIEnv* env, jclass, jint pname,
                                                       jintArray params, jint offset) {
    const auto* d = open592::jaggl::current_dispatch();
    if (d == nullptr || d->get_integerv == nullptr || params == nullptr) {
        return;
    }
    JniIntArrayView view{env, params, 0};
    if (!view.valid() || !valid_offset(view.length(), offset)) {
        return;
    }
    d->get_integerv(static_cast<std::uint32_t>(pname),
                    reinterpret_cast<std::int32_t*>(view.data() + offset));
    const auto pname_u32 = static_cast<std::uint32_t>(pname);
    const std::uint32_t default_fb = current_default_framebuffer();
    if (default_fb != 0U &&
        (pname_u32 == kGlFramebufferBinding || pname_u32 == kGlReadFramebufferBinding) &&
        static_cast<std::uint32_t>(view.data()[offset]) == default_fb) {
        view.data()[offset] = 0;
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glGetObjectParameterivARB(JNIEnv* env, jclass,
                                                                   jlong object, jint pname,
                                                                   jintArray params, jint offset) {
    const auto* d = open592::jaggl::current_dispatch();
    if (d == nullptr || params == nullptr) {
        return;
    }
    JniIntArrayView view{env, params, 0};
    if (!view.valid() || !valid_offset(view.length(), offset)) {
        return;
    }
    d->get_object_parameteriv_arb(static_cast<std::uint64_t>(object),
                                  static_cast<std::uint32_t>(pname),
                                  reinterpret_cast<std::int32_t*>(view.data() + offset));
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glGetProgramivARB(JNIEnv* env, jclass, jint target,
                                                           jint pname, jintArray params,
                                                           jint offset) {
    const auto* d = open592::jaggl::current_dispatch();
    if (d == nullptr || d->get_programiv_arb == nullptr || params == nullptr) {
        return;
    }
    JniIntArrayView view{env, params, 0};
    if (!view.valid() || !valid_offset(view.length(), offset)) {
        return;
    }
    d->get_programiv_arb(static_cast<std::uint32_t>(target), static_cast<std::uint32_t>(pname),
                         reinterpret_cast<std::int32_t*>(view.data() + offset));
}

JNIEXPORT jstring JNICALL Java_jaggl_OpenGL_glGetString(JNIEnv* env, jclass, jint name) {
    const auto* d = open592::jaggl::current_dispatch();
    if (env == nullptr || d == nullptr || d->get_string == nullptr) {
        return nullptr;
    }
    const std::uint8_t* raw = d->get_string(static_cast<std::uint32_t>(name));
    if (raw == nullptr) {
        return nullptr;
    }
    return env->NewStringUTF(reinterpret_cast<const char*>(raw));
}

JNIEXPORT jint JNICALL Java_jaggl_OpenGL_glGetUniformLocationARB(JNIEnv* env, jclass, jlong program,
                                                                 jstring name) {
    const auto* d = open592::jaggl::current_dispatch();
    if (d == nullptr || name == nullptr) {
        return -1;
    }
    JniUtfString utf{env, name};
    if (!utf.valid()) {
        return -1;
    }
    return static_cast<jint>(
        d->get_uniform_location_arb(static_cast<std::uint64_t>(program), utf.data()));
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glHint(JNIEnv*, jclass, jint target, jint mode) {
    if (const auto* d = open592::jaggl::current_dispatch(); d != nullptr && d->hint != nullptr) {
        d->hint(static_cast<std::uint32_t>(target), static_cast<std::uint32_t>(mode));
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glLightf(JNIEnv*, jclass, jint light, jint pname,
                                                  jfloat param) {
    if (const auto* d = open592::jaggl::current_dispatch(); d != nullptr && d->lightf != nullptr) {
        d->lightf(static_cast<std::uint32_t>(light), static_cast<std::uint32_t>(pname), param);
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glLightfv(JNIEnv* env, jclass, jint light, jint pname,
                                                   jfloatArray params, jint offset) {
    const auto* d = open592::jaggl::current_dispatch();
    if (d == nullptr || d->lightfv == nullptr || params == nullptr) {
        return;
    }
    JniFloatArrayView view{env, params, JNI_ABORT};
    if (!view.valid() || !valid_offset(view.length(), offset)) {
        return;
    }
    d->lightfv(static_cast<std::uint32_t>(light), static_cast<std::uint32_t>(pname),
               view.data() + offset);
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glLightModelfv(JNIEnv* env, jclass, jint pname,
                                                        jfloatArray params, jint offset) {
    const auto* d = open592::jaggl::current_dispatch();
    if (d == nullptr || d->light_modelfv == nullptr || params == nullptr) {
        return;
    }
    JniFloatArrayView view{env, params, JNI_ABORT};
    if (!view.valid() || !valid_offset(view.length(), offset)) {
        return;
    }
    d->light_modelfv(static_cast<std::uint32_t>(pname), view.data() + offset);
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glLineWidth(JNIEnv*, jclass, jfloat width) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->line_width != nullptr) {
        d->line_width(width);
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glLinkProgramARB(JNIEnv*, jclass, jlong program) {
    if (const auto* d = open592::jaggl::current_dispatch(); d != nullptr) {
        d->link_program_arb(static_cast<std::uint64_t>(program));
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glLoadIdentity(JNIEnv*, jclass) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->load_identity != nullptr) {
        d->load_identity();
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glLoadMatrixf(JNIEnv* env, jclass, jfloatArray matrix,
                                                       jint offset) {
    const auto* d = open592::jaggl::current_dispatch();
    if (d == nullptr || d->load_matrixf == nullptr || matrix == nullptr) {
        return;
    }
    JniFloatArrayView view{env, matrix, JNI_ABORT};
    if (!view.valid() || !valid_range(view.length(), offset, 16)) {
        return;
    }
    d->load_matrixf(view.data() + offset);
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glMaterialfv(JNIEnv* env, jclass, jint face, jint pname,
                                                      jfloatArray params, jint offset) {
    const auto* d = open592::jaggl::current_dispatch();
    if (d == nullptr || d->materialfv == nullptr || params == nullptr) {
        return;
    }
    JniFloatArrayView view{env, params, JNI_ABORT};
    if (!view.valid() || !valid_offset(view.length(), offset)) {
        return;
    }
    d->materialfv(static_cast<std::uint32_t>(face), static_cast<std::uint32_t>(pname),
                  view.data() + offset);
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glMatrixMode(JNIEnv*, jclass, jint mode) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->matrix_mode != nullptr) {
        d->matrix_mode(static_cast<std::uint32_t>(mode));
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glMultiTexCoord2f(JNIEnv*, jclass, jint target, jfloat s,
                                                           jfloat t) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->multi_tex_coord_2f != nullptr) {
        d->multi_tex_coord_2f(static_cast<std::uint32_t>(target), s, t);
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glMultiTexCoord2i(JNIEnv*, jclass, jint target, jint s,
                                                           jint t) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->multi_tex_coord_2i != nullptr) {
        d->multi_tex_coord_2i(static_cast<std::uint32_t>(target), s, t);
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glMultMatrixf(JNIEnv* env, jclass, jfloatArray matrix,
                                                       jint offset) {
    const auto* d = open592::jaggl::current_dispatch();
    if (d == nullptr || d->mult_matrixf == nullptr || matrix == nullptr) {
        return;
    }
    JniFloatArrayView view{env, matrix, JNI_ABORT};
    if (!view.valid() || !valid_range(view.length(), offset, 16)) {
        return;
    }
    d->mult_matrixf(view.data() + offset);
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glNewList(JNIEnv*, jclass, jint list, jint mode) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->new_list != nullptr) {
        d->new_list(static_cast<std::uint32_t>(list), static_cast<std::uint32_t>(mode));
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glNormal3f(JNIEnv*, jclass, jfloat nx, jfloat ny,
                                                    jfloat nz) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->normal_3f != nullptr) {
        d->normal_3f(nx, ny, nz);
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glNormalPointer(JNIEnv*, jclass, jint type, jint stride,
                                                         jlong pointer) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->normal_pointer != nullptr) {
        d->normal_pointer(static_cast<std::uint32_t>(type), stride, pointer_from_jlong(pointer));
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glOrtho(JNIEnv*, jclass, jdouble left, jdouble right,
                                                 jdouble bottom, jdouble top, jdouble z_near,
                                                 jdouble z_far) {
    if (const auto* d = open592::jaggl::current_dispatch(); d != nullptr && d->ortho != nullptr) {
        d->ortho(left, right, bottom, top, z_near, z_far);
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glPixelStorei(JNIEnv*, jclass, jint pname, jint param) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->pixel_storei != nullptr) {
        d->pixel_storei(static_cast<std::uint32_t>(pname), param);
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glPixelTransferf(JNIEnv*, jclass, jint pname,
                                                          jfloat param) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->pixel_transferf != nullptr) {
        d->pixel_transferf(static_cast<std::uint32_t>(pname), param);
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glPixelZoom(JNIEnv*, jclass, jfloat xfactor,
                                                     jfloat yfactor) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->pixel_zoom != nullptr) {
        d->pixel_zoom(xfactor, yfactor);
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glPointSize(JNIEnv*, jclass, jfloat size) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->point_size != nullptr) {
        d->point_size(size);
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glPolygonMode(JNIEnv*, jclass, jint face, jint mode) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->polygon_mode != nullptr) {
        d->polygon_mode(static_cast<std::uint32_t>(face), static_cast<std::uint32_t>(mode));
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glPopAttrib(JNIEnv*, jclass) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->pop_attrib != nullptr) {
        d->pop_attrib();
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glPopMatrix(JNIEnv*, jclass) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->pop_matrix != nullptr) {
        d->pop_matrix();
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glProgramLocalParameter4fARB(JNIEnv*, jclass, jint target,
                                                                      jint index, jfloat x,
                                                                      jfloat y, jfloat z,
                                                                      jfloat w) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->program_local_parameter_4f_arb != nullptr) {
        d->program_local_parameter_4f_arb(static_cast<std::uint32_t>(target),
                                          static_cast<std::uint32_t>(index), x, y, z, w);
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glProgramLocalParameter4fvARB(JNIEnv* env, jclass,
                                                                       jint target, jint index,
                                                                       jfloatArray params,
                                                                       jint offset) {
    const auto* d = open592::jaggl::current_dispatch();
    if (d == nullptr || d->program_local_parameter_4fv_arb == nullptr || params == nullptr) {
        return;
    }
    JniFloatArrayView view{env, params, JNI_ABORT};
    if (!view.valid() || !valid_range(view.length(), offset, 4)) {
        return;
    }
    d->program_local_parameter_4fv_arb(static_cast<std::uint32_t>(target),
                                       static_cast<std::uint32_t>(index), view.data() + offset);
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glProgramStringARB(JNIEnv* env, jclass, jint target,
                                                            jint format, jstring source) {
    const auto* d = open592::jaggl::current_dispatch();
    if (d == nullptr || d->program_string_arb == nullptr || source == nullptr) {
        return;
    }
    JniUtfString utf{env, source};
    if (!utf.valid()) {
        return;
    }
    d->program_string_arb(static_cast<std::uint32_t>(target), static_cast<std::uint32_t>(format),
                          static_cast<std::int32_t>(utf.length()), utf.data());
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glPushAttrib(JNIEnv*, jclass, jint mask) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->push_attrib != nullptr) {
        d->push_attrib(static_cast<std::uint32_t>(mask));
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glPushMatrix(JNIEnv*, jclass) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->push_matrix != nullptr) {
        d->push_matrix();
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glRasterPos2i(JNIEnv*, jclass, jint x, jint y) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->raster_pos_2i != nullptr) {
        d->raster_pos_2i(x, y);
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glReadBuffer(JNIEnv*, jclass, jint mode) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->read_buffer != nullptr) {
        const bool is_default = g_current_peer == nullptr || g_current_peer->client_read_fbo == 0U;
        d->read_buffer(remap_default_buffer_mode(static_cast<std::uint32_t>(mode), is_default));
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glReadPixelsi(JNIEnv* env, jclass, jint x, jint y,
                                                       jint width, jint height, jint format,
                                                       jint type, jintArray pixels, jint offset) {
    const auto* d = open592::jaggl::current_dispatch();
    if (d == nullptr || d->read_pixels == nullptr || pixels == nullptr) {
        return;
    }
    JniIntArrayView view{env, pixels, 0};
    if (!view.valid() || !valid_offset(view.length(), offset)) {
        return;
    }
    ScopedDefaultReadResolve resolve_guard{};
    d->read_pixels(x, y, width, height, static_cast<std::uint32_t>(format),
                   static_cast<std::uint32_t>(type), view.data() + offset);
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glReadPixelsub(JNIEnv* env, jclass, jint x, jint y,
                                                        jint width, jint height, jint format,
                                                        jint type, jbyteArray pixels, jint offset) {
    const auto* d = open592::jaggl::current_dispatch();
    if (d == nullptr || d->read_pixels == nullptr || pixels == nullptr) {
        return;
    }
    JniByteArrayView view{env, pixels, 0};
    if (!view.valid() || !valid_offset(view.length(), offset)) {
        return;
    }
    ScopedDefaultReadResolve resolve_guard{};
    d->read_pixels(x, y, width, height, static_cast<std::uint32_t>(format),
                   static_cast<std::uint32_t>(type), view.data() + offset);
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glRenderbufferStorageEXT(JNIEnv*, jclass, jint target,
                                                                  jint internal_format, jint width,
                                                                  jint height) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->renderbuffer_storage_ext != nullptr) {
        d->renderbuffer_storage_ext(static_cast<std::uint32_t>(target),
                                    static_cast<std::uint32_t>(internal_format), width, height);
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glRenderbufferStorageMultisampleEXT(
    JNIEnv*, jclass, jint target, jint samples, jint internal_format, jint width, jint height) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->renderbuffer_storage_multisample_ext != nullptr) {
        d->renderbuffer_storage_multisample_ext(static_cast<std::uint32_t>(target), samples,
                                                static_cast<std::uint32_t>(internal_format), width,
                                                height);
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glRotatef(JNIEnv*, jclass, jfloat angle, jfloat x,
                                                   jfloat y, jfloat z) {
    if (const auto* d = open592::jaggl::current_dispatch(); d != nullptr && d->rotatef != nullptr) {
        d->rotatef(angle, x, y, z);
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glScalef(JNIEnv*, jclass, jfloat x, jfloat y, jfloat z) {
    if (const auto* d = open592::jaggl::current_dispatch(); d != nullptr && d->scalef != nullptr) {
        d->scalef(x, y, z);
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glScissor(JNIEnv*, jclass, jint x, jint y, jint width,
                                                   jint height) {
    if (const auto* d = open592::jaggl::current_dispatch(); d != nullptr && d->scissor != nullptr) {
        d->scissor(x, y, width, height);
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glShadeModel(JNIEnv*, jclass, jint mode) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->shade_model != nullptr) {
        d->shade_model(static_cast<std::uint32_t>(mode));
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glShaderSourceARB(JNIEnv* env, jclass, jlong shader,
                                                           jstring source) {
    const auto* d = open592::jaggl::current_dispatch();
    if (d == nullptr || source == nullptr) {
        return;
    }
    JniUtfString utf{env, source};
    if (!utf.valid()) {
        return;
    }
    const char* text = utf.data();
    const auto length = static_cast<std::int32_t>(utf.length());
    d->shader_source_arb(static_cast<std::uint64_t>(shader), 1, &text, &length);
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glTexCoord2f(JNIEnv*, jclass, jfloat s, jfloat t) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->tex_coord_2f != nullptr) {
        d->tex_coord_2f(s, t);
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glTexCoord2i(JNIEnv*, jclass, jint s, jint t) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->tex_coord_2i != nullptr) {
        d->tex_coord_2i(s, t);
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glTexCoord3f(JNIEnv*, jclass, jfloat s, jfloat t,
                                                      jfloat r) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->tex_coord_3f != nullptr) {
        d->tex_coord_3f(s, t, r);
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glTexCoordPointer(JNIEnv*, jclass, jint size, jint type,
                                                           jint stride, jlong pointer) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->tex_coord_pointer != nullptr) {
        d->tex_coord_pointer(size, static_cast<std::uint32_t>(type), stride,
                             pointer_from_jlong(pointer));
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glTexEnvf(JNIEnv*, jclass, jint target, jint pname,
                                                   jfloat param) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->tex_envf != nullptr) {
        d->tex_envf(static_cast<std::uint32_t>(target), static_cast<std::uint32_t>(pname), param);
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glTexEnvfv(JNIEnv* env, jclass, jint target, jint pname,
                                                    jfloatArray params, jint offset) {
    const auto* d = open592::jaggl::current_dispatch();
    if (d == nullptr || d->tex_envfv == nullptr || params == nullptr) {
        return;
    }
    JniFloatArrayView view{env, params, JNI_ABORT};
    if (!view.valid() || !valid_offset(view.length(), offset)) {
        return;
    }
    d->tex_envfv(static_cast<std::uint32_t>(target), static_cast<std::uint32_t>(pname),
                 view.data() + offset);
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glTexEnvi(JNIEnv*, jclass, jint target, jint pname,
                                                   jint param) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->tex_envi != nullptr) {
        d->tex_envi(static_cast<std::uint32_t>(target), static_cast<std::uint32_t>(pname), param);
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glTexGenfv(JNIEnv* env, jclass, jint coord, jint pname,
                                                    jfloatArray params, jint offset) {
    const auto* d = open592::jaggl::current_dispatch();
    if (d == nullptr || d->tex_genfv == nullptr || params == nullptr) {
        return;
    }
    JniFloatArrayView view{env, params, JNI_ABORT};
    if (!view.valid() || !valid_offset(view.length(), offset)) {
        return;
    }
    d->tex_genfv(static_cast<std::uint32_t>(coord), static_cast<std::uint32_t>(pname),
                 view.data() + offset);
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glTexGeni(JNIEnv*, jclass, jint coord, jint pname,
                                                   jint param) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->tex_geni != nullptr) {
        d->tex_geni(static_cast<std::uint32_t>(coord), static_cast<std::uint32_t>(pname), param);
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glTexImage1Dub(JNIEnv* env, jclass, jint target,
                                                        jint level, jint internal_format,
                                                        jint width, jint border, jint format,
                                                        jint type, jbyteArray pixels, jint offset) {
    const auto* d = open592::jaggl::current_dispatch();
    if (d == nullptr || d->tex_image_1d == nullptr) {
        return;
    }
    if (pixels == nullptr) {
        d->tex_image_1d(static_cast<std::uint32_t>(target), level, internal_format, width, border,
                        static_cast<std::uint32_t>(format), static_cast<std::uint32_t>(type),
                        nullptr);
        return;
    }
    JniByteArrayView view{env, pixels, JNI_ABORT};
    if (!view.valid() || !valid_offset(view.length(), offset)) {
        return;
    }
    d->tex_image_1d(static_cast<std::uint32_t>(target), level, internal_format, width, border,
                    static_cast<std::uint32_t>(format), static_cast<std::uint32_t>(type),
                    view.data() + offset);
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glTexImage2Df(JNIEnv* env, jclass, jint target, jint level,
                                                       jint internal_format, jint width,
                                                       jint height, jint border, jint format,
                                                       jint type, jfloatArray pixels, jint offset) {
    const auto* d = open592::jaggl::current_dispatch();
    if (d == nullptr || d->tex_image_2d == nullptr) {
        return;
    }
    if (pixels == nullptr) {
        d->tex_image_2d(static_cast<std::uint32_t>(target), level, internal_format, width, height,
                        border, static_cast<std::uint32_t>(format),
                        static_cast<std::uint32_t>(type), nullptr);
        return;
    }
    JniFloatArrayView view{env, pixels, JNI_ABORT};
    if (!view.valid() || !valid_offset(view.length(), offset)) {
        return;
    }
    d->tex_image_2d(static_cast<std::uint32_t>(target), level, internal_format, width, height,
                    border, static_cast<std::uint32_t>(format), static_cast<std::uint32_t>(type),
                    view.data() + offset);
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glTexImage2Di(JNIEnv* env, jclass, jint target, jint level,
                                                       jint internal_format, jint width,
                                                       jint height, jint border, jint format,
                                                       jint type, jintArray pixels, jint offset) {
    const auto* d = open592::jaggl::current_dispatch();
    if (d == nullptr || d->tex_image_2d == nullptr) {
        return;
    }
    if (pixels == nullptr) {
        d->tex_image_2d(static_cast<std::uint32_t>(target), level, internal_format, width, height,
                        border, static_cast<std::uint32_t>(format),
                        static_cast<std::uint32_t>(type), nullptr);
        return;
    }
    JniIntArrayView view{env, pixels, JNI_ABORT};
    if (!view.valid() || !valid_offset(view.length(), offset)) {
        return;
    }
    d->tex_image_2d(static_cast<std::uint32_t>(target), level, internal_format, width, height,
                    border, static_cast<std::uint32_t>(format), static_cast<std::uint32_t>(type),
                    view.data() + offset);
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glTexImage2Dub(JNIEnv* env, jclass, jint target,
                                                        jint level, jint internal_format,
                                                        jint width, jint height, jint border,
                                                        jint format, jint type, jbyteArray pixels,
                                                        jint offset) {
    const auto* d = open592::jaggl::current_dispatch();
    if (d == nullptr || d->tex_image_2d == nullptr) {
        return;
    }
    if (pixels == nullptr) {
        d->tex_image_2d(static_cast<std::uint32_t>(target), level, internal_format, width, height,
                        border, static_cast<std::uint32_t>(format),
                        static_cast<std::uint32_t>(type), nullptr);
        return;
    }
    JniByteArrayView view{env, pixels, JNI_ABORT};
    if (!view.valid() || !valid_offset(view.length(), offset)) {
        return;
    }
    d->tex_image_2d(static_cast<std::uint32_t>(target), level, internal_format, width, height,
                    border, static_cast<std::uint32_t>(format), static_cast<std::uint32_t>(type),
                    view.data() + offset);
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glTexImage3Dub(JNIEnv* env, jclass, jint target,
                                                        jint level, jint internal_format,
                                                        jint width, jint height, jint depth,
                                                        jint border, jint format, jint type,
                                                        jbyteArray pixels, jint offset) {
    const auto* d = open592::jaggl::current_dispatch();
    if (d == nullptr || d->tex_image_3d == nullptr) {
        return;
    }
    if (pixels == nullptr) {
        d->tex_image_3d(static_cast<std::uint32_t>(target), level, internal_format, width, height,
                        depth, border, static_cast<std::uint32_t>(format),
                        static_cast<std::uint32_t>(type), nullptr);
        return;
    }
    JniByteArrayView view{env, pixels, JNI_ABORT};
    if (!view.valid() || !valid_offset(view.length(), offset)) {
        return;
    }
    d->tex_image_3d(static_cast<std::uint32_t>(target), level, internal_format, width, height,
                    depth, border, static_cast<std::uint32_t>(format),
                    static_cast<std::uint32_t>(type), view.data() + offset);
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glTexParameterf(JNIEnv*, jclass, jint target, jint pname,
                                                         jfloat param) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->tex_parameterf != nullptr) {
        d->tex_parameterf(static_cast<std::uint32_t>(target), static_cast<std::uint32_t>(pname),
                          param);
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glTexParameteri(JNIEnv*, jclass, jint target, jint pname,
                                                         jint param) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->tex_parameteri != nullptr) {
        d->tex_parameteri(static_cast<std::uint32_t>(target), static_cast<std::uint32_t>(pname),
                          param);
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glTexSubImage2Df(JNIEnv* env, jclass, jint target,
                                                          jint level, jint xoffset, jint yoffset,
                                                          jint width, jint height, jint format,
                                                          jint type, jfloatArray pixels,
                                                          jint offset) {
    const auto* d = open592::jaggl::current_dispatch();
    if (d == nullptr || d->tex_sub_image_2d == nullptr || pixels == nullptr) {
        return;
    }
    JniFloatArrayView view{env, pixels, JNI_ABORT};
    if (!view.valid() || !valid_offset(view.length(), offset)) {
        return;
    }
    d->tex_sub_image_2d(static_cast<std::uint32_t>(target), level, xoffset, yoffset, width, height,
                        static_cast<std::uint32_t>(format), static_cast<std::uint32_t>(type),
                        view.data() + offset);
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glTexSubImage2Di(JNIEnv* env, jclass, jint target,
                                                          jint level, jint xoffset, jint yoffset,
                                                          jint width, jint height, jint format,
                                                          jint type, jintArray pixels,
                                                          jint offset) {
    const auto* d = open592::jaggl::current_dispatch();
    if (d == nullptr || d->tex_sub_image_2d == nullptr || pixels == nullptr) {
        return;
    }
    JniIntArrayView view{env, pixels, JNI_ABORT};
    if (!view.valid() || !valid_offset(view.length(), offset)) {
        return;
    }
    d->tex_sub_image_2d(static_cast<std::uint32_t>(target), level, xoffset, yoffset, width, height,
                        static_cast<std::uint32_t>(format), static_cast<std::uint32_t>(type),
                        view.data() + offset);
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glTexSubImage2Dub(JNIEnv* env, jclass, jint target,
                                                           jint level, jint xoffset, jint yoffset,
                                                           jint width, jint height, jint format,
                                                           jint type, jbyteArray pixels,
                                                           jint offset) {
    const auto* d = open592::jaggl::current_dispatch();
    if (d == nullptr || d->tex_sub_image_2d == nullptr || pixels == nullptr) {
        return;
    }
    JniByteArrayView view{env, pixels, JNI_ABORT};
    if (!view.valid() || !valid_offset(view.length(), offset)) {
        return;
    }
    d->tex_sub_image_2d(static_cast<std::uint32_t>(target), level, xoffset, yoffset, width, height,
                        static_cast<std::uint32_t>(format), static_cast<std::uint32_t>(type),
                        view.data() + offset);
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glTranslatef(JNIEnv*, jclass, jfloat x, jfloat y,
                                                      jfloat z) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->translatef != nullptr) {
        d->translatef(x, y, z);
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glUniform1fARB(JNIEnv*, jclass, jint location, jfloat v0) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->uniform_1f_arb != nullptr) {
        d->uniform_1f_arb(location, v0);
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glUniform1iARB(JNIEnv*, jclass, jint location, jint v0) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->uniform_1i_arb != nullptr) {
        d->uniform_1i_arb(location, v0);
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glUniform2fARB(JNIEnv*, jclass, jint location, jfloat v0,
                                                        jfloat v1) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->uniform_2f_arb != nullptr) {
        d->uniform_2f_arb(location, v0, v1);
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glUniform3fARB(JNIEnv*, jclass, jint location, jfloat v0,
                                                        jfloat v1, jfloat v2) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->uniform_3f_arb != nullptr) {
        d->uniform_3f_arb(location, v0, v1, v2);
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glUniform4fARB(JNIEnv*, jclass, jint location, jfloat v0,
                                                        jfloat v1, jfloat v2, jfloat v3) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->uniform_4f_arb != nullptr) {
        d->uniform_4f_arb(location, v0, v1, v2, v3);
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glUseProgramObjectARB(JNIEnv*, jclass, jlong program) {
    if (const auto* d = open592::jaggl::current_dispatch(); d != nullptr) {
        d->use_program_object_arb(static_cast<std::uint64_t>(program));
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glVertex2f(JNIEnv*, jclass, jfloat x, jfloat y) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->vertex_2f != nullptr) {
        d->vertex_2f(x, y);
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glVertex2i(JNIEnv*, jclass, jint x, jint y) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->vertex_2i != nullptr) {
        d->vertex_2i(x, y);
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glVertex3f(JNIEnv*, jclass, jfloat x, jfloat y, jfloat z) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->vertex_3f != nullptr) {
        d->vertex_3f(x, y, z);
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glVertexPointer(JNIEnv*, jclass, jint size, jint type,
                                                         jint stride, jlong pointer) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->vertex_pointer != nullptr) {
        d->vertex_pointer(size, static_cast<std::uint32_t>(type), stride,
                          pointer_from_jlong(pointer));
    }
}

JNIEXPORT void JNICALL Java_jaggl_OpenGL_glViewport(JNIEnv*, jclass, jint x, jint y, jint width,
                                                    jint height) {
    if (const auto* d = open592::jaggl::current_dispatch();
        d != nullptr && d->viewport != nullptr) {
        d->viewport(x, y, width, height);
    }
}
}
