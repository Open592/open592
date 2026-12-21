#include "open592/sw3d/sprite.hpp"

#include "open592/sw3d/math.hpp"
#include "open592/sw3d/toolkit.hpp"

#include <algorithm>
#include <cmath>
#include <cstddef>
#include <cstdint>

namespace open592::sw3d {

Sprite::Sprite(SoftwareToolkit* toolkit, SpriteFormat format,
               std::span<const std::int32_t> src_pixels, std::int32_t offset,
               std::int32_t scan_stride, std::int32_t width, std::int32_t height)
    : toolkit_(toolkit), format_(format), width_(std::max(0, width)), height_(std::max(0, height)) {
    const std::size_t count = static_cast<std::size_t>(width_) * static_cast<std::size_t>(height_);
    pixels_.assign(count, 0U);
    if (width_ <= 0 || height_ <= 0 || scan_stride <= 0) {
        return;
    }
    for (std::int32_t y = 0; y < height_; ++y) {
        const std::int64_t src_row =
            static_cast<std::int64_t>(offset) + static_cast<std::int64_t>(y) * scan_stride;
        if (src_row < 0) {
            continue;
        }
        const std::size_t dst_row = static_cast<std::size_t>(y) * static_cast<std::size_t>(width_);
        for (std::int32_t x = 0; x < width_; ++x) {
            const auto src_idx = static_cast<std::size_t>(src_row + x);
            if (src_idx < src_pixels.size()) {
                pixels_[dst_row + static_cast<std::size_t>(x)] =
                    static_cast<std::uint32_t>(src_pixels[src_idx]);
            }
        }
    }
}

Sprite::Sprite(SoftwareToolkit* toolkit, std::span<const std::int32_t> palette,
               std::span<const std::int8_t> indices, std::int32_t offset, std::int32_t scan_stride,
               std::int32_t width, std::int32_t height)
    : toolkit_(toolkit), format_(SpriteFormat::Paletted), width_(std::max(0, width)),
      height_(std::max(0, height)) {
    palette_.resize(std::max<std::size_t>(256U, palette.size()), 0U);
    for (std::size_t i = 0U; i < palette.size(); ++i) {
        palette_[i] = static_cast<std::uint32_t>(palette[i]);
    }
    const std::size_t count = static_cast<std::size_t>(width_) * static_cast<std::size_t>(height_);
    indices_.assign(count, 0U);
    if (width_ <= 0 || height_ <= 0 || scan_stride <= 0) {
        return;
    }
    for (std::int32_t y = 0; y < height_; ++y) {
        const std::int64_t src_row =
            static_cast<std::int64_t>(offset) + static_cast<std::int64_t>(y) * scan_stride;
        if (src_row < 0) {
            continue;
        }
        const std::size_t dst_row = static_cast<std::size_t>(y) * static_cast<std::size_t>(width_);
        for (std::int32_t x = 0; x < width_; ++x) {
            const auto src_idx = static_cast<std::size_t>(src_row + x);
            if (src_idx < indices.size()) {
                indices_[dst_row + static_cast<std::size_t>(x)] =
                    static_cast<std::uint8_t>(indices[src_idx]);
            }
        }
    }
}

Sprite::Sprite(SoftwareToolkit* toolkit, SpriteFormat format, std::int32_t src_x,
               std::int32_t src_y, std::int32_t width, std::int32_t height)
    : toolkit_(toolkit), format_(format), width_(std::max(0, width)), height_(std::max(0, height)) {
    const std::size_t count = static_cast<std::size_t>(width_) * static_cast<std::size_t>(height_);
    pixels_.assign(count, 0U);
    copy_from_framebuffer(0, 0, width_, height_, src_x, src_y);
}

void Sprite::set_padding(std::int32_t left, std::int32_t top, std::int32_t right,
                         std::int32_t bottom) noexcept {
    pad_left_ = left;
    pad_top_ = top;
    pad_right_ = right;
    pad_bottom_ = bottom;
}

void Sprite::copy_from_framebuffer(std::int32_t dst_x, std::int32_t dst_y, std::int32_t width,
                                   std::int32_t height, std::int32_t src_x,
                                   std::int32_t src_y) noexcept {
    if (toolkit_ == nullptr || format_ == SpriteFormat::Paletted) {
        return;
    }
    SoftwareSurface* surface = toolkit_->active_surface();
    if (surface == nullptr || width <= 0 || height <= 0) {
        return;
    }
    const std::uint32_t* fb = surface->pixels();
    const std::int32_t fb_w = surface->width();
    const std::int32_t fb_h = surface->height();

    for (std::int32_t row = 0; row < height; ++row) {
        const std::int32_t sy = src_y + row;
        const std::int32_t dy = dst_y + row;
        if (sy < 0 || sy >= fb_h || dy < 0 || dy >= height_) {
            continue;
        }
        for (std::int32_t col = 0; col < width; ++col) {
            const std::int32_t sx = src_x + col;
            const std::int32_t dx = dst_x + col;
            if (sx < 0 || sx >= fb_w || dx < 0 || dx >= width_) {
                continue;
            }
            const std::uint32_t px =
                fb[static_cast<std::size_t>(sy) * static_cast<std::size_t>(fb_w) +
                   static_cast<std::size_t>(sx)];
            const std::size_t dst_idx =
                static_cast<std::size_t>(dy) * static_cast<std::size_t>(width_) +
                static_cast<std::size_t>(dx);
            if (format_ == SpriteFormat::AlphaArgb) {
                pixels_[dst_idx] = (pixels_[dst_idx] & 0xFF000000U) | (px & 0x00FFFFFFU);
            } else {
                pixels_[dst_idx] = px;
            }
        }
    }
}

void Sprite::copy_alpha_from_framebuffer(std::int32_t src_x, std::int32_t src_y,
                                         std::int32_t channel) noexcept {
    if (toolkit_ == nullptr || format_ != SpriteFormat::AlphaArgb) {
        return;
    }
    SoftwareSurface* surface = toolkit_->active_surface();
    if (surface == nullptr) {
        return;
    }
    const std::uint32_t* fb = surface->pixels();
    const std::int32_t fb_w = surface->width();
    const std::int32_t fb_h = surface->height();

    for (std::int32_t y = 0; y < height_; ++y) {
        const std::int32_t sy = src_y + y;
        if (sy < 0 || sy >= fb_h) {
            continue;
        }
        const std::size_t dst_row = static_cast<std::size_t>(y) * static_cast<std::size_t>(width_);
        const std::size_t src_row = static_cast<std::size_t>(sy) * static_cast<std::size_t>(fb_w);
        for (std::int32_t x = 0; x < width_; ++x) {
            const std::int32_t sx = src_x + x;
            if (sx < 0 || sx >= fb_w) {
                continue;
            }
            const std::uint32_t fb_px = fb[src_row + static_cast<std::size_t>(sx)];
            std::uint32_t alpha_bits = 0U;
            if (channel == 0) {
                alpha_bits = (fb_px << 8U) & 0xFF000000U;
            } else if (channel == 1) {
                alpha_bits = (fb_px << 16U) & 0xFF000000U;
            } else if (channel == 2) {
                alpha_bits = (fb_px << 24U) & 0xFF000000U;
            } else if (channel == 3) {
                alpha_bits = (fb_px & 0x00FFFFFFU) != 0U ? 0xFF000000U : 0U;
            }
            pixels_[dst_row + static_cast<std::size_t>(x)] =
                (pixels_[dst_row + static_cast<std::size_t>(x)] & 0x00FFFFFFU) | alpha_bits;
        }
    }
}

std::uint32_t Sprite::sample_raw(std::int32_t sx, std::int32_t sy) const noexcept {
    const std::size_t idx = static_cast<std::size_t>(sy) * static_cast<std::size_t>(width_) +
                            static_cast<std::size_t>(sx);
    if (format_ == SpriteFormat::Paletted) {
        const std::uint8_t pal_idx = indices_[idx];
        if (pal_idx == 0U) {
            return 0U;
        }
        return 0xFF000000U | (palette_[pal_idx] & 0x00FFFFFFU);
    }
    return pixels_[idx];
}

void Sprite::plot_pixel(std::uint32_t* dst, std::uint32_t raw_pixel, std::int32_t color_mode,
                        std::uint32_t color, std::int32_t blend_mode) const noexcept {
    if (blend_mode == 0) {
        std::uint32_t px = raw_pixel;
        if (color_mode == 0) {
            px = modulate_rgb(px, color);
        } else if (color_mode == 2) {
            const std::uint32_t a = (color >> 24U) & 0xFFU;
            px = blend_alpha(color, px, a);
        } else if (color_mode == 3) {
            px = blend_additive(px, color);
        }
        *dst = 0xFF000000U | (px & 0x00FFFFFFU);
        return;
    }

    std::uint32_t src_alpha = 255U;
    if (format_ == SpriteFormat::AlphaArgb) {
        src_alpha = (raw_pixel >> 24U) & 0xFFU;
        if (src_alpha == 0U && color_mode != 3) {
            return;
        }
    } else if (raw_pixel == 0U && color_mode != 3) {
        return;
    }

    std::uint32_t px = raw_pixel;
    std::uint32_t eff_alpha = src_alpha;

    if (color_mode == 0) {
        const std::uint32_t color_alpha = (color >> 24U) & 0xFFU;
        if ((color & 0x00FFFFFFU) != 0x00FFFFFFU) {
            px = modulate_rgb(px, color);
        }
        eff_alpha = (src_alpha * color_alpha) / 255U;
    } else if (color_mode == 2) {
        const std::uint32_t a = (color >> 24U) & 0xFFU;
        px = blend_alpha(color, px, a);
    } else if (color_mode == 3) {
        px = blend_additive(px, color);
        if (raw_pixel == 0U) {
            eff_alpha = (color >> 24U) & 0xFFU;
        }
    }

    if (blend_mode == 1) {
        if (eff_alpha == 0U) {
            return;
        }
        if (eff_alpha >= 255U) {
            *dst = 0xFF000000U | (px & 0x00FFFFFFU);
        } else {
            *dst = blend_alpha(*dst, px, eff_alpha);
        }
    } else if (blend_mode == 2) {
        if (eff_alpha < 255U) {
            const std::uint32_t r = (((px >> 16U) & 0xFFU) * eff_alpha) >> 8U;
            const std::uint32_t g = (((px >> 8U) & 0xFFU) * eff_alpha) >> 8U;
            const std::uint32_t b = ((px & 0xFFU) * eff_alpha) >> 8U;
            px = (r << 16U) | (g << 8U) | b;
        }
        *dst = blend_additive(*dst, px);
    }
}

void Sprite::draw(std::int32_t x, std::int32_t y, std::int32_t color_mode, std::uint32_t color,
                  std::int32_t blend_mode) const noexcept {
    if (toolkit_ == nullptr || width_ <= 0 || height_ <= 0) {
        return;
    }
    SoftwareSurface* surface = toolkit_->active_surface();
    if (surface == nullptr) {
        return;
    }

    x += pad_left_;
    y += pad_top_;

    std::int32_t sx = 0;
    std::int32_t sy = 0;
    std::int32_t w = width_;
    std::int32_t h = height_;

    if (y < toolkit_->clip_top()) {
        const std::int32_t delta = toolkit_->clip_top() - y;
        sy += delta;
        h -= delta;
        y = toolkit_->clip_top();
    }
    if (y + h > toolkit_->clip_bottom()) {
        h = toolkit_->clip_bottom() - y;
    }
    if (x < toolkit_->clip_left()) {
        const std::int32_t delta = toolkit_->clip_left() - x;
        sx += delta;
        w -= delta;
        x = toolkit_->clip_left();
    }
    if (x + w > toolkit_->clip_right()) {
        w = toolkit_->clip_right() - x;
    }
    if (w <= 0 || h <= 0) {
        return;
    }

    std::uint32_t* fb = surface->pixels();
    const std::int32_t fb_w = surface->width();

    for (std::int32_t row = 0; row < h; ++row) {
        std::uint32_t* dst =
            fb + static_cast<std::size_t>(y + row) * static_cast<std::size_t>(fb_w) + x;
        for (std::int32_t col = 0; col < w; ++col) {
            plot_pixel(dst + col, sample_raw(sx + col, sy + row), color_mode, color, blend_mode);
        }
    }
}

void Sprite::draw_masked(std::int32_t x, std::int32_t y, const ClipMask* mask, std::int32_t mask_x,
                         std::int32_t mask_y) const noexcept {
    if (mask == nullptr) {
        draw(x, y, 1, 0U, 1);
        return;
    }
    if (toolkit_ == nullptr || width_ <= 0 || height_ <= 0) {
        return;
    }
    SoftwareSurface* surface = toolkit_->active_surface();
    if (surface == nullptr) {
        return;
    }

    x += pad_left_;
    y += pad_top_;

    std::int32_t sx = 0;
    std::int32_t sy = 0;
    std::int32_t w = width_;
    std::int32_t h = height_;

    if (y < toolkit_->clip_top()) {
        const std::int32_t delta = toolkit_->clip_top() - y;
        sy += delta;
        h -= delta;
        y = toolkit_->clip_top();
    }
    if (y + h > toolkit_->clip_bottom()) {
        h = toolkit_->clip_bottom() - y;
    }
    if (x < toolkit_->clip_left()) {
        const std::int32_t delta = toolkit_->clip_left() - x;
        sx += delta;
        w -= delta;
        x = toolkit_->clip_left();
    }
    if (x + w > toolkit_->clip_right()) {
        w = toolkit_->clip_right() - x;
    }
    if (w <= 0 || h <= 0) {
        return;
    }

    const auto offsets = mask->row_offsets();
    const auto widths = mask->row_widths();
    const std::int32_t y_start = std::max(y, mask_y);
    const std::int32_t y_end = std::min(y + h, mask_y + mask->height());
    if (y_start >= y_end) {
        return;
    }

    std::uint32_t* fb = surface->pixels();
    const std::int32_t fb_w = surface->width();

    for (std::int32_t py = y_start; py < y_end; ++py) {
        const auto mask_row = static_cast<std::size_t>(py - mask_y);
        const std::int32_t span_left = std::max(x, mask_x + offsets[mask_row]);
        const std::int32_t span_right =
            std::min(x + w, mask_x + offsets[mask_row] + widths[mask_row]);
        if (span_left >= span_right) {
            continue;
        }
        const std::int32_t src_y = sy + (py - y);
        std::uint32_t* dst =
            fb + static_cast<std::size_t>(py) * static_cast<std::size_t>(fb_w) + span_left;
        for (std::int32_t px = span_left; px < span_right; ++px) {
            const std::int32_t src_x = sx + (px - x);
            plot_pixel(dst + (px - span_left), sample_raw(src_x, src_y), 1, 0U, 1);
        }
    }
}

void Sprite::draw_scaled(std::int32_t x, std::int32_t y, std::int32_t dst_w, std::int32_t dst_h,
                         std::int32_t color_mode, std::uint32_t color,
                         std::int32_t blend_mode) const noexcept {
    if (toolkit_ == nullptr || width_ <= 0 || height_ <= 0 || dst_w <= 0 || dst_h <= 0) {
        return;
    }
    SoftwareSurface* surface = toolkit_->active_surface();
    if (surface == nullptr) {
        return;
    }

    const std::int32_t total_w = total_width();
    const std::int32_t total_h = total_height();
    if (total_w <= 0 || total_h <= 0) {
        return;
    }

    const std::int64_t step_x = (static_cast<std::int64_t>(total_w) << 16) / dst_w;
    const std::int64_t step_y = (static_cast<std::int64_t>(total_h) << 16) / dst_h;
    if (step_x <= 0 || step_y <= 0) {
        return;
    }

    std::int64_t u_start = 0;
    std::int64_t v_start = 0;
    std::int32_t draw_x = x;
    std::int32_t draw_y = y;
    std::int32_t draw_w = dst_w;
    std::int32_t draw_h = dst_h;

    if (pad_left_ > 0) {
        const auto skip = static_cast<std::int32_t>(
            ((static_cast<std::int64_t>(pad_left_) << 16) + step_x - 1) / step_x);
        draw_x += skip;
        u_start +=
            static_cast<std::int64_t>(skip) * step_x - (static_cast<std::int64_t>(pad_left_) << 16);
    }
    if (pad_top_ > 0) {
        const auto skip = static_cast<std::int32_t>(
            ((static_cast<std::int64_t>(pad_top_) << 16) + step_y - 1) / step_y);
        draw_y += skip;
        v_start +=
            static_cast<std::int64_t>(skip) * step_y - (static_cast<std::int64_t>(pad_top_) << 16);
    }
    if (width_ < total_w) {
        draw_w = static_cast<std::int32_t>(
            ((static_cast<std::int64_t>(width_) << 16) - u_start + step_x - 1) / step_x);
    }
    if (height_ < total_h) {
        draw_h = static_cast<std::int32_t>(
            ((static_cast<std::int64_t>(height_) << 16) - v_start + step_y - 1) / step_y);
    }

    if (draw_y < toolkit_->clip_top()) {
        const std::int32_t delta = toolkit_->clip_top() - draw_y;
        draw_h -= delta;
        v_start += static_cast<std::int64_t>(delta) * step_y;
        draw_y = toolkit_->clip_top();
    }
    if (draw_y + draw_h > toolkit_->clip_bottom()) {
        draw_h = toolkit_->clip_bottom() - draw_y;
    }
    if (draw_x < toolkit_->clip_left()) {
        const std::int32_t delta = toolkit_->clip_left() - draw_x;
        draw_w -= delta;
        u_start += static_cast<std::int64_t>(delta) * step_x;
        draw_x = toolkit_->clip_left();
    }
    if (draw_x + draw_w > toolkit_->clip_right()) {
        draw_w = toolkit_->clip_right() - draw_x;
    }
    if (draw_w <= 0 || draw_h <= 0) {
        return;
    }

    std::uint32_t* fb = surface->pixels();
    const std::int32_t fb_w = surface->width();

    std::int64_t v = v_start;
    for (std::int32_t row = 0; row < draw_h; ++row) {
        const std::int32_t sy = static_cast<std::int32_t>(v >> 16);
        v += step_y;
        if (sy < 0 || sy >= height_) {
            continue;
        }
        std::uint32_t* dst =
            fb + static_cast<std::size_t>(draw_y + row) * static_cast<std::size_t>(fb_w) + draw_x;
        std::int64_t u = u_start;
        for (std::int32_t col = 0; col < draw_w; ++col) {
            const std::int32_t sx = static_cast<std::int32_t>(u >> 16);
            u += step_x;
            if (sx >= 0 && sx < width_) {
                plot_pixel(dst + col, sample_raw(sx, sy), color_mode, color, blend_mode);
            }
        }
    }
}

void Sprite::draw_tiled(std::int32_t x, std::int32_t y, std::int32_t area_w, std::int32_t area_h,
                        std::int32_t color_mode, std::uint32_t color,
                        std::int32_t blend_mode) const noexcept {
    if (toolkit_ == nullptr || area_w <= 0 || area_h <= 0) {
        return;
    }
    const std::int32_t tile_w = total_width();
    const std::int32_t tile_h = total_height();
    if (tile_w <= 0 || tile_h <= 0) {
        return;
    }

    std::int32_t saved_clip[4]{};
    toolkit_->get_clip_rect(saved_clip);
    toolkit_->intersect_clip_rect(x, y, x + area_w, y + area_h);

    const std::int32_t cols = (area_w + tile_w - 1) / tile_w;
    const std::int32_t rows = (area_h + tile_h - 1) / tile_h;
    for (std::int32_t r = 0; r < rows; ++r) {
        const std::int32_t py = y + r * tile_h;
        for (std::int32_t c = 0; c < cols; ++c) {
            draw(x + c * tile_w, py, color_mode, color, blend_mode);
        }
    }

    toolkit_->set_clip_rect(saved_clip[0], saved_clip[1], saved_clip[2], saved_clip[3]);
}

void Sprite::draw_parallelogram(float x0, float y0, float x1, float y1, float x2, float y2,
                                std::int32_t color_mode, std::uint32_t color,
                                std::int32_t blend_mode) const noexcept {
    if (toolkit_ == nullptr || width_ <= 0 || height_ <= 0) {
        return;
    }
    SoftwareSurface* surface = toolkit_->active_surface();
    if (surface == nullptr) {
        return;
    }

    const std::int32_t total_w = total_width();
    const std::int32_t total_h = total_height();
    if (total_w <= 0 || total_h <= 0) {
        return;
    }
    if (total_w != width_ || total_h != height_) {
        const float ux = (x1 - x0) / static_cast<float>(total_w);
        const float uy = (y1 - y0) / static_cast<float>(total_w);
        const float vx = (x2 - x0) / static_cast<float>(total_h);
        const float vy = (y2 - y0) / static_cast<float>(total_h);
        const float ox = ux * static_cast<float>(pad_left_) + vx * static_cast<float>(pad_top_);
        const float oy = uy * static_cast<float>(pad_left_) + vy * static_cast<float>(pad_top_);
        x0 += ox;
        y0 += oy;
        x1 = x0 + ux * static_cast<float>(width_);
        y1 = y0 + uy * static_cast<float>(width_);
        x2 = x0 + vx * static_cast<float>(height_);
        y2 = y0 + vy * static_cast<float>(height_);
    }

    const float x3 = x2 + (x1 - x0);
    const float y3 = y2 + (y1 - y0);
    const float det = (x1 - x0) * (y2 - y0) - (y1 - y0) * (x2 - x0);
    if (std::fabs(det) < 1.0e-6F) {
        return;
    }

    const std::int32_t min_x = std::max(
        toolkit_->clip_left(), static_cast<std::int32_t>(std::floor(std::min({x0, x1, x2, x3}))));
    const std::int32_t max_x = std::min(
        toolkit_->clip_right(), static_cast<std::int32_t>(std::ceil(std::max({x0, x1, x2, x3}))));
    const std::int32_t min_y = std::max(
        toolkit_->clip_top(), static_cast<std::int32_t>(std::floor(std::min({y0, y1, y2, y3}))));
    const std::int32_t max_y = std::min(
        toolkit_->clip_bottom(), static_cast<std::int32_t>(std::ceil(std::max({y0, y1, y2, y3}))));
    if (min_x >= max_x || min_y >= max_y) {
        return;
    }

    const float inv_det = 1.0F / det;
    const float du_dx = (y2 - y0) * inv_det * static_cast<float>(width_);
    const float du_dy = -(x2 - x0) * inv_det * static_cast<float>(width_);
    const float dv_dx = -(y1 - y0) * inv_det * static_cast<float>(height_);
    const float dv_dy = (x1 - x0) * inv_det * static_cast<float>(height_);

    std::uint32_t* fb = surface->pixels();
    const std::int32_t fb_w = surface->width();

    for (std::int32_t py = min_y; py < max_y; ++py) {
        const float dy = static_cast<float>(py) + 0.5F - y0;
        const float dx0 = static_cast<float>(min_x) + 0.5F - x0;
        float u = dx0 * du_dx + dy * du_dy;
        float v = dx0 * dv_dx + dy * dv_dy;
        std::uint32_t* dst =
            fb + static_cast<std::size_t>(py) * static_cast<std::size_t>(fb_w) + min_x;
        for (std::int32_t px = min_x; px < max_x; ++px) {
            const auto sx = static_cast<std::int32_t>(std::floor(u));
            const auto sy = static_cast<std::int32_t>(std::floor(v));
            if (sx >= 0 && sx < width_ && sy >= 0 && sy < height_) {
                plot_pixel(dst + (px - min_x), sample_raw(sx, sy), color_mode, color, blend_mode);
            }
            u += du_dx;
            v += dv_dx;
        }
    }
}

void Sprite::draw_parallelogram_masked(float x0, float y0, float x1, float y1, float x2, float y2,
                                       const ClipMask* mask, std::int32_t mask_x,
                                       std::int32_t mask_y) const noexcept {
    if (mask == nullptr) {
        draw_parallelogram(x0, y0, x1, y1, x2, y2, 1, 0U, 1);
        return;
    }
    if (toolkit_ == nullptr || width_ <= 0 || height_ <= 0) {
        return;
    }
    SoftwareSurface* surface = toolkit_->active_surface();
    if (surface == nullptr) {
        return;
    }

    const std::int32_t total_w = total_width();
    const std::int32_t total_h = total_height();
    if (total_w <= 0 || total_h <= 0) {
        return;
    }
    if (total_w != width_ || total_h != height_) {
        const float ux = (x1 - x0) / static_cast<float>(total_w);
        const float uy = (y1 - y0) / static_cast<float>(total_w);
        const float vx = (x2 - x0) / static_cast<float>(total_h);
        const float vy = (y2 - y0) / static_cast<float>(total_h);
        const float ox = ux * static_cast<float>(pad_left_) + vx * static_cast<float>(pad_top_);
        const float oy = uy * static_cast<float>(pad_left_) + vy * static_cast<float>(pad_top_);
        x0 += ox;
        y0 += oy;
        x1 = x0 + ux * static_cast<float>(width_);
        y1 = y0 + uy * static_cast<float>(width_);
        x2 = x0 + vx * static_cast<float>(height_);
        y2 = y0 + vy * static_cast<float>(height_);
    }

    const float x3 = x2 + (x1 - x0);
    const float y3 = y2 + (y1 - y0);
    const float det = (x1 - x0) * (y2 - y0) - (y1 - y0) * (x2 - x0);
    if (std::fabs(det) < 1.0e-6F) {
        return;
    }

    const std::int32_t min_x = std::max(
        toolkit_->clip_left(), static_cast<std::int32_t>(std::floor(std::min({x0, x1, x2, x3}))));
    const std::int32_t max_x = std::min(
        toolkit_->clip_right(), static_cast<std::int32_t>(std::ceil(std::max({x0, x1, x2, x3}))));
    const std::int32_t min_y =
        std::max({toolkit_->clip_top(), mask_y,
                  static_cast<std::int32_t>(std::floor(std::min({y0, y1, y2, y3})))});
    const std::int32_t max_y =
        std::min({toolkit_->clip_bottom(), mask_y + mask->height(),
                  static_cast<std::int32_t>(std::ceil(std::max({y0, y1, y2, y3})))});
    if (min_x >= max_x || min_y >= max_y) {
        return;
    }

    const float inv_det = 1.0F / det;
    const float du_dx = (y2 - y0) * inv_det * static_cast<float>(width_);
    const float du_dy = -(x2 - x0) * inv_det * static_cast<float>(width_);
    const float dv_dx = -(y1 - y0) * inv_det * static_cast<float>(height_);
    const float dv_dy = (x1 - x0) * inv_det * static_cast<float>(height_);

    const auto offsets = mask->row_offsets();
    const auto widths = mask->row_widths();
    std::uint32_t* fb = surface->pixels();
    const std::int32_t fb_w = surface->width();

    for (std::int32_t py = min_y; py < max_y; ++py) {
        const auto mask_row = static_cast<std::size_t>(py - mask_y);
        const std::int32_t span_left = std::max(min_x, mask_x + offsets[mask_row]);
        const std::int32_t span_right =
            std::min(max_x, mask_x + offsets[mask_row] + widths[mask_row]);
        if (span_left >= span_right) {
            continue;
        }
        const float dy = static_cast<float>(py) + 0.5F - y0;
        const float dx0 = static_cast<float>(span_left) + 0.5F - x0;
        float u = dx0 * du_dx + dy * du_dy;
        float v = dx0 * dv_dx + dy * dv_dy;
        std::uint32_t* dst =
            fb + static_cast<std::size_t>(py) * static_cast<std::size_t>(fb_w) + span_left;
        for (std::int32_t px = span_left; px < span_right; ++px) {
            const auto sx = static_cast<std::int32_t>(std::floor(u));
            const auto sy = static_cast<std::int32_t>(std::floor(v));
            if (sx >= 0 && sx < width_ && sy >= 0 && sy < height_) {
                plot_pixel(dst + (px - span_left), sample_raw(sx, sy), 1, 0U, 1);
            }
            u += du_dx;
            v += dv_dx;
        }
    }
}

}
