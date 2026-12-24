#include "open592/jaggl/surface.hpp"
#include "open592/logging/logger.hpp"

#import <Cocoa/Cocoa.h>
#import <IOSurface/IOSurface.h>
#import <Metal/Metal.h>
#import <QuartzCore/QuartzCore.h>
#include <algorithm>
#include <cstddef>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <jawt_md.h>

@interface Open592MockGlSurfaceLayers : NSObject <JAWT_SurfaceLayers>
@property(strong) CALayer* layer;
@property(strong, readonly) CALayer* windowLayer;
- (instancetype)initWithWindowSize:(CGSize)size;
@end

@implementation Open592MockGlSurfaceLayers {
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

using namespace open592::jaggl;

int g_failures = 0;

void expect(bool condition, const char* message) {
    if (!condition) {
        std::fprintf(stderr, "FAIL: %s\n", message);
        ++g_failures;
    }
}

[[nodiscard]] open592::logging::Logger make_test_logger() {
    open592::logging::LogConfig cfg{};
    cfg.service = "jaggl_macos_context_test";
    cfg.level = open592::logging::LogLevel::Error;
    cfg.console_mode = open592::logging::ConsoleLogMode::Off;
    return open592::logging::Logger{std::move(cfg), "jaggl_macos_context_test", {}};
}

void test_calayer_nearest_filtering_and_fixed_surface() {
    @autoreleasepool {
        Open592MockGlSurfaceLayers* host =
            [[Open592MockGlSurfaceLayers alloc] initWithWindowSize:CGSizeMake(1200.0, 800.0)];

        auto context = create_platform_context(make_test_logger());
        expect(context != nullptr, "create_platform_context returns macOS CGL context");

        NativeSurfaceTarget target{};
        target.layer_host = reinterpret_cast<std::uintptr_t>((__bridge void*)host);
        target.x = 217;
        target.y = 0;
        target.width = 765;
        target.height = 503;

        ContextDescriptor desc{};
        desc.red_bits = 8;
        desc.green_bits = 8;
        desc.blue_bits = 8;
        desc.depth_bits = 24;
        desc.stencil_bits = 0;
        desc.samples = 0;

        auto init_result = context->initialize(target, desc);
        expect(init_result.has_value(), "CGL context initializes for fixed 765x503 target");
        if (!init_result.has_value()) {
            return;
        }

        CALayer* container = host.layer;
        expect(container != nil, "container CALayer is attached to JAWT host");
        if (container == nil) {
            context->release();
            return;
        }

        expect([container.magnificationFilter isEqualToString:kCAFilterNearest],
               "container CALayer uses nearest-neighbor magnification");
        expect([container.minificationFilter isEqualToString:kCAFilterNearest],
               "container CALayer uses nearest-neighbor minification");
        expect(container.sublayers.count == 1U, "container CALayer owns one flipped contentLayer");

        CALayer* content = container.sublayers.firstObject;
        expect(content != nil, "contentLayer exists");
        if (content != nil) {
            expect([content.magnificationFilter isEqualToString:kCAFilterNearest],
                   "contentLayer uses nearest-neighbor magnification for Retina crispness");
            expect([content.minificationFilter isEqualToString:kCAFilterNearest],
                   "contentLayer uses nearest-neighbor minification for Retina crispness");
        }

        auto current_result = context->make_current();
        expect(current_result.has_value(), "CGL make_current succeeds");
        context->swap_buffers();

        if (content != nil) {
            IOSurfaceRef surface = (__bridge IOSurfaceRef)content.contents;
            expect(surface != nullptr, "swap_buffers attaches IOSurface to contentLayer");
            if (surface != nullptr) {
                const std::size_t actual_bpr = IOSurfaceGetBytesPerRow(surface);
                const std::size_t required_bpr = std::max<std::size_t>(
                    765U * 4U, IOSurfaceAlignProperty(kIOSurfaceBytesPerRow, 765U * 4U));
                expect(IOSurfaceGetWidth(surface) == 765U && IOSurfaceGetHeight(surface) == 503U,
                       "presented OpenGL IOSurface has 765x503 dimensions");
                expect(actual_bpr >= required_bpr && (actual_bpr % 64U) == 0U,
                       "presented OpenGL IOSurface satisfies Metal row stride alignment");
                id<MTLDevice> metal_device = MTLCreateSystemDefaultDevice();
                if (metal_device != nil) {
                    MTLTextureDescriptor* tex_desc = [MTLTextureDescriptor
                        texture2DDescriptorWithPixelFormat:MTLPixelFormatBGRA8Unorm
                                                     width:765U
                                                    height:503U
                                                 mipmapped:NO];
                    tex_desc.storageMode = MTLStorageModeShared;
                    id<MTLTexture> texture = [metal_device newTextureWithDescriptor:tex_desc
                                                                          iosurface:surface
                                                                              plane:0];
                    expect(texture != nil, "Metal accepts presented OpenGL IOSurface");
                }
            }
        }

        context->detach();
        context->release();
        expect(host.layer == nil, "release detaches OpenGL container CALayer from JAWT host");
    }
}

}

int main() {
    test_calayer_nearest_filtering_and_fixed_surface();
    if (g_failures > 0) {
        std::fprintf(stderr, "open592_jaggl_macos_context_test failed with %d error(s)\n",
                     g_failures);
        return EXIT_FAILURE;
    }
    return EXIT_SUCCESS;
}
