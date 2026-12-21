#include "open592/sw3d/clip_mask.hpp"

#include <algorithm>
#include <cstddef>
#include <cstdint>

namespace open592::sw3d {

ClipMask::ClipMask(std::int32_t width, std::int32_t height,
                   std::span<const std::int32_t> row_offsets,
                   std::span<const std::int32_t> row_widths)
    : width_(std::max(0, width)), height_(std::max(0, height)) {
    const std::size_t count =
        std::min({static_cast<std::size_t>(height_), row_offsets.size(), row_widths.size()});
    height_ = static_cast<std::int32_t>(count);
    row_offsets_.assign(row_offsets.begin(),
                        row_offsets.begin() + static_cast<std::ptrdiff_t>(count));
    row_widths_.assign(row_widths.begin(), row_widths.begin() + static_cast<std::ptrdiff_t>(count));
}

}
