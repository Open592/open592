#pragma once

#include "open592/sw3d/clip_mask.hpp"

#include <cstdint>
#include <span>
#include <vector>

namespace open592::sw3d {

class SoftwareToolkit;

/** Storage format distinguishing {@code ia} (opaque RGB), {@code ra} (alpha ARGB), and {@code k}
 * (paletted) sprites. */
enum class SpriteFormat : std::uint8_t {
    /** 32-bit RGB pixels where 0 denotes color-key transparency ({@code ia}). */
    OpaqueRgb,
    /** 32-bit ARGB pixels with per-pixel alpha in bits 24..31 ({@code ra}). */
    AlphaArgb,
    /** 8-bit palette-indexed pixels with a 32-bit RGB palette where index 0 is transparent
     * ({@code k}). */
    Paletted,
};

/** 2D software sprite backing client classes {@code ia}, {@code ra}, and {@code k}. */
class Sprite final {
  public:
    /** Constructs an ARGB or RGB sprite copied from a strided pixel slice. */
    Sprite(SoftwareToolkit* toolkit, SpriteFormat format, std::span<const std::int32_t> src_pixels,
           std::int32_t offset, std::int32_t scan_stride, std::int32_t width, std::int32_t height);

    /** Constructs a paletted sprite from a palette and strided 8-bit index buffer. */
    Sprite(SoftwareToolkit* toolkit, std::span<const std::int32_t> palette,
           std::span<const std::int8_t> indices, std::int32_t offset, std::int32_t scan_stride,
           std::int32_t width, std::int32_t height);

    /** Constructs a sprite captured from the active framebuffer rectangle {@code (src_x, src_y,
     * width, height)}. */
    Sprite(SoftwareToolkit* toolkit, SpriteFormat format, std::int32_t src_x, std::int32_t src_y,
           std::int32_t width, std::int32_t height);

    /** Sets the trimmed padding offsets around the inner sprite bitmap. */
    void set_padding(std::int32_t left, std::int32_t top, std::int32_t right,
                     std::int32_t bottom) noexcept;

    /** Returns the inner pixel width. */
    [[nodiscard]] std::int32_t inner_width() const noexcept {
        return width_;
    }

    /** Returns the inner pixel height. */
    [[nodiscard]] std::int32_t inner_height() const noexcept {
        return height_;
    }

    /** Returns the total padded width. */
    [[nodiscard]] std::int32_t total_width() const noexcept {
        return pad_left_ + width_ + pad_right_;
    }

    /** Returns the total padded height. */
    [[nodiscard]] std::int32_t total_height() const noexcept {
        return pad_top_ + height_ + pad_bottom_;
    }

    /** Returns the sprite storage format. */
    [[nodiscard]] SpriteFormat format() const noexcept {
        return format_;
    }

    /** Returns the backing 32-bit pixel array (empty for paletted sprites). */
    [[nodiscard]] const std::vector<std::uint32_t>& pixels() const noexcept {
        return pixels_;
    }

    /** Copies pixels from the active framebuffer at {@code (src_x, src_y)} into this sprite at
     * {@code (dst_x, dst_y)}. */
    void copy_from_framebuffer(std::int32_t dst_x, std::int32_t dst_y, std::int32_t width,
                               std::int32_t height, std::int32_t src_x,
                               std::int32_t src_y) noexcept;

    /** Extracts a color channel ({@code 0=R, 1=G, 2=B, 3=nonzero}) from the framebuffer into this
     * alpha sprite's alpha channel. */
    void copy_alpha_from_framebuffer(std::int32_t src_x, std::int32_t src_y,
                                     std::int32_t channel) noexcept;

    /** Draws this sprite 1:1 at {@code (x, y)} with the given color modulation and blend mode. */
    void draw(std::int32_t x, std::int32_t y, std::int32_t color_mode, std::uint32_t color,
              std::int32_t blend_mode) const noexcept;

    /** Draws this sprite 1:1 clipped to {@code mask} positioned at {@code (mask_x, mask_y)}. */
    void draw_masked(std::int32_t x, std::int32_t y, const ClipMask* mask, std::int32_t mask_x,
                     std::int32_t mask_y) const noexcept;

    /** Draws this sprite scaled to {@code (dst_w, dst_h)} at {@code (x, y)}. */
    void draw_scaled(std::int32_t x, std::int32_t y, std::int32_t dst_w, std::int32_t dst_h,
                     std::int32_t color_mode, std::uint32_t color,
                     std::int32_t blend_mode) const noexcept;

    /** Draws this sprite tiled across rectangle {@code (x, y, area_w, area_h)}. */
    void draw_tiled(std::int32_t x, std::int32_t y, std::int32_t area_w, std::int32_t area_h,
                    std::int32_t color_mode, std::uint32_t color,
                    std::int32_t blend_mode) const noexcept;

    /** Draws this sprite warped onto the parallelogram defined by top-left {@code (x0, y0)},
     * top-right {@code (x1, y1)}, and bottom-left {@code (x2, y2)}. */
    void draw_parallelogram(float x0, float y0, float x1, float y1, float x2, float y2,
                            std::int32_t color_mode, std::uint32_t color,
                            std::int32_t blend_mode) const noexcept;

    /** Draws this sprite warped onto a parallelogram and clipped by {@code mask}. */
    void draw_parallelogram_masked(float x0, float y0, float x1, float y1, float x2, float y2,
                                   const ClipMask* mask, std::int32_t mask_x,
                                   std::int32_t mask_y) const noexcept;

  private:
    [[nodiscard]] std::uint32_t sample_raw(std::int32_t sx, std::int32_t sy) const noexcept;
    void plot_pixel(std::uint32_t* dst, std::uint32_t raw_pixel, std::int32_t color_mode,
                    std::uint32_t color, std::int32_t blend_mode) const noexcept;

    SoftwareToolkit* toolkit_ = nullptr;
    SpriteFormat format_ = SpriteFormat::OpaqueRgb;
    std::int32_t width_ = 0;
    std::int32_t height_ = 0;
    std::int32_t pad_left_ = 0;
    std::int32_t pad_top_ = 0;
    std::int32_t pad_right_ = 0;
    std::int32_t pad_bottom_ = 0;
    std::vector<std::uint32_t> pixels_;
    std::vector<std::uint8_t> indices_;
    std::vector<std::uint32_t> palette_;
};

}
