#pragma once

#include <cstdint>
#include <vector>

namespace open592::sw3d {

/** 2D ground shadow coverage map corresponding to client class {@code p}. */
class ShadowMap final {
  public:
    /** Constructs an empty shadow map. */
    ShadowMap() = default;

    /** Resizes and clears the shadow coverage grid covering {@code [min_x, max_x] x [min_z,
     * max_z]}. */
    void reset(std::int32_t min_x, std::int32_t min_z, std::int32_t width, std::int32_t height);

    /** Rasterizes a projected shadow triangle in shadow-grid coordinates into the coverage bitmap.
     */
    void rasterize_triangle(std::int32_t x0, std::int32_t z0, std::int32_t x1, std::int32_t z1,
                            std::int32_t x2, std::int32_t z2) noexcept;

    /** Returns the minimum X grid coordinate. */
    [[nodiscard]] std::int32_t min_x() const noexcept {
        return min_x_;
    }

    /** Returns the minimum Z grid coordinate. */
    [[nodiscard]] std::int32_t min_z() const noexcept {
        return min_z_;
    }

    /** Returns the coverage bitmap width in cells. */
    [[nodiscard]] std::int32_t width() const noexcept {
        return width_;
    }

    /** Returns the coverage bitmap height in cells. */
    [[nodiscard]] std::int32_t height() const noexcept {
        return height_;
    }

    /** Returns the row-major coverage bytes (nonzero indicates shadowed). */
    [[nodiscard]] const std::vector<std::uint8_t>& cells() const noexcept {
        return cells_;
    }

  private:
    std::int32_t min_x_ = 0;
    std::int32_t min_z_ = 0;
    std::int32_t width_ = 0;
    std::int32_t height_ = 0;
    std::vector<std::uint8_t> cells_;
};

}
