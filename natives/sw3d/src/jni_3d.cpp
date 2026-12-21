#include "jni_internal.hpp"

#include <algorithm>
#include <cstddef>
#include <cstdint>
#include <jni.h>
#include <memory>
#include <span>
#include <utility>
#include <vector>

using namespace open592::sw3d;
using namespace open592::sw3d::jni;

namespace {

[[nodiscard]] std::vector<std::int32_t> read_height_grid(JNIEnv* env, jobjectArray grid_2d,
                                                         std::int32_t grid_w, std::int32_t grid_h) {
    const std::size_t verts_w = static_cast<std::size_t>(std::max(0, grid_w)) + 1U;
    const std::size_t verts_h = static_cast<std::size_t>(std::max(0, grid_h)) + 1U;
    std::vector<std::int32_t> flat(verts_w * verts_h, 0);
    if (grid_2d == nullptr) {
        return flat;
    }
    const auto outer_len = std::min<std::size_t>(
        verts_w, static_cast<std::size_t>(std::max<jsize>(0, env->GetArrayLength(grid_2d))));
    for (std::size_t x = 0U; x < outer_len; ++x) {
        auto* row =
            static_cast<jintArray>(env->GetObjectArrayElement(grid_2d, static_cast<jsize>(x)));
        if (row != nullptr) {
            const auto row_len = std::min<std::size_t>(
                verts_h, static_cast<std::size_t>(std::max<jsize>(0, env->GetArrayLength(row))));
            if (row_len > 0U) {
                env->GetIntArrayRegion(row, 0, static_cast<jsize>(row_len),
                                       reinterpret_cast<jint*>(flat.data() + x * verts_h));
            }
            env->DeleteLocalRef(row);
        }
    }
    return flat;
}

[[nodiscard]] jobject obtain_or_allocate_shadow_obj(JNIEnv* env,
                                                    const std::shared_ptr<QaBridgeState>& bridge,
                                                    jobject reuse_shadow,
                                                    ShadowPeer*& out_peer) noexcept {
    out_peer = nullptr;
    if (reuse_shadow != nullptr) {
        auto* existing = read_peer<ShadowPeer>(env, reuse_shadow, PeerKind::P);
        if (existing == nullptr) {
            existing = new ShadowPeer();
            existing->shadow = std::make_unique<ShadowMap>();
            write_peer(env, reuse_shadow, PeerKind::P, existing);
        } else if (existing->shadow == nullptr) {
            existing->shadow = std::make_unique<ShadowMap>();
        }
        out_peer = existing;
        return reuse_shadow;
    }

    if (bridge == nullptr) {
        return nullptr;
    }
    jobject new_obj = bridge->allocate_shadow_wrapper(env);
    if (new_obj == nullptr) {
        return nullptr;
    }
    auto* peer = new ShadowPeer();
    peer->shadow = std::make_unique<ShadowMap>();
    write_peer(env, new_obj, PeerKind::P, peer);
    out_peer = peer;
    return new_obj;
}

void write_picking_if_present(JNIEnv* env, jintArray out_picking6, const std::int32_t picking[6]) {
    if (out_picking6 != nullptr && env->GetArrayLength(out_picking6) >= 6) {
        env->SetIntArrayRegion(out_picking6, 0, 6, reinterpret_cast<const jint*>(picking));
    }
}

}

extern "C" {

JNIEXPORT void JNICALL Java_ha_IA(JNIEnv* env, jobject self, jobject qa_obj, jobject, jint grid_w,
                                  jint grid_h, jobjectArray heights_2d,
                                  jobjectArray light_heights_2d, jint tile_size, jint, jint flags) {
    ScopedActiveEnv active_env{env};
    destroy_peer<FloorPeer>(env, self, PeerKind::Ha);
    auto* tk_peer = read_peer<ToolkitPeer>(env, qa_obj, PeerKind::Qa);
    if (tk_peer == nullptr || tk_peer->toolkit == nullptr) {
        return;
    }
    std::vector<std::int32_t> heights = read_height_grid(env, heights_2d, grid_w, grid_h);
    std::vector<std::int32_t> light_heights =
        read_height_grid(env, light_heights_2d, grid_w, grid_h);

    auto* peer = new FloorPeer();
    peer->toolkit_keepalive = tk_peer->toolkit;
    peer->bridge = tk_peer->bridge;
    peer->floor =
        std::make_unique<Floor>(tk_peer->toolkit.get(), grid_w, grid_h, std::move(heights),
                                std::move(light_heights), tile_size, flags);
    write_peer(env, self, PeerKind::Ha, peer);
}

JNIEXPORT void JNICALL Java_ha_B(JNIEnv* env, jobject self, jint tx, jint tz, jintArray vx,
                                 jintArray vy_offset, jintArray vz, jintArray water_depths,
                                 jintArray colors, jintArray overlay_colors, jintArray textures,
                                 jintArray tex_scales, jint water_color, jint water_scale,
                                 jint water_blend, jboolean casts_shadow) {
    ScopedActiveEnv active_env{env};
    auto* peer = read_peer<FloorPeer>(env, self, PeerKind::Ha);
    if (peer == nullptr || peer->floor == nullptr) {
        return;
    }
    ScopedIntArray a_vx{env, vx};
    ScopedIntArray a_vy{env, vy_offset};
    ScopedIntArray a_vz{env, vz};
    ScopedIntArray a_wd{env, water_depths};
    ScopedIntArray a_col{env, colors};
    ScopedIntArray a_ov{env, overlay_colors};
    ScopedIntArray a_tex{env, textures};
    ScopedIntArray a_ts{env, tex_scales};
    peer->floor->set_tile_geometry(tx, tz, a_vx.span(), a_vy.span(), a_vz.span(), a_wd.span(),
                                   a_col.span(), a_ov.span(), a_tex.span(), a_ts.span(),
                                   water_color, water_scale, water_blend, casts_shadow == JNI_TRUE);
}

JNIEXPORT void JNICALL Java_ha_i(JNIEnv* env, jobject self, jint vx, jint vz, jint value) {
    auto* peer = read_peer<FloorPeer>(env, self, PeerKind::Ha);
    if (peer != nullptr && peer->floor != nullptr) {
        peer->floor->set_corner_shadow(vx, vz, value);
    }
}

JNIEXPORT void JNICALL Java_ha_ca(JNIEnv* env, jobject self) {
    auto* peer = read_peer<FloorPeer>(env, self, PeerKind::Ha);
    if (peer != nullptr && peer->floor != nullptr) {
        peer->floor->finalize_build();
    }
}

JNIEXPORT jint JNICALL Java_ha_l(JNIEnv* env, jobject self, jint tx, jint tz) {
    auto* peer = read_peer<FloorPeer>(env, self, PeerKind::Ha);
    return (peer != nullptr && peer->floor != nullptr) ? peer->floor->corner_height(tx, tz) : 0;
}

JNIEXPORT jint JNICALL Java_ha_a(JNIEnv* env, jobject self, jint wx, jint wz) {
    auto* peer = read_peer<FloorPeer>(env, self, PeerKind::Ha);
    return (peer != nullptr && peer->floor != nullptr) ? peer->floor->sample_height(wx, wz) : 0;
}

JNIEXPORT jobject JNICALL Java_ha_k(JNIEnv* env, jobject self, jint tx, jint tz,
                                    jobject reuse_shadow) {
    ScopedActiveEnv active_env{env};
    auto* peer = read_peer<FloorPeer>(env, self, PeerKind::Ha);
    if (peer == nullptr || peer->floor == nullptr) {
        return nullptr;
    }
    ShadowMap temp{};
    if (!peer->floor->build_tile_shadow(tx, tz, temp)) {
        return nullptr;
    }
    ShadowPeer* shadow_peer = nullptr;
    jobject shadow_obj =
        obtain_or_allocate_shadow_obj(env, peer->bridge, reuse_shadow, shadow_peer);
    if (shadow_obj == nullptr || shadow_peer == nullptr || shadow_peer->shadow == nullptr) {
        return nullptr;
    }
    *shadow_peer->shadow = std::move(temp);
    return shadow_obj;
}

JNIEXPORT void JNICALL Java_ha_b(JNIEnv* env, jobject self, jobject shadow_obj, jint world_x,
                                 jint world_y, jint world_z, jint, jboolean) {
    auto* peer = read_peer<FloorPeer>(env, self, PeerKind::Ha);
    auto* shadow_peer = read_peer<ShadowPeer>(env, shadow_obj, PeerKind::P);
    if (peer != nullptr && peer->floor != nullptr && shadow_peer != nullptr &&
        shadow_peer->shadow != nullptr) {
        peer->floor->apply_shadow(*shadow_peer->shadow, world_x, world_y, world_z, true);
    }
}

JNIEXPORT void JNICALL Java_ha_p(JNIEnv* env, jobject self, jobject shadow_obj, jint world_x,
                                 jint world_y, jint world_z, jint, jboolean) {
    auto* peer = read_peer<FloorPeer>(env, self, PeerKind::Ha);
    auto* shadow_peer = read_peer<ShadowPeer>(env, shadow_obj, PeerKind::P);
    if (peer != nullptr && peer->floor != nullptr && shadow_peer != nullptr &&
        shadow_peer->shadow != nullptr) {
        peer->floor->apply_shadow(*shadow_peer->shadow, world_x, world_y, world_z, false);
    }
}

JNIEXPORT void JNICALL Java_ha_G(JNIEnv* env, jobject self, jint id, jint x, jint y, jint z,
                                 jint radius, jint color, jintArray) {
    auto* peer = read_peer<FloorPeer>(env, self, PeerKind::Ha);
    if (peer != nullptr && peer->floor != nullptr) {
        peer->floor->add_point_light(id, x, y, z, radius, static_cast<std::uint32_t>(color));
    }
}

JNIEXPORT void JNICALL Java_ha_W(JNIEnv* env, jobject self, jfloatArray intensities) {
    auto* peer = read_peer<FloorPeer>(env, self, PeerKind::Ha);
    if (peer == nullptr || peer->floor == nullptr) {
        return;
    }
    ScopedFloatArray arr{env, intensities};
    peer->floor->update_light_intensities(arr.span());
}

JNIEXPORT void JNICALL Java_ha_EA(JNIEnv* env, jobject self) {
    destroy_peer<FloorPeer>(env, self, PeerKind::Ha);
}

JNIEXPORT void JNICALL Java_da_o(JNIEnv* env, jobject self, jobject qa_obj) {
    destroy_peer<ModelPeer>(env, self, PeerKind::Da);
    auto* tk_peer = read_peer<ToolkitPeer>(env, qa_obj, PeerKind::Qa);
    if (tk_peer == nullptr || tk_peer->toolkit == nullptr) {
        return;
    }
    auto* peer = new ModelPeer();
    peer->toolkit_keepalive = tk_peer->toolkit;
    peer->bridge = tk_peer->bridge;
    peer->model = std::make_unique<Model>(tk_peer->toolkit.get());
    write_peer(env, self, PeerKind::Da, peer);
}

JNIEXPORT void JNICALL Java_da_q(
    JNIEnv* env, jobject self, jobject qa_obj, jobject, jint total_verts, jint real_verts,
    jintArray vx, jintArray vy, jintArray vz, jintArray vert_skins, jshortArray vert_skin_flags,
    jint num_faces, jshortArray face_a, jshortArray face_b, jshortArray face_c,
    jbyteArray face_render_types, jbyteArray face_priorities, jbyteArray face_alphas,
    jbyteArray face_tex_coords, jshortArray face_colors, jshortArray face_textures,
    jintArray face_skins, jbyte default_priority, jshortArray face_skin_flags, jint num_tex_maps,
    jbyteArray tex_map_types, jshortArray tex_p, jshortArray tex_m, jshortArray tex_n, jintArray,
    jintArray, jintArray, jbyteArray, jbyteArray, jintArray, jintArray, jintArray,
    jintArray emitter_effector_verts, jint num_emitters, jint num_effectors, jint function_mask,
    jint, jint ambient, jint contrast, jintArray billboard_data) {
    ScopedActiveEnv active_env{env};
    destroy_peer<ModelPeer>(env, self, PeerKind::Da);
    auto* tk_peer = read_peer<ToolkitPeer>(env, qa_obj, PeerKind::Qa);
    if (tk_peer == nullptr || tk_peer->toolkit == nullptr) {
        return;
    }

    ScopedIntArray a_vx{env, vx};
    ScopedIntArray a_vy{env, vy};
    ScopedIntArray a_vz{env, vz};
    ScopedIntArray a_vs{env, vert_skins};
    ScopedShortArray a_vsf{env, vert_skin_flags};
    ScopedShortArray a_fa{env, face_a};
    ScopedShortArray a_fb{env, face_b};
    ScopedShortArray a_fc{env, face_c};
    ScopedByteArray a_frt{env, face_render_types};
    ScopedByteArray a_fp{env, face_priorities};
    ScopedByteArray a_fal{env, face_alphas};
    ScopedByteArray a_ftc{env, face_tex_coords};
    ScopedShortArray a_fcol{env, face_colors};
    ScopedShortArray a_ftex{env, face_textures};
    ScopedIntArray a_fs{env, face_skins};
    ScopedShortArray a_fsf{env, face_skin_flags};
    ScopedByteArray a_tmt{env, tex_map_types};
    ScopedShortArray a_tp{env, tex_p};
    ScopedShortArray a_tm{env, tex_m};
    ScopedShortArray a_tn{env, tex_n};
    ScopedIntArray a_em{env, emitter_effector_verts};
    ScopedIntArray a_bb{env, billboard_data};

    ModelDescriptor desc{};
    desc.total_vertices = total_verts;
    desc.real_vertices = real_verts;
    desc.vx = a_vx.span();
    desc.vy = a_vy.span();
    desc.vz = a_vz.span();
    desc.vert_skins = a_vs.span();
    desc.vert_skin_flags = a_vsf.span();
    desc.num_faces = num_faces;
    desc.face_a = a_fa.span();
    desc.face_b = a_fb.span();
    desc.face_c = a_fc.span();
    desc.face_render_types = a_frt.span();
    desc.face_priorities = a_fp.span();
    desc.face_alphas = a_fal.span();
    desc.face_tex_coords = a_ftc.span();
    desc.face_colors = a_fcol.span();
    desc.face_textures = a_ftex.span();
    desc.face_skins = a_fs.span();
    desc.default_priority = default_priority;
    desc.face_skin_flags = a_fsf.span();
    desc.num_tex_maps = num_tex_maps;
    desc.tex_map_types = a_tmt.span();
    desc.tex_p = a_tp.span();
    desc.tex_m = a_tm.span();
    desc.tex_n = a_tn.span();
    desc.emitter_effector_verts = a_em.span();
    desc.num_emitters = num_emitters;
    desc.num_effectors = num_effectors;
    desc.function_mask = function_mask;
    desc.ambient = ambient;
    desc.contrast = contrast;
    desc.billboard_data = a_bb.span();

    auto* peer = new ModelPeer();
    peer->toolkit_keepalive = tk_peer->toolkit;
    peer->bridge = tk_peer->bridge;
    peer->model = std::make_unique<Model>(tk_peer->toolkit.get(), desc);
    write_peer(env, self, PeerKind::Da, peer);
}

JNIEXPORT void JNICALL Java_da_EA(JNIEnv* env, jobject self) {
    destroy_peer<ModelPeer>(env, self, PeerKind::Da);
}

JNIEXPORT void JNICALL Java_da_ya(JNIEnv* env, jobject self, jobject dst_obj, jobject, jint mask,
                                  jboolean, jboolean compute_normals) {
    ScopedActiveEnv active_env{env};
    auto* src_peer = read_peer<ModelPeer>(env, self, PeerKind::Da);
    auto* dst_peer = read_peer<ModelPeer>(env, dst_obj, PeerKind::Da);
    if (src_peer == nullptr || src_peer->model == nullptr || dst_peer == nullptr ||
        dst_peer->model == nullptr) {
        return;
    }
    src_peer->model->copy_to(*dst_peer->model, mask, compute_normals == JNI_TRUE);
}

JNIEXPORT jint JNICALL Java_da_P(JNIEnv* env, jobject self) {
    auto* peer = read_peer<ModelPeer>(env, self, PeerKind::Da);
    return (peer != nullptr && peer->model != nullptr) ? peer->model->function_mask() : 0;
}

JNIEXPORT void JNICALL Java_da_UA(JNIEnv* env, jobject self, jint mask) {
    ScopedActiveEnv active_env{env};
    auto* peer = read_peer<ModelPeer>(env, self, PeerKind::Da);
    if (peer != nullptr && peer->model != nullptr) {
        peer->model->set_function_mask(mask);
    }
}

JNIEXPORT jint JNICALL Java_da_D(JNIEnv* env, jobject self) {
    auto* peer = read_peer<ModelPeer>(env, self, PeerKind::Da);
    return (peer != nullptr && peer->model != nullptr) ? peer->model->ambient() : 0;
}

JNIEXPORT void JNICALL Java_da_E(JNIEnv* env, jobject self, jint ambient) {
    auto* peer = read_peer<ModelPeer>(env, self, PeerKind::Da);
    if (peer != nullptr && peer->model != nullptr) {
        peer->model->set_ambient(ambient);
    }
}

JNIEXPORT jint JNICALL Java_da_l(JNIEnv* env, jobject self) {
    auto* peer = read_peer<ModelPeer>(env, self, PeerKind::Da);
    return (peer != nullptr && peer->model != nullptr) ? peer->model->contrast() : 0;
}

JNIEXPORT void JNICALL Java_da_aa(JNIEnv* env, jobject self, jint contrast) {
    auto* peer = read_peer<ModelPeer>(env, self, PeerKind::Da);
    if (peer != nullptr && peer->model != nullptr) {
        peer->model->set_contrast(contrast);
    }
}

JNIEXPORT jint JNICALL Java_da_HA(JNIEnv* env, jobject self) {
    auto* peer = read_peer<ModelPeer>(env, self, PeerKind::Da);
    return (peer != nullptr && peer->model != nullptr) ? peer->model->min_x() : 0;
}

JNIEXPORT jint JNICALL Java_da_NA(JNIEnv* env, jobject self) {
    auto* peer = read_peer<ModelPeer>(env, self, PeerKind::Da);
    return (peer != nullptr && peer->model != nullptr) ? peer->model->max_x() : 0;
}

JNIEXPORT jint JNICALL Java_da_MA(JNIEnv* env, jobject self) {
    auto* peer = read_peer<ModelPeer>(env, self, PeerKind::Da);
    return (peer != nullptr && peer->model != nullptr) ? peer->model->min_y() : 0;
}

JNIEXPORT jint JNICALL Java_da_WA(JNIEnv* env, jobject self) {
    auto* peer = read_peer<ModelPeer>(env, self, PeerKind::Da);
    return (peer != nullptr && peer->model != nullptr) ? peer->model->max_y() : 0;
}

JNIEXPORT jint JNICALL Java_da_PA(JNIEnv* env, jobject self) {
    auto* peer = read_peer<ModelPeer>(env, self, PeerKind::Da);
    return (peer != nullptr && peer->model != nullptr) ? peer->model->min_z() : 0;
}

JNIEXPORT jint JNICALL Java_da_m(JNIEnv* env, jobject self) {
    auto* peer = read_peer<ModelPeer>(env, self, PeerKind::Da);
    return (peer != nullptr && peer->model != nullptr) ? peer->model->max_z() : 0;
}

JNIEXPORT jint JNICALL Java_da_U(JNIEnv* env, jobject self) {
    auto* peer = read_peer<ModelPeer>(env, self, PeerKind::Da);
    return (peer != nullptr && peer->model != nullptr) ? peer->model->xz_radius() : 0;
}

JNIEXPORT void JNICALL Java_da_JA(JNIEnv* env, jobject self, jint dx, jint dy, jint dz) {
    auto* peer = read_peer<ModelPeer>(env, self, PeerKind::Da);
    if (peer != nullptr && peer->model != nullptr) {
        peer->model->translate(dx, dy, dz);
    }
}

JNIEXPORT void JNICALL Java_da_H(JNIEnv* env, jobject self, jint sx, jint sy, jint sz) {
    auto* peer = read_peer<ModelPeer>(env, self, PeerKind::Da);
    if (peer != nullptr && peer->model != nullptr) {
        peer->model->scale(sx, sy, sz);
    }
}

JNIEXPORT void JNICALL Java_da_Q(JNIEnv* env, jobject self, jint angle) {
    auto* peer = read_peer<ModelPeer>(env, self, PeerKind::Da);
    if (peer != nullptr && peer->model != nullptr) {
        peer->model->rotate_y(angle);
    }
}

JNIEXPORT void JNICALL Java_da_c(JNIEnv* env, jobject self, jint angle) {
    auto* peer = read_peer<ModelPeer>(env, self, PeerKind::Da);
    if (peer != nullptr && peer->model != nullptr) {
        peer->model->rotate_y_with_normals(angle);
    }
}

JNIEXPORT void JNICALL Java_da_Z(JNIEnv* env, jobject self, jint angle) {
    auto* peer = read_peer<ModelPeer>(env, self, PeerKind::Da);
    if (peer != nullptr && peer->model != nullptr) {
        peer->model->rotate_x(angle);
    }
}

JNIEXPORT void JNICALL Java_da_R(JNIEnv* env, jobject self, jint angle) {
    auto* peer = read_peer<ModelPeer>(env, self, PeerKind::Da);
    if (peer != nullptr && peer->model != nullptr) {
        peer->model->rotate_z(angle);
    }
}

JNIEXPORT void JNICALL Java_da_IA(JNIEnv* env, jobject self) {
    auto* peer = read_peer<ModelPeer>(env, self, PeerKind::Da);
    if (peer != nullptr && peer->model != nullptr) {
        peer->model->mirror_z();
    }
}

JNIEXPORT void JNICALL Java_da_BA(JNIEnv* env, jobject self, jshort from_hsl, jshort to_hsl) {
    auto* peer = read_peer<ModelPeer>(env, self, PeerKind::Da);
    if (peer != nullptr && peer->model != nullptr) {
        peer->model->recolor(from_hsl, to_hsl);
    }
}

JNIEXPORT void JNICALL Java_da_I(JNIEnv* env, jobject self, jshort from_tex, jshort to_tex) {
    auto* peer = read_peer<ModelPeer>(env, self, PeerKind::Da);
    if (peer != nullptr && peer->model != nullptr) {
        peer->model->retexture(from_tex, to_tex);
    }
}

JNIEXPORT jboolean JNICALL Java_da_w(JNIEnv* env, jobject self) {
    auto* peer = read_peer<ModelPeer>(env, self, PeerKind::Da);
    if (peer == nullptr || peer->model == nullptr) {
        return JNI_FALSE;
    }
    return peer->model->begin_animation() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL Java_da_M(JNIEnv* env, jobject self, jint type, jintArray groups, jint dx,
                                 jint dy, jint dz, jboolean flag, jint skin_mask,
                                 jintArray matrix15) {
    auto* peer = read_peer<ModelPeer>(env, self, PeerKind::Da);
    if (peer == nullptr || peer->model == nullptr) {
        return;
    }
    ScopedIntArray g_arr{env, groups};
    ScopedIntArray m_arr{env, matrix15};
    peer->model->animate_masked(type, g_arr.span(), dx, dy, dz, flag == JNI_TRUE, skin_mask,
                                m_arr.span());
}

JNIEXPORT void JNICALL Java_da_XA(JNIEnv* env, jobject self, jint type, jintArray groups, jint dx,
                                  jint dy, jint dz, jint rot_order, jboolean flag) {
    auto* peer = read_peer<ModelPeer>(env, self, PeerKind::Da);
    if (peer == nullptr || peer->model == nullptr) {
        return;
    }
    ScopedIntArray g_arr{env, groups};
    peer->model->animate(type, g_arr.span(), dx, dy, dz, rot_order, flag == JNI_TRUE);
}

JNIEXPORT void JNICALL Java_da_N(JNIEnv* env, jobject self, jint type, jint dx, jint dy, jint dz) {
    auto* peer = read_peer<ModelPeer>(env, self, PeerKind::Da);
    if (peer != nullptr && peer->model != nullptr) {
        peer->model->animate_all(type, dx, dy, dz);
    }
}

JNIEXPORT void JNICALL Java_da_j(JNIEnv* env, jobject self) {
    auto* peer = read_peer<ModelPeer>(env, self, PeerKind::Da);
    if (peer != nullptr && peer->model != nullptr) {
        peer->model->end_animation();
    }
}

JNIEXPORT void JNICALL Java_da_h(JNIEnv* env, jobject self, jint mode, jint param,
                                 jobject floor_below_obj, jobject floor_above_obj, jint world_x,
                                 jint world_y, jint world_z) {
    auto* peer = read_peer<ModelPeer>(env, self, PeerKind::Da);
    if (peer == nullptr || peer->model == nullptr) {
        return;
    }
    auto* below_peer = read_peer<FloorPeer>(env, floor_below_obj, PeerKind::Ha);
    auto* above_peer = read_peer<FloorPeer>(env, floor_above_obj, PeerKind::Ha);
    peer->model->contour_ground(
        mode, param, below_peer != nullptr ? below_peer->floor.get() : nullptr,
        above_peer != nullptr ? above_peer->floor.get() : nullptr, world_x, world_y, world_z);
}

JNIEXPORT jobject JNICALL Java_da_fa(JNIEnv* env, jobject self, jobject reuse_shadow) {
    ScopedActiveEnv active_env{env};
    auto* peer = read_peer<ModelPeer>(env, self, PeerKind::Da);
    if (peer == nullptr || peer->model == nullptr) {
        return nullptr;
    }
    ShadowPeer* shadow_peer = nullptr;
    jobject shadow_obj =
        obtain_or_allocate_shadow_obj(env, peer->bridge, reuse_shadow, shadow_peer);
    if (shadow_obj == nullptr || shadow_peer == nullptr || shadow_peer->shadow == nullptr) {
        return nullptr;
    }
    peer->model->build_shadow(*shadow_peer->shadow);
    return shadow_obj;
}

JNIEXPORT void JNICALL Java_n_O(JNIEnv* env, jobject self, jobject qa_obj, jint max_verts,
                                jint max_faces) {
    destroy_peer<RasterizerPeer>(env, self, PeerKind::N);
    auto* tk_peer = read_peer<ToolkitPeer>(env, qa_obj, PeerKind::Qa);
    if (tk_peer == nullptr || tk_peer->toolkit == nullptr) {
        return;
    }
    auto* peer = new RasterizerPeer();
    peer->toolkit_keepalive = tk_peer->toolkit;
    peer->ctx = std::make_unique<RasterizerContext>(tk_peer->toolkit.get(), max_verts, max_faces);
    write_peer(env, self, PeerKind::N, peer);
}

JNIEXPORT void JNICALL Java_n_EA(JNIEnv* env, jobject self) {
    destroy_peer<RasterizerPeer>(env, self, PeerKind::N);
}

JNIEXPORT void JNICALL Java_n_IA(JNIEnv* env, jobject self) {
    auto* peer = read_peer<RasterizerPeer>(env, self, PeerKind::N);
    if (peer != nullptr && peer->ctx != nullptr) {
        peer->ctx->bind_thread();
    }
}

JNIEXPORT void JNICALL Java_n_c(JNIEnv* env, jobject self) {
    auto* peer = read_peer<RasterizerPeer>(env, self, PeerKind::N);
    if (peer != nullptr && peer->ctx != nullptr) {
        peer->ctx->unbind_thread();
    }
}

JNIEXPORT void JNICALL Java_n_ea(JNIEnv* env, jobject self, jobject model_obj, jobject matrix_obj,
                                 jintArray out_picking6, jint flags) {
    ScopedActiveEnv active_env{env};
    auto* peer = read_peer<RasterizerPeer>(env, self, PeerKind::N);
    auto* m_peer = read_peer<ModelPeer>(env, model_obj, PeerKind::Da);
    auto* mat_peer = read_peer<MatrixPeer>(env, matrix_obj, PeerKind::I);
    if (peer == nullptr || peer->ctx == nullptr || m_peer == nullptr || m_peer->model == nullptr ||
        mat_peer == nullptr || mat_peer->matrix == nullptr) {
        return;
    }
    const Model* model_ptr = m_peer->model.get();
    std::int32_t picking[6]{0, 0, 0, 0, 0, 0};
    peer->ctx->render_models(std::span<const Model* const>{&model_ptr, 1U}, *mat_peer->matrix,
                             out_picking6 != nullptr ? picking : nullptr, -1, flags, nullptr, {});
    write_picking_if_present(env, out_picking6, picking);
}

JNIEXPORT void JNICALL Java_n_ta(JNIEnv* env, jobject self, jobject model_obj, jobject matrix_obj,
                                 jintArray out_picking6, jint fixed_z, jint flags) {
    ScopedActiveEnv active_env{env};
    auto* peer = read_peer<RasterizerPeer>(env, self, PeerKind::N);
    auto* m_peer = read_peer<ModelPeer>(env, model_obj, PeerKind::Da);
    auto* mat_peer = read_peer<MatrixPeer>(env, matrix_obj, PeerKind::I);
    if (peer == nullptr || peer->ctx == nullptr || m_peer == nullptr || m_peer->model == nullptr ||
        mat_peer == nullptr || mat_peer->matrix == nullptr) {
        return;
    }
    const Model* model_ptr = m_peer->model.get();
    std::int32_t picking[6]{0, 0, 0, 0, 0, 0};
    peer->ctx->render_models(std::span<const Model* const>{&model_ptr, 1U}, *mat_peer->matrix,
                             out_picking6 != nullptr ? picking : nullptr, fixed_z, flags, nullptr,
                             {});
    write_picking_if_present(env, out_picking6, picking);
}

JNIEXPORT void JNICALL Java_n_TA(JNIEnv* env, jobject self, jobject, jobjectArray models_arr,
                                 jobject matrix_obj, jintArray out_picking6, jint fixed_z,
                                 jint flags) {
    ScopedActiveEnv active_env{env};
    auto* peer = read_peer<RasterizerPeer>(env, self, PeerKind::N);
    auto* mat_peer = read_peer<MatrixPeer>(env, matrix_obj, PeerKind::I);
    if (peer == nullptr || peer->ctx == nullptr || models_arr == nullptr || mat_peer == nullptr ||
        mat_peer->matrix == nullptr) {
        return;
    }
    const auto len = static_cast<std::size_t>(std::max<jsize>(0, env->GetArrayLength(models_arr)));
    std::vector<const Model*> models;
    models.reserve(len);
    for (std::size_t i = 0U; i < len; ++i) {
        jobject elem = env->GetObjectArrayElement(models_arr, static_cast<jsize>(i));
        if (elem != nullptr) {
            auto* mp = read_peer<ModelPeer>(env, elem, PeerKind::Da);
            if (mp != nullptr && mp->model != nullptr) {
                models.push_back(mp->model.get());
            }
            env->DeleteLocalRef(elem);
        }
    }
    std::int32_t picking[6]{0, 0, 0, 0, 0, 0};
    peer->ctx->render_models(models, *mat_peer->matrix, out_picking6 != nullptr ? picking : nullptr,
                             fixed_z, flags, nullptr, {});
    write_picking_if_present(env, out_picking6, picking);
}

JNIEXPORT void JNICALL Java_n_ba(JNIEnv* env, jobject self, jobject, jobject model_obj,
                                 jobject matrix_obj, jintArray out_picking6, jint flags,
                                 jintArray p_xyz, jintArray p_colors, jintArray p_sizes,
                                 jshortArray p_textures, jbyteArray p_priorities, jint p_count,
                                 jintArray out_emitter_coords) {
    ScopedActiveEnv active_env{env};
    auto* peer = read_peer<RasterizerPeer>(env, self, PeerKind::N);
    auto* m_peer = read_peer<ModelPeer>(env, model_obj, PeerKind::Da);
    auto* mat_peer = read_peer<MatrixPeer>(env, matrix_obj, PeerKind::I);
    if (peer == nullptr || peer->ctx == nullptr || m_peer == nullptr || m_peer->model == nullptr ||
        mat_peer == nullptr || mat_peer->matrix == nullptr) {
        return;
    }
    ScopedIntArray a_xyz{env, p_xyz};
    ScopedIntArray a_col{env, p_colors};
    ScopedIntArray a_sz{env, p_sizes};
    ScopedShortArray a_tex{env, p_textures};
    ScopedByteArray a_prio{env, p_priorities};
    ParticleBatch batch{};
    batch.xyz = a_xyz.span();
    batch.colors = a_col.span();
    batch.sizes = a_sz.span();
    batch.textures = a_tex.span();
    batch.priorities = a_prio.span();
    batch.count = p_count;

    const std::size_t needed_emitters =
        m_peer->model->emitter_verts().size() * 3U + m_peer->model->effector_verts().size() * 3U;
    std::vector<std::int32_t> emitter_buf(needed_emitters, 0);

    const Model* model_ptr = m_peer->model.get();
    std::int32_t picking[6]{0, 0, 0, 0, 0, 0};
    peer->ctx->render_models(std::span<const Model* const>{&model_ptr, 1U}, *mat_peer->matrix,
                             out_picking6 != nullptr ? picking : nullptr, -1, flags,
                             p_count > 0 ? &batch : nullptr, emitter_buf);
    write_picking_if_present(env, out_picking6, picking);

    if (out_emitter_coords != nullptr && !emitter_buf.empty()) {
        const auto out_len =
            static_cast<std::size_t>(std::max<jsize>(0, env->GetArrayLength(out_emitter_coords)));
        const std::size_t copy_n = std::min(out_len, emitter_buf.size());
        if (copy_n > 0U) {
            env->SetIntArrayRegion(out_emitter_coords, 0, static_cast<jsize>(copy_n),
                                   reinterpret_cast<const jint*>(emitter_buf.data()));
        }
    }
}

JNIEXPORT void JNICALL Java_n_Y(JNIEnv* env, jobject self, jobject, jobjectArray models_arr,
                                jobject matrix_obj, jintArray out_picking6, jint flags,
                                jintArray p_xyz, jintArray p_colors, jintArray p_sizes,
                                jshortArray p_textures, jbyteArray p_priorities, jint p_count,
                                jintArray out_emitter_coords) {
    ScopedActiveEnv active_env{env};
    auto* peer = read_peer<RasterizerPeer>(env, self, PeerKind::N);
    auto* mat_peer = read_peer<MatrixPeer>(env, matrix_obj, PeerKind::I);
    if (peer == nullptr || peer->ctx == nullptr || models_arr == nullptr || mat_peer == nullptr ||
        mat_peer->matrix == nullptr) {
        return;
    }
    const auto len = static_cast<std::size_t>(std::max<jsize>(0, env->GetArrayLength(models_arr)));
    std::vector<const Model*> models;
    models.reserve(len);
    std::size_t needed_emitters = 0U;
    for (std::size_t i = 0U; i < len; ++i) {
        jobject elem = env->GetObjectArrayElement(models_arr, static_cast<jsize>(i));
        if (elem != nullptr) {
            auto* mp = read_peer<ModelPeer>(env, elem, PeerKind::Da);
            if (mp != nullptr && mp->model != nullptr) {
                models.push_back(mp->model.get());
                needed_emitters += mp->model->emitter_verts().size() * 3U +
                                   mp->model->effector_verts().size() * 3U;
            }
            env->DeleteLocalRef(elem);
        }
    }

    ScopedIntArray a_xyz{env, p_xyz};
    ScopedIntArray a_col{env, p_colors};
    ScopedIntArray a_sz{env, p_sizes};
    ScopedShortArray a_tex{env, p_textures};
    ScopedByteArray a_prio{env, p_priorities};
    ParticleBatch batch{};
    batch.xyz = a_xyz.span();
    batch.colors = a_col.span();
    batch.sizes = a_sz.span();
    batch.textures = a_tex.span();
    batch.priorities = a_prio.span();
    batch.count = p_count;

    std::vector<std::int32_t> emitter_buf(needed_emitters, 0);
    std::int32_t picking[6]{0, 0, 0, 0, 0, 0};
    peer->ctx->render_models(models, *mat_peer->matrix, out_picking6 != nullptr ? picking : nullptr,
                             -1, flags, p_count > 0 ? &batch : nullptr, emitter_buf);
    write_picking_if_present(env, out_picking6, picking);

    if (out_emitter_coords != nullptr && !emitter_buf.empty()) {
        const auto out_len =
            static_cast<std::size_t>(std::max<jsize>(0, env->GetArrayLength(out_emitter_coords)));
        const std::size_t copy_n = std::min(out_len, emitter_buf.size());
        if (copy_n > 0U) {
            env->SetIntArrayRegion(out_emitter_coords, 0, static_cast<jsize>(copy_n),
                                   reinterpret_cast<const jint*>(emitter_buf.data()));
        }
    }
}

JNIEXPORT jboolean JNICALL Java_n_B(JNIEnv* env, jobject self, jobject model_obj, jint screen_x,
                                    jint screen_y, jobject matrix_obj, jboolean bbox_only) {
    auto* peer = read_peer<RasterizerPeer>(env, self, PeerKind::N);
    auto* m_peer = read_peer<ModelPeer>(env, model_obj, PeerKind::Da);
    auto* mat_peer = read_peer<MatrixPeer>(env, matrix_obj, PeerKind::I);
    if (peer == nullptr || peer->ctx == nullptr || m_peer == nullptr || m_peer->model == nullptr ||
        mat_peer == nullptr || mat_peer->matrix == nullptr) {
        return JNI_FALSE;
    }
    return peer->ctx->hit_test_model(*m_peer->model, screen_x, screen_y, *mat_peer->matrix,
                                     bbox_only == JNI_TRUE)
               ? JNI_TRUE
               : JNI_FALSE;
}

JNIEXPORT void JNICALL Java_n_U(JNIEnv* env, jobject, jobject model_a_obj, jobject model_b_obj,
                                jint dx, jint dy, jint dz, jboolean hide_shared_faces) {
    auto* a_peer = read_peer<ModelPeer>(env, model_a_obj, PeerKind::Da);
    auto* b_peer = read_peer<ModelPeer>(env, model_b_obj, PeerKind::Da);
    if (a_peer == nullptr || a_peer->model == nullptr || b_peer == nullptr ||
        b_peer->model == nullptr) {
        return;
    }
    a_peer->model->merge_normals(*b_peer->model, dx, dy, dz, hide_shared_faces == JNI_TRUE);
}

JNIEXPORT void JNICALL Java_n_A(JNIEnv* env, jobject self, jobject floor_obj, jint tx, jint tz) {
    ScopedActiveEnv active_env{env};
    auto* peer = read_peer<RasterizerPeer>(env, self, PeerKind::N);
    auto* f_peer = read_peer<FloorPeer>(env, floor_obj, PeerKind::Ha);
    if (peer != nullptr && peer->ctx != nullptr && f_peer != nullptr && f_peer->floor != nullptr) {
        peer->ctx->render_floor_tile(*f_peer->floor, tx, tz);
    }
}

JNIEXPORT void JNICALL Java_n_v(JNIEnv* env, jobject self, jobject floor_obj, jint dst_x,
                                jint dst_y, jint tile_scale_256, jint min_x, jint min_z, jint max_x,
                                jint max_z, jobjectArray visible_2d) {
    ScopedActiveEnv active_env{env};
    auto* peer = read_peer<RasterizerPeer>(env, self, PeerKind::N);
    auto* f_peer = read_peer<FloorPeer>(env, floor_obj, PeerKind::Ha);
    if (peer == nullptr || peer->ctx == nullptr || f_peer == nullptr || f_peer->floor == nullptr) {
        return;
    }
    const std::int32_t cols = max_x - min_x;
    const std::int32_t rows = max_z - min_z;
    if (cols <= 0 || rows <= 0) {
        return;
    }
    std::vector<std::uint8_t> vis_flat(
        static_cast<std::size_t>(cols) * static_cast<std::size_t>(rows), 1U);
    if (visible_2d != nullptr) {
        const auto outer_len = std::min<std::size_t>(
            static_cast<std::size_t>(cols),
            static_cast<std::size_t>(std::max<jsize>(0, env->GetArrayLength(visible_2d))));
        for (std::size_t c = 0U; c < outer_len; ++c) {
            auto* row = static_cast<jbooleanArray>(
                env->GetObjectArrayElement(visible_2d, static_cast<jsize>(c)));
            if (row != nullptr) {
                const auto row_len = std::min<std::size_t>(
                    static_cast<std::size_t>(rows),
                    static_cast<std::size_t>(std::max<jsize>(0, env->GetArrayLength(row))));
                if (row_len > 0U) {
                    env->GetBooleanArrayRegion(
                        row, 0, static_cast<jsize>(row_len),
                        reinterpret_cast<jboolean*>(vis_flat.data() +
                                                    c * static_cast<std::size_t>(rows)));
                }
                env->DeleteLocalRef(row);
            }
        }
    }
    peer->ctx->render_floor_minimap(*f_peer->floor, dst_x, dst_y, tile_scale_256, min_x, min_z,
                                    max_x, max_z, vis_flat);
}

JNIEXPORT void JNICALL Java_n_G(JNIEnv* env, jobject self, jobject, jintArray p_xyz,
                                jintArray p_colors, jintArray p_sizes, jshortArray p_textures,
                                jint p_count) {
    ScopedActiveEnv active_env{env};
    auto* peer = read_peer<RasterizerPeer>(env, self, PeerKind::N);
    if (peer == nullptr || peer->ctx == nullptr || p_count <= 0) {
        return;
    }
    ScopedIntArray a_xyz{env, p_xyz};
    ScopedIntArray a_col{env, p_colors};
    ScopedIntArray a_sz{env, p_sizes};
    ScopedShortArray a_tex{env, p_textures};
    ParticleBatch batch{};
    batch.xyz = a_xyz.span();
    batch.colors = a_col.span();
    batch.sizes = a_sz.span();
    batch.textures = a_tex.span();
    batch.count = p_count;
    peer->ctx->render_particles(batch);
}

JNIEXPORT void JNICALL Java_n_va(JNIEnv* env, jobject self, jobject, jint x1, jint y1, jint x2,
                                 jint y2, jint argb, jint thickness, jint blend_mode) {
    auto* peer = read_peer<RasterizerPeer>(env, self, PeerKind::N);
    if (peer != nullptr && peer->ctx != nullptr) {
        peer->ctx->draw_thick_line(x1, y1, x2, y2, static_cast<std::uint32_t>(argb), thickness,
                                   blend_mode);
    }
}
}
