#include "jawt_bridge.hpp"
#include "jni_internal.hpp"
#include "open592/logging/logger.hpp"

#include <algorithm>
#include <array>
#include <atomic>
#include <cstddef>
#include <cstdint>
#include <jni.h>
#include <memory>
#include <mutex>
#include <utility>
#include <vector>

namespace open592::sw3d::jni {

namespace {

std::atomic<JavaVM*> g_jvm{nullptr};
std::array<std::atomic<jfieldID>, static_cast<std::size_t>(PeerKind::Count)> g_field_ids{};
thread_local JNIEnv* g_active_env = nullptr;
std::mutex g_logger_mutex;
std::unique_ptr<open592::logging::Logger> g_logger;

[[nodiscard]] open592::logging::Logger make_sw3d_logger() {
    std::scoped_lock lock{g_logger_mutex};
    if (g_logger == nullptr) {
        const auto config = open592::logging::load_config_from_env("sw3d");
        g_logger = std::make_unique<open592::logging::Logger>(
            open592::logging::Logger::create(config, "sw3d"));
    }
    return g_logger->child("toolkit");
}

void clear_exception(JNIEnv* env) noexcept {
    if (env != nullptr && env->ExceptionCheck() == JNI_TRUE) {
        env->ExceptionClear();
    }
}

}

void set_cached_jvm(JavaVM* vm) noexcept {
    g_jvm.store(vm, std::memory_order_release);
}

JavaVM* cached_jvm() noexcept {
    return g_jvm.load(std::memory_order_acquire);
}

void reset_cached_field_ids() noexcept {
    for (auto& slot : g_field_ids) {
        slot.store(nullptr, std::memory_order_release);
    }
}

JNIEnv* current_thread_env() noexcept {
    if (g_active_env != nullptr) {
        return g_active_env;
    }
    JavaVM* vm = cached_jvm();
    if (vm == nullptr) {
        return nullptr;
    }
    void* raw_env = nullptr;
    if (vm->GetEnv(&raw_env, JNI_VERSION_1_8) == JNI_OK) {
        return static_cast<JNIEnv*>(raw_env);
    }
    return nullptr;
}

ScopedActiveEnv::ScopedActiveEnv(JNIEnv* env) noexcept : previous_(g_active_env) {
    g_active_env = env;
}

ScopedActiveEnv::~ScopedActiveEnv() noexcept {
    g_active_env = previous_;
}

jfieldID resolve_nativeid_field(JNIEnv* env, jobject obj, PeerKind kind) noexcept {
    const auto idx = static_cast<std::size_t>(kind);
    jfieldID cached = g_field_ids[idx].load(std::memory_order_acquire);
    if (cached != nullptr) {
        return cached;
    }
    jclass cls = env->GetObjectClass(obj);
    if (cls == nullptr) {
        clear_exception(env);
        return nullptr;
    }
    jfieldID fid = env->GetFieldID(cls, "nativeid", "J");
    env->DeleteLocalRef(cls);
    if (fid == nullptr) {
        clear_exception(env);
        return nullptr;
    }
    g_field_ids[idx].store(fid, std::memory_order_release);
    return fid;
}

bool QaBridgeState::invoke_texture_meta(std::int16_t id) noexcept {
    JNIEnv* env = current_thread_env();
    if (env == nullptr) {
        return false;
    }
    jobject qa_local = nullptr;
    jmethodID mid = nullptr;
    {
        std::scoped_lock lock{mutex};
        if (!alive || qa_ref == nullptr || mid_r == nullptr) {
            return false;
        }
        qa_local = env->NewLocalRef(qa_ref);
        mid = mid_r;
    }
    if (qa_local == nullptr) {
        return false;
    }
    const jboolean ok = env->CallBooleanMethod(qa_local, mid, static_cast<jshort>(id));
    clear_exception(env);
    env->DeleteLocalRef(qa_local);
    return ok == JNI_TRUE;
}

bool QaBridgeState::invoke_texture_pixels(std::int16_t id) noexcept {
    JNIEnv* env = current_thread_env();
    if (env == nullptr) {
        return false;
    }
    jobject qa_local = nullptr;
    jmethodID mid = nullptr;
    {
        std::scoped_lock lock{mutex};
        if (!alive || qa_ref == nullptr || mid_sa == nullptr) {
            return false;
        }
        qa_local = env->NewLocalRef(qa_ref);
        mid = mid_sa;
    }
    if (qa_local == nullptr) {
        return false;
    }
    const jboolean ok = env->CallBooleanMethod(qa_local, mid, static_cast<jshort>(id));
    clear_exception(env);
    env->DeleteLocalRef(qa_local);
    return ok == JNI_TRUE;
}

void QaBridgeState::invoke_gc() noexcept {
    JNIEnv* env = current_thread_env();
    if (env == nullptr) {
        return;
    }
    jobject qa_local = nullptr;
    jmethodID mid = nullptr;
    {
        std::scoped_lock lock{mutex};
        if (!alive || qa_ref == nullptr || mid_ha == nullptr) {
            return;
        }
        qa_local = env->NewLocalRef(qa_ref);
        mid = mid_ha;
    }
    if (qa_local == nullptr) {
        return;
    }
    env->CallVoidMethod(qa_local, mid);
    clear_exception(env);
    env->DeleteLocalRef(qa_local);
}

jobject QaBridgeState::allocate_shadow_wrapper(JNIEnv* env) noexcept {
    if (env == nullptr) {
        return nullptr;
    }
    jobject qa_local = nullptr;
    jmethodID mid = nullptr;
    {
        std::scoped_lock lock{mutex};
        if (!alive || qa_ref == nullptr || mid_alloc_p == nullptr) {
            return nullptr;
        }
        qa_local = env->NewLocalRef(qa_ref);
        mid = mid_alloc_p;
    }
    if (qa_local == nullptr) {
        return nullptr;
    }
    jobject shadow_obj = env->CallObjectMethod(qa_local, mid);
    clear_exception(env);
    env->DeleteLocalRef(qa_local);
    return shadow_obj;
}

void QaBridgeState::invalidate(JNIEnv* env) noexcept {
    jweak old_ref = nullptr;
    {
        std::scoped_lock lock{mutex};
        alive = false;
        old_ref = qa_ref;
        qa_ref = nullptr;
        mid_r = nullptr;
        mid_sa = nullptr;
        mid_ha = nullptr;
        mid_alloc_p = nullptr;
    }
    if (env != nullptr && old_ref != nullptr) {
        env->DeleteWeakGlobalRef(old_ref);
    }
}

}

using namespace open592::sw3d;
using namespace open592::sw3d::jni;

extern "C" {

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void*) {
    set_cached_jvm(vm);
    reset_cached_field_ids();
    return JNI_VERSION_1_8;
}

JNIEXPORT void JNICALL JNI_OnUnload(JavaVM*, void*) {
    reset_cached_field_ids();
    set_cached_jvm(nullptr);
}

JNIEXPORT void JNICALL Java_qa_K(JNIEnv* env, jobject self, jobject, jint, jint) {
    ScopedActiveEnv active_env{env};
    destroy_peer<ToolkitPeer>(env, self, PeerKind::Qa);

    auto* peer = new ToolkitPeer();
    peer->toolkit = std::make_shared<SoftwareToolkit>(make_sw3d_logger());
    peer->bridge = std::make_shared<QaBridgeState>();
    peer->bridge->qa_ref = env->NewWeakGlobalRef(self);

    jclass cls = env->GetObjectClass(self);
    if (cls != nullptr) {
        peer->bridge->mid_r = env->GetMethodID(cls, "R", "(S)Z");
        if (env->ExceptionCheck() == JNI_TRUE) {
            env->ExceptionClear();
            peer->bridge->mid_r = nullptr;
        }
        peer->bridge->mid_sa = env->GetMethodID(cls, "sa", "(S)Z");
        if (env->ExceptionCheck() == JNI_TRUE) {
            env->ExceptionClear();
            peer->bridge->mid_sa = nullptr;
        }
        peer->bridge->mid_ha = env->GetMethodID(cls, "ha", "()V");
        if (env->ExceptionCheck() == JNI_TRUE) {
            env->ExceptionClear();
            peer->bridge->mid_ha = nullptr;
        }
        peer->bridge->mid_alloc_p = env->GetMethodID(cls, "SA", "()Ljava/lang/Object;");
        if (env->ExceptionCheck() == JNI_TRUE) {
            env->ExceptionClear();
            peer->bridge->mid_alloc_p = nullptr;
        }
        env->DeleteLocalRef(cls);
    }

    ToolkitCallbacks callbacks{};
    std::shared_ptr<QaBridgeState> bridge_ref = peer->bridge;
    callbacks.request_texture_meta = [bridge_ref](std::int16_t id) {
        return bridge_ref->invoke_texture_meta(id);
    };
    callbacks.request_texture_pixels = [bridge_ref](std::int16_t id) {
        return bridge_ref->invoke_texture_pixels(id);
    };
    callbacks.request_gc = [bridge_ref]() { bridge_ref->invoke_gc(); };
    peer->toolkit->set_callbacks(std::move(callbacks));

    write_peer(env, self, PeerKind::Qa, peer);
    make_sw3d_logger().info("sw3d.initialized", "Initialized sw3d native software toolkit.");
}

JNIEXPORT void JNICALL Java_qa_FA(JNIEnv* env, jobject self) {
    auto* peer = read_peer<ToolkitPeer>(env, self, PeerKind::Qa);
    if (peer == nullptr) {
        return;
    }
    if (peer->toolkit != nullptr) {
        peer->toolkit->shutdown();
    }
}

JNIEXPORT void JNICALL Java_qa_EA(JNIEnv* env, jobject self) {
    auto* peer = read_peer<ToolkitPeer>(env, self, PeerKind::Qa);
    if (peer == nullptr) {
        return;
    }
    write_peer<ToolkitPeer>(env, self, PeerKind::Qa, nullptr);
    if (peer->toolkit != nullptr) {
        peer->toolkit->shutdown();
    }
    if (peer->bridge != nullptr) {
        peer->bridge->invalidate(env);
    }
    delete peer;
    make_sw3d_logger().debug("sw3d.shutdown", "Shut down sw3d native software toolkit.");
}

JNIEXPORT void JNICALL Java_qa_PA(JNIEnv* env, jobject self, jobject surface_obj) {
    auto* peer = read_peer<ToolkitPeer>(env, self, PeerKind::Qa);
    if (peer == nullptr || peer->toolkit == nullptr) {
        return;
    }
    auto* surface_peer = read_peer<SurfacePeer>(env, surface_obj, PeerKind::Za);
    peer->toolkit->bind_surface(surface_peer != nullptr ? surface_peer->surface.get() : nullptr);
}

JNIEXPORT void JNICALL Java_qa_I(JNIEnv* env, jobject self, jobject heap_obj) {
    auto* peer = read_peer<ToolkitPeer>(env, self, PeerKind::Qa);
    if (peer == nullptr || peer->toolkit == nullptr) {
        return;
    }
    auto* heap_peer = read_peer<HeapPeer>(env, heap_obj, PeerKind::Na);
    peer->toolkit->bind_heap(heap_peer != nullptr ? heap_peer->heap.get() : nullptr);
}

JNIEXPORT void JNICALL Java_qa_ea(JNIEnv* env, jobject self, jobject matrix_obj) {
    auto* peer = read_peer<ToolkitPeer>(env, self, PeerKind::Qa);
    if (peer == nullptr || peer->toolkit == nullptr) {
        return;
    }
    auto* mat_peer = read_peer<MatrixPeer>(env, matrix_obj, PeerKind::I);
    peer->toolkit->set_camera_matrix(mat_peer != nullptr ? mat_peer->matrix : nullptr);
}

JNIEXPORT void JNICALL Java_qa_H(JNIEnv* env, jobject self, jint cx, jint cy, jint sx, jint sy) {
    auto* peer = read_peer<ToolkitPeer>(env, self, PeerKind::Qa);
    if (peer != nullptr && peer->toolkit != nullptr) {
        peer->toolkit->set_projection(cx, cy, sx, sy);
    }
}

JNIEXPORT void JNICALL Java_qa_OA(JNIEnv* env, jobject self, jint left, jint top, jint right,
                                  jint bottom) {
    auto* peer = read_peer<ToolkitPeer>(env, self, PeerKind::Qa);
    if (peer != nullptr && peer->toolkit != nullptr) {
        peer->toolkit->set_clip_rect(left, top, right, bottom);
    }
}

JNIEXPORT void JNICALL Java_qa_fa(JNIEnv* env, jobject self, jint left, jint top, jint right,
                                  jint bottom) {
    auto* peer = read_peer<ToolkitPeer>(env, self, PeerKind::Qa);
    if (peer != nullptr && peer->toolkit != nullptr) {
        peer->toolkit->intersect_clip_rect(left, top, right, bottom);
    }
}

JNIEXPORT void JNICALL Java_qa_e(JNIEnv* env, jobject self) {
    auto* peer = read_peer<ToolkitPeer>(env, self, PeerKind::Qa);
    if (peer != nullptr && peer->toolkit != nullptr) {
        peer->toolkit->reset_clip_rect();
    }
}

JNIEXPORT void JNICALL Java_qa_da(JNIEnv* env, jobject self, jintArray out_arr) {
    auto* peer = read_peer<ToolkitPeer>(env, self, PeerKind::Qa);
    if (peer == nullptr || peer->toolkit == nullptr || out_arr == nullptr) {
        return;
    }
    if (env->GetArrayLength(out_arr) < 4) {
        return;
    }
    std::int32_t rect[4]{};
    peer->toolkit->get_clip_rect(rect);
    env->SetIntArrayRegion(out_arr, 0, 4, reinterpret_cast<const jint*>(rect));
}

JNIEXPORT void JNICALL Java_qa_ia(JNIEnv* env, jobject self, jint near_z, jint far_z) {
    auto* peer = read_peer<ToolkitPeer>(env, self, PeerKind::Qa);
    if (peer != nullptr && peer->toolkit != nullptr) {
        peer->toolkit->set_clip_planes(near_z, far_z);
    }
}

JNIEXPORT jint JNICALL Java_qa_a(JNIEnv* env, jobject self) {
    auto* peer = read_peer<ToolkitPeer>(env, self, PeerKind::Qa);
    return (peer != nullptr && peer->toolkit != nullptr) ? peer->toolkit->near_z() : 50;
}

JNIEXPORT jint JNICALL Java_qa_YA(JNIEnv* env, jobject self) {
    auto* peer = read_peer<ToolkitPeer>(env, self, PeerKind::Qa);
    return (peer != nullptr && peer->toolkit != nullptr) ? peer->toolkit->far_z() : 3500;
}

JNIEXPORT void JNICALL Java_qa_g(JNIEnv* env, jobject self, jfloat l_param, jfloat bb_param) {
    auto* peer = read_peer<ToolkitPeer>(env, self, PeerKind::Qa);
    if (peer != nullptr && peer->toolkit != nullptr) {
        peer->toolkit->set_depth_curve(l_param, bb_param);
    }
}

JNIEXPORT jfloat JNICALL Java_qa_W(JNIEnv* env, jobject self) {
    auto* peer = read_peer<ToolkitPeer>(env, self, PeerKind::Qa);
    return (peer != nullptr && peer->toolkit != nullptr) ? peer->toolkit->depth_curve_l() : 0.0F;
}

JNIEXPORT jfloat JNICALL Java_qa_xa(JNIEnv* env, jobject self) {
    auto* peer = read_peer<ToolkitPeer>(env, self, PeerKind::Qa);
    return (peer != nullptr && peer->toolkit != nullptr) ? peer->toolkit->depth_curve_bb() : 0.0F;
}

JNIEXPORT void JNICALL Java_qa_B(JNIEnv* env, jobject self, jfloat ambient) {
    auto* peer = read_peer<ToolkitPeer>(env, self, PeerKind::Qa);
    if (peer != nullptr && peer->toolkit != nullptr) {
        peer->toolkit->set_ambient(ambient);
    }
}

JNIEXPORT void JNICALL Java_qa_T(JNIEnv* env, jobject self, jint color, jfloat diffuse,
                                 jfloat back_diffuse, jfloat dx, jfloat dy, jfloat dz) {
    auto* peer = read_peer<ToolkitPeer>(env, self, PeerKind::Qa);
    if (peer != nullptr && peer->toolkit != nullptr) {
        peer->toolkit->set_sun(color, diffuse, back_diffuse, dx, dy, dz);
    }
}

JNIEXPORT void JNICALL Java_qa_za(JNIEnv* env, jobject self, jint count, jintArray packed5,
                                  jfloatArray intensities) {
    auto* peer = read_peer<ToolkitPeer>(env, self, PeerKind::Qa);
    if (peer == nullptr || peer->toolkit == nullptr) {
        return;
    }
    ScopedIntArray p_arr{env, packed5};
    ScopedFloatArray i_arr{env, intensities};
    peer->toolkit->set_point_lights(count, p_arr.span(), i_arr.span());
}

JNIEXPORT void JNICALL Java_qa_UA(JNIEnv* env, jobject self, jint color, jint depth, jint param3) {
    auto* peer = read_peer<ToolkitPeer>(env, self, PeerKind::Qa);
    if (peer != nullptr && peer->toolkit != nullptr) {
        peer->toolkit->set_fog(color, depth, param3);
    }
}

JNIEXPORT void JNICALL Java_qa_AA(JNIEnv* env, jobject self, jint water_y, jint color, jint depth,
                                  jint param4) {
    auto* peer = read_peer<ToolkitPeer>(env, self, PeerKind::Qa);
    if (peer != nullptr && peer->toolkit != nullptr) {
        peer->toolkit->begin_underwater(water_y, color, depth, param4);
    }
}

JNIEXPORT void JNICALL Java_qa_GA(JNIEnv* env, jobject self, jint water_y, jint color, jint depth,
                                  jint param4) {
    auto* peer = read_peer<ToolkitPeer>(env, self, PeerKind::Qa);
    if (peer != nullptr && peer->toolkit != nullptr) {
        peer->toolkit->update_underwater(water_y, color, depth, param4);
    }
}

JNIEXPORT void JNICALL Java_qa_l(JNIEnv* env, jobject self) {
    auto* peer = read_peer<ToolkitPeer>(env, self, PeerKind::Qa);
    if (peer != nullptr && peer->toolkit != nullptr) {
        peer->toolkit->end_underwater();
    }
}

JNIEXPORT void JNICALL Java_qa_MA(JNIEnv* env, jobject self, jint value) {
    auto* peer = read_peer<ToolkitPeer>(env, self, PeerKind::Qa);
    if (peer != nullptr && peer->toolkit != nullptr) {
        peer->toolkit->set_shadow_mode(value);
    }
}

JNIEXPORT void JNICALL Java_qa_ma(JNIEnv* env, jobject self, jint tick_ms) {
    auto* peer = read_peer<ToolkitPeer>(env, self, PeerKind::Qa);
    if (peer != nullptr && peer->toolkit != nullptr) {
        peer->toolkit->advance_texture_clock(tick_ms);
    }
}

JNIEXPORT void JNICALL Java_qa_aa(JNIEnv* env, jobject self, jshort id, jbyte, jbyte,
                                  jboolean opaque, jboolean skip_texture, jboolean, jbyte u_speed,
                                  jbyte v_speed, jbyte effect, jint avg_hsl, jint, jboolean,
                                  jboolean) {
    auto* peer = read_peer<ToolkitPeer>(env, self, PeerKind::Qa);
    if (peer != nullptr && peer->toolkit != nullptr) {
        peer->toolkit->upload_texture_meta(id, opaque == JNI_TRUE, skip_texture == JNI_TRUE,
                                           u_speed, v_speed, effect, avg_hsl);
    }
}

JNIEXPORT void JNICALL Java_qa_q(JNIEnv* env, jobject self, jshort id, jbyte, jbyte,
                                 jboolean opaque, jboolean skip_texture, jboolean, jbyte u_speed,
                                 jbyte v_speed, jbyte effect, jint avg_hsl, jint, jboolean,
                                 jboolean, jintArray pixels) {
    auto* peer = read_peer<ToolkitPeer>(env, self, PeerKind::Qa);
    if (peer == nullptr || peer->toolkit == nullptr) {
        return;
    }
    ScopedIntArray px{env, pixels};
    peer->toolkit->upload_texture_pixels(id, opaque == JNI_TRUE, skip_texture == JNI_TRUE, u_speed,
                                         v_speed, effect, avg_hsl, px.span());
}

JNIEXPORT void JNICALL Java_qa_p(JNIEnv* env, jobject self, jint argb) {
    auto* peer = read_peer<ToolkitPeer>(env, self, PeerKind::Qa);
    if (peer != nullptr && peer->toolkit != nullptr) {
        peer->toolkit->clear(static_cast<std::uint32_t>(argb));
    }
}

JNIEXPORT void JNICALL Java_qa_O(JNIEnv* env, jobject self, jint x, jint y, jint w, jint h,
                                 jint argb, jint blend_mode) {
    auto* peer = read_peer<ToolkitPeer>(env, self, PeerKind::Qa);
    if (peer != nullptr && peer->toolkit != nullptr) {
        peer->toolkit->fill_rect(x, y, w, h, static_cast<std::uint32_t>(argb), blend_mode);
    }
}

JNIEXPORT void JNICALL Java_qa_b(JNIEnv* env, jobject self, jint x, jint y, jint length, jint argb,
                                 jint blend_mode) {
    auto* peer = read_peer<ToolkitPeer>(env, self, PeerKind::Qa);
    if (peer != nullptr && peer->toolkit != nullptr) {
        peer->toolkit->draw_hline(x, y, length, static_cast<std::uint32_t>(argb), blend_mode);
    }
}

JNIEXPORT void JNICALL Java_qa_TA(JNIEnv* env, jobject self, jint x, jint y, jint length, jint argb,
                                  jint blend_mode) {
    auto* peer = read_peer<ToolkitPeer>(env, self, PeerKind::Qa);
    if (peer != nullptr && peer->toolkit != nullptr) {
        peer->toolkit->draw_vline(x, y, length, static_cast<std::uint32_t>(argb), blend_mode);
    }
}

JNIEXPORT void JNICALL Java_qa_RA(JNIEnv* env, jobject self, jint x1, jint y1, jint x2, jint y2,
                                  jint argb, jint blend_mode) {
    auto* peer = read_peer<ToolkitPeer>(env, self, PeerKind::Qa);
    if (peer != nullptr && peer->toolkit != nullptr) {
        peer->toolkit->draw_line(x1, y1, x2, y2, static_cast<std::uint32_t>(argb), blend_mode);
    }
}

JNIEXPORT void JNICALL Java_qa_A(JNIEnv* env, jobject self, jint x1, jint y1, jint x2, jint y2,
                                 jint argb, jint blend_mode, jobject mask_obj, jint mask_x,
                                 jint mask_y) {
    auto* peer = read_peer<ToolkitPeer>(env, self, PeerKind::Qa);
    if (peer == nullptr || peer->toolkit == nullptr) {
        return;
    }
    auto* mask_peer = read_peer<ClipMaskPeer>(env, mask_obj, PeerKind::Sa);
    peer->toolkit->draw_line_masked(x1, y1, x2, y2, static_cast<std::uint32_t>(argb), blend_mode,
                                    mask_peer != nullptr ? mask_peer->mask.get() : nullptr, mask_x,
                                    mask_y);
}

JNIEXPORT void JNICALL Java_qa_NA(JNIEnv* env, jobject self, jint cx, jint cy, jint radius,
                                  jint argb, jint blend_mode) {
    auto* peer = read_peer<ToolkitPeer>(env, self, PeerKind::Qa);
    if (peer != nullptr && peer->toolkit != nullptr) {
        peer->toolkit->fill_circle(cx, cy, radius, static_cast<std::uint32_t>(argb), blend_mode);
    }
}

JNIEXPORT void JNICALL Java_qa_ca(JNIEnv* env, jobject self, jint argb, jobject mask_obj,
                                  jint mask_x, jint mask_y) {
    auto* peer = read_peer<ToolkitPeer>(env, self, PeerKind::Qa);
    if (peer == nullptr || peer->toolkit == nullptr) {
        return;
    }
    auto* mask_peer = read_peer<ClipMaskPeer>(env, mask_obj, PeerKind::Sa);
    peer->toolkit->fill_mask(static_cast<std::uint32_t>(argb),
                             mask_peer != nullptr ? mask_peer->mask.get() : nullptr, mask_x,
                             mask_y);
}

JNIEXPORT void JNICALL Java_qa_DA(JNIEnv* env, jobject self, jint x, jint y, jint w, jint h,
                                  jint color0, jint color1, jbyteArray mask_bytes, jint mask_width,
                                  jint blend_mode) {
    auto* peer = read_peer<ToolkitPeer>(env, self, PeerKind::Qa);
    if (peer == nullptr || peer->toolkit == nullptr) {
        return;
    }
    ScopedByteArray mb{env, mask_bytes};
    peer->toolkit->draw_bitmap_rect(x, y, w, h, static_cast<std::uint32_t>(color0),
                                    static_cast<std::uint32_t>(color1), mb.span(), mask_width,
                                    blend_mode);
}

JNIEXPORT jintArray JNICALL Java_qa_F(JNIEnv* env, jobject self, jint x, jint y, jint w, jint h) {
    auto* peer = read_peer<ToolkitPeer>(env, self, PeerKind::Qa);
    if (peer == nullptr || peer->toolkit == nullptr || w <= 0 || h <= 0) {
        return env->NewIntArray(0);
    }
    std::vector<std::int32_t> pixels = peer->toolkit->read_pixels(x, y, w, h);
    jintArray out = env->NewIntArray(static_cast<jsize>(pixels.size()));
    if (out != nullptr && !pixels.empty()) {
        env->SetIntArrayRegion(out, 0, static_cast<jsize>(pixels.size()),
                               reinterpret_cast<const jint*>(pixels.data()));
    }
    return out;
}

JNIEXPORT void JNICALL Java_qa_X(JNIEnv* env, jobject self, jint wx, jint wy, jint wz,
                                 jintArray out3) {
    auto* peer = read_peer<ToolkitPeer>(env, self, PeerKind::Qa);
    if (peer == nullptr || peer->toolkit == nullptr || out3 == nullptr) {
        return;
    }
    if (env->GetArrayLength(out3) < 3) {
        return;
    }
    std::int32_t projected[3]{-1, -1, -1};
    peer->toolkit->project_point(wx, wy, wz, projected);
    env->SetIntArrayRegion(out3, 0, 3, reinterpret_cast<const jint*>(projected));
}

JNIEXPORT jboolean JNICALL Java_qa_JA(JNIEnv* env, jobject self, jint x1, jint y1, jint z1, jint x2,
                                      jint y2, jint z2) {
    auto* peer = read_peer<ToolkitPeer>(env, self, PeerKind::Qa);
    if (peer == nullptr || peer->toolkit == nullptr) {
        return JNI_FALSE;
    }
    return peer->toolkit->is_segment_visible(x1, y1, z1, x2, y2, z2) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL Java_qa_IA(JNIEnv*, jobject) {
    return 0;
}

JNIEXPORT jint JNICALL Java_qa_ZA(JNIEnv* env, jobject self) {
    auto* peer = read_peer<ToolkitPeer>(env, self, PeerKind::Qa);
    return (peer != nullptr && peer->toolkit != nullptr) ? peer->toolkit->take_drawn_triangles()
                                                         : 0;
}

JNIEXPORT jint JNICALL Java_qa_w(JNIEnv* env, jobject self) {
    auto* peer = read_peer<ToolkitPeer>(env, self, PeerKind::Qa);
    return (peer != nullptr && peer->toolkit != nullptr) ? peer->toolkit->take_drawn_vertices() : 0;
}

JNIEXPORT void JNICALL Java_za_r(JNIEnv* env, jobject self, jobject qa_obj, jobject canvas,
                                 jint width, jint height) {
    auto* old_peer = read_peer<SurfacePeer>(env, self, PeerKind::Za);
    if (old_peer != nullptr) {
        write_peer<SurfacePeer>(env, self, PeerKind::Za, nullptr);
        if (auto tk = old_peer->toolkit_weak.lock(); tk != nullptr) {
            tk->unregister_surface(old_peer->surface.get());
        }
        if (old_peer->surface != nullptr) {
            old_peer->surface->release();
        }
        if (old_peer->canvas_ref != nullptr) {
            env->DeleteWeakGlobalRef(old_peer->canvas_ref);
        }
        delete old_peer;
    }

    auto* tk_peer = read_peer<ToolkitPeer>(env, qa_obj, PeerKind::Qa);
    auto logger = (tk_peer != nullptr && tk_peer->toolkit != nullptr) ? tk_peer->toolkit->logger()
                                                                      : make_sw3d_logger();
    auto* peer = new SurfacePeer();
    if (tk_peer != nullptr) {
        peer->toolkit_weak = tk_peer->toolkit;
    }
    peer->surface = std::make_unique<SoftwareSurface>(width, height,
                                                      create_platform_presenter(std::move(logger)));
    if (tk_peer != nullptr && tk_peer->toolkit != nullptr) {
        tk_peer->toolkit->register_surface(peer->surface.get());
    }
    if (canvas != nullptr) {
        peer->canvas_ref = env->NewWeakGlobalRef(canvas);
    }
    write_peer(env, self, PeerKind::Za, peer);
}

JNIEXPORT void JNICALL Java_za_H(JNIEnv* env, jobject self, jobject canvas, jint width,
                                 jint height) {
    auto* peer = read_peer<SurfacePeer>(env, self, PeerKind::Za);
    if (peer == nullptr || peer->surface == nullptr) {
        return;
    }
    if (peer->canvas_ref != nullptr) {
        env->DeleteWeakGlobalRef(peer->canvas_ref);
        peer->canvas_ref = nullptr;
    }
    if (canvas != nullptr) {
        peer->canvas_ref = env->NewWeakGlobalRef(canvas);
    }
    peer->surface->resize(width, height);
    if (auto tk = peer->toolkit_weak.lock();
        tk != nullptr && tk->active_surface() == peer->surface.get()) {
        tk->bind_surface(peer->surface.get());
    }
}

JNIEXPORT void JNICALL Java_za_ka(JNIEnv* env, jobject self) {
    auto* peer = read_peer<SurfacePeer>(env, self, PeerKind::Za);
    if (peer == nullptr || peer->surface == nullptr || peer->canvas_ref == nullptr) {
        return;
    }
    jobject canvas = env->NewLocalRef(peer->canvas_ref);
    if (canvas == nullptr) {
        return;
    }
    static_cast<void>(present_canvas_locked(env, canvas, *peer->surface, 0, 0,
                                            peer->surface->width(), peer->surface->height()));
    env->DeleteLocalRef(canvas);
}

JNIEXPORT void JNICALL Java_za_d(JNIEnv* env, jobject self, jint x, jint y, jint width,
                                 jint height) {
    auto* peer = read_peer<SurfacePeer>(env, self, PeerKind::Za);
    if (peer == nullptr || peer->surface == nullptr || peer->canvas_ref == nullptr) {
        return;
    }
    jobject canvas = env->NewLocalRef(peer->canvas_ref);
    if (canvas == nullptr) {
        return;
    }
    static_cast<void>(present_canvas_locked(env, canvas, *peer->surface, x, y, width, height));
    env->DeleteLocalRef(canvas);
}

JNIEXPORT void JNICALL Java_za_ca(JNIEnv* env, jobject self) {
    auto* peer = read_peer<SurfacePeer>(env, self, PeerKind::Za);
    if (peer == nullptr) {
        return;
    }
    write_peer<SurfacePeer>(env, self, PeerKind::Za, nullptr);
    if (auto tk = peer->toolkit_weak.lock(); tk != nullptr) {
        tk->unregister_surface(peer->surface.get());
    }
    if (peer->surface != nullptr) {
        peer->surface->release();
    }
    if (peer->canvas_ref != nullptr) {
        env->DeleteWeakGlobalRef(peer->canvas_ref);
    }
    delete peer;
}

JNIEXPORT void JNICALL Java_na_T(JNIEnv* env, jobject self, jobject qa_obj, jint capacity_bytes) {
    destroy_peer<HeapPeer>(env, self, PeerKind::Na);
    auto* tk_peer = read_peer<ToolkitPeer>(env, qa_obj, PeerKind::Qa);
    auto* peer = new HeapPeer();
    if (tk_peer != nullptr) {
        peer->toolkit_weak = tk_peer->toolkit;
    }
    const auto cap = static_cast<std::size_t>(std::max<jint>(0, capacity_bytes));
    peer->heap = std::make_unique<MemoryHeap>(cap);
    write_peer(env, self, PeerKind::Na, peer);
}

JNIEXPORT void JNICALL Java_na_a(JNIEnv* env, jobject self) {
    auto* peer = read_peer<HeapPeer>(env, self, PeerKind::Na);
    if (peer != nullptr && peer->heap != nullptr) {
        peer->heap->maintain();
    }
}

JNIEXPORT void JNICALL Java_na_H(JNIEnv* env, jobject self) {
    auto* peer = read_peer<HeapPeer>(env, self, PeerKind::Na);
    if (peer != nullptr && peer->heap != nullptr) {
        peer->heap->reset();
    }
}

JNIEXPORT void JNICALL Java_na_EA(JNIEnv* env, jobject self) {
    auto* peer = read_peer<HeapPeer>(env, self, PeerKind::Na);
    if (peer == nullptr) {
        return;
    }
    write_peer<HeapPeer>(env, self, PeerKind::Na, nullptr);
    if (auto tk = peer->toolkit_weak.lock(); tk != nullptr) {
        tk->bind_heap(nullptr);
    }
    delete peer;
}

JNIEXPORT void JNICALL Java_i_Q(JNIEnv* env, jobject self) {
    destroy_peer<MatrixPeer>(env, self, PeerKind::I);
    auto* peer = new MatrixPeer();
    peer->matrix = std::make_shared<Matrix>();
    write_peer(env, self, PeerKind::I, peer);
}

JNIEXPORT void JNICALL Java_i_EA(JNIEnv* env, jobject self) {
    destroy_peer<MatrixPeer>(env, self, PeerKind::I);
}

JNIEXPORT void JNICALL Java_i_xa(JNIEnv* env, jobject self) {
    auto* peer = read_peer<MatrixPeer>(env, self, PeerKind::I);
    if (peer != nullptr && peer->matrix != nullptr) {
        peer->matrix->set_identity();
    }
}

JNIEXPORT void JNICALL Java_i_za(JNIEnv* env, jobject self, jobject other_obj) {
    auto* peer = read_peer<MatrixPeer>(env, self, PeerKind::I);
    auto* other = read_peer<MatrixPeer>(env, other_obj, PeerKind::I);
    if (peer != nullptr && peer->matrix != nullptr && other != nullptr &&
        other->matrix != nullptr) {
        peer->matrix->copy_from(*other->matrix);
    }
}

JNIEXPORT void JNICALL Java_i_j(JNIEnv* env, jobject self, jint x, jint y, jint z) {
    auto* peer = read_peer<MatrixPeer>(env, self, PeerKind::I);
    if (peer != nullptr && peer->matrix != nullptr) {
        peer->matrix->set_translation(x, y, z);
    }
}

JNIEXPORT void JNICALL Java_i_o(JNIEnv* env, jobject self, jint dx, jint dy, jint dz) {
    auto* peer = read_peer<MatrixPeer>(env, self, PeerKind::I);
    if (peer != nullptr && peer->matrix != nullptr) {
        peer->matrix->translate(dx, dy, dz);
    }
}

JNIEXPORT void JNICALL Java_i_N(JNIEnv* env, jobject self, jint angle) {
    auto* peer = read_peer<MatrixPeer>(env, self, PeerKind::I);
    if (peer != nullptr && peer->matrix != nullptr) {
        peer->matrix->set_rotation_x(angle);
    }
}

JNIEXPORT void JNICALL Java_i_ra(JNIEnv* env, jobject self, jint angle) {
    auto* peer = read_peer<MatrixPeer>(env, self, PeerKind::I);
    if (peer != nullptr && peer->matrix != nullptr) {
        peer->matrix->set_rotation_y(angle);
    }
}

JNIEXPORT void JNICALL Java_i_O(JNIEnv* env, jobject self, jint angle) {
    auto* peer = read_peer<MatrixPeer>(env, self, PeerKind::I);
    if (peer != nullptr && peer->matrix != nullptr) {
        peer->matrix->set_rotation_z(angle);
    }
}

JNIEXPORT void JNICALL Java_i_ka(JNIEnv* env, jobject self, jint angle) {
    auto* peer = read_peer<MatrixPeer>(env, self, PeerKind::I);
    if (peer != nullptr && peer->matrix != nullptr) {
        peer->matrix->rotate_x(angle);
    }
}

JNIEXPORT void JNICALL Java_i_ja(JNIEnv* env, jobject self, jint angle) {
    auto* peer = read_peer<MatrixPeer>(env, self, PeerKind::I);
    if (peer != nullptr && peer->matrix != nullptr) {
        peer->matrix->rotate_y(angle);
    }
}

JNIEXPORT void JNICALL Java_i_s(JNIEnv* env, jobject self, jint x, jint y, jint z, jint rx, jint ry,
                                jint rz) {
    auto* peer = read_peer<MatrixPeer>(env, self, PeerKind::I);
    if (peer != nullptr && peer->matrix != nullptr) {
        peer->matrix->set_camera(x, y, z, rx, ry, rz);
    }
}

JNIEXPORT void JNICALL Java_i_M(JNIEnv* env, jobject self, jint x, jint y, jint z, jintArray out3) {
    auto* peer = read_peer<MatrixPeer>(env, self, PeerKind::I);
    if (peer == nullptr || peer->matrix == nullptr || out3 == nullptr) {
        return;
    }
    if (env->GetArrayLength(out3) < 3) {
        return;
    }
    std::int32_t out[3]{};
    peer->matrix->transform_point(x, y, z, out[0], out[1], out[2]);
    env->SetIntArrayRegion(out3, 0, 3, reinterpret_cast<const jint*>(out));
}

JNIEXPORT void JNICALL Java_i_p(JNIEnv* env, jobject self, jint x, jint y, jint z, jintArray out3) {
    auto* peer = read_peer<MatrixPeer>(env, self, PeerKind::I);
    if (peer == nullptr || peer->matrix == nullptr || out3 == nullptr) {
        return;
    }
    if (env->GetArrayLength(out3) < 3) {
        return;
    }
    std::int32_t out[3]{};
    peer->matrix->transform_vector(x, y, z, out[0], out[1], out[2]);
    env->SetIntArrayRegion(out3, 0, 3, reinterpret_cast<const jint*>(out));
}

JNIEXPORT void JNICALL Java_i_m(JNIEnv* env, jobject self, jintArray io3) {
    auto* peer = read_peer<MatrixPeer>(env, self, PeerKind::I);
    if (peer == nullptr || peer->matrix == nullptr || io3 == nullptr) {
        return;
    }
    if (env->GetArrayLength(io3) < 3) {
        return;
    }
    std::int32_t io[3]{};
    env->GetIntArrayRegion(io3, 0, 3, reinterpret_cast<jint*>(io));
    peer->matrix->inverse_transform_point(io[0], io[1], io[2]);
    env->SetIntArrayRegion(io3, 0, 3, reinterpret_cast<const jint*>(io));
}
}
