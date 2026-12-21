#include "open592/sw3d/shadow.hpp"

#include <algorithm>
#include <cstddef>
#include <cstdint>

namespace open592::sw3d {

void ShadowMap::reset(std::int32_t min_x, std::int32_t min_z, std::int32_t width,
                      std::int32_t height) {
    min_x_ = min_x;
    min_z_ = min_z;
    width_ = std::max(0, width);
    height_ = std::max(0, height);
    cells_.assign(static_cast<std::size_t>(width_) * static_cast<std::size_t>(height_), 0U);
}

void ShadowMap::rasterize_triangle(std::int32_t x0, std::int32_t z0, std::int32_t x1,
                                   std::int32_t z1, std::int32_t x2, std::int32_t z2) noexcept {
    if (width_ <= 0 || height_ <= 0) {
        return;
    }

    const std::int32_t min_px = std::max(0, std::min({x0, x1, x2}) - min_x_);
    const std::int32_t max_px = std::min(width_ - 1, std::max({x0, x1, x2}) - min_x_);
    const std::int32_t min_pz = std::max(0, std::min({z0, z1, z2}) - min_z_);
    const std::int32_t max_pz = std::min(height_ - 1, std::max({z0, z1, z2}) - min_z_);
    if (min_px > max_px || min_pz > max_pz) {
        return;
    }

    const std::int64_t area = static_cast<std::int64_t>(x1 - x0) * (z2 - z0) -
                              static_cast<std::int64_t>(z1 - z0) * (x2 - x0);
    if (area == 0) {
        return;
    }
    const std::int64_t sign = area > 0 ? 1 : -1;

    for (std::int32_t pz = min_pz; pz <= max_pz; ++pz) {
        const std::int32_t wz = pz + min_z_;
        const std::size_t row = static_cast<std::size_t>(pz) * static_cast<std::size_t>(width_);
        for (std::int32_t px = min_px; px <= max_px; ++px) {
            const std::int32_t wx = px + min_x_;
            const std::int64_t e0 = static_cast<std::int64_t>(x1 - x0) * (wz - z0) -
                                    static_cast<std::int64_t>(z1 - z0) * (wx - x0);
            const std::int64_t e1 = static_cast<std::int64_t>(x2 - x1) * (wz - z1) -
                                    static_cast<std::int64_t>(z2 - z1) * (wx - x1);
            const std::int64_t e2 = static_cast<std::int64_t>(x0 - x2) * (wz - z2) -
                                    static_cast<std::int64_t>(z0 - z2) * (wx - x2);
            if (e0 * sign >= 0 && e1 * sign >= 0 && e2 * sign >= 0) {
                cells_[row + static_cast<std::size_t>(px)] = 1U;
            }
        }
    }
}

}
