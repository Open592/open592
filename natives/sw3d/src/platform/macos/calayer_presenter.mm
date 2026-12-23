#include "open592/sw3d/surface.hpp"

#import <Cocoa/Cocoa.h>
#import <CoreGraphics/CoreGraphics.h>
#import <QuartzCore/QuartzCore.h>
#include <cstdint>
#include <cstring>
#include <expected>
#include <jawt_md.h>
#include <memory>
#include <utility>

namespace open592::sw3d {

namespace {

class CaLayerPresenter final : public SurfacePresenter {
  public:
    explicit CaLayerPresenter(open592::logging::Logger logger) : logger_(std::move(logger)) {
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

        const std::size_t byte_count =
            static_cast<std::size_t>(fb_width) * static_cast<std::size_t>(fb_height) * 4U;
        CFDataRef data = CFDataCreate(kCFAllocatorDefault, reinterpret_cast<const UInt8*>(pixels),
                                      static_cast<CFIndex>(byte_count));
        if (data == nullptr) {
            return std::unexpected(SurfaceError::PlatformError);
        }

        CGDataProviderRef provider = CGDataProviderCreateWithCFData(data);
        CFRelease(data);
        if (provider == nullptr) {
            return std::unexpected(SurfaceError::PlatformError);
        }

        CGColorSpaceRef color_space = CGColorSpaceCreateDeviceRGB();
        const CGBitmapInfo bitmap_info = static_cast<CGBitmapInfo>(kCGBitmapByteOrder32Little) |
                                         static_cast<CGBitmapInfo>(kCGImageAlphaNoneSkipFirst);
        CGImageRef image =
            CGImageCreate(static_cast<std::size_t>(fb_width), static_cast<std::size_t>(fb_height),
                          8U, 32U, static_cast<std::size_t>(fb_width) * 4U, color_space,
                          bitmap_info, provider, nullptr, false, kCGRenderingIntentDefault);
        CGColorSpaceRelease(color_space);
        CGDataProviderRelease(provider);
        if (image == nullptr) {
            return std::unexpected(SurfaceError::PlatformError);
        }

        id<JAWT_SurfaceLayers> surface_layers =
            (__bridge id<JAWT_SurfaceLayers>)reinterpret_cast<void*>(target.layer_host);
        if (layer_ == nil) {
            layer_ = [CALayer layer];
            layer_.contentsGravity = kCAGravityResize;
            surface_layers.layer = layer_;
        }

        [CATransaction begin];
        [CATransaction setDisableActions:YES];
        layer_.contents = (__bridge id)image;
        [CATransaction commit];

        CGImageRelease(image);
        return {};
    }

    void release() noexcept override {
        layer_ = nil;
    }

  private:
    open592::logging::Logger logger_;
    CALayer* layer_ = nil;
};

}

std::unique_ptr<SurfacePresenter> create_platform_presenter(open592::logging::Logger logger) {
    return std::make_unique<CaLayerPresenter>(std::move(logger));
}

}
