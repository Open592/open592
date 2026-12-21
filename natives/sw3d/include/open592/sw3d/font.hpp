#pragma once

#include "open592/sw3d/clip_mask.hpp"

#include <cstdint>
#include <span>
#include <vector>

namespace open592::sw3d {

class SoftwareToolkit;

/** Storage mode distinguishing paletted bitmap fonts ({@code ka}) from monochrome fonts ({@code
 * s}). */
enum class FontMode : std::uint8_t {
    /** Nonzero glyph bytes index into a 256-entry RGB palette unless shadow override is set. */
    Paletted,
    /** Nonzero glyph bytes draw the caller-supplied ARGB color (with alpha blending if < 255). */
    Monochrome,
};

/** Single bitmap glyph stored inside a {@link Font}. */
struct Glyph final {
    /** Glyph bitmap width in pixels. */
    std::int32_t width = 0;
    /** Glyph bitmap height in pixels. */
    std::int32_t height = 0;
    /** Horizontal bearing offset in pixels. */
    std::int32_t offset_x = 0;
    /** Vertical bearing offset in pixels. */
    std::int32_t offset_y = 0;
    /** Row-major glyph pixels (palette index or mask byte). */
    std::vector<std::uint8_t> data;
};

/** Native bitmap font backing client classes {@code ka} and {@code s}. */
class Font final {
  public:
    /** Constructs a native font from glyph bitmaps, optional palette, and glyph metrics. */
    Font(SoftwareToolkit* toolkit, FontMode mode, std::vector<Glyph> glyphs,
         std::span<const std::int32_t> palette);

    /** Draws glyph {@code ch} at {@code (x, y)} using {@code color} and optional color override. */
    void draw_char(std::uint16_t ch, std::int32_t x, std::int32_t y, std::uint32_t color,
                   bool use_color_override) const noexcept;

    /** Draws glyph {@code ch} clipped to {@code mask} positioned at {@code (mask_x, mask_y)}. */
    void draw_char_masked(std::uint16_t ch, std::int32_t x, std::int32_t y, std::uint32_t color,
                          bool use_color_override, const ClipMask* mask, std::int32_t mask_x,
                          std::int32_t mask_y) const noexcept;

    /** Returns the number of stored glyphs. */
    [[nodiscard]] std::size_t glyph_count() const noexcept {
        return glyphs_.size();
    }

  private:
    SoftwareToolkit* toolkit_ = nullptr;
    FontMode mode_ = FontMode::Monochrome;
    std::vector<Glyph> glyphs_;
    std::vector<std::uint32_t> palette_;
};

}
