#include "open592/sw3d/math.hpp"
#include "open592/sw3d/toolkit.hpp"

#include <algorithm>
#include <array>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <limits>

namespace open592::sw3d {

namespace {

struct ClipVertex final {
    float vx = 0.0F;
    float vy = 0.0F;
    float vz = 0.0F;
    float u = 0.0F;
    float v = 0.0F;
    float r = 0.0F;
    float g = 0.0F;
    float b = 0.0F;
    float light = 126.0F;
    float fog = 0.0F;
};

[[nodiscard]] ClipVertex lerp_clip_vertex(const ClipVertex& a, const ClipVertex& b,
                                          float t) noexcept {
    ClipVertex out{};
    out.vx = a.vx + (b.vx - a.vx) * t;
    out.vy = a.vy + (b.vy - a.vy) * t;
    out.vz = a.vz + (b.vz - a.vz) * t;
    out.u = a.u + (b.u - a.u) * t;
    out.v = a.v + (b.v - a.v) * t;
    out.r = a.r + (b.r - a.r) * t;
    out.g = a.g + (b.g - a.g) * t;
    out.b = a.b + (b.b - a.b) * t;
    out.light = a.light + (b.light - a.light) * t;
    out.fog = a.fog + (b.fog - a.fog) * t;
    return out;
}

[[nodiscard]] std::size_t clip_triangle_near(const ClipVertex in[3], float near_z,
                                             ClipVertex out[4]) noexcept {
    std::size_t count = 0U;
    for (std::size_t i = 0U; i < 3U; ++i) {
        const ClipVertex& cur = in[i];
        const ClipVertex& nxt = in[(i + 1U) % 3U];
        const bool cur_in = cur.vz >= near_z;
        const bool nxt_in = nxt.vz >= near_z;
        if (cur_in) {
            out[count++] = cur;
        }
        if (cur_in != nxt_in) {
            const float denom = nxt.vz - cur.vz;
            const float t = std::fabs(denom) > 1.0e-6F ? (near_z - cur.vz) / denom : 0.0F;
            out[count++] = lerp_clip_vertex(cur, nxt, std::clamp(t, 0.0F, 1.0F));
        }
    }
    return count;
}

[[nodiscard]] inline float edge_func(float ax, float ay, float bx, float by, float cx,
                                     float cy) noexcept {
    return (ax - bx) * (cy - by) - (ay - by) * (cx - bx);
}

constexpr float kCoplanarInvZTolerance = 1.0F - 1.0e-5F;

[[nodiscard]] inline bool passes_depth_test(const DepthCell& cell, std::uint32_t gen,
                                            float inv_z) noexcept {
    return cell.generation != gen || inv_z >= cell.inv_z * kCoplanarInvZTolerance;
}

inline void write_depth_cell(DepthCell& cell, std::uint32_t gen, float inv_z) noexcept {
    cell.inv_z = cell.generation == gen ? std::max(cell.inv_z, inv_z) : inv_z;
    cell.generation = gen;
}

[[nodiscard]] inline std::uint32_t pack_rgb_floats(float r, float g, float b) noexcept {
    const auto ri = static_cast<std::uint32_t>(std::clamp(static_cast<std::int32_t>(r), 0, 255));
    const auto gi = static_cast<std::uint32_t>(std::clamp(static_cast<std::int32_t>(g), 0, 255));
    const auto bi = static_cast<std::uint32_t>(std::clamp(static_cast<std::int32_t>(b), 0, 255));
    return 0xFF000000U | (ri << 16U) | (gi << 8U) | bi;
}

void compute_planar_uv(float px, float py, float pz, float mx, float my, float mz, float nx,
                       float ny, float nz, float vx, float vy, float vz, float& out_u,
                       float& out_v) noexcept {
    const float pmx = mx - px;
    const float pmy = my - py;
    const float pmz = mz - pz;
    const float pnx = nx - px;
    const float pny = ny - py;
    const float pnz = nz - pz;
    const float a = pmx * pmx + pmy * pmy + pmz * pmz;
    const float b = pmx * pnx + pmy * pny + pmz * pnz;
    const float c = pnx * pnx + pny * pny + pnz * pnz;
    const float det = a * c - b * b;
    if (std::fabs(det) < 1.0e-4F) {
        out_u = 0.0F;
        out_v = 0.0F;
        return;
    }
    const float dx = vx - px;
    const float dy = vy - py;
    const float dz = vz - pz;
    const float d_pm = dx * pmx + dy * pmy + dz * pmz;
    const float d_pn = dx * pnx + dy * pny + dz * pnz;
    const float inv_det = 1.0F / det;
    out_u = (c * d_pm - b * d_pn) * inv_det;
    out_v = (a * d_pn - b * d_pm) * inv_det;
}

[[nodiscard]] std::int32_t compute_vertex_fog(const SoftwareToolkit& tk, float vz,
                                              std::int32_t world_y) noexcept {
    if (tk.underwater_enabled()) {
        const std::int32_t wy = tk.underwater_y();
        const std::int32_t wd = tk.underwater_depth();
        if (world_y > wd) {
            return 255;
        }
        if (world_y > wy && wy != wd) {
            return std::clamp(((wy - world_y) * 255) / (wy - wd), 0, 255);
        }
        return 0;
    }
    if (tk.fog_enabled()) {
        const std::int32_t delta = static_cast<std::int32_t>(vz) - tk.fog_start_z();
        if (delta > 0) {
            return std::min(delta, 255);
        }
    }
    return 0;
}

[[nodiscard]] std::uint32_t apply_point_lights_rgb(const SoftwareToolkit& tk,
                                                   std::uint32_t base_rgb, std::int32_t wx,
                                                   std::int32_t wy, std::int32_t wz) noexcept {
    const auto& lights = tk.point_lights();
    if (lights.empty()) {
        return base_rgb;
    }
    std::int32_t r = static_cast<std::int32_t>((base_rgb >> 16U) & 0xFFU);
    std::int32_t g = static_cast<std::int32_t>((base_rgb >> 8U) & 0xFFU);
    std::int32_t b = static_cast<std::int32_t>(base_rgb & 0xFFU);
    for (const auto& light : lights) {
        if (light.intensity <= 0.001F || light.radius <= 0) {
            continue;
        }
        const float dx = static_cast<float>(wx - light.x);
        const float dy = static_cast<float>(wy - light.y);
        const float dz = static_cast<float>(wz - light.z);
        const float dist_sq = dx * dx + dy * dy + dz * dz;
        const float rad_sq = static_cast<float>(light.radius) * static_cast<float>(light.radius);
        if (dist_sq >= rad_sq) {
            continue;
        }
        const float atten =
            (1.0F - std::sqrt(dist_sq) / static_cast<float>(light.radius)) * light.intensity;
        if (atten <= 0.0F) {
            continue;
        }
        const float lr = static_cast<float>((light.color >> 16U) & 0xFFU) * atten;
        const float lg = static_cast<float>((light.color >> 8U) & 0xFFU) * atten;
        const float lb = static_cast<float>(light.color & 0xFFU) * atten;
        r = std::min(255, r + static_cast<std::int32_t>(lr * 0.5F));
        g = std::min(255, g + static_cast<std::int32_t>(lg * 0.5F));
        b = std::min(255, b + static_cast<std::int32_t>(lb * 0.5F));
    }
    return 0xFF000000U | (static_cast<std::uint32_t>(r) << 16U) |
           (static_cast<std::uint32_t>(g) << 8U) | static_cast<std::uint32_t>(b);
}

[[nodiscard]] bool point_in_triangle_2d(float px, float py, float x0, float y0, float x1, float y1,
                                        float x2, float y2) noexcept {
    const float area = edge_func(x0, y0, x1, y1, x2, y2);
    if (std::fabs(area) < 1.0e-4F) {
        return false;
    }
    const float w0 = edge_func(x1, y1, x2, y2, px, py);
    const float w1 = edge_func(x2, y2, x0, y0, px, py);
    const float w2 = edge_func(x0, y0, x1, y1, px, py);
    if (area > 0.0F) {
        return w0 >= 0.0F && w1 >= 0.0F && w2 >= 0.0F;
    }
    return w0 <= 0.0F && w1 <= 0.0F && w2 <= 0.0F;
}

}

RasterizerContext::RasterizerContext(SoftwareToolkit* toolkit, std::int32_t max_verts,
                                     std::int32_t max_faces)
    : toolkit_(toolkit) {
    vertex_scratch_.reserve(static_cast<std::size_t>(std::max(256, max_verts)));
    draw_queue_.reserve(static_cast<std::size_t>(std::max(256, max_faces)));
}

void RasterizerContext::bind_thread() noexcept {
}

void RasterizerContext::unbind_thread() noexcept {
}

void RasterizerContext::rasterize_flat_triangle(float x0, float y0, float z0, float x1, float y1,
                                                float z1, float x2, float y2, float z2,
                                                std::uint32_t rgb, std::uint32_t alpha,
                                                bool use_depth, bool write_depth) noexcept {
    SoftwareSurface* surface = toolkit_->active_surface();
    if (surface == nullptr) {
        return;
    }

    const float area = edge_func(x0, y0, x1, y1, x2, y2);
    if (area <= 0.0F) {
        return;
    }

    const std::int32_t min_x = std::max(
        toolkit_->clip_left(), static_cast<std::int32_t>(std::floor(std::min({x0, x1, x2}))));
    const std::int32_t max_x = std::min(
        toolkit_->clip_right() - 1, static_cast<std::int32_t>(std::ceil(std::max({x0, x1, x2}))));
    const std::int32_t min_y = std::max(
        toolkit_->clip_top(), static_cast<std::int32_t>(std::floor(std::min({y0, y1, y2}))));
    const std::int32_t max_y = std::min(
        toolkit_->clip_bottom() - 1, static_cast<std::int32_t>(std::ceil(std::max({y0, y1, y2}))));
    if (min_x > max_x || min_y > max_y) {
        return;
    }

    const float inv_area = 1.0F / area;
    const float iz0 = 1.0F / std::max(1.0F, z0);
    const float iz1 = 1.0F / std::max(1.0F, z1);
    const float iz2 = 1.0F / std::max(1.0F, z2);
    const float diz1 = (iz1 - iz0) * inv_area;
    const float diz2 = (iz2 - iz0) * inv_area;
    const float dw0_dx = y2 - y1;
    const float dw0_dy = x1 - x2;
    const float dw1_dx = y0 - y2;
    const float dw1_dy = x2 - x0;
    const float dw2_dx = y1 - y0;
    const float dw2_dy = x0 - x1;

    const float px0 = static_cast<float>(min_x) + 0.5F;
    const float py0 = static_cast<float>(min_y) + 0.5F;
    float w0_row = edge_func(x1, y1, x2, y2, px0, py0);
    float w1_row = edge_func(x2, y2, x0, y0, px0, py0);
    float w2_row = edge_func(x0, y0, x1, y1, px0, py0);

    std::uint32_t* fb = surface->pixels();
    DepthCell* depth = surface->depth_cells();
    const std::uint32_t gen = surface->depth_generation();
    const std::int32_t fb_w = surface->width();
    const std::uint32_t opaque_px = 0xFF000000U | (rgb & 0x00FFFFFFU);
    const std::uint32_t opacity = 255U - std::min<std::uint32_t>(255U, alpha);

    for (std::int32_t y = min_y; y <= max_y; ++y) {
        float w0 = w0_row;
        float w1 = w1_row;
        float w2 = w2_row;
        const std::size_t row_off = static_cast<std::size_t>(y) * static_cast<std::size_t>(fb_w);
        for (std::int32_t x = min_x; x <= max_x; ++x) {
            if (w0 >= 0.0F && w1 >= 0.0F && w2 >= 0.0F) {
                const std::size_t idx = row_off + static_cast<std::size_t>(x);
                if (use_depth) {
                    const float inv_z = iz0 + w1 * diz1 + w2 * diz2;
                    DepthCell& cell = depth[idx];
                    if (!passes_depth_test(cell, gen, inv_z)) {
                        w0 += dw0_dx;
                        w1 += dw1_dx;
                        w2 += dw2_dx;
                        continue;
                    }
                    if (write_depth) {
                        write_depth_cell(cell, gen, inv_z);
                    }
                }
                if (opacity >= 255U) {
                    fb[idx] = opaque_px;
                } else if (opacity > 0U) {
                    fb[idx] = blend_alpha(fb[idx], opaque_px, opacity);
                }
            }
            w0 += dw0_dx;
            w1 += dw1_dx;
            w2 += dw2_dx;
        }
        w0_row += dw0_dy;
        w1_row += dw1_dy;
        w2_row += dw2_dy;
    }
    toolkit_->add_drawn_triangles(1);
}

void RasterizerContext::rasterize_gouraud_triangle(float x0, float y0, float z0, std::uint32_t c0,
                                                   float x1, float y1, float z1, std::uint32_t c1,
                                                   float x2, float y2, float z2, std::uint32_t c2,
                                                   std::uint32_t alpha, bool use_depth,
                                                   bool write_depth) noexcept {
    if ((c0 & 0x00FFFFFFU) == (c1 & 0x00FFFFFFU) && (c1 & 0x00FFFFFFU) == (c2 & 0x00FFFFFFU)) {
        rasterize_flat_triangle(x0, y0, z0, x1, y1, z1, x2, y2, z2, c0, alpha, use_depth,
                                write_depth);
        return;
    }

    SoftwareSurface* surface = toolkit_->active_surface();
    if (surface == nullptr) {
        return;
    }

    const float area = edge_func(x0, y0, x1, y1, x2, y2);
    if (area <= 0.0F) {
        return;
    }

    const std::int32_t min_x = std::max(
        toolkit_->clip_left(), static_cast<std::int32_t>(std::floor(std::min({x0, x1, x2}))));
    const std::int32_t max_x = std::min(
        toolkit_->clip_right() - 1, static_cast<std::int32_t>(std::ceil(std::max({x0, x1, x2}))));
    const std::int32_t min_y = std::max(
        toolkit_->clip_top(), static_cast<std::int32_t>(std::floor(std::min({y0, y1, y2}))));
    const std::int32_t max_y = std::min(
        toolkit_->clip_bottom() - 1, static_cast<std::int32_t>(std::ceil(std::max({y0, y1, y2}))));
    if (min_x > max_x || min_y > max_y) {
        return;
    }

    const float inv_area = 1.0F / area;
    const float iz0 = 1.0F / std::max(1.0F, z0);
    const float iz1 = 1.0F / std::max(1.0F, z1);
    const float iz2 = 1.0F / std::max(1.0F, z2);
    const float diz1 = iz1 - iz0;
    const float diz2 = iz2 - iz0;
    const float r0 = static_cast<float>((c0 >> 16U) & 0xFFU);
    const float g0 = static_cast<float>((c0 >> 8U) & 0xFFU);
    const float b0 = static_cast<float>(c0 & 0xFFU);
    const float r1 = static_cast<float>((c1 >> 16U) & 0xFFU);
    const float g1 = static_cast<float>((c1 >> 8U) & 0xFFU);
    const float b1 = static_cast<float>(c1 & 0xFFU);
    const float r2 = static_cast<float>((c2 >> 16U) & 0xFFU);
    const float g2 = static_cast<float>((c2 >> 8U) & 0xFFU);
    const float b2 = static_cast<float>(c2 & 0xFFU);

    const float dw0_dx = y2 - y1;
    const float dw0_dy = x1 - x2;
    const float dw1_dx = y0 - y2;
    const float dw1_dy = x2 - x0;
    const float dw2_dx = y1 - y0;
    const float dw2_dy = x0 - x1;

    const float px0 = static_cast<float>(min_x) + 0.5F;
    const float py0 = static_cast<float>(min_y) + 0.5F;
    float w0_row = edge_func(x1, y1, x2, y2, px0, py0);
    float w1_row = edge_func(x2, y2, x0, y0, px0, py0);
    float w2_row = edge_func(x0, y0, x1, y1, px0, py0);

    std::uint32_t* fb = surface->pixels();
    DepthCell* depth = surface->depth_cells();
    const std::uint32_t gen = surface->depth_generation();
    const std::int32_t fb_w = surface->width();
    const std::uint32_t opacity = 255U - std::min<std::uint32_t>(255U, alpha);

    for (std::int32_t y = min_y; y <= max_y; ++y) {
        float w0 = w0_row;
        float w1 = w1_row;
        float w2 = w2_row;
        const std::size_t row_off = static_cast<std::size_t>(y) * static_cast<std::size_t>(fb_w);
        for (std::int32_t x = min_x; x <= max_x; ++x) {
            if (w0 >= 0.0F && w1 >= 0.0F && w2 >= 0.0F) {
                const std::size_t idx = row_off + static_cast<std::size_t>(x);
                const float l0 = w0 * inv_area;
                const float l1 = w1 * inv_area;
                const float l2 = w2 * inv_area;
                if (use_depth) {
                    const float inv_z = iz0 + l1 * diz1 + l2 * diz2;
                    DepthCell& cell = depth[idx];
                    if (!passes_depth_test(cell, gen, inv_z)) {
                        w0 += dw0_dx;
                        w1 += dw1_dx;
                        w2 += dw2_dx;
                        continue;
                    }
                    if (write_depth) {
                        write_depth_cell(cell, gen, inv_z);
                    }
                }
                const std::uint32_t px =
                    pack_rgb_floats(l0 * r0 + l1 * r1 + l2 * r2, l0 * g0 + l1 * g1 + l2 * g2,
                                    l0 * b0 + l1 * b1 + l2 * b2);
                if (opacity >= 255U) {
                    fb[idx] = px;
                } else if (opacity > 0U) {
                    fb[idx] = blend_alpha(fb[idx], px, opacity);
                }
            }
            w0 += dw0_dx;
            w1 += dw1_dx;
            w2 += dw2_dx;
        }
        w0_row += dw0_dy;
        w1_row += dw1_dy;
        w2_row += dw2_dy;
    }
    toolkit_->add_drawn_triangles(1);
}

void RasterizerContext::rasterize_textured_triangle(
    float x0, float y0, float z0, float u0, float v0, std::int32_t l0, float x1, float y1, float z1,
    float u1, float v1, std::int32_t l1, float x2, float y2, float z2, float u2, float v2,
    std::int32_t l2, const TextureMaterial& tex, std::uint32_t alpha, std::int32_t fog0,
    std::int32_t fog1, std::int32_t fog2, bool use_depth, bool write_depth) noexcept {
    SoftwareSurface* surface = toolkit_->active_surface();
    if (surface == nullptr) {
        return;
    }
    if (!tex.has_pixels || tex.texels.size() < 16384U) {
        const std::uint32_t c0 = blend_fog(shade_rgb(tex.avg_rgb, l0), toolkit_->fog_color(), fog0);
        const std::uint32_t c1 = blend_fog(shade_rgb(tex.avg_rgb, l1), toolkit_->fog_color(), fog1);
        const std::uint32_t c2 = blend_fog(shade_rgb(tex.avg_rgb, l2), toolkit_->fog_color(), fog2);
        rasterize_gouraud_triangle(x0, y0, z0, c0, x1, y1, z1, c1, x2, y2, z2, c2, alpha, use_depth,
                                   write_depth);
        return;
    }

    const float area = edge_func(x0, y0, x1, y1, x2, y2);
    if (area <= 0.0F) {
        return;
    }

    const std::int32_t min_x = std::max(
        toolkit_->clip_left(), static_cast<std::int32_t>(std::floor(std::min({x0, x1, x2}))));
    const std::int32_t max_x = std::min(
        toolkit_->clip_right() - 1, static_cast<std::int32_t>(std::ceil(std::max({x0, x1, x2}))));
    const std::int32_t min_y = std::max(
        toolkit_->clip_top(), static_cast<std::int32_t>(std::floor(std::min({y0, y1, y2}))));
    const std::int32_t max_y = std::min(
        toolkit_->clip_bottom() - 1, static_cast<std::int32_t>(std::ceil(std::max({y0, y1, y2}))));
    if (min_x > max_x || min_y > max_y) {
        return;
    }

    const float inv_area = 1.0F / area;
    const float iz0 = 1.0F / std::max(1.0F, z0);
    const float iz1 = 1.0F / std::max(1.0F, z1);
    const float iz2 = 1.0F / std::max(1.0F, z2);
    const float diz1 = iz1 - iz0;
    const float diz2 = iz2 - iz0;
    const float uz0 = u0 * iz0;
    const float uz1 = u1 * iz1;
    const float uz2 = u2 * iz2;
    const float vz0 = v0 * iz0;
    const float vz1 = v1 * iz1;
    const float vz2 = v2 * iz2;

    const float dw0_dx = y2 - y1;
    const float dw0_dy = x1 - x2;
    const float dw1_dx = y0 - y2;
    const float dw1_dy = x2 - x0;
    const float dw2_dx = y1 - y0;
    const float dw2_dy = x0 - x1;

    const float px0 = static_cast<float>(min_x) + 0.5F;
    const float py0 = static_cast<float>(min_y) + 0.5F;
    float w0_row = edge_func(x1, y1, x2, y2, px0, py0);
    float w1_row = edge_func(x2, y2, x0, y0, px0, py0);
    float w2_row = edge_func(x0, y0, x1, y1, px0, py0);

    std::uint32_t* fb = surface->pixels();
    DepthCell* depth = surface->depth_cells();
    const std::uint32_t gen = surface->depth_generation();
    const std::int32_t fb_w = surface->width();
    const std::uint32_t opacity = 255U - std::min<std::uint32_t>(255U, alpha);
    const std::uint32_t fog_rgb = toolkit_->fog_color();
    const bool has_fog = (fog0 + fog1 + fog2) > 0;
    const std::uint32_t* texels = tex.texels.data();
    const std::int32_t u_off = tex.u_offset;
    const std::int32_t v_off = tex.v_offset;

    for (std::int32_t y = min_y; y <= max_y; ++y) {
        float w0 = w0_row;
        float w1 = w1_row;
        float w2 = w2_row;
        const std::size_t row_off = static_cast<std::size_t>(y) * static_cast<std::size_t>(fb_w);
        for (std::int32_t x = min_x; x <= max_x; ++x) {
            if (w0 >= 0.0F && w1 >= 0.0F && w2 >= 0.0F) {
                const float b0 = w0 * inv_area;
                const float b1 = w1 * inv_area;
                const float b2 = w2 * inv_area;
                const float inv_z = iz0 + b1 * diz1 + b2 * diz2;
                const std::size_t idx = row_off + static_cast<std::size_t>(x);
                if (use_depth && !passes_depth_test(depth[idx], gen, inv_z)) {
                    w0 += dw0_dx;
                    w1 += dw1_dx;
                    w2 += dw2_dx;
                    continue;
                }
                const float z = inv_z > 1.0e-7F ? (1.0F / inv_z) : 1.0e7F;
                const float u = (b0 * uz0 + b1 * uz1 + b2 * uz2) * z;
                const float v = (b0 * vz0 + b1 * vz1 + b2 * vz2) * z;
                const std::int32_t tx =
                    (static_cast<std::int32_t>(std::floor(u * 128.0F)) + u_off) & 127;
                const std::int32_t ty =
                    (static_cast<std::int32_t>(std::floor(v * 128.0F)) + v_off) & 127;
                const std::uint32_t texel = texels[static_cast<std::size_t>((ty << 7) | tx)];
                if (!tex.opaque && (texel & 0x00FFFFFFU) == 0U) {
                    w0 += dw0_dx;
                    w1 += dw1_dx;
                    w2 += dw2_dx;
                    continue;
                }
                if (use_depth && write_depth) {
                    write_depth_cell(depth[idx], gen, inv_z);
                }
                const auto light = static_cast<std::int32_t>(b0 * static_cast<float>(l0) +
                                                             b1 * static_cast<float>(l1) +
                                                             b2 * static_cast<float>(l2));
                std::uint32_t px = shade_rgb(texel, light);
                if (has_fog) {
                    const auto f = static_cast<std::int32_t>(b0 * static_cast<float>(fog0) +
                                                             b1 * static_cast<float>(fog1) +
                                                             b2 * static_cast<float>(fog2));
                    if (f > 0) {
                        px = blend_fog(px, fog_rgb, f);
                    }
                }
                if (opacity >= 255U) {
                    fb[idx] = px;
                } else if (opacity > 0U) {
                    fb[idx] = blend_alpha(fb[idx], px, opacity);
                }
            }
            w0 += dw0_dx;
            w1 += dw1_dx;
            w2 += dw2_dx;
        }
        w0_row += dw0_dy;
        w1_row += dw1_dy;
        w2_row += dw2_dy;
    }
    toolkit_->add_drawn_triangles(1);
}

void RasterizerContext::draw_particle_billboard(std::int32_t sx, std::int32_t sy,
                                                std::int32_t diameter, std::uint32_t color,
                                                std::int16_t tex_id) {
    if (diameter <= 0) {
        return;
    }
    const std::int32_t radius = std::max(1, diameter >> 1);
    if (tex_id < 0) {
        toolkit_->fill_circle(sx, sy, radius, color, 1);
        return;
    }
    const TextureMaterial* tex = toolkit_->ensure_texture_pixels(tex_id);
    if (tex == nullptr || !tex->has_pixels || tex->texels.size() < 16384U) {
        toolkit_->fill_circle(sx, sy, radius, color, 1);
        return;
    }
    SoftwareSurface* surface = toolkit_->active_surface();
    if (surface == nullptr) {
        return;
    }
    const std::int32_t x0 = sx - radius;
    const std::int32_t y0 = sy - radius;
    const std::int32_t x1 = std::min(toolkit_->clip_right(), x0 + diameter);
    const std::int32_t y1 = std::min(toolkit_->clip_bottom(), y0 + diameter);
    const std::int32_t cx0 = std::max(toolkit_->clip_left(), x0);
    const std::int32_t cy0 = std::max(toolkit_->clip_top(), y0);
    if (cx0 >= x1 || cy0 >= y1) {
        return;
    }
    const std::uint32_t alpha = (color >> 24U) & 0xFFU;
    std::uint32_t* fb = surface->pixels();
    const std::int32_t fb_w = surface->width();
    for (std::int32_t py = cy0; py < y1; ++py) {
        const std::int32_t ty = (((py - y0) * 128) / diameter) & 127;
        std::uint32_t* dst = fb + static_cast<std::size_t>(py) * static_cast<std::size_t>(fb_w);
        for (std::int32_t px = cx0; px < x1; ++px) {
            const std::int32_t tx = (((px - x0) * 128) / diameter) & 127;
            const std::uint32_t texel = tex->texels[static_cast<std::size_t>((ty << 7) | tx)];
            if ((texel & 0x00FFFFFFU) == 0U) {
                continue;
            }
            const std::uint32_t mod = modulate_rgb(texel, color);
            dst[px] = blend_alpha(dst[px], mod, alpha);
        }
    }
}

void RasterizerContext::render_models(std::span<const Model* const> models,
                                      const Matrix& model_matrix, std::int32_t* out_picking6,
                                      std::int32_t fixed_z, std::int32_t flags,
                                      const ParticleBatch* particles,
                                      std::span<std::int32_t> out_emitter_coords) {
    if (toolkit_ == nullptr) {
        return;
    }
    SoftwareSurface* surface = toolkit_->active_surface();
    if (surface == nullptr) {
        return;
    }

    const Matrix& cam = toolkit_->camera_matrix();
    const Matrix mv = Matrix::multiply(cam, model_matrix);
    const std::int32_t near_z = toolkit_->near_z();
    const std::int32_t far_z = toolkit_->effective_far_z();
    const auto cx = static_cast<float>(toolkit_->center_x());
    const auto cy = static_cast<float>(toolkit_->center_y());
    const auto sx = static_cast<float>(toolkit_->scale_x());
    const auto sy = static_cast<float>(toolkit_->scale_y());

    std::size_t emitter_cursor = 0U;
    std::size_t total_verts = 0U;
    std::size_t total_faces = 0U;
    model_vertex_offsets_.clear();
    model_vertex_offsets_.reserve(models.size());

    bool any_visible = false;
    std::int32_t global_min_x = 32767;
    std::int32_t global_max_x = -32768;
    std::int32_t global_min_y = 32767;
    std::int32_t global_max_y = -32768;
    std::int32_t global_min_z = 32767;
    std::int32_t global_max_z = -32768;
    std::int32_t global_radius = 0;

    for (const Model* m : models) {
        model_vertex_offsets_.push_back(total_verts);
        if (m == nullptr || m->real_vertices() <= 0) {
            continue;
        }
        m->ensure_bounds();

        if (!out_emitter_coords.empty()) {
            const auto& vx = m->vx();
            const auto& vy = m->vy();
            const auto& vz = m->vz();
            const auto& em = m->emitter_verts();
            for (std::size_t i = 0U;
                 i + 2U < em.size() && emitter_cursor + 8U < out_emitter_coords.size(); i += 3U) {
                for (std::size_t k = 0U; k < 3U; ++k) {
                    const auto vi = static_cast<std::size_t>(em[i + k]);
                    std::int32_t ox = 0;
                    std::int32_t oy = 0;
                    std::int32_t oz = 0;
                    if (vi < vx.size()) {
                        model_matrix.transform_point(vx[vi], vy[vi], vz[vi], ox, oy, oz);
                    }
                    out_emitter_coords[emitter_cursor++] = ox;
                    out_emitter_coords[emitter_cursor++] = oy;
                    out_emitter_coords[emitter_cursor++] = oz;
                }
            }
            const auto& ef = m->effector_verts();
            for (const std::int32_t v_idx : ef) {
                if (emitter_cursor + 2U >= out_emitter_coords.size()) {
                    break;
                }
                const auto vi = static_cast<std::size_t>(v_idx);
                std::int32_t ox = 0;
                std::int32_t oy = 0;
                std::int32_t oz = 0;
                if (vi < vx.size()) {
                    model_matrix.transform_point(vx[vi], vy[vi], vz[vi], ox, oy, oz);
                }
                out_emitter_coords[emitter_cursor++] = ox;
                out_emitter_coords[emitter_cursor++] = oy;
                out_emitter_coords[emitter_cursor++] = oz;
            }
        }

        total_verts += static_cast<std::size_t>(m->total_vertices());
        total_faces += static_cast<std::size_t>(m->face_count());
        global_min_x = std::min(global_min_x, m->min_x());
        global_max_x = std::max(global_max_x, m->max_x());
        global_min_y = std::min(global_min_y, m->min_y());
        global_max_y = std::max(global_max_y, m->max_y());
        global_min_z = std::min(global_min_z, m->min_z());
        global_max_z = std::max(global_max_z, m->max_z());
        global_radius = std::max(global_radius, m->xz_radius());
        any_visible = true;
    }

    if (!any_visible) {
        return;
    }

    const std::int32_t z_bot =
        mv.tz + static_cast<std::int32_t>((static_cast<std::int64_t>(mv.m21) * global_min_y) >> 15);
    const std::int32_t z_top =
        mv.tz + static_cast<std::int32_t>((static_cast<std::int64_t>(mv.m21) * global_max_y) >> 15);
    const std::int32_t z_near_bound = std::min(z_bot, z_top) - global_radius;
    const std::int32_t z_far_bound = std::max(z_bot, z_top) + global_radius;
    if (z_near_bound >= far_z || z_far_bound <= near_z) {
        return;
    }

    if (out_picking6 != nullptr) {
        const std::int32_t mid_x = (global_min_x + global_max_x) >> 1;
        const std::int32_t mid_z = (global_min_z + global_max_z) >> 1;
        std::int32_t bx = 0;
        std::int32_t by = 0;
        std::int32_t bz = 0;
        std::int32_t tx = 0;
        std::int32_t ty = 0;
        std::int32_t tz = 0;
        mv.transform_point(mid_x, global_min_y, mid_z, bx, by, bz);
        mv.transform_point(mid_x, global_max_y, mid_z, tx, ty, tz);
        bool valid = true;
        if (bz < near_z && tz < near_z) {
            valid = false;
        } else {
            if (bz < near_z) {
                const float t = static_cast<float>(near_z - tz) / static_cast<float>(bz - tz);
                bx = tx + static_cast<std::int32_t>(static_cast<float>(bx - tx) * t);
                by = ty + static_cast<std::int32_t>(static_cast<float>(by - ty) * t);
                bz = near_z;
            } else if (tz < near_z) {
                const float t = static_cast<float>(near_z - bz) / static_cast<float>(tz - bz);
                tx = bx + static_cast<std::int32_t>(static_cast<float>(tx - bx) * t);
                ty = by + static_cast<std::int32_t>(static_cast<float>(ty - by) * t);
                tz = near_z;
            }
            const std::int32_t div_b = fixed_z != -1 ? fixed_z : std::max(1, bz);
            const std::int32_t div_t = fixed_z != -1 ? fixed_z : std::max(1, tz);
            out_picking6[0] = toolkit_->center_x() +
                              static_cast<std::int32_t>(
                                  (static_cast<std::int64_t>(bx) * toolkit_->scale_x()) / div_b);
            out_picking6[1] = toolkit_->center_y() +
                              static_cast<std::int32_t>(
                                  (static_cast<std::int64_t>(by) * toolkit_->scale_y()) / div_b);
            out_picking6[2] = toolkit_->center_x() +
                              static_cast<std::int32_t>(
                                  (static_cast<std::int64_t>(tx) * toolkit_->scale_x()) / div_t);
            out_picking6[3] = toolkit_->center_y() +
                              static_cast<std::int32_t>(
                                  (static_cast<std::int64_t>(ty) * toolkit_->scale_y()) / div_t);
            const std::int32_t rad_div = std::max(1, fixed_z != -1 ? fixed_z : std::max(bz, tz));
            out_picking6[4] = static_cast<std::int32_t>(
                (static_cast<std::int64_t>(global_radius) * toolkit_->scale_x()) / rad_div);
        }
        out_picking6[5] = valid ? 1 : 0;
    }

    vertex_scratch_.resize(total_verts);
    draw_queue_.clear();
    draw_queue_.reserve(total_faces + (particles != nullptr
                                           ? static_cast<std::size_t>(std::max(0, particles->count))
                                           : 0U));

    for (std::size_t mi = 0U; mi < models.size(); ++mi) {
        const Model* m = models[mi];
        if (m == nullptr || m->real_vertices() <= 0) {
            continue;
        }
        m->ensure_lit();
        const std::size_t base = model_vertex_offsets_[mi];
        const auto& vx = m->vx();
        const auto& vy = m->vy();
        const auto& vz = m->vz();
        const bool need_world_y = toolkit_->underwater_enabled();

        for (std::size_t vi = 0U; vi < vx.size(); ++vi) {
            std::int32_t cx_i = 0;
            std::int32_t cy_i = 0;
            std::int32_t cz_i = 0;
            mv.transform_point(vx[vi], vy[vi], vz[vi], cx_i, cy_i, cz_i);
            ProjectedVertex& pv = vertex_scratch_[base + vi];
            pv.vx = static_cast<float>(cx_i);
            pv.vy = static_cast<float>(cy_i);
            pv.vz = static_cast<float>(cz_i);
            pv.behind_near = cz_i < near_z;
            if (!pv.behind_near) {
                const float div =
                    fixed_z != -1 ? static_cast<float>(fixed_z) : static_cast<float>(cz_i);
                pv.sx = cx + (pv.vx * sx) / div;
                pv.sy = cy + (pv.vy * sy) / div;
            }
            if (need_world_y) {
                std::int32_t wx = 0;
                std::int32_t wy = 0;
                std::int32_t wz = 0;
                model_matrix.transform_point(vx[vi], vy[vi], vz[vi], wx, wy, wz);
                pv.world_y = wy;
            }
        }
        toolkit_->add_drawn_vertices(m->real_vertices());

        const auto& fa = m->face_a();
        const auto& fb_arr = m->face_b();
        const auto& fc = m->face_c();
        const auto& lc = m->lit_c();
        const auto& priorities = m->face_priorities();
        const auto& alphas = m->face_alphas();
        const std::int32_t def_prio = static_cast<std::int32_t>(m->default_priority());

        for (std::int32_t f = 0; f < m->face_count(); ++f) {
            const auto fi = static_cast<std::size_t>(f);
            if (fi < lc.size() && lc[fi] == -2) {
                continue;
            }
            const auto ia = base + static_cast<std::size_t>(static_cast<std::uint16_t>(fa[fi]));
            const auto ib = base + static_cast<std::size_t>(static_cast<std::uint16_t>(fb_arr[fi]));
            const auto ic = base + static_cast<std::size_t>(static_cast<std::uint16_t>(fc[fi]));
            if (ia >= vertex_scratch_.size() || ib >= vertex_scratch_.size() ||
                ic >= vertex_scratch_.size()) {
                continue;
            }
            const ProjectedVertex& p0 = vertex_scratch_[ia];
            const ProjectedVertex& p1 = vertex_scratch_[ib];
            const ProjectedVertex& p2 = vertex_scratch_[ic];
            if (p0.behind_near && p1.behind_near && p2.behind_near) {
                continue;
            }
            if (!p0.behind_near && !p1.behind_near && !p2.behind_near) {
                if (edge_func(p0.sx, p0.sy, p1.sx, p1.sy, p2.sx, p2.sy) <= 0.0F) {
                    continue;
                }
            } else {
                const float e1x = p0.vx - p1.vx;
                const float e1y = p0.vy - p1.vy;
                const float e1z = p0.vz - p1.vz;
                const float e2x = p2.vx - p1.vx;
                const float e2y = p2.vy - p1.vy;
                const float e2z = p2.vz - p1.vz;
                const float nx = e1y * e2z - e1z * e2y;
                const float ny = e1z * e2x - e1x * e2z;
                const float nz = e1x * e2y - e1y * e2x;
                if (p1.vx * nx + p1.vy * ny + p1.vz * nz <= 0.0F) {
                    continue;
                }
            }

            const std::uint32_t alpha =
                fi < alphas.size()
                    ? static_cast<std::uint32_t>(static_cast<std::uint8_t>(alphas[fi]))
                    : 0U;
            DrawTri dt{};
            dt.model_index = static_cast<std::int32_t>(mi);
            dt.face_index = f;
            dt.priority =
                fi < priorities.size() ? static_cast<std::int32_t>(priorities[fi]) : def_prio;
            dt.avg_z = static_cast<std::int32_t>((p0.vz + p1.vz + p2.vz) * (1.0F / 3.0F));
            dt.is_transparent = alpha > 0U;
            draw_queue_.push_back(dt);
        }
    }

    if (particles != nullptr && particles->count > 0) {
        for (std::int32_t i = 0; i < particles->count; ++i) {
            const auto ui = static_cast<std::size_t>(i);
            if (ui * 3U + 2U >= particles->xyz.size()) {
                break;
            }
            const std::int32_t wx = particles->xyz[ui * 3U + 0U] >> 12;
            const std::int32_t wy = particles->xyz[ui * 3U + 1U] >> 12;
            const std::int32_t wz = particles->xyz[ui * 3U + 2U] >> 12;
            std::int32_t cx_i = 0;
            std::int32_t cy_i = 0;
            std::int32_t cz_i = 0;
            cam.transform_point(wx, wy, wz, cx_i, cy_i, cz_i);
            if (cz_i < near_z || cz_i > far_z) {
                continue;
            }
            DrawTri dt{};
            dt.is_transparent = true;
            dt.is_particle = true;
            dt.particle_index = i;
            dt.priority = ui < particles->priorities.size()
                              ? static_cast<std::int32_t>(particles->priorities[ui])
                              : 5;
            dt.avg_z = cz_i;
            draw_queue_.push_back(dt);
        }
    }

    std::stable_sort(draw_queue_.begin(), draw_queue_.end(),
                     [](const DrawTri& a, const DrawTri& b) noexcept {
                         if (a.is_transparent != b.is_transparent) {
                             return !a.is_transparent;
                         }
                         if (a.priority != b.priority) {
                             return a.priority < b.priority;
                         }
                         return a.avg_z > b.avg_z;
                     });

    /* open592-lint-ignore(doc-comments-only): RuneTek 5 passes flags bit 0 = 1 for the local
     * player (PlayerEntity), inventory sprites (ObjType), and 3D UI models to request per-pixel
     * Gouraud shading instead of 4-pixel scanline stepping — never to disable depth testing.
     * Depth must stay enabled and reset once per render_models batch (not per priority bucket) so
     * multi-priority player body kits (feet=0, legs=1, torso=3, head=6, arms/hands=10) self-occlude
     * against a single unified depth buffer while preserving painter ordering across scene nodes.
     */
    static_cast<void>(flags);
    const auto& tables = math_tables();
    constexpr bool allow_depth = true;
    const bool has_point_lights = !toolkit_->point_lights().empty();
    surface->reset_depth_pass();

    for (const DrawTri& dt : draw_queue_) {

        if (dt.is_particle && particles != nullptr) {
            const auto ui = static_cast<std::size_t>(dt.particle_index);
            const std::int32_t wx = particles->xyz[ui * 3U + 0U] >> 12;
            const std::int32_t wy = particles->xyz[ui * 3U + 1U] >> 12;
            const std::int32_t wz = particles->xyz[ui * 3U + 2U] >> 12;
            std::int32_t cx_i = 0;
            std::int32_t cy_i = 0;
            std::int32_t cz_i = 0;
            cam.transform_point(wx, wy, wz, cx_i, cy_i, cz_i);
            if (cz_i >= near_z) {
                const std::int32_t psx =
                    toolkit_->center_x() +
                    static_cast<std::int32_t>(
                        (static_cast<std::int64_t>(cx_i) * toolkit_->scale_x()) / cz_i);
                const std::int32_t psy =
                    toolkit_->center_y() +
                    static_cast<std::int32_t>(
                        (static_cast<std::int64_t>(cy_i) * toolkit_->scale_y()) / cz_i);
                const std::int32_t diam = ui < particles->sizes.size()
                                              ? ((particles->sizes[ui] >> 2) / std::max(1, cz_i))
                                              : 2;
                const std::uint32_t col = ui < particles->colors.size()
                                              ? static_cast<std::uint32_t>(particles->colors[ui])
                                              : 0xFFFFFFFFU;
                const std::int16_t tid = ui < particles->textures.size()
                                             ? particles->textures[ui]
                                             : static_cast<std::int16_t>(-1);
                draw_particle_billboard(psx, psy, diam, col, tid);
            }
            continue;
        }

        const Model* m = models[static_cast<std::size_t>(dt.model_index)];
        const std::size_t base = model_vertex_offsets_[static_cast<std::size_t>(dt.model_index)];
        const auto fi = static_cast<std::size_t>(dt.face_index);
        const auto va = static_cast<std::size_t>(static_cast<std::uint16_t>(m->face_a()[fi]));
        const auto vb = static_cast<std::size_t>(static_cast<std::uint16_t>(m->face_b()[fi]));
        const auto vc = static_cast<std::size_t>(static_cast<std::uint16_t>(m->face_c()[fi]));
        const ProjectedVertex& p0 = vertex_scratch_[base + va];
        const ProjectedVertex& p1 = vertex_scratch_[base + vb];
        const ProjectedVertex& p2 = vertex_scratch_[base + vc];

        const std::uint32_t alpha =
            fi < m->face_alphas().size()
                ? static_cast<std::uint32_t>(static_cast<std::uint8_t>(m->face_alphas()[fi]))
                : 0U;
        const bool write_depth = allow_depth && (alpha == 0U);
        const std::int16_t tex_id =
            fi < m->face_textures().size() ? m->face_textures()[fi] : static_cast<std::int16_t>(-1);
        const TextureMaterial* tex =
            tex_id >= 0 ? toolkit_->ensure_texture_pixels(tex_id) : nullptr;
        const bool is_flat = m->lit_c()[fi] == -1;

        const std::int32_t f0 = compute_vertex_fog(*toolkit_, p0.vz, p0.world_y);
        const std::int32_t f1 = compute_vertex_fog(*toolkit_, p1.vz, p1.world_y);
        const std::int32_t f2 = compute_vertex_fog(*toolkit_, p2.vz, p2.world_y);
        if (f0 >= 255 && f1 >= 255 && f2 >= 255 && !toolkit_->underwater_enabled()) {
            continue;
        }

        const bool needs_clip = p0.behind_near || p1.behind_near || p2.behind_near;

        if (tex != nullptr) {
            const std::int32_t l0 = std::clamp(m->lit_a()[fi], 2, 126);
            const std::int32_t l1 = is_flat ? l0 : std::clamp(m->lit_b()[fi], 2, 126);
            const std::int32_t l2 = is_flat ? l0 : std::clamp(m->lit_c()[fi], 2, 126);

            float u0 = 0.0F;
            float v0 = 0.0F;
            float u1 = 1.0F;
            float v1 = 0.0F;
            float u2 = 0.0F;
            float v2 = 1.0F;

            if (fi < m->face_tex_coords().size() && m->face_tex_coords()[fi] >= 0) {
                const auto tm_idx =
                    static_cast<std::size_t>(static_cast<std::uint8_t>(m->face_tex_coords()[fi]));
                if (tm_idx < m->tex_mappings().size()) {
                    const TexMapping& tm = m->tex_mappings()[tm_idx];
                    const auto vp_idx = base + static_cast<std::size_t>(tm.p);
                    const auto vm_idx = base + static_cast<std::size_t>(tm.m);
                    const auto vn_idx = base + static_cast<std::size_t>(tm.n);
                    if (vp_idx < vertex_scratch_.size() && vm_idx < vertex_scratch_.size() &&
                        vn_idx < vertex_scratch_.size()) {
                        const ProjectedVertex& pp = vertex_scratch_[vp_idx];
                        const ProjectedVertex& pm = vertex_scratch_[vm_idx];
                        const ProjectedVertex& pn = vertex_scratch_[vn_idx];
                        compute_planar_uv(pp.vx, pp.vy, pp.vz, pm.vx, pm.vy, pm.vz, pn.vx, pn.vy,
                                          pn.vz, p0.vx, p0.vy, p0.vz, u0, v0);
                        compute_planar_uv(pp.vx, pp.vy, pp.vz, pm.vx, pm.vy, pm.vz, pn.vx, pn.vy,
                                          pn.vz, p1.vx, p1.vy, p1.vz, u1, v1);
                        compute_planar_uv(pp.vx, pp.vy, pp.vz, pm.vx, pm.vy, pm.vz, pn.vx, pn.vy,
                                          pn.vz, p2.vx, p2.vy, p2.vz, u2, v2);
                    }
                }
            }

            if (!needs_clip) {
                rasterize_textured_triangle(p0.sx, p0.sy, p0.vz, u0, v0, l0, p1.sx, p1.sy, p1.vz,
                                            u1, v1, l1, p2.sx, p2.sy, p2.vz, u2, v2, l2, *tex,
                                            alpha, f0, f1, f2, allow_depth, write_depth);
            } else {
                ClipVertex in[3]{
                    {p0.vx, p0.vy, p0.vz, u0, v0, 0.0F, 0.0F, 0.0F, static_cast<float>(l0),
                     static_cast<float>(f0)},
                    {p1.vx, p1.vy, p1.vz, u1, v1, 0.0F, 0.0F, 0.0F, static_cast<float>(l1),
                     static_cast<float>(f1)},
                    {p2.vx, p2.vy, p2.vz, u2, v2, 0.0F, 0.0F, 0.0F, static_cast<float>(l2),
                     static_cast<float>(f2)},
                };
                ClipVertex out[4]{};
                const std::size_t n = clip_triangle_near(in, static_cast<float>(near_z), out);
                for (std::size_t k = 1U; k + 1U < n; ++k) {
                    const auto proj = [&](const ClipVertex& cv, float& ox, float& oy) noexcept {
                        const float div =
                            fixed_z != -1 ? static_cast<float>(fixed_z) : std::max(1.0F, cv.vz);
                        ox = cx + (cv.vx * sx) / div;
                        oy = cy + (cv.vy * sy) / div;
                    };
                    float sx0 = 0.0F;
                    float sy0 = 0.0F;
                    float sx1 = 0.0F;
                    float sy1 = 0.0F;
                    float sx2 = 0.0F;
                    float sy2 = 0.0F;
                    proj(out[0], sx0, sy0);
                    proj(out[k], sx1, sy1);
                    proj(out[k + 1U], sx2, sy2);
                    rasterize_textured_triangle(
                        sx0, sy0, out[0].vz, out[0].u, out[0].v,
                        static_cast<std::int32_t>(out[0].light), sx1, sy1, out[k].vz, out[k].u,
                        out[k].v, static_cast<std::int32_t>(out[k].light), sx2, sy2, out[k + 1U].vz,
                        out[k + 1U].u, out[k + 1U].v, static_cast<std::int32_t>(out[k + 1U].light),
                        *tex, alpha, static_cast<std::int32_t>(out[0].fog),
                        static_cast<std::int32_t>(out[k].fog),
                        static_cast<std::int32_t>(out[k + 1U].fog), allow_depth, write_depth);
                }
            }
        } else {
            std::uint32_t c0 = tables.hsv_to_rgb[static_cast<std::size_t>(m->lit_a()[fi] & 65535)];
            std::uint32_t c1 =
                is_flat ? c0 : tables.hsv_to_rgb[static_cast<std::size_t>(m->lit_b()[fi] & 65535)];
            std::uint32_t c2 =
                is_flat ? c0 : tables.hsv_to_rgb[static_cast<std::size_t>(m->lit_c()[fi] & 65535)];

            if (has_point_lights) {
                std::int32_t wx0 = 0;
                std::int32_t wy0 = 0;
                std::int32_t wz0 = 0;
                std::int32_t wx1 = 0;
                std::int32_t wy1 = 0;
                std::int32_t wz1 = 0;
                std::int32_t wx2 = 0;
                std::int32_t wy2 = 0;
                std::int32_t wz2 = 0;
                model_matrix.transform_point(m->vx()[va], m->vy()[va], m->vz()[va], wx0, wy0, wz0);
                model_matrix.transform_point(m->vx()[vb], m->vy()[vb], m->vz()[vb], wx1, wy1, wz1);
                model_matrix.transform_point(m->vx()[vc], m->vy()[vc], m->vz()[vc], wx2, wy2, wz2);
                c0 = apply_point_lights_rgb(*toolkit_, c0, wx0, wy0, wz0);
                c1 = apply_point_lights_rgb(*toolkit_, c1, wx1, wy1, wz1);
                c2 = apply_point_lights_rgb(*toolkit_, c2, wx2, wy2, wz2);
            }
            if (f0 > 0) {
                c0 = blend_fog(c0, toolkit_->fog_color(), f0);
            }
            if (f1 > 0) {
                c1 = blend_fog(c1, toolkit_->fog_color(), f1);
            }
            if (f2 > 0) {
                c2 = blend_fog(c2, toolkit_->fog_color(), f2);
            }

            if (!needs_clip) {
                rasterize_gouraud_triangle(p0.sx, p0.sy, p0.vz, c0, p1.sx, p1.sy, p1.vz, c1, p2.sx,
                                           p2.sy, p2.vz, c2, alpha, allow_depth, write_depth);
            } else {
                ClipVertex in[3]{
                    {p0.vx, p0.vy, p0.vz, 0.0F, 0.0F, static_cast<float>((c0 >> 16U) & 0xFFU),
                     static_cast<float>((c0 >> 8U) & 0xFFU), static_cast<float>(c0 & 0xFFU), 0.0F,
                     0.0F},
                    {p1.vx, p1.vy, p1.vz, 0.0F, 0.0F, static_cast<float>((c1 >> 16U) & 0xFFU),
                     static_cast<float>((c1 >> 8U) & 0xFFU), static_cast<float>(c1 & 0xFFU), 0.0F,
                     0.0F},
                    {p2.vx, p2.vy, p2.vz, 0.0F, 0.0F, static_cast<float>((c2 >> 16U) & 0xFFU),
                     static_cast<float>((c2 >> 8U) & 0xFFU), static_cast<float>(c2 & 0xFFU), 0.0F,
                     0.0F},
                };
                ClipVertex out[4]{};
                const std::size_t n = clip_triangle_near(in, static_cast<float>(near_z), out);
                for (std::size_t k = 1U; k + 1U < n; ++k) {
                    const auto proj = [&](const ClipVertex& cv, float& ox, float& oy) noexcept {
                        const float div =
                            fixed_z != -1 ? static_cast<float>(fixed_z) : std::max(1.0F, cv.vz);
                        ox = cx + (cv.vx * sx) / div;
                        oy = cy + (cv.vy * sy) / div;
                    };
                    float sx0 = 0.0F;
                    float sy0 = 0.0F;
                    float sx1 = 0.0F;
                    float sy1 = 0.0F;
                    float sx2 = 0.0F;
                    float sy2 = 0.0F;
                    proj(out[0], sx0, sy0);
                    proj(out[k], sx1, sy1);
                    proj(out[k + 1U], sx2, sy2);
                    rasterize_gouraud_triangle(
                        sx0, sy0, out[0].vz, pack_rgb_floats(out[0].r, out[0].g, out[0].b), sx1,
                        sy1, out[k].vz, pack_rgb_floats(out[k].r, out[k].g, out[k].b), sx2, sy2,
                        out[k + 1U].vz,
                        pack_rgb_floats(out[k + 1U].r, out[k + 1U].g, out[k + 1U].b), alpha,
                        allow_depth, write_depth);
                }
            }
        }
    }

    for (const Model* m : models) {
        if (m == nullptr || m->billboards().empty()) {
            continue;
        }
        for (const auto& bb : m->billboards()) {
            const auto fi = static_cast<std::size_t>(bb.face_index);
            if (fi >= static_cast<std::size_t>(m->face_count())) {
                continue;
            }
            const auto a = static_cast<std::size_t>(static_cast<std::uint16_t>(m->face_a()[fi]));
            const auto b = static_cast<std::size_t>(static_cast<std::uint16_t>(m->face_b()[fi]));
            const auto c = static_cast<std::size_t>(static_cast<std::uint16_t>(m->face_c()[fi]));
            if (a >= m->vx().size() || b >= m->vx().size() || c >= m->vx().size()) {
                continue;
            }
            const std::int32_t lx = (m->vx()[a] + m->vx()[b] + m->vx()[c]) / 3;
            const std::int32_t ly = (m->vy()[a] + m->vy()[b] + m->vy()[c]) / 3;
            const std::int32_t lz = (m->vz()[a] + m->vz()[b] + m->vz()[c]) / 3;
            std::int32_t vx_i = 0;
            std::int32_t vy_i = 0;
            std::int32_t vz_i = 0;
            mv.transform_point(lx, ly, lz, vx_i, vy_i, vz_i);
            if (vz_i <= near_z) {
                continue;
            }
            const std::int32_t div = fixed_z != -1 ? fixed_z : vz_i;
            const std::int32_t bsx =
                toolkit_->center_x() +
                static_cast<std::int32_t>(
                    (static_cast<std::int64_t>(vx_i + bb.offset_x) * toolkit_->scale_x()) / div);
            const std::int32_t bsy =
                toolkit_->center_y() +
                static_cast<std::int32_t>(
                    (static_cast<std::int64_t>(vy_i + bb.offset_y) * toolkit_->scale_y()) / div);
            const std::int32_t bw = static_cast<std::int32_t>(
                (static_cast<std::int64_t>(bb.scale_x) * bb.width * toolkit_->scale_x()) /
                (static_cast<std::int64_t>(div) << 7));
            draw_particle_billboard(bsx, bsy, bw * 2, bb.argb,
                                    static_cast<std::int16_t>(bb.texture_id));
        }
    }
}

bool RasterizerContext::hit_test_model(const Model& model, std::int32_t screen_x,
                                       std::int32_t screen_y, const Matrix& model_matrix,
                                       bool bbox_only) const noexcept {
    if (toolkit_ == nullptr || model.real_vertices() <= 0) {
        return false;
    }
    model.ensure_bounds();
    const Matrix mv = Matrix::multiply(toolkit_->camera_matrix(), model_matrix);
    const std::int32_t near_z = toolkit_->near_z();
    const auto cx = static_cast<float>(toolkit_->center_x());
    const auto cy = static_cast<float>(toolkit_->center_y());
    const auto sx = static_cast<float>(toolkit_->scale_x());
    const auto sy = static_cast<float>(toolkit_->scale_y());

    const std::int32_t xs[2]{model.min_x(), model.max_x()};
    const std::int32_t ys[2]{model.min_y(), model.max_y()};
    const std::int32_t zs[2]{model.min_z(), model.max_z()};
    bool any_front = false;
    float min_sx = 1.0e30F;
    float max_sx = -1.0e30F;
    float min_sy = 1.0e30F;
    float max_sy = -1.0e30F;

    for (std::int32_t ix = 0; ix < 2; ++ix) {
        for (std::int32_t iy = 0; iy < 2; ++iy) {
            for (std::int32_t iz = 0; iz < 2; ++iz) {
                std::int32_t vx = 0;
                std::int32_t vy = 0;
                std::int32_t vz = 0;
                mv.transform_point(xs[ix], ys[iy], zs[iz], vx, vy, vz);
                if (vz >= near_z) {
                    const float px = cx + (static_cast<float>(vx) * sx) / static_cast<float>(vz);
                    const float py = cy + (static_cast<float>(vy) * sy) / static_cast<float>(vz);
                    min_sx = std::min(min_sx, px);
                    max_sx = std::max(max_sx, px);
                    min_sy = std::min(min_sy, py);
                    max_sy = std::max(max_sy, py);
                    any_front = true;
                }
            }
        }
    }

    const auto fpx = static_cast<float>(screen_x);
    const auto fpy = static_cast<float>(screen_y);
    if (!any_front || fpx < min_sx || fpx > max_sx || fpy < min_sy || fpy > max_sy) {
        return false;
    }
    if (bbox_only) {
        return true;
    }

    const auto& mvx = model.vx();
    const auto& mvy = model.vy();
    const auto& mvz = model.vz();
    std::vector<float> psx(mvx.size(), -999999.0F);
    std::vector<float> psy(mvx.size(), -999999.0F);
    for (std::size_t i = 0U; i < mvx.size(); ++i) {
        std::int32_t vx = 0;
        std::int32_t vy = 0;
        std::int32_t vz = 0;
        mv.transform_point(mvx[i], mvy[i], mvz[i], vx, vy, vz);
        if (vz >= near_z) {
            psx[i] = cx + (static_cast<float>(vx) * sx) / static_cast<float>(vz);
            psy[i] = cy + (static_cast<float>(vy) * sy) / static_cast<float>(vz);
        }
    }

    const auto& fa = model.face_a();
    const auto& fb = model.face_b();
    const auto& fc = model.face_c();
    for (std::int32_t f = 0; f < model.face_count(); ++f) {
        const auto fi = static_cast<std::size_t>(f);
        const auto a = static_cast<std::size_t>(static_cast<std::uint16_t>(fa[fi]));
        const auto b = static_cast<std::size_t>(static_cast<std::uint16_t>(fb[fi]));
        const auto c = static_cast<std::size_t>(static_cast<std::uint16_t>(fc[fi]));
        if (a >= psx.size() || b >= psx.size() || c >= psx.size()) {
            continue;
        }
        if (psx[a] == -999999.0F || psx[b] == -999999.0F || psx[c] == -999999.0F) {
            continue;
        }
        if (point_in_triangle_2d(fpx, fpy, psx[a], psy[a], psx[b], psy[b], psx[c], psy[c])) {
            return true;
        }
    }
    return false;
}

void RasterizerContext::render_floor_tile(const Floor& floor, std::int32_t tx, std::int32_t tz) {
    if (toolkit_ == nullptr || toolkit_->active_surface() == nullptr) {
        return;
    }
    const FloorTile* ft = floor.tile(tx, tz);
    if (ft == nullptr || ft->triangles.empty()) {
        return;
    }

    const Matrix& cam = toolkit_->camera_matrix();
    const std::int32_t near_z = toolkit_->near_z();
    const auto cx = static_cast<float>(toolkit_->center_x());
    const auto cy = static_cast<float>(toolkit_->center_y());
    const auto sx = static_cast<float>(toolkit_->scale_x());
    const auto sy = static_cast<float>(toolkit_->scale_y());
    const std::int32_t base_wx = tx << floor.tile_shift();
    const std::int32_t base_wz = tz << floor.tile_shift();
    const bool underwater = toolkit_->underwater_enabled();
    const bool fog_on = toolkit_->fog_enabled();
    const std::int32_t fog_start = toolkit_->fog_start_z();
    const std::uint32_t fog_rgb = toolkit_->fog_color();

    for (const FloorTriangle& tri : ft->triangles) {
        if (!tri.has_foreground) {
            continue;
        }
        std::array<float, 3> vx{};
        std::array<float, 3> vy{};
        std::array<float, 3> vz{};
        std::array<float, 3> psx{};
        std::array<float, 3> psy{};
        std::array<std::int32_t, 3> fog{};
        std::array<std::uint32_t, 3> col{};
        bool any_behind = false;
        bool all_behind = true;

        for (std::size_t k = 0U; k < 3U; ++k) {
            const std::int32_t wx = base_wx + tri.lx[k];
            const std::int32_t wz = base_wz + tri.lz[k];
            std::int32_t wy = tri.wy[k];

            std::int32_t cx_i = 0;
            std::int32_t cy_i = 0;
            std::int32_t cz_i = 0;
            cam.transform_point(wx, wy, wz, cx_i, cy_i, cz_i);

            std::int32_t f = 0;
            if (underwater) {
                const std::int32_t delta = cz_i - fog_start;
                if (delta > 0) {
                    f = std::min(delta, 255);
                    const std::int32_t lift = (tri.water_depth[k] * f) / 255;
                    if (lift > 0) {
                        wy -= lift;
                        cam.transform_point(wx, wy, wz, cx_i, cy_i, cz_i);
                    }
                }
            } else if (fog_on) {
                const std::int32_t delta = cz_i - fog_start;
                if (delta > 0) {
                    f = std::min(delta, 255);
                }
            }

            vx[k] = static_cast<float>(cx_i);
            vy[k] = static_cast<float>(cy_i);
            vz[k] = static_cast<float>(cz_i);
            fog[k] = f;
            if (cz_i < near_z) {
                any_behind = true;
            } else {
                all_behind = false;
                psx[k] = cx + (vx[k] * sx) / vz[k];
                psy[k] = cy + (vy[k] * sy) / vz[k];
            }

            if (tri.texture_id < 0) {
                std::uint32_t c = tri.color[k];
                const std::uint8_t sh = floor.sample_dynamic_shadow(wx, wz);
                if (sh > 0U) {
                    c = shade_rgb(c, 128 - static_cast<std::int32_t>(sh));
                }
                if (f > 0) {
                    c = blend_fog(c, fog_rgb, f);
                }
                col[k] = c;
            } else {
                const std::uint8_t sh = floor.sample_dynamic_shadow(wx, wz);
                const std::int32_t l = std::max(2, static_cast<std::int32_t>(tri.color[k]) -
                                                       (static_cast<std::int32_t>(sh) >> 1));
                col[k] = static_cast<std::uint32_t>(l);
            }
        }

        if (all_behind) {
            continue;
        }
        if (!any_behind && edge_func(psx[0], psy[0], psx[1], psy[1], psx[2], psy[2]) <= 0.0F) {
            continue;
        }

        if (fog[0] >= 255 && fog[1] >= 255 && fog[2] >= 255) {
            if (!any_behind) {
                rasterize_flat_triangle(psx[0], psy[0], vz[0], psx[1], psy[1], vz[1], psx[2],
                                        psy[2], vz[2], fog_rgb, 0U, false, false);
            }
            continue;
        }

        if (tri.texture_id >= 0) {
            const TextureMaterial* tex = toolkit_->ensure_texture_pixels(tri.texture_id);
            if (tex != nullptr) {
                const float inv_scale = tri.texture_scale > 0
                                            ? (1.0F / static_cast<float>(tri.texture_scale))
                                            : (1.0F / static_cast<float>(floor.tile_size()));
                const float u0 = static_cast<float>(base_wx + tri.lx[0]) * inv_scale;
                const float v0 = static_cast<float>(base_wz + tri.lz[0]) * inv_scale;
                const float u1 = static_cast<float>(base_wx + tri.lx[1]) * inv_scale;
                const float v1 = static_cast<float>(base_wz + tri.lz[1]) * inv_scale;
                const float u2 = static_cast<float>(base_wx + tri.lx[2]) * inv_scale;
                const float v2 = static_cast<float>(base_wz + tri.lz[2]) * inv_scale;
                const std::uint32_t water_alpha =
                    (tex->effect == 4 || tex->effect == 8 || tex->effect == 9) ? 100U : 0U;

                if (!any_behind) {
                    rasterize_textured_triangle(
                        psx[0], psy[0], vz[0], u0, v0, static_cast<std::int32_t>(col[0]), psx[1],
                        psy[1], vz[1], u1, v1, static_cast<std::int32_t>(col[1]), psx[2], psy[2],
                        vz[2], u2, v2, static_cast<std::int32_t>(col[2]), *tex, water_alpha, fog[0],
                        fog[1], fog[2], false, false);
                } else {
                    ClipVertex in[3]{
                        {vx[0], vy[0], vz[0], u0, v0, 0.0F, 0.0F, 0.0F, static_cast<float>(col[0]),
                         static_cast<float>(fog[0])},
                        {vx[1], vy[1], vz[1], u1, v1, 0.0F, 0.0F, 0.0F, static_cast<float>(col[1]),
                         static_cast<float>(fog[1])},
                        {vx[2], vy[2], vz[2], u2, v2, 0.0F, 0.0F, 0.0F, static_cast<float>(col[2]),
                         static_cast<float>(fog[2])},
                    };
                    ClipVertex out[4]{};
                    const std::size_t n = clip_triangle_near(in, static_cast<float>(near_z), out);
                    for (std::size_t k = 1U; k + 1U < n; ++k) {
                        const float sx0 = cx + (out[0].vx * sx) / std::max(1.0F, out[0].vz);
                        const float sy0 = cy + (out[0].vy * sy) / std::max(1.0F, out[0].vz);
                        const float sx1 = cx + (out[k].vx * sx) / std::max(1.0F, out[k].vz);
                        const float sy1 = cy + (out[k].vy * sy) / std::max(1.0F, out[k].vz);
                        const float sx2 =
                            cx + (out[k + 1U].vx * sx) / std::max(1.0F, out[k + 1U].vz);
                        const float sy2 =
                            cy + (out[k + 1U].vy * sy) / std::max(1.0F, out[k + 1U].vz);
                        rasterize_textured_triangle(
                            sx0, sy0, out[0].vz, out[0].u, out[0].v,
                            static_cast<std::int32_t>(out[0].light), sx1, sy1, out[k].vz, out[k].u,
                            out[k].v, static_cast<std::int32_t>(out[k].light), sx2, sy2,
                            out[k + 1U].vz, out[k + 1U].u, out[k + 1U].v,
                            static_cast<std::int32_t>(out[k + 1U].light), *tex, water_alpha,
                            static_cast<std::int32_t>(out[0].fog),
                            static_cast<std::int32_t>(out[k].fog),
                            static_cast<std::int32_t>(out[k + 1U].fog), false, false);
                    }
                }
                continue;
            }
        }

        if (!any_behind) {
            rasterize_gouraud_triangle(psx[0], psy[0], vz[0], col[0], psx[1], psy[1], vz[1], col[1],
                                       psx[2], psy[2], vz[2], col[2], 0U, false, false);
        } else {
            ClipVertex in[3]{
                {vx[0], vy[0], vz[0], 0.0F, 0.0F, static_cast<float>((col[0] >> 16U) & 0xFFU),
                 static_cast<float>((col[0] >> 8U) & 0xFFU), static_cast<float>(col[0] & 0xFFU),
                 0.0F, 0.0F},
                {vx[1], vy[1], vz[1], 0.0F, 0.0F, static_cast<float>((col[1] >> 16U) & 0xFFU),
                 static_cast<float>((col[1] >> 8U) & 0xFFU), static_cast<float>(col[1] & 0xFFU),
                 0.0F, 0.0F},
                {vx[2], vy[2], vz[2], 0.0F, 0.0F, static_cast<float>((col[2] >> 16U) & 0xFFU),
                 static_cast<float>((col[2] >> 8U) & 0xFFU), static_cast<float>(col[2] & 0xFFU),
                 0.0F, 0.0F},
            };
            ClipVertex out[4]{};
            const std::size_t n = clip_triangle_near(in, static_cast<float>(near_z), out);
            for (std::size_t k = 1U; k + 1U < n; ++k) {
                const float sx0 = cx + (out[0].vx * sx) / std::max(1.0F, out[0].vz);
                const float sy0 = cy + (out[0].vy * sy) / std::max(1.0F, out[0].vz);
                const float sx1 = cx + (out[k].vx * sx) / std::max(1.0F, out[k].vz);
                const float sy1 = cy + (out[k].vy * sy) / std::max(1.0F, out[k].vz);
                const float sx2 = cx + (out[k + 1U].vx * sx) / std::max(1.0F, out[k + 1U].vz);
                const float sy2 = cy + (out[k + 1U].vy * sy) / std::max(1.0F, out[k + 1U].vz);
                rasterize_gouraud_triangle(
                    sx0, sy0, out[0].vz, pack_rgb_floats(out[0].r, out[0].g, out[0].b), sx1, sy1,
                    out[k].vz, pack_rgb_floats(out[k].r, out[k].g, out[k].b), sx2, sy2,
                    out[k + 1U].vz, pack_rgb_floats(out[k + 1U].r, out[k + 1U].g, out[k + 1U].b),
                    0U, false, false);
            }
        }
    }
}

void RasterizerContext::render_floor_minimap(const Floor& floor, std::int32_t dst_x,
                                             std::int32_t dst_y, std::int32_t tile_scale_256,
                                             std::int32_t min_x, std::int32_t min_z,
                                             std::int32_t max_x, std::int32_t max_z,
                                             std::span<const std::uint8_t> visible_grid) {
    if (toolkit_ == nullptr || toolkit_->active_surface() == nullptr) {
        return;
    }
    const std::int32_t rows = max_z - min_z;
    const std::int32_t cols = max_x - min_x;
    if (rows <= 0 || cols <= 0 || tile_scale_256 <= 0) {
        return;
    }
    const float tile_px = static_cast<float>(tile_scale_256) / 256.0F;
    const float inv_tile = tile_px / static_cast<float>(floor.tile_size());
    const float total_h = static_cast<float>(rows) * tile_px;

    for (std::int32_t tx = min_x; tx < max_x; ++tx) {
        const float px_base = static_cast<float>(dst_x) + static_cast<float>(tx - min_x) * tile_px;
        for (std::int32_t tz = min_z; tz < max_z; ++tz) {
            const std::size_t vis_idx =
                static_cast<std::size_t>(tx - min_x) * static_cast<std::size_t>(rows) +
                static_cast<std::size_t>(tz - min_z);
            if (vis_idx < visible_grid.size() && visible_grid[vis_idx] == 0U) {
                continue;
            }
            const FloorTile* ft = floor.tile(tx, tz);
            if (ft == nullptr || ft->triangles.empty()) {
                continue;
            }
            const float py_base =
                static_cast<float>(dst_y) + total_h - static_cast<float>(tz - min_z) * tile_px;
            for (const FloorTriangle& tri : ft->triangles) {
                const float x0 = px_base + static_cast<float>(tri.lx[0]) * inv_tile;
                const float y0 = py_base - static_cast<float>(tri.lz[0]) * inv_tile;
                const float x1 = px_base + static_cast<float>(tri.lx[1]) * inv_tile;
                const float y1 = py_base - static_cast<float>(tri.lz[1]) * inv_tile;
                const float x2 = px_base + static_cast<float>(tri.lx[2]) * inv_tile;
                const float y2 = py_base - static_cast<float>(tri.lz[2]) * inv_tile;
                if (edge_func(x0, y0, x1, y1, x2, y2) > 0.0F) {
                    rasterize_gouraud_triangle(x0, y0, 1.0F, tri.minimap_color[0], x1, y1, 1.0F,
                                               tri.minimap_color[1], x2, y2, 1.0F,
                                               tri.minimap_color[2], 0U, false, false);
                } else {
                    rasterize_gouraud_triangle(x0, y0, 1.0F, tri.minimap_color[0], x2, y2, 1.0F,
                                               tri.minimap_color[2], x1, y1, 1.0F,
                                               tri.minimap_color[1], 0U, false, false);
                }
            }
        }
    }
}

void RasterizerContext::render_particles(const ParticleBatch& particles) {
    if (toolkit_ == nullptr || toolkit_->active_surface() == nullptr || particles.count <= 0) {
        return;
    }
    const Matrix& cam = toolkit_->camera_matrix();
    const std::int32_t near_z = toolkit_->near_z();
    const std::int32_t far_z = toolkit_->far_z();
    for (std::int32_t i = 0; i < particles.count; ++i) {
        const auto ui = static_cast<std::size_t>(i);
        if (ui * 3U + 2U >= particles.xyz.size()) {
            break;
        }
        const std::int32_t wx = particles.xyz[ui * 3U + 0U] >> 12;
        const std::int32_t wy = particles.xyz[ui * 3U + 1U] >> 12;
        const std::int32_t wz = particles.xyz[ui * 3U + 2U] >> 12;
        std::int32_t vx = 0;
        std::int32_t vy = 0;
        std::int32_t vz = 0;
        cam.transform_point(wx, wy, wz, vx, vy, vz);
        if (vz < near_z || vz > far_z) {
            continue;
        }
        const std::int32_t psx =
            toolkit_->center_x() +
            static_cast<std::int32_t>((static_cast<std::int64_t>(vx) * toolkit_->scale_x()) / vz);
        const std::int32_t psy =
            toolkit_->center_y() +
            static_cast<std::int32_t>((static_cast<std::int64_t>(vy) * toolkit_->scale_y()) / vz);
        if (psx < toolkit_->clip_left() || psx > toolkit_->clip_right() ||
            psy < toolkit_->clip_top() || psy > toolkit_->clip_bottom()) {
            continue;
        }
        const std::int32_t diam =
            ui < particles.sizes.size() ? ((particles.sizes[ui] >> 2) / std::max(1, vz)) : 2;
        const std::uint32_t col = ui < particles.colors.size()
                                      ? static_cast<std::uint32_t>(particles.colors[ui])
                                      : 0xFFFFFFFFU;
        const std::int16_t tid =
            ui < particles.textures.size() ? particles.textures[ui] : static_cast<std::int16_t>(-1);
        draw_particle_billboard(psx, psy, diam, col, tid);
    }
}

void RasterizerContext::draw_thick_line(std::int32_t x1, std::int32_t y1, std::int32_t x2,
                                        std::int32_t y2, std::uint32_t argb, std::int32_t thickness,
                                        std::int32_t blend_mode) noexcept {
    if (toolkit_ == nullptr || toolkit_->active_surface() == nullptr) {
        return;
    }
    const float dx = static_cast<float>(x2 - x1);
    const float dy = static_cast<float>(y2 - y1);
    const float len = std::sqrt(dx * dx + dy * dy);
    if (len < 1.0e-4F) {
        return;
    }
    const float half = std::max(0.5F, static_cast<float>(thickness) * 0.5F);
    const float nx = (-dy / len) * half;
    const float ny = (dx / len) * half;

    const float ax = static_cast<float>(x1) + nx;
    const float ay = static_cast<float>(y1) + ny;
    const float bx = static_cast<float>(x1) - nx;
    const float by = static_cast<float>(y1) - ny;
    const float cx = static_cast<float>(x2) - nx;
    const float cy = static_cast<float>(y2) - ny;
    const float dxp = static_cast<float>(x2) + nx;
    const float dyp = static_cast<float>(y2) + ny;

    const std::uint32_t alpha = blend_mode == 0 ? 0U : (255U - ((argb >> 24U) & 0xFFU));
    const auto emit_tri = [&](float px0, float py0, float px1, float py1, float px2,
                              float py2) noexcept {
        if (edge_func(px0, py0, px1, py1, px2, py2) > 0.0F) {
            rasterize_flat_triangle(px0, py0, 1.0F, px1, py1, 1.0F, px2, py2, 1.0F, argb, alpha,
                                    false, false);
        } else {
            rasterize_flat_triangle(px0, py0, 1.0F, px2, py2, 1.0F, px1, py1, 1.0F, argb, alpha,
                                    false, false);
        }
    };
    emit_tri(ax, ay, bx, by, cx, cy);
    emit_tri(ax, ay, cx, cy, dxp, dyp);
}

}
