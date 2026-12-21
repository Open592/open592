#include "open592/sw3d/model.hpp"

#include "open592/sw3d/floor.hpp"
#include "open592/sw3d/math.hpp"
#include "open592/sw3d/toolkit.hpp"

#include <algorithm>
#include <array>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <limits>
#include <vector>

namespace open592::sw3d {

namespace {

[[nodiscard]] std::vector<std::vector<std::int32_t>>
build_skin_groups(std::span<const std::int32_t> skin_ids, std::int32_t count) {
    if (skin_ids.empty() || count <= 0) {
        return {};
    }
    const auto limit = std::min<std::size_t>(static_cast<std::size_t>(count), skin_ids.size());
    std::int32_t max_group = -1;
    for (std::size_t i = 0U; i < limit; ++i) {
        if (skin_ids[i] > max_group && skin_ids[i] < 4096) {
            max_group = skin_ids[i];
        }
    }
    if (max_group < 0) {
        return {};
    }
    std::vector<std::vector<std::int32_t>> groups(static_cast<std::size_t>(max_group + 1));
    for (std::size_t i = 0U; i < limit; ++i) {
        const std::int32_t g = skin_ids[i];
        if (g >= 0 && g <= max_group) {
            groups[static_cast<std::size_t>(g)].push_back(static_cast<std::int32_t>(i));
        }
    }
    return groups;
}

[[nodiscard]] std::int32_t clamp_tex_light(std::int32_t value) noexcept {
    return std::clamp(value, 2, 126);
}

[[nodiscard]] std::int32_t mul_round15(std::int32_t a, std::int32_t b) noexcept {
    return static_cast<std::int32_t>(
        (static_cast<std::int64_t>(a) * static_cast<std::int64_t>(b) + 16384) >> 15);
}

[[nodiscard]] std::int32_t mul_anim15(std::int64_t value) noexcept {
    return static_cast<std::int32_t>((value + 32767) >> 15);
}

}

Model::Model(SoftwareToolkit* toolkit) noexcept : toolkit_(toolkit) {
}

Model::Model(SoftwareToolkit* toolkit, const ModelDescriptor& desc)
    : toolkit_(toolkit), function_mask_(desc.function_mask), ambient_(desc.ambient),
      contrast_(desc.contrast != 0 ? desc.contrast : 768),
      total_vertices_(std::max(0, desc.total_vertices)),
      real_vertices_(std::clamp(desc.real_vertices, 0, std::max(0, desc.total_vertices))),
      num_faces_(std::max(0, desc.num_faces)), default_priority_(desc.default_priority) {
    const auto vcount = static_cast<std::size_t>(total_vertices_);
    vx_.assign(vcount, 0);
    vy_.assign(vcount, 0);
    vz_.assign(vcount, 0);
    for (std::size_t i = 0U; i < vcount; ++i) {
        if (i < desc.vx.size()) {
            vx_[i] = desc.vx[i];
        }
        if (i < desc.vy.size()) {
            vy_[i] = desc.vy[i];
        }
        if (i < desc.vz.size()) {
            vz_[i] = desc.vz[i];
        }
    }

    if (!desc.vert_skins.empty()) {
        vert_skin_groups_ = build_skin_groups(desc.vert_skins, real_vertices_);
    }
    if (!desc.vert_skin_flags.empty()) {
        vert_skin_flags_.assign(desc.vert_skin_flags.begin(), desc.vert_skin_flags.end());
    }

    const auto fcount = static_cast<std::size_t>(num_faces_);
    face_a_.assign(fcount, 0);
    face_b_.assign(fcount, 0);
    face_c_.assign(fcount, 0);
    face_colors_.assign(fcount, 0);
    for (std::size_t i = 0U; i < fcount; ++i) {
        if (i < desc.face_a.size()) {
            face_a_[i] = desc.face_a[i];
        }
        if (i < desc.face_b.size()) {
            face_b_[i] = desc.face_b[i];
        }
        if (i < desc.face_c.size()) {
            face_c_[i] = desc.face_c[i];
        }
        if (i < desc.face_colors.size()) {
            face_colors_[i] = desc.face_colors[i];
        }
    }

    if (!desc.face_render_types.empty()) {
        face_render_types_.assign(desc.face_render_types.begin(), desc.face_render_types.end());
    }
    if (!desc.face_priorities.empty()) {
        face_priorities_.assign(desc.face_priorities.begin(), desc.face_priorities.end());
    }
    if (!desc.face_alphas.empty()) {
        face_alphas_.assign(desc.face_alphas.begin(), desc.face_alphas.end());
    }
    if (!desc.face_textures.empty()) {
        bool any_tex = false;
        face_textures_.assign(fcount, -1);
        for (std::size_t i = 0U; i < fcount && i < desc.face_textures.size(); ++i) {
            const std::int16_t tid = desc.face_textures[i];
            if (tid != -1) {
                const TextureMaterial* meta =
                    toolkit_ != nullptr ? toolkit_->ensure_texture_meta(tid) : nullptr;
                if (meta != nullptr && meta->skip_texture) {
                    face_textures_[i] = -1;
                } else {
                    face_textures_[i] = tid;
                    any_tex = true;
                }
            }
        }
        if (!any_tex) {
            face_textures_.clear();
        }
    }

    if (!desc.face_skins.empty()) {
        face_skin_groups_ = build_skin_groups(desc.face_skins, num_faces_);
    }
    if (!desc.face_skin_flags.empty()) {
        face_skin_flags_.assign(desc.face_skin_flags.begin(), desc.face_skin_flags.end());
    }

    if (desc.num_tex_maps > 0 && !desc.tex_map_types.empty() && !desc.face_tex_coords.empty()) {
        const auto mcount = static_cast<std::size_t>(desc.num_tex_maps);
        std::vector<std::int32_t> remap(mcount, -1);
        for (std::size_t i = 0U; i < mcount; ++i) {
            if (i < desc.tex_map_types.size() && desc.tex_map_types[i] == 0 &&
                i < desc.tex_p.size() && i < desc.tex_m.size() && i < desc.tex_n.size()) {
                remap[i] = static_cast<std::int32_t>(tex_mappings_.size());
                TexMapping tm{};
                tm.p = static_cast<std::int32_t>(static_cast<std::uint16_t>(desc.tex_p[i]));
                tm.m = static_cast<std::int32_t>(static_cast<std::uint16_t>(desc.tex_m[i]));
                tm.n = static_cast<std::int32_t>(static_cast<std::uint16_t>(desc.tex_n[i]));
                tm.type = desc.tex_map_types[i];
                tex_mappings_.push_back(tm);
            }
        }
        face_tex_coords_.assign(fcount, -1);
        for (std::size_t i = 0U; i < fcount && i < desc.face_tex_coords.size(); ++i) {
            const std::int8_t raw = desc.face_tex_coords[i];
            if (raw != -1) {
                const auto u = static_cast<std::size_t>(static_cast<std::uint8_t>(raw));
                if (u < remap.size() && remap[u] >= 0) {
                    face_tex_coords_[i] = static_cast<std::int8_t>(remap[u]);
                }
            }
        }
    }

    const auto emit_count = static_cast<std::size_t>(std::max(0, desc.num_emitters));
    const auto eff_count = static_cast<std::size_t>(std::max(0, desc.num_effectors));
    const std::size_t emit_ints = emit_count * 3U;
    if (desc.emitter_effector_verts.size() >= emit_ints) {
        emitter_verts_.assign(desc.emitter_effector_verts.begin(),
                              desc.emitter_effector_verts.begin() +
                                  static_cast<std::ptrdiff_t>(emit_ints));
    }
    if (desc.emitter_effector_verts.size() >= emit_ints + eff_count) {
        effector_verts_.assign(desc.emitter_effector_verts.begin() +
                                   static_cast<std::ptrdiff_t>(emit_ints),
                               desc.emitter_effector_verts.begin() +
                                   static_cast<std::ptrdiff_t>(emit_ints + eff_count));
    }

    if (!desc.billboard_data.empty() && (desc.billboard_data.size() % 8U) == 0U) {
        const std::size_t bcount = desc.billboard_data.size() / 8U;
        billboards_.resize(bcount);
        std::vector<std::int32_t> bb_skins(bcount, -1);
        for (std::size_t i = 0U; i < bcount; ++i) {
            ModelBillboard& bb = billboards_[i];
            bb.face_index = desc.billboard_data[i * 7U + 0U];
            bb.texture_id = desc.billboard_data[i * 7U + 1U];
            bb.width = desc.billboard_data[i * 7U + 2U];
            bb.height = desc.billboard_data[i * 7U + 3U];
            bb.color_mode = desc.billboard_data[i * 7U + 4U];
            bb.blend_mode = desc.billboard_data[i * 7U + 5U];
            bb.hide_face = desc.billboard_data[i * 7U + 6U] != 0;
            bb.skin_group = desc.billboard_data[bcount * 7U + i];
            bb_skins[i] = bb.skin_group;
        }
        billboard_skin_groups_ = build_skin_groups(bb_skins, static_cast<std::int32_t>(bcount));
        refresh_billboard_colors();
    }
}

void Model::copy_to(Model& dst, std::int32_t mask, bool compute_normals) const {
    if (compute_normals) {
        ensure_normals();
        ensure_lit();
    }
    dst.toolkit_ = toolkit_;
    dst.function_mask_ = mask;
    dst.ambient_ = ambient_;
    dst.contrast_ = contrast_;
    dst.total_vertices_ = total_vertices_;
    dst.real_vertices_ = real_vertices_;
    dst.vx_ = vx_;
    dst.vy_ = vy_;
    dst.vz_ = vz_;
    dst.vert_skin_groups_ = vert_skin_groups_;
    dst.vert_skin_flags_ = vert_skin_flags_;

    dst.num_faces_ = num_faces_;
    dst.face_a_ = face_a_;
    dst.face_b_ = face_b_;
    dst.face_c_ = face_c_;
    dst.face_render_types_ = face_render_types_;
    dst.face_priorities_ = face_priorities_;
    dst.default_priority_ = default_priority_;
    if ((mask & 256) != 0 && face_alphas_.empty()) {
        dst.face_alphas_.assign(static_cast<std::size_t>(num_faces_), 0);
    } else {
        dst.face_alphas_ = face_alphas_;
    }
    dst.face_tex_coords_ = face_tex_coords_;
    dst.face_colors_ = face_colors_;
    dst.face_textures_ = face_textures_;
    dst.face_skin_groups_ = face_skin_groups_;
    dst.face_skin_flags_ = face_skin_flags_;
    dst.tex_mappings_ = tex_mappings_;
    dst.emitter_verts_ = emitter_verts_;
    dst.effector_verts_ = effector_verts_;
    dst.billboards_ = billboards_;
    dst.billboard_skin_groups_ = billboard_skin_groups_;

    dst.bounds_valid_ = bounds_valid_;
    dst.min_x_ = min_x_;
    dst.max_x_ = max_x_;
    dst.min_y_ = min_y_;
    dst.max_y_ = max_y_;
    dst.min_z_ = min_z_;
    dst.max_z_ = max_z_;
    dst.xz_radius_ = xz_radius_;

    dst.normals_valid_ = normals_valid_;
    dst.vert_normals_ = vert_normals_;
    dst.merged_normals_.clear();
    dst.face_normals_ = face_normals_;

    if ((mask & 619032) != 0) {
        dst.lighting_state_ = 0;
        dst.lit_a_.clear();
        dst.lit_b_.clear();
        dst.lit_c_.clear();
    } else {
        dst.lighting_state_ = lighting_state_;
        dst.lit_a_ = lit_a_;
        dst.lit_b_ = lit_b_;
        dst.lit_c_ = lit_c_;
    }
    dst.anim_shifted_ = false;
    dst.anim_origin_local_ = false;
    dst.anim_recolor_dirty_ = false;
}

void Model::set_function_mask(std::int32_t mask) noexcept {
    if ((function_mask_ & 65536) == 65536 && (mask & 65536) == 0) {
        ensure_lit();
    }
    function_mask_ = mask;
}

void Model::set_ambient(std::int32_t ambient) noexcept {
    ambient_ = ambient;
    lighting_state_ = 0;
}

void Model::set_contrast(std::int32_t contrast) noexcept {
    contrast_ = contrast != 0 ? contrast : 768;
    lighting_state_ = 0;
}

void Model::invalidate_normals_and_bounds() noexcept {
    normals_valid_ = false;
    vert_normals_.clear();
    merged_normals_.clear();
    face_normals_.clear();
    bounds_valid_ = false;
    lighting_state_ = 0;
}

void Model::ensure_bounds() const noexcept {
    if (bounds_valid_) {
        return;
    }
    if (real_vertices_ <= 0) {
        min_x_ = max_x_ = min_y_ = max_y_ = min_z_ = max_z_ = xz_radius_ = 0;
        bounds_valid_ = true;
        return;
    }

    std::int32_t lo_x = 32767;
    std::int32_t hi_x = -32768;
    std::int32_t lo_y = 32767;
    std::int32_t hi_y = -32768;
    std::int32_t lo_z = 32767;
    std::int32_t hi_z = -32768;
    std::int64_t max_r2 = 0;

    for (std::int32_t i = 0; i < real_vertices_; ++i) {
        const auto idx = static_cast<std::size_t>(i);
        const std::int32_t x = vx_[idx];
        const std::int32_t y = vy_[idx];
        const std::int32_t z = vz_[idx];
        lo_x = std::min(lo_x, x);
        hi_x = std::max(hi_x, x);
        lo_y = std::min(lo_y, y);
        hi_y = std::max(hi_y, y);
        lo_z = std::min(lo_z, z);
        hi_z = std::max(hi_z, z);
        const std::int64_t r2 = static_cast<std::int64_t>(x) * x + static_cast<std::int64_t>(z) * z;
        if (r2 > max_r2) {
            max_r2 = r2;
        }
    }

    min_x_ = static_cast<std::int16_t>(std::clamp(lo_x, -32768, 32767));
    max_x_ = static_cast<std::int16_t>(std::clamp(hi_x, -32768, 32767));
    min_y_ = static_cast<std::int16_t>(std::clamp(lo_y, -32768, 32767));
    max_y_ = static_cast<std::int16_t>(std::clamp(hi_y, -32768, 32767));
    min_z_ = static_cast<std::int16_t>(std::clamp(lo_z, -32768, 32767));
    max_z_ = static_cast<std::int16_t>(std::clamp(hi_z, -32768, 32767));
    xz_radius_ = static_cast<std::int16_t>(std::clamp(
        static_cast<std::int32_t>(std::sqrt(static_cast<double>(max_r2)) + 0.99), 0, 32767));
    bounds_valid_ = true;
}

void Model::ensure_normals() const {
    if (normals_valid_) {
        return;
    }
    vert_normals_.assign(static_cast<std::size_t>(std::max(0, real_vertices_)), VertexNormal{});
    face_normals_.clear();

    for (std::int32_t f = 0; f < num_faces_; ++f) {
        const auto fi = static_cast<std::size_t>(f);
        const auto a = static_cast<std::size_t>(static_cast<std::uint16_t>(face_a_[fi]));
        const auto b = static_cast<std::size_t>(static_cast<std::uint16_t>(face_b_[fi]));
        const auto c = static_cast<std::size_t>(static_cast<std::uint16_t>(face_c_[fi]));
        if (a >= vx_.size() || b >= vx_.size() || c >= vx_.size()) {
            continue;
        }

        const std::int64_t dx1 = static_cast<std::int64_t>(vx_[b]) - vx_[a];
        const std::int64_t dy1 = static_cast<std::int64_t>(vy_[b]) - vy_[a];
        const std::int64_t dz1 = static_cast<std::int64_t>(vz_[b]) - vz_[a];
        const std::int64_t dx2 = static_cast<std::int64_t>(vx_[c]) - vx_[a];
        const std::int64_t dy2 = static_cast<std::int64_t>(vy_[c]) - vy_[a];
        const std::int64_t dz2 = static_cast<std::int64_t>(vz_[c]) - vz_[a];

        std::int64_t nx = dy1 * dz2 - dy2 * dz1;
        std::int64_t ny = dz1 * dx2 - dz2 * dx1;
        std::int64_t nz = dx1 * dy2 - dx2 * dy1;
        while (nx > 8192 || ny > 8192 || nz > 8192 || nx < -8192 || ny < -8192 || nz < -8192) {
            nx >>= 1;
            ny >>= 1;
            nz >>= 1;
        }
        auto len =
            static_cast<std::int64_t>(std::sqrt(static_cast<double>(nx * nx + ny * ny + nz * nz)));
        if (len <= 0) {
            len = 1;
        }
        const auto nnx = static_cast<std::int32_t>((nx * 256) / len);
        const auto nny = static_cast<std::int32_t>((ny * 256) / len);
        const auto nnz = static_cast<std::int32_t>((nz * 256) / len);

        const std::int8_t rtype = fi < face_render_types_.size() ? face_render_types_[fi] : 0;
        if (rtype == 0) {
            if (a < vert_normals_.size()) {
                vert_normals_[a].x += nnx;
                vert_normals_[a].y += nny;
                vert_normals_[a].z += nnz;
                vert_normals_[a].count += 1;
            }
            if (b < vert_normals_.size()) {
                vert_normals_[b].x += nnx;
                vert_normals_[b].y += nny;
                vert_normals_[b].z += nnz;
                vert_normals_[b].count += 1;
            }
            if (c < vert_normals_.size()) {
                vert_normals_[c].x += nnx;
                vert_normals_[c].y += nny;
                vert_normals_[c].z += nnz;
                vert_normals_[c].count += 1;
            }
        } else if (rtype == 1) {
            if (face_normals_.empty()) {
                face_normals_.resize(static_cast<std::size_t>(num_faces_));
            }
            face_normals_[fi] = FaceNormal{nnx, nny, nnz};
        }
    }

    normals_valid_ = true;
}

void Model::ensure_lit() const {
    if (lighting_state_ == 2) {
        return;
    }

    const auto fcount = static_cast<std::size_t>(num_faces_);
    if (lighting_state_ == 1 && lit_a_.size() == fcount && lit_b_.size() == fcount &&
        lit_c_.size() == fcount) {
        for (std::size_t i = 0U; i < fcount; ++i) {
            const std::int16_t tex = i < face_textures_.size() ? face_textures_[i] : -1;
            if (tex == -1) {
                const auto raw =
                    static_cast<std::int32_t>(static_cast<std::uint16_t>(face_colors_[i]));
                const std::int32_t l_scaled = ((raw & 127) * ambient_) >> 7;
                const std::uint16_t hsv = hsl_to_hsv((raw & ~127) | l_scaled);
                if (lit_c_[i] == -1) {
                    const std::int32_t packed_l = lit_a_[i] & ~131071;
                    lit_a_[i] = packed_l | multiply_lightness(hsv, packed_l >> 17);
                } else if (lit_c_[i] != -2) {
                    const std::int32_t la = lit_a_[i] & ~131071;
                    const std::int32_t lb = lit_b_[i] & ~131071;
                    const std::int32_t lc = lit_c_[i] & ~131071;
                    lit_a_[i] = la | multiply_lightness(hsv, la >> 17);
                    lit_b_[i] = lb | multiply_lightness(hsv, lb >> 17);
                    lit_c_[i] = lc | multiply_lightness(hsv, lc >> 17);
                }
            }
        }
        lighting_state_ = 2;
        return;
    }

    ensure_normals();

    const std::int32_t sun_x = toolkit_ != nullptr ? toolkit_->sun_dx_fixed() : -37837;
    const std::int32_t sun_y = toolkit_ != nullptr ? toolkit_->sun_dy_fixed() : -37837;
    const std::int32_t sun_z = toolkit_ != nullptr ? toolkit_->sun_dz_fixed() : -37837;
    const std::int32_t amb = toolkit_ != nullptr ? (toolkit_->ambient_fixed() >> 8) : 295;
    const std::int32_t safe_contrast = contrast_ != 0 ? contrast_ : 768;
    const std::int32_t diff_front =
        (toolkit_ != nullptr ? toolkit_->sun_diffuse_fixed() : 45823) * 768 / safe_contrast;
    const std::int32_t diff_back =
        (toolkit_ != nullptr ? toolkit_->sun_back_diffuse_fixed() : 78642) * 768 / safe_contrast;

    lit_a_.assign(fcount, 0);
    lit_b_.assign(fcount, 0);
    lit_c_.assign(fcount, 0);

    const auto lookup_normal = [this](std::size_t idx) noexcept -> VertexNormal {
        if (idx < merged_normals_.size() && merged_normals_[idx].count > 0) {
            return merged_normals_[idx];
        }
        if (idx < vert_normals_.size() && vert_normals_[idx].count > 0) {
            return vert_normals_[idx];
        }
        return VertexNormal{0, -256, 0, 1};
    };

    for (std::size_t i = 0U; i < fcount; ++i) {
        std::int8_t rtype = i < face_render_types_.size() ? face_render_types_[i] : 0;
        const std::int8_t alpha = i < face_alphas_.size() ? face_alphas_[i] : 0;
        const std::int16_t tex = i < face_textures_.size() ? face_textures_[i] : -1;

        if (alpha == -2) {
            rtype = 3;
        }
        if (alpha == -1) {
            rtype = 2;
        }

        const auto a = static_cast<std::size_t>(static_cast<std::uint16_t>(face_a_[i]));
        const auto b = static_cast<std::size_t>(static_cast<std::uint16_t>(face_b_[i]));
        const auto c = static_cast<std::size_t>(static_cast<std::uint16_t>(face_c_[i]));

        if (tex == -1) {
            if (rtype == 0) {
                const auto raw =
                    static_cast<std::int32_t>(static_cast<std::uint16_t>(face_colors_[i]));
                const std::int32_t l_scaled = ((raw & 127) * ambient_) >> 7;
                const std::uint16_t hsv = hsl_to_hsv((raw & ~127) | l_scaled);

                const auto shade_vert = [&](std::size_t vi) noexcept -> std::int32_t {
                    const VertexNormal vn = lookup_normal(vi);
                    const std::int32_t dot =
                        static_cast<std::int32_t>(((static_cast<std::int64_t>(sun_x) * vn.x +
                                                    static_cast<std::int64_t>(sun_y) * vn.y +
                                                    static_cast<std::int64_t>(sun_z) * vn.z) /
                                                   vn.count) >>
                                                  16);
                    const std::int32_t diff = dot > 256 ? diff_front : diff_back;
                    const std::int32_t light =
                        (amb >> 1) +
                        static_cast<std::int32_t>((static_cast<std::int64_t>(diff) * dot) >> 17);
                    return (light << 17) | multiply_lightness(hsv, light);
                };

                lit_a_[i] = shade_vert(a);
                lit_b_[i] = shade_vert(b);
                lit_c_[i] = shade_vert(c);
            } else if (rtype == 1) {
                const auto raw =
                    static_cast<std::int32_t>(static_cast<std::uint16_t>(face_colors_[i]));
                const std::int32_t l_scaled = ((raw & 127) * ambient_) >> 7;
                const std::uint16_t hsv = hsl_to_hsv((raw & ~127) | l_scaled);
                const FaceNormal fn =
                    i < face_normals_.size() ? face_normals_[i] : FaceNormal{0, -256, 0};
                const std::int32_t dot =
                    static_cast<std::int32_t>((static_cast<std::int64_t>(sun_x) * fn.x +
                                               static_cast<std::int64_t>(sun_y) * fn.y +
                                               static_cast<std::int64_t>(sun_z) * fn.z) >>
                                              16);
                const std::int32_t diff = dot > 256 ? diff_front : diff_back;
                const std::int32_t light =
                    (amb >> 1) +
                    static_cast<std::int32_t>((static_cast<std::int64_t>(diff) * dot) >> 17);
                lit_a_[i] = (light << 17) | multiply_lightness(hsv, light);
                lit_c_[i] = -1;
            } else if (rtype == 3) {
                lit_a_[i] = 128;
                lit_c_[i] = -1;
            } else {
                lit_c_[i] = -2;
            }
        } else {
            if (rtype == 0) {
                const auto shade_tex_vert = [&](std::size_t vi) noexcept -> std::int32_t {
                    const VertexNormal vn = lookup_normal(vi);
                    const std::int32_t dot =
                        static_cast<std::int32_t>(((static_cast<std::int64_t>(sun_x) * vn.x +
                                                    static_cast<std::int64_t>(sun_y) * vn.y +
                                                    static_cast<std::int64_t>(sun_z) * vn.z) /
                                                   vn.count) >>
                                                  16);
                    const std::int32_t diff = dot > 256 ? diff_front : diff_back;
                    const std::int32_t light =
                        (amb >> 2) +
                        static_cast<std::int32_t>((static_cast<std::int64_t>(diff) * dot) >> 18);
                    return clamp_tex_light(light);
                };
                lit_a_[i] = shade_tex_vert(a);
                lit_b_[i] = shade_tex_vert(b);
                lit_c_[i] = shade_tex_vert(c);
            } else if (rtype == 1) {
                const FaceNormal fn =
                    i < face_normals_.size() ? face_normals_[i] : FaceNormal{0, -256, 0};
                const std::int32_t dot =
                    static_cast<std::int32_t>((static_cast<std::int64_t>(sun_x) * fn.x +
                                               static_cast<std::int64_t>(sun_y) * fn.y +
                                               static_cast<std::int64_t>(sun_z) * fn.z) >>
                                              16);
                const std::int32_t diff = dot > 256 ? diff_front : diff_back;
                const std::int32_t light =
                    (amb >> 2) +
                    static_cast<std::int32_t>((static_cast<std::int64_t>(diff) * dot) >> 18);
                lit_a_[i] = clamp_tex_light(light);
                lit_c_[i] = -1;
            } else if (rtype == 3) {
                lit_a_[i] = 126;
                lit_c_[i] = -1;
            } else {
                lit_c_[i] = -2;
            }
        }
    }

    lighting_state_ = 2;
}

void Model::translate(std::int32_t dx, std::int32_t dy, std::int32_t dz) noexcept {
    for (std::size_t i = 0U; i < vx_.size(); ++i) {
        vx_[i] += dx;
        vy_[i] += dy;
        vz_[i] += dz;
    }
    bounds_valid_ = false;
}

void Model::scale(std::int32_t sx, std::int32_t sy, std::int32_t sz) noexcept {
    for (std::size_t i = 0U; i < vx_.size(); ++i) {
        vx_[i] = static_cast<std::int32_t>((static_cast<std::int64_t>(vx_[i]) * sx) >> 7);
        vy_[i] = static_cast<std::int32_t>((static_cast<std::int64_t>(vy_[i]) * sy) >> 7);
        vz_[i] = static_cast<std::int32_t>((static_cast<std::int64_t>(vz_[i]) * sz) >> 7);
    }
    bounds_valid_ = false;
}

void Model::rotate_y(std::int32_t angle) noexcept {
    const std::int32_t wrapped = angle & kAngleMask;
    if (wrapped == 4096) {
        for (std::size_t i = 0U; i < vx_.size(); ++i) {
            const std::int32_t x = vx_[i];
            vx_[i] = vz_[i];
            vz_[i] = -x;
        }
    } else if (wrapped == 8192) {
        for (std::size_t i = 0U; i < vx_.size(); ++i) {
            vx_[i] = -vx_[i];
            vz_[i] = -vz_[i];
        }
    } else if (wrapped == 12288) {
        for (std::size_t i = 0U; i < vx_.size(); ++i) {
            const std::int32_t z = vz_[i];
            vz_[i] = vx_[i];
            vx_[i] = -z;
        }
    } else if (wrapped != 0) {
        const std::int32_t s = sin_fixed(wrapped);
        const std::int32_t c = cos_fixed(wrapped);
        for (std::size_t i = 0U; i < vx_.size(); ++i) {
            const std::int32_t nx = static_cast<std::int32_t>(
                (static_cast<std::int64_t>(vz_[i]) * s + static_cast<std::int64_t>(vx_[i]) * c) >>
                15);
            vz_[i] = static_cast<std::int32_t>(
                (static_cast<std::int64_t>(vz_[i]) * c - static_cast<std::int64_t>(vx_[i]) * s) >>
                15);
            vx_[i] = nx;
        }
    }
    invalidate_normals_and_bounds();
}

void Model::rotate_y_with_normals(std::int32_t angle) noexcept {
    if (!normals_valid_) {
        rotate_y(angle);
        return;
    }
    const std::int32_t wrapped = angle & kAngleMask;
    const std::int32_t s = sin_fixed(wrapped);
    const std::int32_t c = cos_fixed(wrapped);

    for (std::size_t i = 0U; i < vx_.size(); ++i) {
        const std::int32_t nx = static_cast<std::int32_t>(
            (static_cast<std::int64_t>(vz_[i]) * s + static_cast<std::int64_t>(vx_[i]) * c) >> 15);
        vz_[i] = static_cast<std::int32_t>(
            (static_cast<std::int64_t>(vz_[i]) * c - static_cast<std::int64_t>(vx_[i]) * s) >> 15);
        vx_[i] = nx;
    }
    for (auto& vn : vert_normals_) {
        const std::int32_t nx = static_cast<std::int32_t>(
            (static_cast<std::int64_t>(vn.z) * s + static_cast<std::int64_t>(vn.x) * c) >> 15);
        vn.z = static_cast<std::int32_t>(
            (static_cast<std::int64_t>(vn.z) * c - static_cast<std::int64_t>(vn.x) * s) >> 15);
        vn.x = nx;
    }
    for (auto& fn : face_normals_) {
        const std::int32_t nx = static_cast<std::int32_t>(
            (static_cast<std::int64_t>(fn.z) * s + static_cast<std::int64_t>(fn.x) * c) >> 15);
        fn.z = static_cast<std::int32_t>(
            (static_cast<std::int64_t>(fn.z) * c - static_cast<std::int64_t>(fn.x) * s) >> 15);
        fn.x = nx;
    }
    lighting_state_ = 0;
    bounds_valid_ = false;
}

void Model::rotate_x(std::int32_t angle) noexcept {
    const std::int32_t wrapped = angle & kAngleMask;
    const std::int32_t s = sin_fixed(wrapped);
    const std::int32_t c = cos_fixed(wrapped);
    for (std::size_t i = 0U; i < vx_.size(); ++i) {
        const std::int32_t ny = static_cast<std::int32_t>(
            (static_cast<std::int64_t>(vy_[i]) * c - static_cast<std::int64_t>(vz_[i]) * s) >> 15);
        vz_[i] = static_cast<std::int32_t>(
            (static_cast<std::int64_t>(vy_[i]) * s + static_cast<std::int64_t>(vz_[i]) * c) >> 15);
        vy_[i] = ny;
    }
    invalidate_normals_and_bounds();
}

void Model::rotate_z(std::int32_t angle) noexcept {
    const std::int32_t wrapped = angle & kAngleMask;
    const std::int32_t s = sin_fixed(wrapped);
    const std::int32_t c = cos_fixed(wrapped);
    for (std::size_t i = 0U; i < vx_.size(); ++i) {
        const std::int32_t nx = static_cast<std::int32_t>(
            (static_cast<std::int64_t>(vy_[i]) * s + static_cast<std::int64_t>(vx_[i]) * c) >> 15);
        vy_[i] = static_cast<std::int32_t>(
            (static_cast<std::int64_t>(vy_[i]) * c - static_cast<std::int64_t>(vx_[i]) * s) >> 15);
        vx_[i] = nx;
    }
    invalidate_normals_and_bounds();
}

void Model::mirror_z() noexcept {
    for (std::size_t i = 0U; i < vz_.size(); ++i) {
        vz_[i] = -vz_[i];
    }
    for (auto& vn : vert_normals_) {
        vn.z = -vn.z;
    }
    for (auto& mn : merged_normals_) {
        mn.z = -mn.z;
    }
    for (auto& fn : face_normals_) {
        fn.z = -fn.z;
    }
    std::swap(face_a_, face_c_);
    bounds_valid_ = false;
    lighting_state_ = 0;
}

void Model::recolor(std::int16_t from_hsl, std::int16_t to_hsl) noexcept {
    for (auto& c : face_colors_) {
        if (c == from_hsl) {
            c = to_hsl;
        }
    }
    refresh_billboard_colors();
    if (lighting_state_ == 2) {
        lighting_state_ = 1;
    }
}

void Model::retexture(std::int16_t from_tex, std::int16_t to_tex) noexcept {
    if (face_textures_.empty()) {
        return;
    }
    for (auto& t : face_textures_) {
        if (t == from_tex) {
            t = to_tex;
        }
    }
    lighting_state_ = 0;
}

void Model::ensure_shifted_for_animation() noexcept {
    if (anim_shifted_) {
        return;
    }
    for (std::size_t i = 0U; i < vx_.size(); ++i) {
        vx_[i] <<= 4;
        vy_[i] <<= 4;
        vz_[i] <<= 4;
    }
    anim_shifted_ = true;
}

void Model::refresh_billboard_colors() noexcept {
    for (auto& bb : billboards_) {
        const auto fi = static_cast<std::size_t>(bb.face_index);
        if (fi < face_colors_.size()) {
            const std::uint16_t hsv = hsl_to_hsv(static_cast<std::uint16_t>(face_colors_[fi]));
            const std::uint32_t rgb = math_tables().hsv_to_rgb[hsv] & 0x00FFFFFFU;
            const std::uint32_t alpha =
                fi < face_alphas_.size()
                    ? (255U -
                       static_cast<std::uint32_t>(static_cast<std::uint8_t>(face_alphas_[fi])))
                    : 255U;
            bb.argb = (alpha << 24U) | rgb;
        }
    }
}

bool Model::begin_animation() noexcept {
    if (vert_skin_groups_.empty() && face_skin_groups_.empty() && billboard_skin_groups_.empty()) {
        return false;
    }
    anim_origin_x_ = 0;
    anim_origin_y_ = 0;
    anim_origin_z_ = 0;
    anim_origin_local_ = false;
    return true;
}

void Model::animate_masked(std::int32_t type, std::span<const std::int32_t> groups, std::int32_t dx,
                           std::int32_t dy, std::int32_t dz, bool, std::int32_t skin_mask,
                           std::span<const std::int32_t> mat15) noexcept {
    const auto matches_vert = [this, skin_mask](std::int32_t vi) noexcept -> bool {
        if (vert_skin_flags_.empty()) {
            return true;
        }
        const auto idx = static_cast<std::size_t>(vi);
        return idx < vert_skin_flags_.size() &&
               ((skin_mask & static_cast<std::uint16_t>(vert_skin_flags_[idx])) != 0);
    };
    const auto matches_face = [this, skin_mask](std::int32_t fi) noexcept -> bool {
        if (face_skin_flags_.empty()) {
            return true;
        }
        const auto idx = static_cast<std::size_t>(fi);
        return idx < face_skin_flags_.size() &&
               ((skin_mask & static_cast<std::uint16_t>(face_skin_flags_[idx])) != 0);
    };

    const bool has_mat = mat15.size() >= 15U;

    if (type == 0) {
        ensure_shifted_for_animation();
        dx <<= 4;
        dy <<= 4;
        dz <<= 4;
        std::int64_t sum_x = 0;
        std::int64_t sum_y = 0;
        std::int64_t sum_z = 0;
        std::int32_t count = 0;
        for (const std::int32_t g : groups) {
            if (g < 0 || static_cast<std::size_t>(g) >= vert_skin_groups_.size()) {
                continue;
            }
            for (const std::int32_t vi : vert_skin_groups_[static_cast<std::size_t>(g)]) {
                if (vi >= 0 && static_cast<std::size_t>(vi) < vx_.size() && matches_vert(vi)) {
                    sum_x += vx_[static_cast<std::size_t>(vi)];
                    sum_y += vy_[static_cast<std::size_t>(vi)];
                    sum_z += vz_[static_cast<std::size_t>(vi)];
                    ++count;
                }
            }
        }
        if (count > 0) {
            anim_origin_x_ = static_cast<std::int32_t>(sum_x / count) + dx;
            anim_origin_y_ = static_cast<std::int32_t>(sum_y / count) + dy;
            anim_origin_z_ = static_cast<std::int32_t>(sum_z / count) + dz;
            anim_origin_local_ = true;
        } else {
            anim_origin_x_ = dx;
            anim_origin_y_ = dy;
            anim_origin_z_ = dz;
        }
        return;
    }

    if (type == 1) {
        if (has_mat) {
            const std::int32_t tx =
                mul_round15(mat15[0], dx) + mul_round15(mat15[1], dy) + mul_round15(mat15[2], dz);
            const std::int32_t ty =
                mul_round15(mat15[3], dx) + mul_round15(mat15[4], dy) + mul_round15(mat15[5], dz);
            const std::int32_t tz =
                mul_round15(mat15[6], dx) + mul_round15(mat15[7], dy) + mul_round15(mat15[8], dz);
            dx = tx;
            dy = ty;
            dz = tz;
        }
        ensure_shifted_for_animation();
        dx <<= 4;
        dy <<= 4;
        dz <<= 4;
        for (const std::int32_t g : groups) {
            if (g < 0 || static_cast<std::size_t>(g) >= vert_skin_groups_.size()) {
                continue;
            }
            for (const std::int32_t vi : vert_skin_groups_[static_cast<std::size_t>(g)]) {
                if (vi >= 0 && static_cast<std::size_t>(vi) < vx_.size() && matches_vert(vi)) {
                    const auto idx = static_cast<std::size_t>(vi);
                    vx_[idx] += dx;
                    vy_[idx] += dy;
                    vz_[idx] += dz;
                }
            }
        }
        return;
    }

    if (type == 2) {
        if (has_mat) {
            ensure_shifted_for_animation();
            const std::int32_t ox0 = mat15[9] << 4;
            const std::int32_t oy0 = mat15[10] << 4;
            const std::int32_t oz0 = mat15[11] << 4;
            const std::int32_t ox1 = mat15[12] << 4;
            const std::int32_t oy1 = mat15[13] << 4;
            const std::int32_t oz1 = mat15[14] << 4;
            if (anim_origin_local_) {
                const std::int32_t nx =
                    static_cast<std::int32_t>(
                        (static_cast<std::int64_t>(mat15[0]) * anim_origin_x_ +
                         static_cast<std::int64_t>(mat15[3]) * anim_origin_y_ +
                         static_cast<std::int64_t>(mat15[6]) * anim_origin_z_ + 16384) >>
                        15) +
                    ox1;
                const std::int32_t ny =
                    static_cast<std::int32_t>(
                        (static_cast<std::int64_t>(mat15[1]) * anim_origin_x_ +
                         static_cast<std::int64_t>(mat15[4]) * anim_origin_y_ +
                         static_cast<std::int64_t>(mat15[7]) * anim_origin_z_ + 16384) >>
                        15) +
                    oy1;
                const std::int32_t nz =
                    static_cast<std::int32_t>(
                        (static_cast<std::int64_t>(mat15[2]) * anim_origin_x_ +
                         static_cast<std::int64_t>(mat15[5]) * anim_origin_y_ +
                         static_cast<std::int64_t>(mat15[8]) * anim_origin_z_ + 16384) >>
                        15) +
                    oz1;
                anim_origin_x_ = nx;
                anim_origin_y_ = ny;
                anim_origin_z_ = nz;
                anim_origin_local_ = false;
            }
            const std::int32_t cx = cos_fixed(dx);
            const std::int32_t sx = sin_fixed(dx);
            const std::int32_t cy = cos_fixed(dy);
            const std::int32_t sy = sin_fixed(dy);
            const std::int32_t cz = cos_fixed(dz);
            const std::int32_t sz = sin_fixed(dz);
            const std::int32_t sxc = mul_round15(sx, cz);
            const std::int32_t sxs = mul_round15(sx, sz);
            std::array<std::int32_t, 9> r{
                static_cast<std::int32_t>((static_cast<std::int64_t>(cy) * cz +
                                           static_cast<std::int64_t>(sy) * sxs + 16384) >>
                                          15),
                static_cast<std::int32_t>((-static_cast<std::int64_t>(cy) * sz +
                                           static_cast<std::int64_t>(sy) * sxc + 16384) >>
                                          15),
                mul_round15(sy, cx),
                mul_round15(cx, sz),
                mul_round15(cx, cz),
                -sx,
                static_cast<std::int32_t>((-static_cast<std::int64_t>(sy) * cz +
                                           static_cast<std::int64_t>(cy) * sxs + 16384) >>
                                          15),
                static_cast<std::int32_t>((static_cast<std::int64_t>(sy) * sz +
                                           static_cast<std::int64_t>(cy) * sxc + 16384) >>
                                          15),
                mul_round15(cy, cx),
            };
            const auto tx_p = static_cast<std::int32_t>(
                (static_cast<std::int64_t>(r[0]) * -anim_origin_x_ +
                 static_cast<std::int64_t>(r[1]) * -anim_origin_y_ +
                 static_cast<std::int64_t>(r[2]) * -anim_origin_z_ + 16384) >>
                15);
            const auto ty_p = static_cast<std::int32_t>(
                (static_cast<std::int64_t>(r[3]) * -anim_origin_x_ +
                 static_cast<std::int64_t>(r[4]) * -anim_origin_y_ +
                 static_cast<std::int64_t>(r[5]) * -anim_origin_z_ + 16384) >>
                15);
            const auto tz_p = static_cast<std::int32_t>(
                (static_cast<std::int64_t>(r[6]) * -anim_origin_x_ +
                 static_cast<std::int64_t>(r[7]) * -anim_origin_y_ +
                 static_cast<std::int64_t>(r[8]) * -anim_origin_z_ + 16384) >>
                15);
            const std::int32_t px = tx_p + anim_origin_x_;
            const std::int32_t py = ty_p + anim_origin_y_;
            const std::int32_t pz = tz_p + anim_origin_z_;

            std::array<std::int32_t, 9> rm{};
            for (std::size_t row = 0U; row < 3U; ++row) {
                for (std::size_t col = 0U; col < 3U; ++col) {
                    std::int64_t acc = 0;
                    for (std::size_t k = 0U; k < 3U; ++k) {
                        acc += static_cast<std::int64_t>(r[row * 3U + k]) * mat15[col * 3U + k];
                    }
                    rm[row * 3U + col] = static_cast<std::int32_t>((acc + 16384) >> 15);
                }
            }
            const std::int32_t qx =
                static_cast<std::int32_t>((static_cast<std::int64_t>(r[0]) * ox1 +
                                           static_cast<std::int64_t>(r[1]) * oy1 +
                                           static_cast<std::int64_t>(r[2]) * oz1 + 16384) >>
                                          15) +
                px;
            const std::int32_t qy =
                static_cast<std::int32_t>((static_cast<std::int64_t>(r[3]) * ox1 +
                                           static_cast<std::int64_t>(r[4]) * oy1 +
                                           static_cast<std::int64_t>(r[5]) * oz1 + 16384) >>
                                          15) +
                py;
            const std::int32_t qz =
                static_cast<std::int32_t>((static_cast<std::int64_t>(r[6]) * ox1 +
                                           static_cast<std::int64_t>(r[7]) * oy1 +
                                           static_cast<std::int64_t>(r[8]) * oz1 + 16384) >>
                                          15) +
                pz;

            std::array<std::int32_t, 9> mrm{};
            for (std::size_t row = 0U; row < 3U; ++row) {
                for (std::size_t col = 0U; col < 3U; ++col) {
                    std::int64_t acc = 0;
                    for (std::size_t k = 0U; k < 3U; ++k) {
                        acc += static_cast<std::int64_t>(mat15[row * 3U + k]) * rm[k * 3U + col];
                    }
                    mrm[row * 3U + col] = static_cast<std::int32_t>((acc + 16384) >> 15);
                }
            }
            const std::int32_t ftx =
                static_cast<std::int32_t>((static_cast<std::int64_t>(mat15[0]) * qx +
                                           static_cast<std::int64_t>(mat15[1]) * qy +
                                           static_cast<std::int64_t>(mat15[2]) * qz + 16384) >>
                                          15) +
                ox0;
            const std::int32_t fty =
                static_cast<std::int32_t>((static_cast<std::int64_t>(mat15[3]) * qx +
                                           static_cast<std::int64_t>(mat15[4]) * qy +
                                           static_cast<std::int64_t>(mat15[5]) * qz + 16384) >>
                                          15) +
                oy0;
            const std::int32_t ftz =
                static_cast<std::int32_t>((static_cast<std::int64_t>(mat15[6]) * qx +
                                           static_cast<std::int64_t>(mat15[7]) * qy +
                                           static_cast<std::int64_t>(mat15[8]) * qz + 16384) >>
                                          15) +
                oz0;

            for (const std::int32_t g : groups) {
                if (g < 0 || static_cast<std::size_t>(g) >= vert_skin_groups_.size()) {
                    continue;
                }
                for (const std::int32_t vi : vert_skin_groups_[static_cast<std::size_t>(g)]) {
                    if (vi >= 0 && static_cast<std::size_t>(vi) < vx_.size() && matches_vert(vi)) {
                        const auto idx = static_cast<std::size_t>(vi);
                        const std::int32_t x = vx_[idx];
                        const std::int32_t y = vy_[idx];
                        const std::int32_t z = vz_[idx];
                        vx_[idx] = static_cast<std::int32_t>(
                                       (static_cast<std::int64_t>(mrm[0]) * x +
                                        static_cast<std::int64_t>(mrm[1]) * y +
                                        static_cast<std::int64_t>(mrm[2]) * z + 16384) >>
                                       15) +
                                   ftx;
                        vy_[idx] = static_cast<std::int32_t>(
                                       (static_cast<std::int64_t>(mrm[3]) * x +
                                        static_cast<std::int64_t>(mrm[4]) * y +
                                        static_cast<std::int64_t>(mrm[5]) * z + 16384) >>
                                       15) +
                                   fty;
                        vz_[idx] = static_cast<std::int32_t>(
                                       (static_cast<std::int64_t>(mrm[6]) * x +
                                        static_cast<std::int64_t>(mrm[7]) * y +
                                        static_cast<std::int64_t>(mrm[8]) * z + 16384) >>
                                       15) +
                                   ftz;
                    }
                }
            }
        } else {
            const std::int32_t sz = dz != 0 ? sin_fixed(dz) : 0;
            const std::int32_t cz = dz != 0 ? cos_fixed(dz) : kTrigScale;
            const std::int32_t sx = dx != 0 ? sin_fixed(dx) : 0;
            const std::int32_t cx = dx != 0 ? cos_fixed(dx) : kTrigScale;
            const std::int32_t sy = dy != 0 ? sin_fixed(dy) : 0;
            const std::int32_t cy = dy != 0 ? cos_fixed(dy) : kTrigScale;
            for (const std::int32_t g : groups) {
                if (g < 0 || static_cast<std::size_t>(g) >= vert_skin_groups_.size()) {
                    continue;
                }
                for (const std::int32_t vi : vert_skin_groups_[static_cast<std::size_t>(g)]) {
                    if (vi >= 0 && static_cast<std::size_t>(vi) < vx_.size() && matches_vert(vi)) {
                        const auto idx = static_cast<std::size_t>(vi);
                        std::int32_t x = vx_[idx] - anim_origin_x_;
                        std::int32_t y = vy_[idx] - anim_origin_y_;
                        std::int32_t z = vz_[idx] - anim_origin_z_;
                        if (dz != 0) {
                            const std::int32_t nx = mul_anim15(static_cast<std::int64_t>(y) * sz +
                                                               static_cast<std::int64_t>(x) * cz);
                            y = mul_anim15(static_cast<std::int64_t>(y) * cz -
                                           static_cast<std::int64_t>(x) * sz);
                            x = nx;
                        }
                        if (dx != 0) {
                            const std::int32_t ny = mul_anim15(static_cast<std::int64_t>(y) * cx -
                                                               static_cast<std::int64_t>(z) * sx);
                            z = mul_anim15(static_cast<std::int64_t>(y) * sx +
                                           static_cast<std::int64_t>(z) * cx);
                            y = ny;
                        }
                        if (dy != 0) {
                            const std::int32_t nx = mul_anim15(static_cast<std::int64_t>(z) * sy +
                                                               static_cast<std::int64_t>(x) * cy);
                            z = mul_anim15(static_cast<std::int64_t>(z) * cy -
                                           static_cast<std::int64_t>(x) * sy);
                            x = nx;
                        }
                        vx_[idx] = x + anim_origin_x_;
                        vy_[idx] = y + anim_origin_y_;
                        vz_[idx] = z + anim_origin_z_;
                    }
                }
            }
        }
        return;
    }

    if (type == 3) {
        for (const std::int32_t g : groups) {
            if (g < 0 || static_cast<std::size_t>(g) >= vert_skin_groups_.size()) {
                continue;
            }
            for (const std::int32_t vi : vert_skin_groups_[static_cast<std::size_t>(g)]) {
                if (vi >= 0 && static_cast<std::size_t>(vi) < vx_.size() && matches_vert(vi)) {
                    const auto idx = static_cast<std::size_t>(vi);
                    vx_[idx] =
                        anim_origin_x_ +
                        static_cast<std::int32_t>(
                            (static_cast<std::int64_t>(vx_[idx] - anim_origin_x_) * dx) / 128);
                    vy_[idx] =
                        anim_origin_y_ +
                        static_cast<std::int32_t>(
                            (static_cast<std::int64_t>(vy_[idx] - anim_origin_y_) * dy) / 128);
                    vz_[idx] =
                        anim_origin_z_ +
                        static_cast<std::int32_t>(
                            (static_cast<std::int64_t>(vz_[idx] - anim_origin_z_) * dz) / 128);
                }
            }
        }
        return;
    }

    if (type == 5) {
        if (!face_skin_groups_.empty() && !face_alphas_.empty()) {
            for (const std::int32_t g : groups) {
                if (g < 0 || static_cast<std::size_t>(g) >= face_skin_groups_.size()) {
                    continue;
                }
                for (const std::int32_t fi : face_skin_groups_[static_cast<std::size_t>(g)]) {
                    if (fi >= 0 && static_cast<std::size_t>(fi) < face_alphas_.size() &&
                        matches_face(fi)) {
                        const auto idx = static_cast<std::size_t>(fi);
                        const std::int32_t alpha =
                            std::clamp(static_cast<std::int32_t>(
                                           static_cast<std::uint8_t>(face_alphas_[idx])) +
                                           dx * 8,
                                       0, 255);
                        face_alphas_[idx] = static_cast<std::int8_t>(alpha);
                    }
                }
            }
            refresh_billboard_colors();
        }
        return;
    }

    if (type == 7) {
        if (!face_skin_groups_.empty()) {
            for (const std::int32_t g : groups) {
                if (g < 0 || static_cast<std::size_t>(g) >= face_skin_groups_.size()) {
                    continue;
                }
                for (const std::int32_t fi : face_skin_groups_[static_cast<std::size_t>(g)]) {
                    if (fi >= 0 && static_cast<std::size_t>(fi) < face_colors_.size() &&
                        matches_face(fi)) {
                        const auto idx = static_cast<std::size_t>(fi);
                        const std::int32_t raw = static_cast<std::int32_t>(
                            static_cast<std::uint16_t>(face_colors_[idx]));
                        const std::int32_t h = (((raw >> 10) & 63) + dx) & 63;
                        const std::int32_t s = std::clamp(((raw >> 7) & 7) + dy, 0, 7);
                        const std::int32_t l = std::clamp((raw & 127) + dz, 0, 127);
                        face_colors_[idx] = static_cast<std::int16_t>((h << 10) | (s << 7) | l);
                    }
                }
                anim_recolor_dirty_ = true;
            }
            refresh_billboard_colors();
        }
        return;
    }

    if (type == 8 || type == 9 || type == 10) {
        if (!billboard_skin_groups_.empty()) {
            for (const std::int32_t g : groups) {
                if (g < 0 || static_cast<std::size_t>(g) >= billboard_skin_groups_.size()) {
                    continue;
                }
                for (const std::int32_t bi : billboard_skin_groups_[static_cast<std::size_t>(g)]) {
                    if (bi >= 0 && static_cast<std::size_t>(bi) < billboards_.size()) {
                        auto& bb = billboards_[static_cast<std::size_t>(bi)];
                        if (type == 8) {
                            bb.offset_x += dx;
                            bb.offset_y += dy;
                        } else if (type == 9) {
                            bb.rotation = (bb.rotation + dx) & kAngleMask;
                        } else {
                            bb.scale_x = (bb.scale_x * dx) >> 7;
                            bb.scale_y = (bb.scale_y * dy) >> 7;
                        }
                    }
                }
            }
        }
    }
}

void Model::animate(std::int32_t type, std::span<const std::int32_t> groups, std::int32_t dx,
                    std::int32_t dy, std::int32_t dz, std::int32_t rot_order, bool flag) noexcept {
    if (type == 2 && (rot_order & 1) != 0) {
        const std::int32_t sx = dx != 0 ? sin_fixed(dx) : 0;
        const std::int32_t cx = dx != 0 ? cos_fixed(dx) : kTrigScale;
        const std::int32_t sz = dz != 0 ? sin_fixed(dz) : 0;
        const std::int32_t cz = dz != 0 ? cos_fixed(dz) : kTrigScale;
        const std::int32_t sy = dy != 0 ? sin_fixed(dy) : 0;
        const std::int32_t cy = dy != 0 ? cos_fixed(dy) : kTrigScale;
        for (const std::int32_t g : groups) {
            if (g < 0 || static_cast<std::size_t>(g) >= vert_skin_groups_.size()) {
                continue;
            }
            for (const std::int32_t vi : vert_skin_groups_[static_cast<std::size_t>(g)]) {
                if (vi < 0 || static_cast<std::size_t>(vi) >= vx_.size()) {
                    continue;
                }
                const auto idx = static_cast<std::size_t>(vi);
                std::int32_t x = vx_[idx] - anim_origin_x_;
                std::int32_t y = vy_[idx] - anim_origin_y_;
                std::int32_t z = vz_[idx] - anim_origin_z_;
                if (dx != 0) {
                    const std::int32_t ny = mul_anim15(static_cast<std::int64_t>(y) * cx -
                                                       static_cast<std::int64_t>(z) * sx);
                    z = mul_anim15(static_cast<std::int64_t>(y) * sx +
                                   static_cast<std::int64_t>(z) * cx);
                    y = ny;
                }
                if (dz != 0) {
                    const std::int32_t nx = mul_anim15(static_cast<std::int64_t>(y) * sz +
                                                       static_cast<std::int64_t>(x) * cz);
                    y = mul_anim15(static_cast<std::int64_t>(y) * cz -
                                   static_cast<std::int64_t>(x) * sz);
                    x = nx;
                }
                if (dy != 0) {
                    const std::int32_t nx = mul_anim15(static_cast<std::int64_t>(z) * sy +
                                                       static_cast<std::int64_t>(x) * cy);
                    z = mul_anim15(static_cast<std::int64_t>(z) * cy -
                                   static_cast<std::int64_t>(x) * sy);
                    x = nx;
                }
                vx_[idx] = x + anim_origin_x_;
                vy_[idx] = y + anim_origin_y_;
                vz_[idx] = z + anim_origin_z_;
            }
        }
        return;
    }

    animate_masked(type, groups, dx, dy, dz, flag, 65535, {});
}

void Model::animate_all(std::int32_t type, std::int32_t dx, std::int32_t dy,
                        std::int32_t dz) noexcept {
    if (type == 0) {
        std::int64_t sx = 0;
        std::int64_t sy = 0;
        std::int64_t sz = 0;
        for (std::size_t i = 0U; i < vx_.size(); ++i) {
            sx += vx_[i];
            sy += vy_[i];
            sz += vz_[i];
        }
        if (!vx_.empty()) {
            const auto n = static_cast<std::int64_t>(vx_.size());
            anim_origin_x_ = static_cast<std::int32_t>(sx / n) + dx;
            anim_origin_y_ = static_cast<std::int32_t>(sy / n) + dy;
            anim_origin_z_ = static_cast<std::int32_t>(sz / n) + dz;
        } else {
            anim_origin_x_ = dx;
            anim_origin_y_ = dy;
            anim_origin_z_ = dz;
        }
    } else if (type == 1) {
        for (std::size_t i = 0U; i < vx_.size(); ++i) {
            vx_[i] += dx;
            vy_[i] += dy;
            vz_[i] += dz;
        }
    } else if (type == 2) {
        const std::int32_t sz = dz != 0 ? sin_fixed(dz) : 0;
        const std::int32_t cz = dz != 0 ? cos_fixed(dz) : kTrigScale;
        const std::int32_t sx = dx != 0 ? sin_fixed(dx) : 0;
        const std::int32_t cx = dx != 0 ? cos_fixed(dx) : kTrigScale;
        const std::int32_t sy = dy != 0 ? sin_fixed(dy) : 0;
        const std::int32_t cy = dy != 0 ? cos_fixed(dy) : kTrigScale;
        for (std::size_t i = 0U; i < vx_.size(); ++i) {
            std::int32_t x = vx_[i] - anim_origin_x_;
            std::int32_t y = vy_[i] - anim_origin_y_;
            std::int32_t z = vz_[i] - anim_origin_z_;
            if (dz != 0) {
                const std::int32_t nx = mul_anim15(static_cast<std::int64_t>(y) * sz +
                                                   static_cast<std::int64_t>(x) * cz);
                y = mul_anim15(static_cast<std::int64_t>(y) * cz -
                               static_cast<std::int64_t>(x) * sz);
                x = nx;
            }
            if (dx != 0) {
                const std::int32_t ny = mul_anim15(static_cast<std::int64_t>(y) * cx -
                                                   static_cast<std::int64_t>(z) * sx);
                z = mul_anim15(static_cast<std::int64_t>(y) * sx +
                               static_cast<std::int64_t>(z) * cx);
                y = ny;
            }
            if (dy != 0) {
                const std::int32_t nx = mul_anim15(static_cast<std::int64_t>(z) * sy +
                                                   static_cast<std::int64_t>(x) * cy);
                z = mul_anim15(static_cast<std::int64_t>(z) * cy -
                               static_cast<std::int64_t>(x) * sy);
                x = nx;
            }
            vx_[i] = x + anim_origin_x_;
            vy_[i] = y + anim_origin_y_;
            vz_[i] = z + anim_origin_z_;
        }
    } else if (type == 3) {
        for (std::size_t i = 0U; i < vx_.size(); ++i) {
            vx_[i] = anim_origin_x_ +
                     static_cast<std::int32_t>(
                         (static_cast<std::int64_t>(vx_[i] - anim_origin_x_) * dx) / 128);
            vy_[i] = anim_origin_y_ +
                     static_cast<std::int32_t>(
                         (static_cast<std::int64_t>(vy_[i] - anim_origin_y_) * dy) / 128);
            vz_[i] = anim_origin_z_ +
                     static_cast<std::int32_t>(
                         (static_cast<std::int64_t>(vz_[i] - anim_origin_z_) * dz) / 128);
        }
    } else if (type == 5) {
        for (auto& a : face_alphas_) {
            const std::int32_t nv = std::clamp(
                static_cast<std::int32_t>(static_cast<std::uint8_t>(a)) + dx * 8, 0, 255);
            a = static_cast<std::int8_t>(nv);
        }
        refresh_billboard_colors();
    } else if (type == 7) {
        for (auto& c : face_colors_) {
            const std::int32_t raw = static_cast<std::int32_t>(static_cast<std::uint16_t>(c));
            const std::int32_t h = (((raw >> 10) & 63) + dx) & 63;
            const std::int32_t s = std::clamp(((raw >> 7) & 7) + dy, 0, 7);
            const std::int32_t l = std::clamp((raw & 127) + dz, 0, 127);
            c = static_cast<std::int16_t>((h << 10) | (s << 7) | l);
        }
        anim_recolor_dirty_ = true;
        refresh_billboard_colors();
    } else if (type == 8) {
        for (auto& bb : billboards_) {
            bb.offset_x += dx;
            bb.offset_y += dy;
        }
    } else if (type == 9) {
        for (auto& bb : billboards_) {
            bb.rotation = (bb.rotation + dx) & kAngleMask;
        }
    } else if (type == 10) {
        for (auto& bb : billboards_) {
            bb.scale_x = (bb.scale_x * dx) >> 7;
            bb.scale_y = (bb.scale_y * dy) >> 7;
        }
    }
}

void Model::end_animation() noexcept {
    if (anim_shifted_) {
        for (std::size_t i = 0U; i < vx_.size(); ++i) {
            vx_[i] = (vx_[i] + 7) >> 4;
            vy_[i] = (vy_[i] + 7) >> 4;
            vz_[i] = (vz_[i] + 7) >> 4;
        }
        anim_shifted_ = false;
    }
    if (anim_recolor_dirty_) {
        if (lighting_state_ == 2) {
            lighting_state_ = 1;
        }
        ensure_lit();
        anim_recolor_dirty_ = false;
    }
    bounds_valid_ = false;
}

void Model::contour_ground(std::int32_t mode, std::int32_t param, const Floor* floor_below,
                           const Floor* floor_above, std::int32_t world_x, std::int32_t world_y,
                           std::int32_t world_z) noexcept {
    ensure_bounds();
    if (mode == 1) {
        if (floor_below == nullptr) {
            return;
        }
        for (std::size_t i = 0U; i < vx_.size(); ++i) {
            const std::int32_t h = floor_below->sample_height(vx_[i] + world_x, vz_[i] + world_z);
            vy_[i] += h - world_y;
        }
    } else if (mode == 2) {
        if (floor_below == nullptr || min_y_ == 0 || param == 0) {
            return;
        }
        for (std::size_t i = 0U; i < vx_.size(); ++i) {
            const std::int32_t ratio = (vy_[i] << 16) / static_cast<std::int32_t>(min_y_);
            if (ratio < param) {
                const std::int32_t h =
                    floor_below->sample_height(vx_[i] + world_x, vz_[i] + world_z);
                vy_[i] += static_cast<std::int32_t>(
                    (static_cast<std::int64_t>(h - world_y) * (param - ratio)) / param);
            }
        }
    } else if (mode == 3) {
        if (floor_below == nullptr) {
            return;
        }
        const std::int32_t size_x = (param & 0xFF) * 4;
        const std::int32_t size_z = ((param >> 8) & 0xFF) * 4;
        const std::int32_t max_pitch = ((param >> 16) & 0xFF) << 6;
        const std::int32_t max_roll = ((param >> 24) & 0xFF) << 6;
        const std::int32_t h_nw =
            floor_below->sample_height(world_x - size_x / 2, world_z - size_z / 2);
        const std::int32_t h_ne =
            floor_below->sample_height(world_x + size_x / 2, world_z - size_z / 2);
        const std::int32_t h_sw =
            floor_below->sample_height(world_x - size_x / 2, world_z + size_z / 2);
        const std::int32_t h_se =
            floor_below->sample_height(world_x + size_x / 2, world_z + size_z / 2);
        const std::int32_t h_n = std::min(h_nw, h_ne);
        const std::int32_t h_s = std::min(h_sw, h_se);
        const std::int32_t h_e = std::min(h_ne, h_se);
        const std::int32_t h_w = std::min(h_nw, h_sw);
        if (size_z != 0) {
            std::int32_t pitch =
                static_cast<std::int32_t>(2607.5945876176133 * std::atan2(h_n - h_s, size_z)) &
                kAngleMask;
            if (pitch != 0) {
                if (max_pitch != 0) {
                    if (pitch > 8192) {
                        const std::int32_t limit = kAngleCount - max_pitch;
                        if (pitch < limit) {
                            pitch = limit;
                        }
                    } else if (pitch > max_pitch) {
                        pitch = max_pitch;
                    }
                }
                rotate_x(pitch);
            }
        }
        if (size_x != 0) {
            std::int32_t roll =
                static_cast<std::int32_t>(2607.5945876176133 * std::atan2(h_w - h_e, size_x)) &
                kAngleMask;
            if (roll != 0) {
                if (max_roll != 0) {
                    if (roll > 8192) {
                        const std::int32_t limit = kAngleCount - max_roll;
                        if (roll < limit) {
                            roll = limit;
                        }
                    } else if (roll > max_roll) {
                        roll = max_roll;
                    }
                }
                rotate_z(roll);
            }
        }
        std::int32_t avg = h_nw + h_se;
        if (avg > h_ne + h_sw) {
            avg = h_ne + h_sw;
        }
        const std::int32_t dy = (avg >> 1) - world_y;
        if (dy != 0) {
            translate(0, dy, 0);
        }
    } else if (mode == 4) {
        if (floor_above == nullptr) {
            return;
        }
        const std::int32_t height_span = static_cast<std::int32_t>(max_y_) - min_y_;
        for (std::size_t i = 0U; i < vx_.size(); ++i) {
            const std::int32_t h = floor_above->sample_height(vx_[i] + world_x, vz_[i] + world_z);
            vy_[i] += (h - world_y) + height_span;
        }
    } else if (mode == 5) {
        if (floor_below == nullptr || floor_above == nullptr) {
            return;
        }
        const std::int32_t height_span = static_cast<std::int32_t>(max_y_) - min_y_;
        if (height_span == 0) {
            return;
        }
        for (std::size_t i = 0U; i < vx_.size(); ++i) {
            const std::int32_t wx = vx_[i] + world_x;
            const std::int32_t wz = vz_[i] + world_z;
            const std::int32_t hb = floor_below->sample_height(wx, wz);
            const std::int32_t ha = floor_above->sample_height(wx, wz);
            const std::int32_t diff = hb - ha;
            vy_[i] = static_cast<std::int32_t>(
                         ((static_cast<std::int64_t>(vy_[i]) << 8) / height_span * diff) >> 8) -
                     (world_y - hb);
        }
    }
    bounds_valid_ = false;
}

void Model::merge_normals(Model& other, std::int32_t dx, std::int32_t dy, std::int32_t dz,
                          bool hide_shared_faces) {
    ensure_bounds();
    ensure_normals();
    other.ensure_bounds();
    other.ensure_normals();

    std::vector<std::uint8_t> shared_a(static_cast<std::size_t>(std::max(0, real_vertices_)), 0U);
    std::vector<std::uint8_t> shared_b(static_cast<std::size_t>(std::max(0, other.real_vertices_)),
                                       0U);
    std::int32_t shared_count = 0;

    for (std::int32_t i = 0; i < real_vertices_; ++i) {
        const auto ii = static_cast<std::size_t>(i);
        if (ii >= vert_normals_.size() || vert_normals_[ii].count == 0) {
            continue;
        }
        const std::int32_t ry = vy_[ii] - dy;
        if (ry < other.min_y_ || ry > other.max_y_) {
            continue;
        }
        const std::int32_t rx = vx_[ii] - dx;
        if (rx < other.min_x_ || rx > other.max_x_) {
            continue;
        }
        const std::int32_t rz = vz_[ii] - dz;
        if (rz < other.min_z_ || rz > other.max_z_) {
            continue;
        }
        for (std::int32_t j = 0; j < other.real_vertices_; ++j) {
            const auto jj = static_cast<std::size_t>(j);
            if (jj >= other.vert_normals_.size() || other.vert_normals_[jj].count == 0) {
                continue;
            }
            if (rx == other.vx_[jj] && ry == other.vy_[jj] && rz == other.vz_[jj]) {
                if (merged_normals_.empty()) {
                    merged_normals_ = vert_normals_;
                }
                if (other.merged_normals_.empty()) {
                    other.merged_normals_ = other.vert_normals_;
                }
                merged_normals_[ii].x += other.vert_normals_[jj].x;
                merged_normals_[ii].y += other.vert_normals_[jj].y;
                merged_normals_[ii].z += other.vert_normals_[jj].z;
                merged_normals_[ii].count += other.vert_normals_[jj].count;

                other.merged_normals_[jj].x += vert_normals_[ii].x;
                other.merged_normals_[jj].y += vert_normals_[ii].y;
                other.merged_normals_[jj].z += vert_normals_[ii].z;
                other.merged_normals_[jj].count += vert_normals_[ii].count;

                shared_a[ii] = 1U;
                shared_b[jj] = 1U;
                ++shared_count;
            }
        }
    }

    if (shared_count > 0) {
        lighting_state_ = 0;
        other.lighting_state_ = 0;
    }

    if (shared_count >= 3 && hide_shared_faces) {
        for (std::int32_t f = 0; f < num_faces_; ++f) {
            const auto fi = static_cast<std::size_t>(f);
            const auto a = static_cast<std::size_t>(static_cast<std::uint16_t>(face_a_[fi]));
            const auto b = static_cast<std::size_t>(static_cast<std::uint16_t>(face_b_[fi]));
            const auto c = static_cast<std::size_t>(static_cast<std::uint16_t>(face_c_[fi]));
            if (a < shared_a.size() && b < shared_a.size() && c < shared_a.size() &&
                shared_a[a] != 0U && shared_a[b] != 0U && shared_a[c] != 0U) {
                if (face_render_types_.empty()) {
                    face_render_types_.assign(static_cast<std::size_t>(num_faces_), 0);
                }
                face_render_types_[fi] = 2;
            }
        }
        for (std::int32_t f = 0; f < other.num_faces_; ++f) {
            const auto fi = static_cast<std::size_t>(f);
            const auto a = static_cast<std::size_t>(static_cast<std::uint16_t>(other.face_a_[fi]));
            const auto b = static_cast<std::size_t>(static_cast<std::uint16_t>(other.face_b_[fi]));
            const auto c = static_cast<std::size_t>(static_cast<std::uint16_t>(other.face_c_[fi]));
            if (a < shared_b.size() && b < shared_b.size() && c < shared_b.size() &&
                shared_b[a] != 0U && shared_b[b] != 0U && shared_b[c] != 0U) {
                if (other.face_render_types_.empty()) {
                    other.face_render_types_.assign(static_cast<std::size_t>(other.num_faces_), 0);
                }
                other.face_render_types_[fi] = 2;
            }
        }
    }
}

void Model::build_shadow(ShadowMap& out_shadow) const {
    if (real_vertices_ <= 0 || num_faces_ <= 0) {
        out_shadow.reset(0, 0, 0, 0);
        return;
    }
    ensure_bounds();

    constexpr std::int32_t kShift = 5;
    std::int32_t skew_x = 128;
    std::int32_t skew_z = 128;
    if (toolkit_ != nullptr && toolkit_->sun_dy_fixed() != 0) {
        skew_x = std::clamp(
            static_cast<std::int32_t>((static_cast<std::int64_t>(toolkit_->sun_dx_fixed()) << 8) /
                                      toolkit_->sun_dy_fixed()),
            -512, 512);
        skew_z = std::clamp(
            static_cast<std::int32_t>((static_cast<std::int64_t>(toolkit_->sun_dz_fixed()) << 8) /
                                      toolkit_->sun_dy_fixed()),
            -512, 512);
    }

    std::vector<std::int32_t> px(static_cast<std::size_t>(real_vertices_), 0);
    std::vector<std::int32_t> pz(static_cast<std::size_t>(real_vertices_), 0);
    std::int32_t lo_x = std::numeric_limits<std::int32_t>::max();
    std::int32_t hi_x = std::numeric_limits<std::int32_t>::min();
    std::int32_t lo_z = std::numeric_limits<std::int32_t>::max();
    std::int32_t hi_z = std::numeric_limits<std::int32_t>::min();

    for (std::int32_t i = 0; i < real_vertices_; ++i) {
        const auto ii = static_cast<std::size_t>(i);
        const std::int32_t sx = (vx_[ii] - ((vy_[ii] * skew_x) >> 8)) >> kShift;
        const std::int32_t sz = (vz_[ii] - ((vy_[ii] * skew_z) >> 8)) >> kShift;
        px[ii] = sx;
        pz[ii] = sz;
        lo_x = std::min(lo_x, sx);
        hi_x = std::max(hi_x, sx);
        lo_z = std::min(lo_z, sz);
        hi_z = std::max(hi_z, sz);
    }

    const std::int32_t w = std::clamp(hi_x - lo_x + 1, 0, 256);
    const std::int32_t h = std::clamp(hi_z - lo_z + 1, 0, 256);
    out_shadow.reset(lo_x, lo_z, w, h);

    for (std::int32_t f = 0; f < num_faces_; ++f) {
        const auto fi = static_cast<std::size_t>(f);
        if (fi < face_render_types_.size() && face_render_types_[fi] == 2) {
            continue;
        }
        const auto a = static_cast<std::size_t>(static_cast<std::uint16_t>(face_a_[fi]));
        const auto b = static_cast<std::size_t>(static_cast<std::uint16_t>(face_b_[fi]));
        const auto c = static_cast<std::size_t>(static_cast<std::uint16_t>(face_c_[fi]));
        if (a < px.size() && b < px.size() && c < px.size()) {
            out_shadow.rasterize_triangle(px[a], pz[a], px[b], pz[b], px[c], pz[c]);
        }
    }
}

}
