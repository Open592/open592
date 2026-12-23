#pragma once

#include "open592/logging/logger.hpp"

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

/** Constructs the active operating system's {@link SurfacePresenter} implementation. */
[[nodiscard]] std::unique_ptr<SurfacePresenter>
create_platform_presenter(open592::logging::Logger logger);

}
