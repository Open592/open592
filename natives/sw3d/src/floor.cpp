#include "open592/sw3d/floor.hpp"

#include "open592/sw3d/math.hpp"
#include "open592/sw3d/toolkit.hpp"

#include <algorithm>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <utility>

namespace open592::sw3d {

namespace {

[[nodiscard]] std::int32_t compute_tile_shift(std::int32_t tile_size) noexcept {
    std::int32_t shift = 0;
    std::int32_t s = tile_size;
    while (s > 1) {
        s >>= 1;
        ++shift;
    }
    return shift;
}

[[nodiscard]] std::uint32_t shade_floor_rgb(std::uint32_t rgb, std::int32_t light) noexcept {
    const std::int32_t r = std::clamp(
        static_cast<std::int32_t>(((rgb & 0xFF0000U) * static_cast<std::uint32_t>(light)) >> 23U),
        2, 253);
    const std::int32_t g = std::clamp(
        static_cast<std::int32_t>(((rgb & 0x00FF00U) * static_cast<std::uint32_t>(light)) >> 15U),
        2, 253);
    const std::int32_t b = std::clamp(
        static_cast<std::int32_t>(((rgb & 0x0000FFU) * static_cast<std::uint32_t>(light)) >> 7U), 2,
        253);
    return 0xFF000000U | (static_cast<std::uint32_t>(r) << 16U) |
           (static_cast<std::uint32_t>(g) << 8U) | static_cast<std::uint32_t>(b);
}

}

Floor::Floor(SoftwareToolkit* toolkit, std::int32_t grid_w, std::int32_t grid_h,
             std::vector<std::int32_t> heights, std::vector<std::int32_t> light_heights,
             std::int32_t tile_size, std::int32_t flags)
    : toolkit_(toolkit), grid_w_(std::max(0, grid_w)), grid_h_(std::max(0, grid_h)),
      tile_size_(tile_size > 0 ? tile_size : 128),
      tile_shift_(compute_tile_shift(tile_size > 0 ? tile_size : 128)), flags_(flags),
      heights_(std::move(heights)) {
    const std::size_t verts_w = static_cast<std::size_t>(grid_w_) + 1U;
    const std::size_t verts_h = static_cast<std::size_t>(grid_h_) + 1U;
    const std::size_t vert_count = verts_w * verts_h;
    if (heights_.size() < vert_count) {
        heights_.resize(vert_count, 0);
    }
    if (light_heights.size() < vert_count) {
        light_heights.resize(vert_count, 0);
    }

    light_grid_.assign(vert_count, 64U);
    corner_shadows_.assign(vert_count, 0U);
    tiles_.resize(static_cast<std::size_t>(grid_w_) * static_cast<std::size_t>(grid_h_));

    const std::int32_t amb = toolkit_ != nullptr ? (toolkit_->ambient_fixed() >> 9) : 147;
    const std::int32_t sun_x = toolkit_ != nullptr ? toolkit_->sun_dx_fixed() : -37837;
    const std::int32_t sun_y = toolkit_ != nullptr ? toolkit_->sun_dy_fixed() : -37837;
    const std::int32_t sun_z = toolkit_ != nullptr ? toolkit_->sun_dz_fixed() : -37837;
    const std::int64_t ny_scale = static_cast<std::int64_t>(tile_size_) * 512;

    for (std::int32_t z = 1; z < grid_h_; ++z) {
        for (std::int32_t x = 1; x < grid_w_; ++x) {
            const std::int32_t dx = light_heights[static_cast<std::size_t>(x + 1) * verts_h +
                                                  static_cast<std::size_t>(z)] -
                                    light_heights[static_cast<std::size_t>(x - 1) * verts_h +
                                                  static_cast<std::size_t>(z)];
            const std::int32_t dz = light_heights[static_cast<std::size_t>(x) * verts_h +
                                                  static_cast<std::size_t>(z + 1)] -
                                    light_heights[static_cast<std::size_t>(x) * verts_h +
                                                  static_cast<std::size_t>(z - 1)];
            const double sq = static_cast<double>(dx) * dx + static_cast<double>(ny_scale) +
                              static_cast<double>(dz) * dz;
            const auto len = std::max<std::int64_t>(1, static_cast<std::int64_t>(std::sqrt(sq)));
            const std::int64_t nx = (static_cast<std::int64_t>(dx) << 8) / len;
            const std::int64_t ny = -ny_scale / len;
            const std::int64_t nz = (static_cast<std::int64_t>(dz) << 8) / len;
            std::int32_t l =
                (amb + static_cast<std::int32_t>((sun_x * nx + sun_y * ny + sun_z * nz) >> 17)) >>
                1;
            l = std::clamp(l, 2, 126);
            light_grid_[static_cast<std::size_t>(x) * verts_h + static_cast<std::size_t>(z)] =
                static_cast<std::uint8_t>(l);
        }
    }

    shadow_res_shift_ = std::max(0, tile_shift_ - 5);
    shadow_grid_w_ = grid_w_ << shadow_res_shift_;
    shadow_grid_h_ = grid_h_ << shadow_res_shift_;
    dynamic_shadow_counts_.assign(
        static_cast<std::size_t>(shadow_grid_w_) * static_cast<std::size_t>(shadow_grid_h_), 0U);
}

std::int32_t Floor::corner_height(std::int32_t tx, std::int32_t tz) const noexcept {
    if (tx < 0 || tz < 0 || tx > grid_w_ || tz > grid_h_) {
        return 0;
    }
    const std::size_t verts_h = static_cast<std::size_t>(grid_h_) + 1U;
    return heights_[static_cast<std::size_t>(tx) * verts_h + static_cast<std::size_t>(tz)];
}

std::int32_t Floor::sample_height(std::int32_t wx, std::int32_t wz) const noexcept {
    const std::int32_t tx = wx >> tile_shift_;
    const std::int32_t tz = wz >> tile_shift_;
    if (tx < 0 || tz < 0 || tx >= grid_w_ || tz >= grid_h_) {
        return 0;
    }
    const std::int32_t mask = tile_size_ - 1;
    const std::int32_t fx = wx & mask;
    const std::int32_t fz = wz & mask;
    const std::int32_t h00 = corner_height(tx, tz);
    const std::int32_t h10 = corner_height(tx + 1, tz);
    const std::int32_t h01 = corner_height(tx, tz + 1);
    const std::int32_t h11 = corner_height(tx + 1, tz + 1);
    const std::int32_t top = (h00 * (tile_size_ - fx) + h10 * fx) >> tile_shift_;
    const std::int32_t bot = (h01 * (tile_size_ - fx) + h11 * fx) >> tile_shift_;
    return (top * (tile_size_ - fz) + bot * fz) >> tile_shift_;
}

void Floor::set_corner_shadow(std::int32_t vx, std::int32_t vz, std::int32_t value) noexcept {
    if (vx < 0 || vz < 0 || vx > grid_w_ || vz > grid_h_) {
        return;
    }
    const std::size_t verts_h = static_cast<std::size_t>(grid_h_) + 1U;
    const std::size_t idx = static_cast<std::size_t>(vx) * verts_h + static_cast<std::size_t>(vz);
    const auto clamped = static_cast<std::uint8_t>(std::clamp(value, 0, 255));
    if (corner_shadows_[idx] < clamped) {
        corner_shadows_[idx] = clamped;
    }
}

std::int32_t Floor::corner_light(std::int32_t vx, std::int32_t vz) const noexcept {
    if (vx < 0 || vz < 0 || vx > grid_w_ || vz > grid_h_) {
        return 64;
    }
    const std::size_t verts_h = static_cast<std::size_t>(grid_h_) + 1U;
    const std::size_t idx = static_cast<std::size_t>(vx) * verts_h + static_cast<std::size_t>(vz);
    return std::max(2, static_cast<std::int32_t>(light_grid_[idx]) -
                           static_cast<std::int32_t>(corner_shadows_[idx]));
}

std::int32_t Floor::sample_tile_light(std::int32_t tx, std::int32_t tz, std::int32_t lx,
                                      std::int32_t lz) const noexcept {
    if (lx == 0 && lz == 0) {
        return corner_light(tx, tz);
    }
    if (lx == tile_size_ && lz == 0) {
        return corner_light(tx + 1, tz);
    }
    if (lx == tile_size_ && lz == tile_size_) {
        return corner_light(tx + 1, tz + 1);
    }
    if (lx == 0 && lz == tile_size_) {
        return corner_light(tx, tz + 1);
    }
    const std::int32_t l00 = corner_light(tx, tz);
    const std::int32_t l10 = corner_light(tx + 1, tz);
    const std::int32_t l01 = corner_light(tx, tz + 1);
    const std::int32_t l11 = corner_light(tx + 1, tz + 1);
    const std::int32_t top = l00 * (tile_size_ - lx) + l10 * lx;
    const std::int32_t bot = l01 * (tile_size_ - lx) + l11 * lx;
    return std::clamp((top * (tile_size_ - lz) + bot * lz) >> (2 * tile_shift_), 2, 126);
}

void Floor::set_tile_geometry(std::int32_t tx, std::int32_t tz, std::span<const std::int32_t> vx,
                              std::span<const std::int32_t> vy_offset,
                              std::span<const std::int32_t> vz,
                              std::span<const std::int32_t> water_depths,
                              std::span<const std::int32_t> colors,
                              std::span<const std::int32_t> overlay_colors,
                              std::span<const std::int32_t> textures,
                              std::span<const std::int32_t> tex_scales, std::int32_t water_color,
                              std::int32_t water_scale, std::int32_t, bool casts_shadow) {
    if (tx < 0 || tz < 0 || tx >= grid_w_ || tz >= grid_h_) {
        return;
    }
    const std::size_t vert_count = std::min({vx.size(), vz.size(), colors.size()});
    const std::size_t tri_count = vert_count / 3U;
    if (tri_count == 0U) {
        return;
    }

    FloorTile& dest = tiles_[static_cast<std::size_t>(tx) +
                             static_cast<std::size_t>(tz) * static_cast<std::size_t>(grid_w_)];
    dest.triangles.clear();
    dest.triangles.reserve(tri_count);
    dest.casts_shadow = casts_shadow;

    const auto& tables = math_tables();

    for (std::size_t t = 0U; t < tri_count; ++t) {
        const std::size_t base = t * 3U;
        FloorTriangle tri{};

        bool all_textured = true;
        std::int16_t tri_tex = -1;
        for (std::size_t k = 0U; k < 3U; ++k) {
            const std::size_t i = base + k;
            const std::int32_t tex_id = i < textures.size() ? textures[i] : -1;
            const TextureMaterial* meta =
                (tex_id != -1 && toolkit_ != nullptr)
                    ? toolkit_->ensure_texture_meta(static_cast<std::int16_t>(tex_id))
                    : nullptr;
            if (tex_id == -1 || (meta != nullptr && meta->skip_texture)) {
                all_textured = false;
            } else {
                tri_tex = static_cast<std::int16_t>(tex_id);
            }
        }
        tri.texture_id = all_textured ? tri_tex : -1;
        tri.texture_scale =
            base < tex_scales.size() ? static_cast<std::int16_t>(tex_scales[base]) : 128;

        for (std::size_t k = 0U; k < 3U; ++k) {
            const std::size_t i = base + k;
            const std::int32_t lx = vx[i];
            const std::int32_t lz = vz[i];
            const std::int32_t wx = (tx << tile_shift_) + lx;
            const std::int32_t wz = (tz << tile_shift_) + lz;
            const std::int32_t y_off = i < vy_offset.size() ? vy_offset[i] : 0;
            const std::int32_t wy = sample_height(wx, wz) + y_off;
            const std::int32_t light = sample_tile_light(tx, tz, lx, lz);
            const std::int32_t wdepth = i < water_depths.size() ? water_depths[i] : 0;

            tri.lx[k] = static_cast<std::int16_t>(lx);
            tri.wy[k] = static_cast<std::int16_t>(wy);
            tri.lz[k] = static_cast<std::int16_t>(lz);
            tri.water_depth[k] = static_cast<std::int16_t>(wdepth);

            const std::int32_t raw_col = colors[i];
            if (tri.texture_id != -1) {
                tri.has_foreground = true;
                tri.color[k] = static_cast<std::uint32_t>(light);
                const TextureMaterial* meta =
                    toolkit_ != nullptr ? toolkit_->ensure_texture_meta(tri.texture_id) : nullptr;
                const std::uint16_t avg_hsv =
                    meta != nullptr ? hsl_to_hsv(meta->avg_hsl) : static_cast<std::uint16_t>(0U);
                tri.minimap_color[k] = tables.hsv_to_rgb[multiply_lightness(avg_hsv, light)];
            } else if (raw_col != -1) {
                tri.has_foreground = true;
                const std::uint32_t base_rgb = tables.hsv_to_rgb[hsl_to_hsv(raw_col)];
                std::uint32_t shaded = shade_floor_rgb(base_rgb, light);
                if (!water_depths.empty() && water_scale != 0) {
                    const std::int32_t wf = std::clamp((255 * wdepth) / water_scale, 0, 255);
                    if (wf > 0) {
                        shaded = blend_fog(shaded, static_cast<std::uint32_t>(water_color), wf);
                    }
                }
                tri.color[k] = shaded;
                tri.minimap_color[k] = shaded;
            }

            if (i < overlay_colors.size() && overlay_colors[i] != -1) {
                tri.has_overlay = true;
                const std::uint32_t ov_rgb = tables.hsv_to_rgb[hsl_to_hsv(overlay_colors[i])];
                tri.minimap_color[k] = shade_floor_rgb(ov_rgb, light);
            }
        }

        if (tri.has_foreground || tri.has_overlay) {
            dest.triangles.push_back(tri);
        }
    }
}

void Floor::finalize_build() noexcept {
}

bool Floor::build_tile_shadow(std::int32_t tx, std::int32_t tz, ShadowMap& out_shadow) const {
    const FloorTile* t = tile(tx, tz);
    if (t == nullptr || !t->casts_shadow || t->triangles.empty()) {
        return false;
    }
    const std::int32_t dim = std::max(1, tile_size_ >> 5);
    out_shadow.reset(0, 0, dim, dim);
    for (const auto& tri : t->triangles) {
        out_shadow.rasterize_triangle(tri.lx[0] >> 5, tri.lz[0] >> 5, tri.lx[1] >> 5,
                                      tri.lz[1] >> 5, tri.lx[2] >> 5, tri.lz[2] >> 5);
    }
    return true;
}

void Floor::apply_shadow(const ShadowMap& shadow, std::int32_t world_x, std::int32_t world_y,
                         std::int32_t world_z, bool add) noexcept {
    if (shadow.width() <= 0 || shadow.height() <= 0 || dynamic_shadow_counts_.empty()) {
        return;
    }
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

    const std::int32_t base_x = ((world_x - ((world_y * skew_x) >> 8)) >> 5) + shadow.min_x();
    const std::int32_t base_z = ((world_z - ((world_y * skew_z) >> 8)) >> 5) + shadow.min_z();
    const auto& cells = shadow.cells();

    for (std::int32_t sz = 0; sz < shadow.height(); ++sz) {
        const std::int32_t gz = base_z + sz;
        if (gz < 0 || gz >= shadow_grid_h_) {
            continue;
        }
        const std::size_t src_row =
            static_cast<std::size_t>(sz) * static_cast<std::size_t>(shadow.width());
        const std::size_t dst_row =
            static_cast<std::size_t>(gz) * static_cast<std::size_t>(shadow_grid_w_);
        for (std::int32_t sx = 0; sx < shadow.width(); ++sx) {
            if (cells[src_row + static_cast<std::size_t>(sx)] == 0U) {
                continue;
            }
            const std::int32_t gx = base_x + sx;
            if (gx < 0 || gx >= shadow_grid_w_) {
                continue;
            }
            std::uint16_t& cell = dynamic_shadow_counts_[dst_row + static_cast<std::size_t>(gx)];
            if (add) {
                if (cell < 65535U) {
                    ++cell;
                }
            } else if (cell > 0U) {
                --cell;
            }
        }
    }
}

void Floor::add_point_light(std::int32_t id, std::int32_t x, std::int32_t y, std::int32_t z,
                            std::int32_t radius, std::uint32_t color) {
    lights_.push_back(FloorLight{id, x, y, z, std::max(1, radius), color & 0x00FFFFFFU, 1.0F});
}

void Floor::update_light_intensities(std::span<const float> intensities) noexcept {
    const std::size_t count = std::min(lights_.size(), intensities.size());
    for (std::size_t i = 0U; i < count; ++i) {
        lights_[i].intensity = intensities[i];
    }
}

const FloorTile* Floor::tile(std::int32_t tx, std::int32_t tz) const noexcept {
    if (tx < 0 || tz < 0 || tx >= grid_w_ || tz >= grid_h_) {
        return nullptr;
    }
    return &tiles_[static_cast<std::size_t>(tx) +
                   static_cast<std::size_t>(tz) * static_cast<std::size_t>(grid_w_)];
}

std::uint8_t Floor::sample_dynamic_shadow(std::int32_t wx, std::int32_t wz) const noexcept {
    const std::int32_t gx = wx >> 5;
    const std::int32_t gz = wz >> 5;
    if (gx < 0 || gz < 0 || gx >= shadow_grid_w_ || gz >= shadow_grid_h_) {
        return 0U;
    }
    const std::uint16_t count =
        dynamic_shadow_counts_[static_cast<std::size_t>(gz) *
                                   static_cast<std::size_t>(shadow_grid_w_) +
                               static_cast<std::size_t>(gx)];
    return count > 0U ? 48U : 0U;
}

}
