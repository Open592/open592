#pragma once

#include "open592/logging/logger.hpp"

#include <cstdint>
#include <expected>
#include <memory>
#include <string_view>

namespace open592::jaggl {

/** Opaque handle identifying a platform OpenGL window surface managed by a {@link GlContext}. */
using GlSurfaceHandle = std::uint64_t;

/** Opaque handle identifying an off-screen OpenGL pixel buffer managed by a {@link GlContext}. */
using GlPbufferHandle = std::uint64_t;

/** Generic type-erased OpenGL function pointer returned by platform symbol resolution. */
using GlProcAddress = void (*)();

/** Error codes returned by platform OpenGL context and surface lifecycle operations. */
enum class SurfaceError : std::uint8_t {
    /** A supplied window, surface, or pixel buffer handle was null or unknown. */
    InvalidHandle,
    /** Creating the native OpenGL rendering context failed. */
    ContextCreationFailed,
    /** Preparing or configuring the pixel format for a native window surface failed. */
    SurfaceCreationFailed,
    /** Making the OpenGL context current on the calling thread failed. */
    MakeCurrentFailed,
    /** Creating an off-screen pixel buffer failed. */
    PbufferCreationFailed,
    /** The requested operation is unsupported on the active platform backend. */
    Unsupported,
    /** An underlying platform windowing API reported an unexpected failure. */
    PlatformError,
};

/** Requested framebuffer color, depth, stencil, and multisample attributes for a context. */
struct ContextDescriptor {
    /** Requested red channel precision in bits. */
    std::int32_t red_bits = 8;
    /** Requested green channel precision in bits. */
    std::int32_t green_bits = 8;
    /** Requested blue channel precision in bits. */
    std::int32_t blue_bits = 8;
    /** Requested depth buffer precision in bits. */
    std::int32_t depth_bits = 24;
    /** Requested stencil buffer precision in bits. */
    std::int32_t stencil_bits = 0;
    /** Requested multisample antialiasing sample count (0 disables MSAA). */
    std::int32_t samples = 0;
};

/** Platform-neutral native window handles extracted from an AWT canvas via JAWT. */
struct NativeSurfaceTarget {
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
    /** Current drawable surface width in pixels. */
    std::int32_t width = 0;
    /** Current drawable surface height in pixels. */
    std::int32_t height = 0;
};

/** Pure C++23 platform interface managing an OpenGL 1.2-2.1 context, window surfaces, and pbuffers.
 */
class GlContext {
  public:
    /** Virtual destructor releasing native OpenGL context resources. */
    virtual ~GlContext() = default;

    /** Initializes the OpenGL context bound to {@code target} and returns its primary surface
     * handle. */
    [[nodiscard]] virtual std::expected<GlSurfaceHandle, SurfaceError>
    initialize(const NativeSurfaceTarget& target, const ContextDescriptor& descriptor) noexcept = 0;

    /** Attaches this OpenGL context to the calling thread for the active surface. */
    [[nodiscard]] virtual std::expected<void, SurfaceError> make_current() noexcept = 0;

    /** Detaches this OpenGL context from the calling thread. */
    virtual void detach() noexcept = 0;

    /** Swaps front and back color buffers on the active window surface. */
    virtual void swap_buffers() noexcept = 0;

    /** Sets the vertical synchronization swap interval (0 disables vsync). */
    virtual void set_swap_interval(std::int32_t interval) noexcept = 0;

    /** Prepares an additional native window target compatible with this context's pixel format. */
    [[nodiscard]] virtual std::expected<GlSurfaceHandle, SurfaceError>
    prepare_surface(const NativeSurfaceTarget& target) noexcept = 0;

    /** Selects {@code surface} as the active drawable target for rendering and buffer swaps. */
    [[nodiscard]] virtual std::expected<void, SurfaceError>
    set_surface(GlSurfaceHandle surface) noexcept = 0;

    /** Releases native resources associated with {@code surface}. */
    virtual void release_surface(GlSurfaceHandle surface) noexcept = 0;

    /** Notifies the backend that {@code surface} dimensions changed. */
    virtual void surface_resized(GlSurfaceHandle surface) noexcept = 0;

    /** Allocates an off-screen pixel buffer of {@code width} by {@code height} pixels. */
    [[nodiscard]] virtual std::expected<GlPbufferHandle, SurfaceError>
    create_pbuffer(std::int32_t width, std::int32_t height) noexcept = 0;

    /** Binds {@code pbuffer} as the active off-screen render target. */
    virtual void set_pbuffer(GlPbufferHandle pbuffer) noexcept = 0;

    /** Destroys {@code pbuffer} and frees its native drawable resources. */
    virtual void release_pbuffer(GlPbufferHandle pbuffer) noexcept = 0;

    /** Returns whether off-screen pixel buffers are supported by the active backend. */
    [[nodiscard]] virtual bool pbuffers_available() const noexcept = 0;

    /** Returns the backing framebuffer object ID representing default framebuffer {@code 0}. */
    [[nodiscard]] virtual std::uint32_t default_framebuffer() const noexcept {
        return 0U;
    }

    /** Resolves a multisampled default framebuffer into a readable single-sample FBO and binds it
     * as {@code GL_READ_FRAMEBUFFER}, returning the previous read FBO to restore (or 0). */
    [[nodiscard]] virtual std::uint32_t resolve_default_read_framebuffer() noexcept {
        return 0U;
    }

    /** Restores the read framebuffer binding returned by {@link resolve_default_read_framebuffer}.
     */
    virtual void restore_default_read_framebuffer(std::uint32_t previous_fbo) noexcept {
        static_cast<void>(previous_fbo);
    }

    /** Resolves an OpenGL core or extension function pointer by symbol name. */
    [[nodiscard]] virtual GlProcAddress get_proc_address(std::string_view name) const noexcept = 0;

    /** Tears down all surfaces, pbuffers, and the underlying OpenGL context. */
    virtual void release() noexcept = 0;
};

/** Constructs the active operating system's {@link GlContext} backend implementation. */
[[nodiscard]] std::unique_ptr<GlContext> create_platform_context(open592::logging::Logger logger);

}
