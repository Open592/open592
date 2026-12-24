#include "open592/logging/logger.hpp"
#include "open592/sw3d/surface.hpp"

#import <Cocoa/Cocoa.h>
#import <IOSurface/IOSurface.h>
#import <Metal/Metal.h>
#import <QuartzCore/QuartzCore.h>
#include <algorithm>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <initializer_list>
#include <jawt_md.h>
#include <vector>

@interface Open592MockSurfaceLayers : NSObject <JAWT_SurfaceLayers>
@property(strong) CALayer* layer;
@property(strong, readonly) CALayer* windowLayer;
- (instancetype)initWithWindowSize:(CGSize)size;
@end

@implementation Open592MockSurfaceLayers {
    CALayer* _layer;
    CALayer* _windowLayer;
}

- (instancetype)initWithWindowSize:(CGSize)size {
    self = [super init];
    if (self != nil) {
        _windowLayer = [CALayer layer];
        _windowLayer.bounds = CGRectMake(0.0, 0.0, size.width, size.height);
    }
    return self;
}

- (CALayer*)windowLayer {
    return _windowLayer;
}

- (CALayer*)layer {
    return _layer;
}

- (void)setLayer:(CALayer*)newLayer {
    if (_layer == newLayer) {
        return;
    }
    if (_layer != nil) {
        [_layer removeFromSuperlayer];
    }
    _layer = newLayer;
    if (_layer != nil && _windowLayer != nil) {
        [_windowLayer addSublayer:_layer];
    }
}

@end

namespace {

using namespace open592::sw3d;

int g_failures = 0;

void expect(bool condition, const char* message) {
    if (!condition) {
        std::fprintf(stderr, "FAIL: %s\n", message);
        ++g_failures;
    }
}

[[nodiscard]] open592::logging::Logger make_test_logger() {
    open592::logging::LogConfig cfg{};
    cfg.service = "sw3d_macos_presenter_test";
    cfg.level = open592::logging::LogLevel::Error;
    cfg.console_mode = open592::logging::ConsoleLogMode::Off;
    return open592::logging::Logger{std::move(cfg), "sw3d_macos_presenter_test", {}};
}

[[nodiscard]] std::uint32_t expected_pixel(std::int32_t x, std::int32_t y) noexcept {
    const std::uint32_t r = static_cast<std::uint32_t>((x * 7 + 13) & 0xFF);
    const std::uint32_t g = static_cast<std::uint32_t>((y * 11 + 29) & 0xFF);
    const std::uint32_t b = static_cast<std::uint32_t>(((x ^ y) * 5 + 53) & 0xFF);
    return 0xFF000000U | (r << 16U) | (g << 8U) | b;
}

[[nodiscard]] std::vector<std::uint32_t> build_pattern(std::int32_t width, std::int32_t height) {
    std::vector<std::uint32_t> pixels(static_cast<std::size_t>(width) *
                                      static_cast<std::size_t>(height));
    for (std::int32_t y = 0; y < height; ++y) {
        for (std::int32_t x = 0; x < width; ++x) {
            pixels[static_cast<std::size_t>(y) * static_cast<std::size_t>(width) +
                   static_cast<std::size_t>(x)] = expected_pixel(x, y) & 0x00FFFFFFU;
        }
    }
    return pixels;
}

void verify_presented_surface(Open592MockSurfaceLayers* host, id<MTLDevice> metal_device,
                              std::int32_t expected_w, std::int32_t expected_h,
                              CGRect expected_frame, const char* label) {
    CALayer* layer = host.layer;
    expect(layer != nil, label);
    if (layer == nil) {
        return;
    }

    expect(layer.superlayer == host.windowLayer, "presented CALayer is attached to windowLayer");
    expect([layer.magnificationFilter isEqualToString:kCAFilterNearest],
           "presented CALayer uses nearest-neighbor magnification for Retina crispness");
    expect([layer.minificationFilter isEqualToString:kCAFilterNearest],
           "presented CALayer uses nearest-neighbor minification for Retina crispness");
    expect(std::fabs(layer.frame.origin.x - expected_frame.origin.x) < 0.5 &&
               std::fabs(layer.frame.origin.y - expected_frame.origin.y) < 0.5 &&
               std::fabs(layer.frame.size.width - expected_frame.size.width) < 0.5 &&
               std::fabs(layer.frame.size.height - expected_frame.size.height) < 0.5,
           "presented CALayer frame matches window-relative canvas bounds");

    IOSurfaceRef surface = (__bridge IOSurfaceRef)layer.contents;
    expect(surface != nullptr, "presented CALayer holds an IOSurface");
    if (surface == nullptr) {
        return;
    }

    const std::size_t actual_w = IOSurfaceGetWidth(surface);
    const std::size_t actual_h = IOSurfaceGetHeight(surface);
    const std::size_t actual_bpr = IOSurfaceGetBytesPerRow(surface);
    const std::size_t unaligned_bpr = static_cast<std::size_t>(expected_w) * 4U;
    const std::size_t required_bpr = std::max<std::size_t>(
        unaligned_bpr, IOSurfaceAlignProperty(kIOSurfaceBytesPerRow, unaligned_bpr));

    expect(actual_w == static_cast<std::size_t>(expected_w), "IOSurface width matches framebuffer");
    expect(actual_h == static_cast<std::size_t>(expected_h),
           "IOSurface height matches framebuffer");
    expect(actual_bpr >= required_bpr, "IOSurface bytesPerRow satisfies IOSurfaceAlignProperty");
    expect((actual_bpr % 16U) == 0U && (actual_bpr % 64U) == 0U,
           "IOSurface bytesPerRow is aligned for Metal and CoreAnimation");

    if (IOSurfaceLock(surface, kIOSurfaceLockReadOnly, nullptr) == kIOReturnSuccess) {
        const auto* base = static_cast<const std::uint8_t*>(IOSurfaceGetBaseAddress(surface));
        expect(base != nullptr, "IOSurface base address is non-null");
        if (base != nullptr) {
            const auto sample = [&](std::int32_t x, std::int32_t y) noexcept {
                const auto* row = reinterpret_cast<const std::uint32_t*>(
                    base + static_cast<std::size_t>(y) * actual_bpr);
                return row[static_cast<std::size_t>(x)];
            };
            expect(sample(0, 0) == expected_pixel(0, 0),
                   "top-left pixel matches with opaque alpha");
            expect(sample(expected_w - 1, 0) == expected_pixel(expected_w - 1, 0),
                   "top-right pixel matches with opaque alpha");
            expect(sample(0, expected_h - 1) == expected_pixel(0, expected_h - 1),
                   "bottom-left pixel matches across aligned row stride");
            expect(sample(expected_w - 1, expected_h - 1) ==
                       expected_pixel(expected_w - 1, expected_h - 1),
                   "bottom-right pixel matches across aligned row stride");
        }
        IOSurfaceUnlock(surface, kIOSurfaceLockReadOnly, nullptr);
    } else {
        expect(false, "IOSurfaceLock for readback succeeded");
    }

    if (metal_device != nil) {
        MTLTextureDescriptor* desc = [MTLTextureDescriptor
            texture2DDescriptorWithPixelFormat:MTLPixelFormatBGRA8Unorm
                                         width:static_cast<NSUInteger>(expected_w)
                                        height:static_cast<NSUInteger>(expected_h)
                                     mipmapped:NO];
        desc.storageMode = MTLStorageModeShared;
        id<MTLTexture> texture = [metal_device newTextureWithDescriptor:desc
                                                              iosurface:surface
                                                                  plane:0];
        expect(texture != nil, "Metal accepts presented IOSurface as BGRA8Unorm texture");
    }
}

void test_resizable_to_fixed_and_odd_widths() {
    @autoreleasepool {
        id<MTLDevice> metal_device = MTLCreateSystemDefaultDevice();
        Open592MockSurfaceLayers* host =
            [[Open592MockSurfaceLayers alloc] initWithWindowSize:CGSizeMake(1200.0, 800.0)];

        auto presenter = create_platform_presenter(make_test_logger());
        expect(presenter != nullptr, "create_platform_presenter returns macOS presenter");

        const auto resizable_pixels = build_pattern(1200, 800);
        NativeSurfaceTarget resizable_target{};
        resizable_target.layer_host = reinterpret_cast<std::uintptr_t>((__bridge void*)host);
        resizable_target.x = 0;
        resizable_target.y = 0;
        resizable_target.width = 1200;
        resizable_target.height = 800;

        auto res = presenter->present(resizable_target, resizable_pixels.data(), 1200, 800, 0, 0,
                                      1200, 800);
        expect(res.has_value(), "resizable present succeeds");
        verify_presented_surface(host, metal_device, 1200, 800, CGRectMake(0.0, 0.0, 1200.0, 800.0),
                                 "resizable 1200x800 CALayer attached");

        const auto fixed_pixels = build_pattern(765, 503);
        NativeSurfaceTarget fixed_target{};
        fixed_target.layer_host = reinterpret_cast<std::uintptr_t>((__bridge void*)host);
        fixed_target.x = 217;
        fixed_target.y = 0;
        fixed_target.width = 765;
        fixed_target.height = 503;

        res = presenter->present(fixed_target, fixed_pixels.data(), 765, 503, 0, 0, 765, 503);
        expect(res.has_value(), "fixed 765x503 present succeeds");
        verify_presented_surface(host, metal_device, 765, 503,
                                 CGRectMake(217.0, 297.0, 765.0, 503.0),
                                 "fixed 765x503 CALayer attached");

        presenter->release();
        expect(host.layer == nil, "release detaches CALayer from old JAWT host");

        Open592MockSurfaceLayers* replaced_host =
            [[Open592MockSurfaceLayers alloc] initWithWindowSize:CGSizeMake(1200.0, 800.0)];
        auto replacement = create_platform_presenter(make_test_logger());
        NativeSurfaceTarget replaced_target = fixed_target;
        replaced_target.layer_host =
            reinterpret_cast<std::uintptr_t>((__bridge void*)replaced_host);

        res = replacement->present(replaced_target, fixed_pixels.data(), 765, 503, 0, 0, 765, 503);
        expect(res.has_value(), "replacement canvas fixed 765x503 present succeeds");
        verify_presented_surface(replaced_host, metal_device, 765, 503,
                                 CGRectMake(217.0, 297.0, 765.0, 503.0),
                                 "replacement canvas fixed 765x503 CALayer attached");

        for (std::int32_t odd_width : {1, 766, 767, 1001}) {
            const auto pixels = build_pattern(odd_width, 64);
            NativeSurfaceTarget target{};
            target.layer_host = reinterpret_cast<std::uintptr_t>((__bridge void*)replaced_host);
            target.x = 0;
            target.y = 0;
            target.width = odd_width;
            target.height = 64;
            res = replacement->present(target, pixels.data(), odd_width, 64, 0, 0, odd_width, 64);
            expect(res.has_value(), "odd-width present succeeds");
            verify_presented_surface(
                replaced_host, metal_device, odd_width, 64,
                CGRectMake(0.0, 800.0 - 64.0, static_cast<CGFloat>(odd_width), 64.0),
                "odd-width CALayer attached");
        }

        replacement->release();
        expect(replaced_host.layer == nil, "replacement release detaches CALayer");
    }
}

}

int main() {
    test_resizable_to_fixed_and_odd_widths();
    if (g_failures > 0) {
        std::fprintf(stderr, "open592_sw3d_macos_presenter_test failed with %d error(s)\n",
                     g_failures);
        return EXIT_FAILURE;
    }
    return EXIT_SUCCESS;
}
