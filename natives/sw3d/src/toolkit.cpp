#include "open592/sw3d/toolkit.hpp"

#include "open592/sw3d/math.hpp"

#include <algorithm>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <utility>

namespace open592::sw3d {

namespace {

inline void write_pixel_mode(std::uint32_t* dst, std::uint32_t argb, std::int32_t mode) noexcept {
    const std::uint32_t alpha = (argb >> 24U) & 0xFFU;
    if (mode == 0 || (mode == 1 && alpha >= 255U)) {
        *dst = 0xFF000000U | (argb & 0x00FFFFFFU);
    } else if (mode == 1) {
        *dst = blend_alpha(*dst, argb, alpha);
    } else if (mode == 2) {
        *dst = blend_additive(*dst, argb);
    }
}

}

SoftwareSurface::SoftwareSurface(std::int32_t width, std::int32_t height,
                                 std::unique_ptr<SurfacePresenter> presenter)
    : presenter_(std::move(presenter)) {
    resize(width, height);
}

SoftwareSurface::~SoftwareSurface() noexcept {
    release();
}

void SoftwareSurface::resize(std::int32_t width, std::int32_t height) {
    width_ = std::max(1, width);
    height_ = std::max(1, height);
    const std::size_t count = static_cast<std::size_t>(width_) * static_cast<std::size_t>(height_);
    pixels_.assign(count, 0xFF000000U);
    depth_.assign(count, DepthCell{1.0e30F, 0U});
    depth_generation_ = 1U;
}

std::expected<void, SurfaceError> SoftwareSurface::present(const NativeSurfaceTarget& target,
                                                           std::int32_t x, std::int32_t y,
                                                           std::int32_t width,
                                                           std::int32_t height) noexcept {
    if (presenter_ == nullptr) {
        return {};
    }
    const std::int32_t x0 = std::clamp(x, 0, width_);
    const std::int32_t y0 = std::clamp(y, 0, height_);
    const std::int32_t x1 = std::clamp(x + width, 0, width_);
    const std::int32_t y1 = std::clamp(y + height, 0, height_);
    if (x1 <= x0 || y1 <= y0) {
        return {};
    }
    return presenter_->present(target, pixels_.data(), width_, height_, x0, y0, x1 - x0, y1 - y0);
}

void SoftwareSurface::release() noexcept {
    if (presenter_ != nullptr) {
        presenter_->release();
    }
}

void SoftwareSurface::reset_depth_pass() noexcept {
    ++depth_generation_;
    if (depth_generation_ == 0U) {
        std::fill(depth_.begin(), depth_.end(), DepthCell{1.0e30F, 0U});
        depth_generation_ = 1U;
    }
}

SoftwareToolkit::SoftwareToolkit(open592::logging::Logger logger)
    : logger_(std::move(logger)), camera_matrix_(std::make_shared<Matrix>()) {
    static_cast<void>(math_tables());
}

SoftwareToolkit::~SoftwareToolkit() noexcept {
    shutdown();
}

void SoftwareToolkit::set_callbacks(ToolkitCallbacks callbacks) noexcept {
    callbacks_ = std::move(callbacks);
}

void SoftwareToolkit::register_surface(SoftwareSurface* surface) {
    if (surface == nullptr) {
        return;
    }
    if (std::find(registered_surfaces_.begin(), registered_surfaces_.end(), surface) ==
        registered_surfaces_.end()) {
        registered_surfaces_.push_back(surface);
    }
}

void SoftwareToolkit::unregister_surface(SoftwareSurface* surface) noexcept {
    if (surface == nullptr) {
        return;
    }
    std::erase(registered_surfaces_, surface);
    if (active_surface_ == surface) {
        active_surface_ = nullptr;
    }
}

void SoftwareToolkit::shutdown() noexcept {
    if (active_surface_ != nullptr) {
        active_surface_->release();
    }
    for (SoftwareSurface* surface : registered_surfaces_) {
        if (surface != nullptr) {
            surface->release();
        }
    }
    registered_surfaces_.clear();
    active_surface_ = nullptr;
    active_heap_ = nullptr;
    std::scoped_lock lock{texture_mutex_};
    textures_.clear();
}

void SoftwareToolkit::bind_surface(SoftwareSurface* surface) noexcept {
    active_surface_ = surface;
    if (surface != nullptr) {
        width_ = surface->width();
        height_ = surface->height();
    } else {
        width_ = 0;
        height_ = 0;
    }
    reset_clip_rect();
}

void SoftwareToolkit::set_camera_matrix(std::shared_ptr<Matrix> matrix) noexcept {
    if (matrix != nullptr) {
        camera_matrix_ = std::move(matrix);
    } else {
        camera_matrix_ = std::make_shared<Matrix>();
    }
}

const Matrix& SoftwareToolkit::camera_matrix() const noexcept {
    return *camera_matrix_;
}

void SoftwareToolkit::set_projection(std::int32_t cx, std::int32_t cy, std::int32_t sx,
                                     std::int32_t sy) noexcept {
    center_x_ = cx;
    center_y_ = cy;
    scale_x_ = sx;
    scale_y_ = sy;
}

void SoftwareToolkit::set_clip_rect(std::int32_t left, std::int32_t top, std::int32_t right,
                                    std::int32_t bottom) noexcept {
    clip_left_ = std::clamp(left, 0, width_);
    clip_top_ = std::clamp(top, 0, height_);
    clip_right_ = std::clamp(right, clip_left_, width_);
    clip_bottom_ = std::clamp(bottom, clip_top_, height_);
}

void SoftwareToolkit::intersect_clip_rect(std::int32_t left, std::int32_t top, std::int32_t right,
                                          std::int32_t bottom) noexcept {
    clip_left_ = std::max(clip_left_, left);
    clip_top_ = std::max(clip_top_, top);
    clip_right_ = std::min(clip_right_, right);
    clip_bottom_ = std::min(clip_bottom_, bottom);
    if (clip_right_ < clip_left_) {
        clip_right_ = clip_left_;
    }
    if (clip_bottom_ < clip_top_) {
        clip_bottom_ = clip_top_;
    }
}

void SoftwareToolkit::reset_clip_rect() noexcept {
    clip_left_ = 0;
    clip_top_ = 0;
    clip_right_ = width_;
    clip_bottom_ = height_;
}

void SoftwareToolkit::get_clip_rect(std::int32_t out[4]) const noexcept {
    out[0] = clip_left_;
    out[1] = clip_top_;
    out[2] = clip_right_;
    out[3] = clip_bottom_;
}

void SoftwareToolkit::set_clip_planes(std::int32_t near_z, std::int32_t far_z) noexcept {
    near_z_ = std::max(1, near_z);
    far_z_ = std::max(near_z_ + 1, far_z);
    fog_start_z_ = far_z_ - fog_depth_;
    recompute_horizon();
}

void SoftwareToolkit::set_depth_curve(float l_param, float bb_param) noexcept {
    depth_curve_l_ = l_param;
    depth_curve_bb_ = bb_param;
    recompute_horizon();
}

void SoftwareToolkit::recompute_horizon() noexcept {
    if (depth_curve_bb_ != 0.0F && far_z_ > near_z_) {
        const auto f = static_cast<float>(far_z_);
        const auto n = static_cast<float>(near_z_);
        const float c = -(2.0F * n * f) / (f - n);
        const float r = depth_curve_l_ / (depth_curve_bb_ + depth_curve_l_);
        const float r2 = r * r;
        const float q = -c * (1.0F - r) * (1.0F - r) / depth_curve_bb_;
        const float denom = (f + n) / (f - n) - q;
        if (std::fabs(denom) > 1.0e-5F) {
            effective_far_z_ = static_cast<std::int32_t>(0.5F + (f - c * r2) / denom);
            return;
        }
    }
    effective_far_z_ = far_z_;
}

void SoftwareToolkit::set_ambient(float ambient) noexcept {
    ambient_fixed_ = static_cast<std::int32_t>(ambient * 65535.0F);
}

void SoftwareToolkit::set_sun(std::int32_t, float diffuse, float back_diffuse, float dx, float dy,
                              float dz) noexcept {
    sun_diffuse_fixed_ = static_cast<std::int32_t>(diffuse * 65535.0F);
    sun_back_diffuse_fixed_ = static_cast<std::int32_t>(back_diffuse * 65535.0F);
    const float len = std::sqrt(dx * dx + dy * dy + dz * dz);
    if (len > 1.0e-6F) {
        sun_dx_fixed_ = static_cast<std::int32_t>((dx * 65535.0F) / len);
        sun_dy_fixed_ = static_cast<std::int32_t>((dy * 65535.0F) / len);
        sun_dz_fixed_ = static_cast<std::int32_t>((dz * 65535.0F) / len);
    }
}

void SoftwareToolkit::set_point_lights(std::int32_t count, std::span<const std::int32_t> packed5,
                                       std::span<const float> intensities) {
    point_lights_.clear();
    if (count <= 0) {
        return;
    }
    const auto safe_count = std::min<std::size_t>(
        {static_cast<std::size_t>(count), packed5.size() / 5U, intensities.size()});
    point_lights_.reserve(safe_count);
    for (std::size_t i = 0U; i < safe_count; ++i) {
        ActivePointLight light{};
        light.x = packed5[i * 5U + 0U];
        light.y = packed5[i * 5U + 1U];
        light.z = packed5[i * 5U + 2U];
        light.radius = std::max(1, packed5[i * 5U + 3U]);
        light.color = static_cast<std::uint32_t>(packed5[i * 5U + 4U]) & 0x00FFFFFFU;
        light.intensity = intensities[i];
        point_lights_.push_back(light);
    }
}

void SoftwareToolkit::set_fog(std::int32_t color, std::int32_t depth, std::int32_t) noexcept {
    std::uint32_t r = (static_cast<std::uint32_t>(color) >> 16U) & 0xFFU;
    std::uint32_t g = (static_cast<std::uint32_t>(color) >> 8U) & 0xFFU;
    std::uint32_t b = static_cast<std::uint32_t>(color) & 0xFFU;
    r = std::max<std::uint32_t>(r, 2U);
    g = std::max<std::uint32_t>(g, 2U);
    b = std::max<std::uint32_t>(b, 2U);
    fog_color_ = (r << 16U) | (g << 8U) | b;
    if (depth < 0) {
        fog_enabled_ = false;
    } else {
        fog_enabled_ = true;
        fog_depth_ = std::max(1, depth);
        fog_start_z_ = far_z_ - fog_depth_;
    }
}

void SoftwareToolkit::begin_underwater(std::int32_t water_y, std::int32_t color, std::int32_t depth,
                                       std::int32_t) noexcept {
    saved_fog_color_ = fog_color_;
    underwater_y_ = water_y;
    fog_color_ = static_cast<std::uint32_t>(color) & 0x00FFFFFFU;
    underwater_depth_ = depth;
    underwater_enabled_ = true;
}

void SoftwareToolkit::update_underwater(std::int32_t water_y, std::int32_t color,
                                        std::int32_t depth, std::int32_t) noexcept {
    underwater_y_ = water_y;
    fog_color_ = static_cast<std::uint32_t>(color) & 0x00FFFFFFU;
    underwater_depth_ = depth;
}

void SoftwareToolkit::end_underwater() noexcept {
    fog_color_ = saved_fog_color_;
    underwater_enabled_ = false;
}

void SoftwareToolkit::advance_texture_clock(std::int32_t tick_ms) noexcept {
    const std::int32_t delta = tick_ms - last_texture_tick_;
    last_texture_tick_ = tick_ms;
    if (delta <= 0) {
        return;
    }
    std::scoped_lock lock{texture_mutex_};
    for (auto& [id, mat] : textures_) {
        if (mat.u_speed != 0) {
            mat.u_offset =
                (mat.u_offset + (static_cast<std::int32_t>(mat.u_speed) * delta * 50) / 1000) & 127;
        }
        if (mat.v_speed != 0) {
            mat.v_offset =
                (mat.v_offset + (static_cast<std::int32_t>(mat.v_speed) * delta * 50) / 1000) & 127;
        }
    }
}

void SoftwareToolkit::upload_texture_meta(std::int16_t id, bool opaque, bool skip_texture,
                                          std::int8_t u_speed, std::int8_t v_speed,
                                          std::int8_t effect, std::int32_t avg_hsl) {
    std::scoped_lock lock{texture_mutex_};
    TextureMaterial& mat = textures_[id];
    mat.id = id;
    mat.opaque = opaque;
    mat.skip_texture = skip_texture;
    mat.u_speed = u_speed;
    mat.v_speed = v_speed;
    mat.effect = effect;
    mat.avg_hsl = static_cast<std::uint16_t>(avg_hsl & 0xFFFF);
    mat.avg_rgb = hsl_to_argb(mat.avg_hsl);
    mat.has_meta = true;
}

void SoftwareToolkit::upload_texture_pixels(std::int16_t id, bool opaque, bool skip_texture,
                                            std::int8_t u_speed, std::int8_t v_speed,
                                            std::int8_t effect, std::int32_t avg_hsl,
                                            std::span<const std::int32_t> pixels) {
    std::scoped_lock lock{texture_mutex_};
    TextureMaterial& mat = textures_[id];
    mat.id = id;
    mat.opaque = opaque;
    mat.skip_texture = skip_texture;
    mat.u_speed = u_speed;
    mat.v_speed = v_speed;
    mat.effect = effect;
    mat.avg_hsl = static_cast<std::uint16_t>(avg_hsl & 0xFFFF);
    mat.avg_rgb = hsl_to_argb(mat.avg_hsl);
    mat.has_meta = true;
    if (!pixels.empty()) {
        mat.texels.resize(16384U, 0U);
        const std::size_t copy_count = std::min<std::size_t>(16384U, pixels.size());
        for (std::size_t i = 0U; i < copy_count; ++i) {
            mat.texels[i] = static_cast<std::uint32_t>(pixels[i]);
        }
        mat.has_pixels = true;
    }
}

const TextureMaterial* SoftwareToolkit::ensure_texture_meta(std::int16_t id) {
    if (id < 0) {
        return nullptr;
    }
    {
        std::scoped_lock lock{texture_mutex_};
        const auto it = textures_.find(id);
        if (it != textures_.end() && it->second.has_meta) {
            return &it->second;
        }
    }
    if (callbacks_.request_texture_meta) {
        static_cast<void>(callbacks_.request_texture_meta(id));
    }
    std::scoped_lock lock{texture_mutex_};
    const auto it = textures_.find(id);
    return it != textures_.end() && it->second.has_meta ? &it->second : nullptr;
}

const TextureMaterial* SoftwareToolkit::ensure_texture_pixels(std::int16_t id) {
    if (id < 0) {
        return nullptr;
    }
    {
        std::scoped_lock lock{texture_mutex_};
        const auto it = textures_.find(id);
        if (it != textures_.end() && it->second.has_pixels) {
            return &it->second;
        }
    }
    if (callbacks_.request_texture_pixels) {
        static_cast<void>(callbacks_.request_texture_pixels(id));
    }
    std::scoped_lock lock{texture_mutex_};
    const auto it = textures_.find(id);
    if (it != textures_.end() && it->second.has_pixels) {
        return &it->second;
    }
    return it != textures_.end() && it->second.has_meta ? &it->second : nullptr;
}

void SoftwareToolkit::clear(std::uint32_t argb) noexcept {
    if (active_surface_ == nullptr) {
        return;
    }
    /* open592-lint-ignore(doc-comments-only): Fixed mode uses dirty-rectangle UI rendering and
     * sets the clip rectangle to the 3D viewport before calling clear(), so pixels outside the
     * active clip rectangle (static frame borders, chatbox, inventory, and orbs) must be preserved.
     */
    const std::int32_t fb_w = active_surface_->width();
    const std::int32_t fb_h = active_surface_->height();
    const std::int32_t x0 = std::clamp(clip_left_, 0, fb_w);
    const std::int32_t y0 = std::clamp(clip_top_, 0, fb_h);
    const std::int32_t x1 = std::clamp(clip_right_, x0, fb_w);
    const std::int32_t y1 = std::clamp(clip_bottom_, y0, fb_h);
    const std::uint32_t px = 0xFF000000U | (argb & 0x00FFFFFFU);
    if (x0 == 0 && y0 == 0 && x1 == fb_w && y1 == fb_h) {
        const std::size_t count = static_cast<std::size_t>(fb_w) * static_cast<std::size_t>(fb_h);
        std::fill_n(active_surface_->pixels(), count, px);
    } else if (x1 > x0 && y1 > y0) {
        std::uint32_t* fb = active_surface_->pixels();
        const auto row_w = static_cast<std::size_t>(x1 - x0);
        for (std::int32_t y = y0; y < y1; ++y) {
            std::fill_n(fb + static_cast<std::size_t>(y) * static_cast<std::size_t>(fb_w) + x0,
                        row_w, px);
        }
    }
    active_surface_->reset_depth_pass();
}

void SoftwareToolkit::fill_rect(std::int32_t x, std::int32_t y, std::int32_t w, std::int32_t h,
                                std::uint32_t argb, std::int32_t blend_mode) noexcept {
    if (active_surface_ == nullptr) {
        return;
    }
    if (x < clip_left_) {
        w -= clip_left_ - x;
        x = clip_left_;
    }
    if (y < clip_top_) {
        h -= clip_top_ - y;
        y = clip_top_;
    }
    if (x + w > clip_right_) {
        w = clip_right_ - x;
    }
    if (y + h > clip_bottom_) {
        h = clip_bottom_ - y;
    }
    if (w <= 0 || h <= 0) {
        return;
    }

    std::uint32_t* fb = active_surface_->pixels();
    const std::int32_t fb_w = active_surface_->width();
    const std::uint32_t alpha = (argb >> 24U) & 0xFFU;
    const std::uint32_t opaque_px = 0xFF000000U | (argb & 0x00FFFFFFU);

    for (std::int32_t row = 0; row < h; ++row) {
        std::uint32_t* dst =
            fb + static_cast<std::size_t>(y + row) * static_cast<std::size_t>(fb_w) + x;
        if (blend_mode == 0 || (blend_mode == 1 && alpha >= 255U)) {
            std::fill_n(dst, static_cast<std::size_t>(w), opaque_px);
        } else {
            for (std::int32_t col = 0; col < w; ++col) {
                write_pixel_mode(dst + col, argb, blend_mode);
            }
        }
    }
}

void SoftwareToolkit::draw_hline(std::int32_t x, std::int32_t y, std::int32_t length,
                                 std::uint32_t argb, std::int32_t blend_mode) noexcept {
    if (active_surface_ == nullptr || y < clip_top_ || y >= clip_bottom_) {
        return;
    }
    if (x < clip_left_) {
        length -= clip_left_ - x;
        x = clip_left_;
    }
    if (x + length > clip_right_) {
        length = clip_right_ - x;
    }
    if (length <= 0) {
        return;
    }
    std::uint32_t* dst =
        active_surface_->pixels() +
        static_cast<std::size_t>(y) * static_cast<std::size_t>(active_surface_->width()) + x;
    for (std::int32_t i = 0; i < length; ++i) {
        write_pixel_mode(dst + i, argb, blend_mode);
    }
}

void SoftwareToolkit::draw_vline(std::int32_t x, std::int32_t y, std::int32_t length,
                                 std::uint32_t argb, std::int32_t blend_mode) noexcept {
    if (active_surface_ == nullptr || x < clip_left_ || x >= clip_right_) {
        return;
    }
    if (y < clip_top_) {
        length -= clip_top_ - y;
        y = clip_top_;
    }
    if (y + length > clip_bottom_) {
        length = clip_bottom_ - y;
    }
    if (length <= 0) {
        return;
    }
    std::uint32_t* fb = active_surface_->pixels();
    const std::int32_t fb_w = active_surface_->width();
    for (std::int32_t i = 0; i < length; ++i) {
        write_pixel_mode(fb + static_cast<std::size_t>(y + i) * static_cast<std::size_t>(fb_w) + x,
                         argb, blend_mode);
    }
}

void SoftwareToolkit::draw_line(std::int32_t x1, std::int32_t y1, std::int32_t x2, std::int32_t y2,
                                std::uint32_t argb, std::int32_t blend_mode) noexcept {
    if (active_surface_ == nullptr) {
        return;
    }
    std::int32_t dx = x2 - x1;
    std::int32_t dy = y2 - y1;
    if (dy == 0) {
        if (dx >= 0) {
            draw_hline(x1, y1, dx + 1, argb, blend_mode);
        } else {
            draw_hline(x1 + dx, y1, -dx + 1, argb, blend_mode);
        }
        return;
    }
    if (dx == 0) {
        if (dy >= 0) {
            draw_vline(x1, y1, dy + 1, argb, blend_mode);
        } else {
            draw_vline(x1, y1 + dy, -dy + 1, argb, blend_mode);
        }
        return;
    }

    if (dx + dy < 0) {
        x1 += dx;
        dx = -dx;
        y1 += dy;
        dy = -dy;
    }

    std::uint32_t* fb = active_surface_->pixels();
    const std::int32_t fb_w = active_surface_->width();

    if (dx > dy) {
        std::int64_t y_fp = (static_cast<std::int64_t>(y1) << 16) + 32768;
        const auto step = static_cast<std::int64_t>(std::floor(
            static_cast<double>(static_cast<std::int64_t>(dy) << 16) / static_cast<double>(dx) +
            0.5));
        std::int32_t x_end = x1 + dx;
        if (x1 < clip_left_) {
            y_fp += step * static_cast<std::int64_t>(clip_left_ - x1);
            x1 = clip_left_;
        }
        if (x_end >= clip_right_) {
            x_end = clip_right_ - 1;
        }
        for (std::int32_t x = x1; x <= x_end; ++x) {
            const auto py = static_cast<std::int32_t>(y_fp >> 16);
            if (py >= clip_top_ && py < clip_bottom_) {
                write_pixel_mode(
                    fb + static_cast<std::size_t>(py) * static_cast<std::size_t>(fb_w) + x, argb,
                    blend_mode);
            }
            y_fp += step;
        }
    } else {
        std::int64_t x_fp = (static_cast<std::int64_t>(x1) << 16) + 32768;
        const auto step = static_cast<std::int64_t>(std::floor(
            static_cast<double>(static_cast<std::int64_t>(dx) << 16) / static_cast<double>(dy) +
            0.5));
        std::int32_t y_end = y1 + dy;
        if (y1 < clip_top_) {
            x_fp += step * static_cast<std::int64_t>(clip_top_ - y1);
            y1 = clip_top_;
        }
        if (y_end >= clip_bottom_) {
            y_end = clip_bottom_ - 1;
        }
        for (std::int32_t y = y1; y <= y_end; ++y) {
            const auto px = static_cast<std::int32_t>(x_fp >> 16);
            if (px >= clip_left_ && px < clip_right_) {
                write_pixel_mode(fb + static_cast<std::size_t>(y) * static_cast<std::size_t>(fb_w) +
                                     px,
                                 argb, blend_mode);
            }
            x_fp += step;
        }
    }
}

void SoftwareToolkit::draw_line_masked(std::int32_t x1, std::int32_t y1, std::int32_t x2,
                                       std::int32_t y2, std::uint32_t argb, std::int32_t blend_mode,
                                       const ClipMask* mask, std::int32_t mask_x,
                                       std::int32_t mask_y) noexcept {
    if (mask == nullptr) {
        draw_line(x1, y1, x2, y2, argb, blend_mode);
        return;
    }
    if (active_surface_ == nullptr) {
        return;
    }

    const auto offsets = mask->row_offsets();
    const auto widths = mask->row_widths();
    const std::int32_t min_y = std::max(clip_top_, mask_y);
    const std::int32_t max_y = std::min(clip_bottom_, mask_y + mask->height());
    if (min_y >= max_y) {
        return;
    }

    std::int32_t dx = x2 - x1;
    std::int32_t dy = y2 - y1;
    if (dx == 0 && dy == 0) {
        if (y1 >= min_y && y1 < max_y && x1 >= clip_left_ && x1 < clip_right_) {
            const auto mr = static_cast<std::size_t>(y1 - mask_y);
            const std::int32_t sx = mask_x + offsets[mr];
            if (x1 >= sx && x1 < sx + widths[mr]) {
                write_pixel_mode(active_surface_->pixels() +
                                     static_cast<std::size_t>(y1) *
                                         static_cast<std::size_t>(active_surface_->width()) +
                                     x1,
                                 argb, blend_mode);
            }
        }
        return;
    }
    if (dx + dy < 0) {
        x1 += dx;
        dx = -dx;
        y1 += dy;
        dy = -dy;
    }

    std::uint32_t* fb = active_surface_->pixels();
    const std::int32_t fb_w = active_surface_->width();

    if (dx > dy) {
        std::int64_t y_fp = (static_cast<std::int64_t>(y1) << 16) + 32768;
        const auto step = static_cast<std::int64_t>(std::floor(
            static_cast<double>(static_cast<std::int64_t>(dy) << 16) / static_cast<double>(dx) +
            0.5));
        std::int32_t x_end = x1 + dx;
        if (x1 < clip_left_) {
            y_fp += step * static_cast<std::int64_t>(clip_left_ - x1);
            x1 = clip_left_;
        }
        if (x_end >= clip_right_) {
            x_end = clip_right_ - 1;
        }
        for (std::int32_t x = x1; x <= x_end; ++x) {
            const auto py = static_cast<std::int32_t>(y_fp >> 16);
            if (py >= min_y && py < max_y) {
                const auto mr = static_cast<std::size_t>(py - mask_y);
                const std::int32_t sx = mask_x + offsets[mr];
                if (x >= sx && x < sx + widths[mr]) {
                    write_pixel_mode(
                        fb + static_cast<std::size_t>(py) * static_cast<std::size_t>(fb_w) + x,
                        argb, blend_mode);
                }
            }
            y_fp += step;
        }
    } else {
        std::int64_t x_fp = (static_cast<std::int64_t>(x1) << 16) + 32768;
        const auto step = static_cast<std::int64_t>(std::floor(
            static_cast<double>(static_cast<std::int64_t>(dx) << 16) / static_cast<double>(dy) +
            0.5));
        std::int32_t y_end = y1 + dy;
        if (y1 < min_y) {
            x_fp += step * static_cast<std::int64_t>(min_y - y1);
            y1 = min_y;
        }
        if (y_end >= max_y) {
            y_end = max_y - 1;
        }
        for (std::int32_t y = y1; y <= y_end; ++y) {
            const auto px = static_cast<std::int32_t>(x_fp >> 16);
            const auto mr = static_cast<std::size_t>(y - mask_y);
            const std::int32_t sx = mask_x + offsets[mr];
            if (px >= clip_left_ && px < clip_right_ && px >= sx && px < sx + widths[mr]) {
                write_pixel_mode(fb + static_cast<std::size_t>(y) * static_cast<std::size_t>(fb_w) +
                                     px,
                                 argb, blend_mode);
            }
            x_fp += step;
        }
    }
}

void SoftwareToolkit::fill_circle(std::int32_t cx, std::int32_t cy, std::int32_t radius,
                                  std::uint32_t argb, std::int32_t blend_mode) noexcept {
    if (active_surface_ == nullptr) {
        return;
    }
    if (radius < 0) {
        radius = -radius;
    }
    const std::int32_t y_min = std::max(clip_top_, cy - radius);
    const std::int32_t y_max = std::min(clip_bottom_ - 1, cy + radius);
    if (y_min > y_max) {
        return;
    }

    const std::int64_t r2 = static_cast<std::int64_t>(radius) * radius;
    std::uint32_t* fb = active_surface_->pixels();
    const std::int32_t fb_w = active_surface_->width();

    for (std::int32_t y = y_min; y <= y_max; ++y) {
        const std::int64_t dy = static_cast<std::int64_t>(y) - cy;
        const std::int64_t rem = r2 - dy * dy;
        if (rem < 0) {
            continue;
        }
        const auto half_w = static_cast<std::int32_t>(std::sqrt(static_cast<double>(rem)));
        const std::int32_t x0 = std::max(clip_left_, cx - half_w);
        const std::int32_t x1 = std::min(clip_right_ - 1, cx + half_w);
        if (x0 > x1) {
            continue;
        }
        std::uint32_t* dst = fb + static_cast<std::size_t>(y) * static_cast<std::size_t>(fb_w) + x0;
        for (std::int32_t x = x0; x <= x1; ++x) {
            write_pixel_mode(dst + (x - x0), argb, blend_mode);
        }
    }
}

void SoftwareToolkit::fill_mask(std::uint32_t argb, const ClipMask* mask, std::int32_t mask_x,
                                std::int32_t mask_y) noexcept {
    if (active_surface_ == nullptr || mask == nullptr) {
        return;
    }
    const auto offsets = mask->row_offsets();
    const auto widths = mask->row_widths();
    const std::int32_t y_start = std::max(clip_top_, mask_y);
    const std::int32_t y_end = std::min(clip_bottom_, mask_y + mask->height());
    if (y_start >= y_end) {
        return;
    }
    const std::uint32_t opaque_px = 0xFF000000U | (argb & 0x00FFFFFFU);
    std::uint32_t* fb = active_surface_->pixels();
    const std::int32_t fb_w = active_surface_->width();

    for (std::int32_t y = y_start; y < y_end; ++y) {
        const auto mr = static_cast<std::size_t>(y - mask_y);
        const std::int32_t x0 = std::max(clip_left_, mask_x + offsets[mr]);
        const std::int32_t x1 = std::min(clip_right_, mask_x + offsets[mr] + widths[mr]);
        if (x0 < x1) {
            std::fill_n(fb + static_cast<std::size_t>(y) * static_cast<std::size_t>(fb_w) + x0,
                        static_cast<std::size_t>(x1 - x0), opaque_px);
        }
    }
}

void SoftwareToolkit::draw_bitmap_rect(std::int32_t x, std::int32_t y, std::int32_t w,
                                       std::int32_t h, std::uint32_t color0, std::uint32_t color1,
                                       std::span<const std::int8_t> mask_bytes,
                                       std::int32_t mask_width, std::int32_t blend_mode) noexcept {
    if (active_surface_ == nullptr || w <= 0 || h <= 0 || mask_width <= 0 || mask_bytes.empty()) {
        return;
    }
    const auto mask_height =
        static_cast<std::int32_t>(mask_bytes.size() / static_cast<std::size_t>(mask_width));
    if (mask_height <= 0) {
        return;
    }

    const std::int64_t step_x = (static_cast<std::int64_t>(mask_width) << 16) / w;
    const std::int64_t step_y = (static_cast<std::int64_t>(mask_height) << 16) / h;
    std::int64_t u_start = 0;
    std::int64_t v_start = 0;

    if (y < clip_top_) {
        const std::int32_t delta = clip_top_ - y;
        h -= delta;
        v_start += static_cast<std::int64_t>(delta) * step_y;
        y = clip_top_;
    }
    if (y + h > clip_bottom_) {
        h = clip_bottom_ - y;
    }
    if (x < clip_left_) {
        const std::int32_t delta = clip_left_ - x;
        w -= delta;
        u_start += static_cast<std::int64_t>(delta) * step_x;
        x = clip_left_;
    }
    if (x + w > clip_right_) {
        w = clip_right_ - x;
    }
    if (w <= 0 || h <= 0) {
        return;
    }

    std::uint32_t* fb = active_surface_->pixels();
    const std::int32_t fb_w = active_surface_->width();
    std::int64_t v = v_start;

    for (std::int32_t row = 0; row < h; ++row) {
        const std::int32_t sy = std::clamp(static_cast<std::int32_t>(v >> 16), 0, mask_height - 1);
        v += step_y;
        const std::size_t mask_row =
            static_cast<std::size_t>(sy) * static_cast<std::size_t>(mask_width);
        std::uint32_t* dst =
            fb + static_cast<std::size_t>(y + row) * static_cast<std::size_t>(fb_w) + x;
        std::int64_t u = u_start;
        for (std::int32_t col = 0; col < w; ++col) {
            const std::int32_t sx =
                std::clamp(static_cast<std::int32_t>(u >> 16), 0, mask_width - 1);
            u += step_x;
            const std::uint32_t chosen =
                mask_bytes[mask_row + static_cast<std::size_t>(sx)] != 0 ? color1 : color0;
            if (blend_mode == 2 && chosen == 0U) {
                continue;
            }
            write_pixel_mode(dst + col, chosen, blend_mode);
        }
    }
}

std::vector<std::int32_t> SoftwareToolkit::read_pixels(std::int32_t x, std::int32_t y,
                                                       std::int32_t w, std::int32_t h) const {
    if (w <= 0 || h <= 0) {
        return {};
    }
    std::vector<std::int32_t> out(static_cast<std::size_t>(w) * static_cast<std::size_t>(h), 0);
    if (active_surface_ == nullptr) {
        return out;
    }
    const std::uint32_t* fb = active_surface_->pixels();
    const std::int32_t fb_w = active_surface_->width();
    const std::int32_t fb_h = active_surface_->height();
    for (std::int32_t row = 0; row < h; ++row) {
        const std::int32_t sy = y + row;
        if (sy < 0 || sy >= fb_h) {
            continue;
        }
        for (std::int32_t col = 0; col < w; ++col) {
            const std::int32_t sx = x + col;
            if (sx < 0 || sx >= fb_w) {
                continue;
            }
            out[static_cast<std::size_t>(row) * static_cast<std::size_t>(w) +
                static_cast<std::size_t>(col)] =
                static_cast<std::int32_t>(
                    fb[static_cast<std::size_t>(sy) * static_cast<std::size_t>(fb_w) +
                       static_cast<std::size_t>(sx)]);
        }
    }
    return out;
}

void SoftwareToolkit::project_point(std::int32_t wx, std::int32_t wy, std::int32_t wz,
                                    std::int32_t out3[3]) const noexcept {
    std::int32_t vx = 0;
    std::int32_t vy = 0;
    std::int32_t vz = 0;
    camera_matrix_->transform_point(wx, wy, wz, vx, vy, vz);
    if (vz >= near_z_ && vz <= far_z_) {
        const std::int32_t px =
            static_cast<std::int32_t>((static_cast<std::int64_t>(scale_x_) * vx) / vz);
        const std::int32_t py =
            static_cast<std::int32_t>((static_cast<std::int64_t>(scale_y_) * vy) / vz);
        const std::int32_t min_x = clip_left_ - center_x_;
        const std::int32_t max_x = clip_right_ - center_x_;
        const std::int32_t min_y = clip_top_ - center_y_;
        const std::int32_t max_y = clip_bottom_ - center_y_;
        if (px >= min_x && px <= max_x && py >= min_y && py <= max_y) {
            out3[0] = px - min_x;
            out3[1] = py - min_y;
            out3[2] = vz;
            return;
        }
    }
    out3[0] = -1;
    out3[1] = -1;
    out3[2] = -1;
}

bool SoftwareToolkit::is_segment_visible(std::int32_t x1, std::int32_t y1, std::int32_t z1,
                                         std::int32_t x2, std::int32_t y2,
                                         std::int32_t z2) const noexcept {
    std::int32_t vx1 = 0;
    std::int32_t vy1 = 0;
    std::int32_t vz1 = 0;
    std::int32_t vx2 = 0;
    std::int32_t vy2 = 0;
    std::int32_t vz2 = 0;
    camera_matrix_->transform_point(x1, y1, z1, vx1, vy1, vz1);
    camera_matrix_->transform_point(x2, y2, z2, vx2, vy2, vz2);
    if (vz1 < 1) {
        vz1 = 1;
    }
    if (vz2 < 1) {
        vz2 = 1;
    }
    if ((vz1 >= near_z_ || vz2 >= near_z_) && (vz1 <= far_z_ || vz2 <= far_z_)) {
        const std::int32_t px1 =
            static_cast<std::int32_t>((static_cast<std::int64_t>(scale_x_) * vx1) / vz1);
        const std::int32_t px2 =
            static_cast<std::int32_t>((static_cast<std::int64_t>(scale_x_) * vx2) / vz2);
        const std::int32_t min_x = clip_left_ - center_x_;
        const std::int32_t max_x = clip_right_ - center_x_;
        if ((px1 >= min_x || px2 >= min_x) && (px1 <= max_x || px2 <= max_x)) {
            const std::int32_t py1 =
                static_cast<std::int32_t>((static_cast<std::int64_t>(scale_y_) * vy1) / vz1);
            const std::int32_t py2 =
                static_cast<std::int32_t>((static_cast<std::int64_t>(scale_y_) * vy2) / vz2);
            const std::int32_t min_y = clip_top_ - center_y_;
            const std::int32_t max_y = clip_bottom_ - center_y_;
            return (py1 >= min_y || py2 >= min_y) && (py1 <= max_y || py2 <= max_y);
        }
    }
    return false;
}

}
