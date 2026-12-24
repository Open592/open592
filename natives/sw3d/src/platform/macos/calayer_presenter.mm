#include "open592/sw3d/surface.hpp"

#import <Cocoa/Cocoa.h>
#import <CoreGraphics/CoreGraphics.h>
#import <IOSurface/IOSurface.h>
#import <QuartzCore/QuartzCore.h>
#include <algorithm>
#include <array>
#include <cstddef>
#include <cstdint>
#include <cstring>
#include <dispatch/dispatch.h>
#include <expected>
#include <jawt_md.h>
#include <memory>
#include <mutex>
#include <utility>

namespace open592::sw3d {

namespace {

constexpr std::uint32_t kPixelFormatBgra = 0x42475241U;
constexpr std::uint32_t kOpaqueAlphaMask = 0xFF000000U;

struct PresenterState final {
    std::mutex mutex;
    bool released = false;
    bool flush_scheduled = false;
    bool logged_attach = false;
    IOSurfaceRef pending_surface = nullptr;
    std::int32_t pending_x = 0;
    std::int32_t pending_y = 0;
    std::int32_t pending_width = 0;
    std::int32_t pending_height = 0;
    __strong id<JAWT_SurfaceLayers> pending_host = nil;
    __strong id<JAWT_SurfaceLayers> attached_host = nil;
    __strong CALayer* layer = nil;
    open592::logging::Logger logger;

    explicit PresenterState(open592::logging::Logger log) : logger(std::move(log)) {
    }

    ~PresenterState() {
        if (pending_surface != nullptr) {
            CFRelease(pending_surface);
            pending_surface = nullptr;
        }
    }
};

/* open592-lint-ignore(doc-comments-only): macOS QuartzCore / Metal requires IOSurface
 * bytesPerRow to satisfy both Metal's 16-byte linear-texture stride and Apple Silicon's
 * IOSurfaceAlignProperty(kIOSurfaceBytesPerRow, ...) alignment (128 bytes). Fixed mode
 * (765x503) produces an unaligned 3060-byte row that IOSurfaceCreate accepts but Metal
 * texture validation rejects, causing WindowServer to composite solid black.
 */
[[nodiscard]] IOSurfaceRef create_bgra_iosurface(std::int32_t width, std::int32_t height) noexcept {
    if (width <= 0 || height <= 0) {
        return nullptr;
    }
    const std::size_t bytes_per_element = 4U;
    const std::size_t unaligned_row = static_cast<std::size_t>(width) * bytes_per_element;
    const std::size_t bytes_per_row = compute_aligned_bgra_row_stride(
        width, IOSurfaceAlignProperty(kIOSurfaceBytesPerRow, unaligned_row));
    const std::size_t unaligned_size = bytes_per_row * static_cast<std::size_t>(height);
    const std::size_t alloc_size = std::max<std::size_t>(
        unaligned_size, IOSurfaceAlignProperty(kIOSurfaceAllocSize, unaligned_size));
    NSDictionary* properties = @{
        (__bridge NSString*)kIOSurfaceWidth : @(width),
        (__bridge NSString*)kIOSurfaceHeight : @(height),
        (__bridge NSString*)kIOSurfaceBytesPerElement : @(bytes_per_element),
        (__bridge NSString*)kIOSurfaceBytesPerRow : @(bytes_per_row),
        (__bridge NSString*)kIOSurfaceAllocSize : @(alloc_size),
        (__bridge NSString*)kIOSurfacePixelFormat : @(kPixelFormatBgra),
    };
    return IOSurfaceCreate((__bridge CFDictionaryRef)properties);
}

void flush_pending_on_main_thread(const std::shared_ptr<PresenterState>& state) noexcept {
    @autoreleasepool {
        IOSurfaceRef surface = nullptr;
        id<JAWT_SurfaceLayers> host = nil;
        std::int32_t target_x = 0;
        std::int32_t target_y = 0;
        std::int32_t target_w = 0;
        std::int32_t target_h = 0;
        bool is_released = false;
        {
            std::scoped_lock lock{state->mutex};
            state->flush_scheduled = false;
            is_released = state->released;
            if (!is_released) {
                surface = state->pending_surface;
                state->pending_surface = nullptr;
                host = state->pending_host;
                target_x = state->pending_x;
                target_y = state->pending_y;
                target_w = state->pending_width;
                target_h = state->pending_height;
            }
        }

        if (is_released || surface == nullptr || host == nil) {
            if (surface != nullptr) {
                CFRelease(surface);
            }
            return;
        }

        if (state->layer == nil) {
            CALayer* created = [CALayer layer];
            created.contentsGravity = kCAGravityResize;
            /* open592-lint-ignore(doc-comments-only): Revision 592 renders 1x logical UI bitmaps
             * and fonts; nearest-neighbor CALayer filtering preserves crisp 2x integer pixel
             * scaling on macOS Retina displays (matching Safe Mode) instead of bilinear blur.
             */
            created.magnificationFilter = kCAFilterNearest;
            created.minificationFilter = kCAFilterNearest;
            created.edgeAntialiasingMask = 0;
            created.opaque = YES;
            state->layer = created;
        }

        const bool host_changed = state->attached_host != host || host.layer != state->layer;
        if (host_changed) {
            if (state->attached_host != nil && state->attached_host.layer == state->layer) {
                state->attached_host.layer = nil;
            }
            host.layer = state->layer;
            state->attached_host = host;
        }

        const CGRect window_bounds = host.windowLayer != nil ? host.windowLayer.bounds : CGRectZero;
        const CGFloat frame_w =
            target_w > 0 ? static_cast<CGFloat>(target_w) : window_bounds.size.width;
        const CGFloat frame_h =
            target_h > 0 ? static_cast<CGFloat>(target_h) : window_bounds.size.height;
        const CGFloat frame_x = static_cast<CGFloat>(target_x);
        const CGFloat frame_y =
            window_bounds.size.height > 0.0
                ? (window_bounds.size.height - static_cast<CGFloat>(target_y) - frame_h)
                : 0.0;
        const CGRect desired_frame = CGRectMake(frame_x, frame_y, frame_w, frame_h);

        [CATransaction begin];
        [CATransaction setDisableActions:YES];
        if (!CGRectEqualToRect(state->layer.frame, desired_frame) && frame_w > 0.0 &&
            frame_h > 0.0) {
            state->layer.frame = desired_frame;
        }
        /* open592-lint-ignore(doc-comments-only): CoreAnimation may treat assigning the same
         * IOSurfaceRef pointer as a no-op when a double-buffer slot repeats across dropped frames.
         */
        if (state->layer.contents == (__bridge id)surface) {
            state->layer.contents = nil;
        }
        state->layer.contents = (__bridge id)surface;
        [CATransaction commit];

        if (!state->logged_attach) {
            state->logged_attach = true;
            state->logger.info(
                "sw3d.macos.layer_attached", "Attached macOS IOSurface CALayer for sw3d.",
                {
                    {.key = "canvas_x", .value = static_cast<std::int64_t>(target_x)},
                    {.key = "canvas_y", .value = static_cast<std::int64_t>(target_y)},
                    {.key = "canvas_w", .value = static_cast<std::int64_t>(target_w)},
                    {.key = "canvas_h", .value = static_cast<std::int64_t>(target_h)},
                    {.key = "window_w",
                     .value = static_cast<std::int64_t>(window_bounds.size.width)},
                    {.key = "window_h",
                     .value = static_cast<std::int64_t>(window_bounds.size.height)},
                });
        }

        CFRelease(surface);
    }
}

void detach_on_main_thread(const std::shared_ptr<PresenterState>& state) noexcept {
    @autoreleasepool {
        if (state->attached_host != nil && state->attached_host.layer == state->layer) {
            state->attached_host.layer = nil;
        }
        state->attached_host = nil;
        state->layer = nil;
        std::scoped_lock lock{state->mutex};
        state->pending_host = nil;
    }
}

class CaLayerPresenter final : public SurfacePresenter {
  public:
    explicit CaLayerPresenter(open592::logging::Logger logger)
        : state_(std::make_shared<PresenterState>(std::move(logger))) {
    }

    ~CaLayerPresenter() override {
        release();
    }

    std::expected<void, SurfaceError> present(const NativeSurfaceTarget& target,
                                              const std::uint32_t* pixels, std::int32_t fb_width,
                                              std::int32_t fb_height, std::int32_t, std::int32_t,
                                              std::int32_t, std::int32_t) noexcept override {
        if (pixels == nullptr || fb_width <= 0 || fb_height <= 0 || target.layer_host == 0U) {
            return {};
        }

        @autoreleasepool {
            if (!ensure_surfaces(fb_width, fb_height)) {
                return std::unexpected(SurfaceError::PlatformError);
            }

            IOSurfaceRef slot = surfaces_[back_index_];
            back_index_ = 1U - back_index_;

            if (IOSurfaceLock(slot, 0U, nullptr) != kIOReturnSuccess) {
                return std::unexpected(SurfaceError::PlatformError);
            }

            auto* dst_bytes = static_cast<std::uint8_t*>(IOSurfaceGetBaseAddress(slot));
            const std::size_t dst_stride = IOSurfaceGetBytesPerRow(slot);
            const auto width = static_cast<std::size_t>(fb_width);
            const auto height = static_cast<std::size_t>(fb_height);
            if (dst_bytes != nullptr) {
                for (std::size_t row = 0U; row < height; ++row) {
                    const std::uint32_t* src_row = pixels + row * width;
                    auto* dst_row = reinterpret_cast<std::uint32_t*>(dst_bytes + row * dst_stride);
                    for (std::size_t col = 0U; col < width; ++col) {
                        dst_row[col] = src_row[col] | kOpaqueAlphaMask;
                    }
                }
            }

            IOSurfaceUnlock(slot, 0U, nullptr);
            CFRetain(slot);

            id<JAWT_SurfaceLayers> surface_layers =
                (__bridge id<JAWT_SurfaceLayers>)reinterpret_cast<void*>(target.layer_host);
            bool should_dispatch = false;
            {
                std::scoped_lock lock{state_->mutex};
                if (state_->released) {
                    CFRelease(slot);
                    return {};
                }
                if (state_->pending_surface != nullptr) {
                    CFRelease(state_->pending_surface);
                }
                state_->pending_surface = slot;
                state_->pending_host = surface_layers;
                state_->pending_x = target.x;
                state_->pending_y = target.y;
                state_->pending_width = target.width > 0 ? target.width : fb_width;
                state_->pending_height = target.height > 0 ? target.height : fb_height;
                if (!state_->flush_scheduled) {
                    state_->flush_scheduled = true;
                    should_dispatch = true;
                }
            }

            if (should_dispatch) {
                auto state = state_;
                if ([NSThread isMainThread]) {
                    flush_pending_on_main_thread(state);
                } else {
                    dispatch_async(dispatch_get_main_queue(), ^{
                      flush_pending_on_main_thread(state);
                    });
                }
            }

            return {};
        }
    }

    void release() noexcept override {
        @autoreleasepool {
            destroy_surfaces();

            {
                std::scoped_lock lock{state_->mutex};
                if (state_->released) {
                    return;
                }
                state_->released = true;
                if (state_->pending_surface != nullptr) {
                    CFRelease(state_->pending_surface);
                    state_->pending_surface = nullptr;
                }
            }

            auto state = state_;
            if ([NSThread isMainThread]) {
                detach_on_main_thread(state);
            } else {
                dispatch_async(dispatch_get_main_queue(), ^{
                  detach_on_main_thread(state);
                });
            }
        }
    }

  private:
    [[nodiscard]] bool ensure_surfaces(std::int32_t width, std::int32_t height) noexcept {
        if (surface_width_ == width && surface_height_ == height && surfaces_[0] != nullptr &&
            surfaces_[1] != nullptr) {
            return true;
        }
        destroy_surfaces();
        surfaces_[0] = create_bgra_iosurface(width, height);
        surfaces_[1] = create_bgra_iosurface(width, height);
        if (surfaces_[0] == nullptr || surfaces_[1] == nullptr) {
            destroy_surfaces();
            return false;
        }
        surface_width_ = width;
        surface_height_ = height;
        back_index_ = 0U;
        return true;
    }

    void destroy_surfaces() noexcept {
        for (IOSurfaceRef& surface : surfaces_) {
            if (surface != nullptr) {
                CFRelease(surface);
                surface = nullptr;
            }
        }
        surface_width_ = 0;
        surface_height_ = 0;
        back_index_ = 0U;
    }

    std::shared_ptr<PresenterState> state_;
    std::array<IOSurfaceRef, 2> surfaces_{nullptr, nullptr};
    std::int32_t surface_width_ = 0;
    std::int32_t surface_height_ = 0;
    std::size_t back_index_ = 0U;
};

}

std::unique_ptr<SurfacePresenter> create_platform_presenter(open592::logging::Logger logger) {
    return std::make_unique<CaLayerPresenter>(std::move(logger));
}

}
