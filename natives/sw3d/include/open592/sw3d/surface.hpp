#pragma once

#include "open592/logging/logger.hpp"

#include <cstddef>
#include <cstdint>
#include <expected>
#include <memory>

namespace open592::sw3d {

/** Error codes returned by platform software surface presentation operations. */
enum class SurfaceError : std::uint8_t {
    /** The supplied AWT canvas or platform window handle was null or invalid. */
    InvalidHandle,
    /** The AWT drawing surface is not currently displayable or could not be locked. */
    SurfaceNotReady,
    /** An underlying platform windowing or blitting call failed. */
    PlatformError,
};

/** Platform-neutral native window handles extracted from an AWT {@code Canvas} via JAWT. */
struct NativeSurfaceTarget final {
    /** Native display connection pointer (X11 {@code Display*} on Linux, 0 elsewhere). */
    std::uintptr_t display = 0U;
    /** Native window handle ({@code HWND} on Win32, X11 {@code Drawable} on Linux). */
    std::uintptr_t window = 0U;
    /** Optional native device context handle ({@code HDC} on Win32). */
    std::uintptr_t device = 0U;
    /** Optional surface layers host pointer ({@code id<JAWT_SurfaceLayers>} on macOS). */
    std::uintptr_t layer_host = 0U;
    /** Horizontal offset of the canvas relative to the window content area in logical pixels. */
    std::int32_t x = 0;
    /** Vertical offset of the canvas relative to the window content area in logical pixels. */
    std::int32_t y = 0;
    /** Native drawable width in pixels as reported by JAWT. */
    std::int32_t width = 0;
    /** Native drawable height in pixels as reported by JAWT. */
    std::int32_t height = 0;
};

/** Platform backend interface presenting a 32-bit top-down ARGB software framebuffer to a window.
 */
class SurfacePresenter {
  public:
    /** Virtual destructor releasing any cached platform presentation objects. */
    virtual ~SurfacePresenter() = default;

    /** Presents a sub-rectangle of {@code pixels} ({@code fb_width x fb_height}, top-down
     * {@code 0xAARRGGBB}) onto {@code target}. */
    [[nodiscard]] virtual std::expected<void, SurfaceError>
    present(const NativeSurfaceTarget& target, const std::uint32_t* pixels, std::int32_t fb_width,
            std::int32_t fb_height, std::int32_t x, std::int32_t y, std::int32_t width,
            std::int32_t height) noexcept = 0;

    /** Releases any platform resources cached by this presenter. */
    virtual void release() noexcept = 0;
};

/**
 * Computes an aligned 32-bit BGRA8 row stride in bytes for hardware-composited surfaces.
 *
 * GPU compositors—specifically macOS QuartzCore / Metal when binding an {@code IOSurface} as
 * {@code CALayer.contents}—reject linear textures whose {@code bytesPerRow} is not aligned to at
 * least 16 bytes (Metal validation) and the hardware alignment returned by
 * {@code IOSurfaceAlignProperty(kIOSurfaceBytesPerRow, ...)} (128 bytes on Apple Silicon). Passing
 * an unaligned stride such as revision 592 fixed mode ({@code 765 * 4 = 3060}) still succeeds in
 * {@code IOSurfaceCreate}, but Metal texture validation rejects the surface and the compositor
 * presents solid black. Rounding {@code max(width * 4, platform_aligned_row)} up to a 64-byte
 * boundary satisfies Metal and CoreAnimation alignment across all widths, including fixed mode
 * ({@code 765 -> 3072}) and arbitrary odd resizable window widths.
 */
[[nodiscard]] constexpr std::size_t
compute_aligned_bgra_row_stride(std::int32_t width,
                                std::size_t platform_aligned_row = 0U) noexcept {
    if (width <= 0) {
        return 0U;
    }
    constexpr std::size_t kBytesPerPixel = 4U;
    constexpr std::size_t kMinRowAlignment = 64U;
    const std::size_t unaligned_row = static_cast<std::size_t>(width) * kBytesPerPixel;
    const std::size_t minimum_row =
        platform_aligned_row > unaligned_row ? platform_aligned_row : unaligned_row;
    return (minimum_row + (kMinRowAlignment - 1U)) & ~(kMinRowAlignment - 1U);
}

/** Constructs the active operating system's {@link SurfacePresenter} implementation. */
[[nodiscard]] std::unique_ptr<SurfacePresenter>
create_platform_presenter(open592::logging::Logger logger);

}
