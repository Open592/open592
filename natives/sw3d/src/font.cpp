#include "open592/sw3d/font.hpp"

#include "open592/sw3d/math.hpp"
#include "open592/sw3d/toolkit.hpp"

#include <algorithm>
#include <cstddef>
#include <cstdint>
#include <utility>

namespace open592::sw3d {

Font::Font(SoftwareToolkit* toolkit, FontMode mode, std::vector<Glyph> glyphs,
           std::span<const std::int32_t> palette)
    : toolkit_(toolkit), mode_(mode), glyphs_(std::move(glyphs)) {
    if (!palette.empty()) {
        palette_.resize(std::max<std::size_t>(256U, palette.size()), 0U);
        for (std::size_t i = 0U; i < palette.size(); ++i) {
            palette_[i] = 0xFF000000U | (static_cast<std::uint32_t>(palette[i]) & 0x00FFFFFFU);
        }
    }
}

void Font::draw_char(std::uint16_t ch, std::int32_t x, std::int32_t y, std::uint32_t color,
                     bool use_color_override) const noexcept {
    if (toolkit_ == nullptr || ch >= glyphs_.size()) {
        return;
    }
    SoftwareSurface* surface = toolkit_->active_surface();
    if (surface == nullptr) {
        return;
    }
    const Glyph& glyph = glyphs_[ch];
    if (glyph.width <= 0 || glyph.height <= 0 || glyph.data.empty()) {
        return;
    }

    x += glyph.offset_x;
    y += glyph.offset_y;

    std::int32_t sx = 0;
    std::int32_t sy = 0;
    std::int32_t w = glyph.width;
    std::int32_t h = glyph.height;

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

    const bool paletted = (mode_ == FontMode::Paletted) && !use_color_override && !palette_.empty();
    const std::uint32_t alpha = (color >> 24U) & 0xFFU;
    if (!paletted && alpha == 0U) {
        return;
    }

    std::uint32_t* fb = surface->pixels();
    const std::int32_t fb_w = surface->width();

    for (std::int32_t row = 0; row < h; ++row) {
        const std::size_t src_row =
            static_cast<std::size_t>(sy + row) * static_cast<std::size_t>(glyph.width) +
            static_cast<std::size_t>(sx);
        std::uint32_t* dst =
            fb + static_cast<std::size_t>(y + row) * static_cast<std::size_t>(fb_w) + x;
        for (std::int32_t col = 0; col < w; ++col) {
            const std::size_t src_idx = src_row + static_cast<std::size_t>(col);
            if (src_idx >= glyph.data.size()) {
                break;
            }
            const std::uint8_t value = glyph.data[src_idx];
            if (value == 0U) {
                continue;
            }
            if (paletted) {
                dst[col] = palette_[value];
            } else if (alpha >= 255U) {
                dst[col] = 0xFF000000U | (color & 0x00FFFFFFU);
            } else {
                dst[col] = blend_alpha(dst[col], color, alpha);
            }
        }
    }
}

void Font::draw_char_masked(std::uint16_t ch, std::int32_t x, std::int32_t y, std::uint32_t color,
                            bool use_color_override, const ClipMask* mask, std::int32_t mask_x,
                            std::int32_t mask_y) const noexcept {
    if (mask == nullptr) {
        draw_char(ch, x, y, color, use_color_override);
        return;
    }
    if (toolkit_ == nullptr || ch >= glyphs_.size()) {
        return;
    }
    SoftwareSurface* surface = toolkit_->active_surface();
    if (surface == nullptr) {
        return;
    }
    const Glyph& glyph = glyphs_[ch];
    if (glyph.width <= 0 || glyph.height <= 0 || glyph.data.empty()) {
        return;
    }

    x += glyph.offset_x;
    y += glyph.offset_y;

    std::int32_t sx = 0;
    std::int32_t sy = 0;
    std::int32_t w = glyph.width;
    std::int32_t h = glyph.height;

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

    const bool paletted = (mode_ == FontMode::Paletted) && !use_color_override && !palette_.empty();
    const std::uint32_t alpha = (color >> 24U) & 0xFFU;
    if (!paletted && alpha == 0U) {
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
        const std::size_t src_row =
            static_cast<std::size_t>(sy + (py - y)) * static_cast<std::size_t>(glyph.width);
        std::uint32_t* dst =
            fb + static_cast<std::size_t>(py) * static_cast<std::size_t>(fb_w) + span_left;
        for (std::int32_t px = span_left; px < span_right; ++px) {
            const std::size_t src_idx = src_row + static_cast<std::size_t>(sx + (px - x));
            if (src_idx >= glyph.data.size()) {
                break;
            }
            const std::uint8_t value = glyph.data[src_idx];
            if (value == 0U) {
                continue;
            }
            if (paletted) {
                dst[px - span_left] = palette_[value];
            } else if (alpha >= 255U) {
                dst[px - span_left] = 0xFF000000U | (color & 0x00FFFFFFU);
            } else {
                dst[px - span_left] = blend_alpha(dst[px - span_left], color, alpha);
            }
        }
    }
}

}
