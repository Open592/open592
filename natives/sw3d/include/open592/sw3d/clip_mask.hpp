#pragma once

#include <cstdint>
#include <span>
#include <vector>

namespace open592::sw3d {

/** Per-scanline horizontal clip mask corresponding to client class {@code sa}. */
class ClipMask final {
  public:
    /** Constructs a scanline clip mask of dimensions {@code width x height}. */
    ClipMask(std::int32_t width, std::int32_t height, std::span<const std::int32_t> row_offsets,
             std::span<const std::int32_t> row_widths);

    /** Returns the logical mask width in pixels. */
    [[nodiscard]] std::int32_t width() const noexcept {
        return width_;
    }

    /** Returns the mask height (number of scanline rows). */
    [[nodiscard]] std::int32_t height() const noexcept {
        return height_;
    }

    /** Returns the per-row starting X offsets relative to the mask origin. */
    [[nodiscard]] std::span<const std::int32_t> row_offsets() const noexcept {
        return row_offsets_;
    }

    /** Returns the per-row visible pixel span widths. */
    [[nodiscard]] std::span<const std::int32_t> row_widths() const noexcept {
        return row_widths_;
    }

  private:
    std::int32_t width_ = 0;
    std::int32_t height_ = 0;
    std::vector<std::int32_t> row_offsets_;
    std::vector<std::int32_t> row_widths_;
};

}
