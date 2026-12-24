#include "open592/jaggl/surface.hpp"

#import <Cocoa/Cocoa.h>
#import <IOSurface/IOSurface.h>
#import <OpenGL/CGLIOSurface.h>
#import <OpenGL/OpenGL.h>
#import <OpenGL/gl.h>
#import <OpenGL/glext.h>
#import <QuartzCore/QuartzCore.h>
#include <algorithm>
#include <array>
#include <atomic>
#include <cmath>
#include <cstdint>
#include <dispatch/dispatch.h>
#include <dlfcn.h>
#include <expected>
#include <jawt_md.h>
#include <memory>
#include <mutex>
#include <string>
#include <string_view>
#include <unordered_map>
#include <utility>

@interface Open592GlContainerLayer : CALayer {
  @public
    std::atomic<std::int32_t> logical_width_;
    std::atomic<std::int32_t> logical_height_;
}
@property(nonatomic, strong) CALayer* contentLayer;
@end

@implementation Open592GlContainerLayer

- (instancetype)init {
    self = [super init];
    if (self != nil) {
        logical_width_.store(0, std::memory_order_relaxed);
        logical_height_.store(0, std::memory_order_relaxed);
        self.opaque = YES;
        self.backgroundColor = CGColorGetConstantColor(kCGColorBlack);
        /* open592-lint-ignore(doc-comments-only): Revision 592 renders 1x logical UI bitmaps
         * and fonts; nearest-neighbor CALayer filtering preserves crisp 2x integer pixel
         * scaling on macOS Retina displays (matching Safe Mode) instead of bilinear blur.
         */
        self.magnificationFilter = kCAFilterNearest;
        self.minificationFilter = kCAFilterNearest;
        self.edgeAntialiasingMask = 0;

        CALayer* child = [CALayer layer];
        child.contentsGravity = kCAGravityResize;
        child.magnificationFilter = kCAFilterNearest;
        child.minificationFilter = kCAFilterNearest;
        child.edgeAntialiasingMask = 0;
        child.opaque = YES;
        child.transform = CATransform3DMakeScale(1.0, -1.0, 1.0);
        [self addSublayer:child];
        self.contentLayer = child;
    }
    return self;
}

- (void)setBounds:(CGRect)bounds {
    [super setBounds:bounds];
    const auto w = static_cast<std::int32_t>(std::lround(bounds.size.width));
    const auto h = static_cast<std::int32_t>(std::lround(bounds.size.height));
    if (w > 0 && h > 0) {
        logical_width_.store(w, std::memory_order_release);
        logical_height_.store(h, std::memory_order_release);
    }
    if (self.contentLayer != nil) {
        [CATransaction begin];
        [CATransaction setDisableActions:YES];
        self.contentLayer.bounds = bounds;
        self.contentLayer.position = CGPointMake(CGRectGetMidX(bounds), CGRectGetMidY(bounds));
        [CATransaction commit];
    }
}

@end

namespace open592::jaggl {

namespace {

constexpr std::uint32_t kPixelFormatBgra = 0x42475241U;

struct LayerHostState final {
    std::mutex mutex;
    bool released = false;
    bool flush_scheduled = false;
    IOSurfaceRef pending_surface = nullptr;
    std::int32_t initial_x = 0;
    std::int32_t initial_y = 0;
    std::int32_t initial_width = 1;
    std::int32_t initial_height = 1;
    __strong id<JAWT_SurfaceLayers> host = nil;
    __strong Open592GlContainerLayer* container = nil;

    ~LayerHostState() {
        if (pending_surface != nullptr) {
            CFRelease(pending_surface);
            pending_surface = nullptr;
        }
    }
};

[[nodiscard]] IOSurfaceRef create_bgra_iosurface(std::int32_t width, std::int32_t height) noexcept {
    if (width <= 0 || height <= 0) {
        return nullptr;
    }
    const std::size_t bytes_per_element = 4U;
    const std::size_t unaligned_row = static_cast<std::size_t>(width) * bytes_per_element;
    const std::size_t aligned_row = std::max<std::size_t>(
        unaligned_row, IOSurfaceAlignProperty(kIOSurfaceBytesPerRow, unaligned_row));
    const std::size_t bytes_per_row = (aligned_row + 63U) & ~std::size_t{63U};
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

void attach_layer_on_main_thread(const std::shared_ptr<LayerHostState>& state) noexcept {
    if (state == nullptr) {
        return;
    }
    @autoreleasepool {
        id<JAWT_SurfaceLayers> host = nil;
        Open592GlContainerLayer* container = nil;
        std::int32_t x = 0;
        std::int32_t y = 0;
        std::int32_t w = 1;
        std::int32_t h = 1;
        {
            std::scoped_lock lock{state->mutex};
            if (state->released) {
                return;
            }
            host = state->host;
            container = state->container;
            x = state->initial_x;
            y = state->initial_y;
            w = state->initial_width;
            h = state->initial_height;
        }
        if (host == nil || container == nil) {
            return;
        }

        if (host.layer != container) {
            host.layer = container;
        }

        const CGRect window_bounds = host.windowLayer != nil ? host.windowLayer.bounds : CGRectZero;
        const CGFloat frame_w = w > 0 ? static_cast<CGFloat>(w) : window_bounds.size.width;
        const CGFloat frame_h = h > 0 ? static_cast<CGFloat>(h) : window_bounds.size.height;
        const CGFloat frame_x = static_cast<CGFloat>(x);
        const CGFloat frame_y =
            window_bounds.size.height > 0.0
                ? (window_bounds.size.height - static_cast<CGFloat>(y) - frame_h)
                : 0.0;
        if (frame_w > 0.0 && frame_h > 0.0) {
            [CATransaction begin];
            [CATransaction setDisableActions:YES];
            container.frame = CGRectMake(frame_x, frame_y, frame_w, frame_h);
            [CATransaction commit];
        }
    }
}

void flush_surface_on_main_thread(const std::shared_ptr<LayerHostState>& state) noexcept {
    if (state == nullptr) {
        return;
    }
    @autoreleasepool {
        IOSurfaceRef surface = nullptr;
        id<JAWT_SurfaceLayers> host = nil;
        Open592GlContainerLayer* container = nil;
        bool is_released = false;
        {
            std::scoped_lock lock{state->mutex};
            state->flush_scheduled = false;
            is_released = state->released;
            if (!is_released) {
                surface = state->pending_surface;
                state->pending_surface = nullptr;
                host = state->host;
                container = state->container;
            }
        }

        if (is_released || surface == nullptr || container == nil) {
            if (surface != nullptr) {
                CFRelease(surface);
            }
            return;
        }

        if (host != nil && host.layer != container) {
            attach_layer_on_main_thread(state);
        }

        [CATransaction begin];
        [CATransaction setDisableActions:YES];
        /* open592-lint-ignore(doc-comments-only): CoreAnimation may treat assigning the same
         * IOSurfaceRef pointer as a no-op when a double-buffer slot repeats across dropped frames.
         */
        if (container.contentLayer.contents == (__bridge id)surface) {
            container.contentLayer.contents = nil;
        }
        container.contentLayer.contents = (__bridge id)surface;
        [CATransaction commit];

        CFRelease(surface);
    }
}

void detach_layer_on_main_thread(const std::shared_ptr<LayerHostState>& state) noexcept {
    if (state == nullptr) {
        return;
    }
    @autoreleasepool {
        id<JAWT_SurfaceLayers> host = nil;
        Open592GlContainerLayer* container = nil;
        {
            std::scoped_lock lock{state->mutex};
            host = state->host;
            container = state->container;
            state->host = nil;
            state->container = nil;
        }
        if (host != nil && host.layer == container) {
            host.layer = nil;
        }
    }
}

struct SwapSlot final {
    IOSurfaceRef io_surface = nullptr;
    GLuint texture = 0U;
    GLuint fbo = 0U;
};

struct SurfaceEntry final {
    std::shared_ptr<LayerHostState> layer_state;
    std::int32_t width = 1;
    std::int32_t height = 1;
    std::int32_t active_samples = 0;
    std::array<SwapSlot, 2> slots{};
    std::size_t back_index = 0U;
    GLuint depth_stencil_rbo = 0U;
    GLuint msaa_fbo = 0U;
    GLuint msaa_color_rbo = 0U;
    GLuint msaa_depth_rbo = 0U;
    bool initialized_viewport = false;

    [[nodiscard]] GLuint draw_fbo() const noexcept {
        return msaa_fbo != 0U ? msaa_fbo : slots[back_index].fbo;
    }
};

class CaLayerContext final : public GlContext {
  public:
    explicit CaLayerContext(open592::logging::Logger logger) : logger_(std::move(logger)) {
    }

    ~CaLayerContext() override {
        release();
    }

    std::expected<GlSurfaceHandle, SurfaceError>
    initialize(const NativeSurfaceTarget& target,
               const ContextDescriptor& descriptor) noexcept override {
        std::scoped_lock lock{mutex_};
        @autoreleasepool {
            if (target.layer_host == 0U) {
                return std::unexpected(SurfaceError::InvalidHandle);
            }

            release_locked();
            descriptor_ = descriptor;

            const std::int32_t color_bits =
                std::max(24, descriptor.red_bits + descriptor.green_bits + descriptor.blue_bits);
            const CGLPixelFormatAttribute attrs[] = {
                kCGLPFAAccelerated,
                kCGLPFAColorSize,
                static_cast<CGLPixelFormatAttribute>(color_bits),
                kCGLPFADepthSize,
                static_cast<CGLPixelFormatAttribute>(std::max(0, descriptor.depth_bits)),
                kCGLPFAStencilSize,
                static_cast<CGLPixelFormatAttribute>(std::max(0, descriptor.stencil_bits)),
                kCGLPFAAllowOfflineRenderers,
                static_cast<CGLPixelFormatAttribute>(0),
            };

            GLint format_count = 0;
            if (CGLChoosePixelFormat(attrs, &pixel_format_, &format_count) != kCGLNoError ||
                pixel_format_ == nullptr) {
                const CGLPixelFormatAttribute fallback_attrs[] = {
                    kCGLPFAAccelerated,
                    kCGLPFAAllowOfflineRenderers,
                    static_cast<CGLPixelFormatAttribute>(0),
                };
                if (CGLChoosePixelFormat(fallback_attrs, &pixel_format_, &format_count) !=
                        kCGLNoError ||
                    pixel_format_ == nullptr) {
                    return std::unexpected(SurfaceError::ContextCreationFailed);
                }
            }

            if (CGLCreateContext(pixel_format_, nullptr, &cgl_context_) != kCGLNoError ||
                cgl_context_ == nullptr) {
                CGLDestroyPixelFormat(pixel_format_);
                pixel_format_ = nullptr;
                return std::unexpected(SurfaceError::ContextCreationFailed);
            }

            opengl_framework_ =
                dlopen("/System/Library/Frameworks/OpenGL.framework/OpenGL", RTLD_LAZY);

            auto entry = create_surface_entry_locked(target);
            if (!entry.has_value()) {
                release_locked();
                return std::unexpected(entry.error());
            }

            const GlSurfaceHandle handle = next_surface_handle_++;
            surfaces_.emplace(handle, std::move(*entry));
            active_surface_ = handle;

            logger_.info(
                "macos.cgl_initialized", "Initialized macOS CGL/IOSurface CALayer OpenGL context.",
                {
                    {.key = "width", .value = static_cast<std::int64_t>(target.width)},
                    {.key = "height", .value = static_cast<std::int64_t>(target.height)},
                    {.key = "depth_bits",
                     .value = static_cast<std::int64_t>(descriptor.depth_bits)},
                    {.key = "stencil_bits",
                     .value = static_cast<std::int64_t>(descriptor.stencil_bits)},
                    {.key = "samples", .value = static_cast<std::int64_t>(descriptor.samples)},
                });
            return handle;
        }
    }

    std::expected<void, SurfaceError> make_current() noexcept override {
        std::scoped_lock lock{mutex_};
        @autoreleasepool {
            if (cgl_context_ == nullptr) {
                return std::unexpected(SurfaceError::InvalidHandle);
            }
            if (CGLSetCurrentContext(cgl_context_) != kCGLNoError) {
                return std::unexpected(SurfaceError::MakeCurrentFailed);
            }

            if (auto iter = surfaces_.find(active_surface_); iter != surfaces_.end()) {
                if (!ensure_surface_storage_locked(iter->second)) {
                    return std::unexpected(SurfaceError::SurfaceCreationFailed);
                }
                GLint current_fbo = 0;
                glGetIntegerv(GL_FRAMEBUFFER_BINDING_EXT, &current_fbo);
                if (current_fbo == 0) {
                    const GLuint draw_fbo = iter->second.draw_fbo();
                    glBindFramebufferEXT(GL_FRAMEBUFFER_EXT, draw_fbo);
                    glDrawBuffer(GL_COLOR_ATTACHMENT0_EXT);
                    glReadBuffer(GL_COLOR_ATTACHMENT0_EXT);
                }
            }
            return {};
        }
    }

    void detach() noexcept override {
        std::scoped_lock lock{mutex_};
        if (cgl_context_ != nullptr && CGLGetCurrentContext() == cgl_context_) {
            CGLSetCurrentContext(nullptr);
        }
    }

    void swap_buffers() noexcept override {
        std::scoped_lock lock{mutex_};
        @autoreleasepool {
            if (cgl_context_ == nullptr) {
                return;
            }
            auto iter = surfaces_.find(active_surface_);
            if (iter == surfaces_.end()) {
                return;
            }
            SurfaceEntry& surface = iter->second;

            CGLContextObj prev_ctx = CGLGetCurrentContext();
            const bool switched_ctx = prev_ctx != cgl_context_;
            if (switched_ctx && CGLSetCurrentContext(cgl_context_) != kCGLNoError) {
                return;
            }

            if (!ensure_surface_storage_locked(surface)) {
                if (switched_ctx) {
                    CGLSetCurrentContext(prev_ctx);
                }
                return;
            }

            GLint bound_draw = 0;
            GLint bound_read = 0;
            glGetIntegerv(GL_DRAW_FRAMEBUFFER_BINDING_EXT, &bound_draw);
            glGetIntegerv(GL_READ_FRAMEBUFFER_BINDING_EXT, &bound_read);

            const GLuint old_draw_fbo = surface.draw_fbo();
            const std::size_t present_idx = surface.back_index;

            if (surface.msaa_fbo != 0U) {
                resolve_msaa_into_slot_locked(surface, present_idx);
            }

            glFlush();

            IOSurfaceRef presented = surface.slots[present_idx].io_surface;
            if (presented != nullptr) {
                present_iosurface_locked(surface.layer_state, presented);
            }

            surface.back_index = 1U - surface.back_index;
            static_cast<void>(ensure_surface_storage_locked(surface));

            const GLuint new_draw_fbo = surface.draw_fbo();
            const bool restore_draw_to_default =
                bound_draw == 0 || static_cast<GLuint>(bound_draw) == old_draw_fbo;
            const bool restore_read_to_default =
                bound_read == 0 || static_cast<GLuint>(bound_read) == old_draw_fbo;

            glBindFramebufferEXT(GL_DRAW_FRAMEBUFFER_EXT, restore_draw_to_default
                                                              ? new_draw_fbo
                                                              : static_cast<GLuint>(bound_draw));
            glBindFramebufferEXT(GL_READ_FRAMEBUFFER_EXT, restore_read_to_default
                                                              ? new_draw_fbo
                                                              : static_cast<GLuint>(bound_read));

            if (switched_ctx) {
                CGLSetCurrentContext(prev_ctx);
            }
        }
    }

    void set_swap_interval(std::int32_t interval) noexcept override {
        std::scoped_lock lock{mutex_};
        if (cgl_context_ != nullptr) {
            GLint value = interval;
            CGLSetParameter(cgl_context_, kCGLCPSwapInterval, &value);
        }
    }

    std::expected<GlSurfaceHandle, SurfaceError>
    prepare_surface(const NativeSurfaceTarget& target) noexcept override {
        std::scoped_lock lock{mutex_};
        @autoreleasepool {
            if (cgl_context_ == nullptr || target.layer_host == 0U) {
                return std::unexpected(SurfaceError::InvalidHandle);
            }
            auto entry = create_surface_entry_locked(target);
            if (!entry.has_value()) {
                return std::unexpected(entry.error());
            }
            const GlSurfaceHandle handle = next_surface_handle_++;
            surfaces_.emplace(handle, std::move(*entry));
            return handle;
        }
    }

    std::expected<void, SurfaceError> set_surface(GlSurfaceHandle surface) noexcept override {
        std::scoped_lock lock{mutex_};
        @autoreleasepool {
            auto iter = surfaces_.find(surface);
            if (iter == surfaces_.end()) {
                return std::unexpected(SurfaceError::InvalidHandle);
            }
            active_surface_ = surface;
            if (cgl_context_ != nullptr && CGLGetCurrentContext() == cgl_context_) {
                if (!ensure_surface_storage_locked(iter->second)) {
                    return std::unexpected(SurfaceError::SurfaceCreationFailed);
                }
                const GLuint draw_fbo = iter->second.draw_fbo();
                glBindFramebufferEXT(GL_FRAMEBUFFER_EXT, draw_fbo);
                glDrawBuffer(GL_COLOR_ATTACHMENT0_EXT);
                glReadBuffer(GL_COLOR_ATTACHMENT0_EXT);
            }
            return {};
        }
    }

    void release_surface(GlSurfaceHandle surface) noexcept override {
        std::scoped_lock lock{mutex_};
        @autoreleasepool {
            auto iter = surfaces_.find(surface);
            if (iter == surfaces_.end()) {
                return;
            }
            if (active_surface_ == surface) {
                active_surface_ = 0U;
            }
            destroy_surface_entry_locked(iter->second);
            surfaces_.erase(iter);
        }
    }

    void surface_resized(GlSurfaceHandle surface) noexcept override {
        std::scoped_lock lock{mutex_};
        @autoreleasepool {
            auto iter = surfaces_.find(surface);
            if (iter == surfaces_.end() || cgl_context_ == nullptr) {
                return;
            }
            if (CGLGetCurrentContext() == cgl_context_) {
                const GLuint old_fbo = iter->second.draw_fbo();
                GLint bound_fbo = 0;
                glGetIntegerv(GL_FRAMEBUFFER_BINDING_EXT, &bound_fbo);
                static_cast<void>(ensure_surface_storage_locked(iter->second));
                if (bound_fbo == 0 || static_cast<GLuint>(bound_fbo) == old_fbo) {
                    glBindFramebufferEXT(GL_FRAMEBUFFER_EXT, iter->second.draw_fbo());
                }
            }
        }
    }

    std::expected<GlPbufferHandle, SurfaceError> create_pbuffer(std::int32_t,
                                                                std::int32_t) noexcept override {
        return std::unexpected(SurfaceError::Unsupported);
    }

    void set_pbuffer(GlPbufferHandle) noexcept override {
    }

    void release_pbuffer(GlPbufferHandle) noexcept override {
    }

    bool pbuffers_available() const noexcept override {
        return false;
    }

    std::uint32_t default_framebuffer() const noexcept override {
        std::scoped_lock lock{mutex_};
        const auto iter = surfaces_.find(active_surface_);
        if (iter == surfaces_.end()) {
            return 0U;
        }
        return static_cast<std::uint32_t>(iter->second.draw_fbo());
    }

    std::uint32_t resolve_default_read_framebuffer() noexcept override {
        std::scoped_lock lock{mutex_};
        if (cgl_context_ == nullptr || CGLGetCurrentContext() != cgl_context_) {
            return 0U;
        }
        auto iter = surfaces_.find(active_surface_);
        if (iter == surfaces_.end() || iter->second.msaa_fbo == 0U) {
            return 0U;
        }
        SurfaceEntry& surface = iter->second;
        GLint bound_read = 0;
        GLint bound_draw = 0;
        glGetIntegerv(GL_READ_FRAMEBUFFER_BINDING_EXT, &bound_read);
        glGetIntegerv(GL_DRAW_FRAMEBUFFER_BINDING_EXT, &bound_draw);
        if (bound_read != 0 && static_cast<GLuint>(bound_read) != surface.msaa_fbo) {
            return 0U;
        }

        resolve_msaa_into_slot_locked(surface, surface.back_index);

        glBindFramebufferEXT(GL_DRAW_FRAMEBUFFER_EXT, static_cast<GLuint>(bound_draw));
        glBindFramebufferEXT(GL_READ_FRAMEBUFFER_EXT, surface.slots[surface.back_index].fbo);
        glReadBuffer(GL_COLOR_ATTACHMENT0_EXT);
        return static_cast<std::uint32_t>(bound_read != 0 ? bound_read : surface.msaa_fbo);
    }

    void restore_default_read_framebuffer(std::uint32_t previous_fbo) noexcept override {
        std::scoped_lock lock{mutex_};
        if (previous_fbo == 0U || cgl_context_ == nullptr ||
            CGLGetCurrentContext() != cgl_context_) {
            return;
        }
        glBindFramebufferEXT(GL_READ_FRAMEBUFFER_EXT, static_cast<GLuint>(previous_fbo));
    }

    GlProcAddress get_proc_address(std::string_view name) const noexcept override {
        if (name.empty()) {
            return nullptr;
        }
        std::string symbol;
        try {
            symbol.assign(name);
        } catch (...) {
            return nullptr;
        }
        std::scoped_lock lock{mutex_};
        void* handle = opengl_framework_ != nullptr ? opengl_framework_ : RTLD_DEFAULT;
        return reinterpret_cast<GlProcAddress>(dlsym(handle, symbol.c_str()));
    }

    void release() noexcept override {
        std::scoped_lock lock{mutex_};
        @autoreleasepool {
            release_locked();
        }
    }

  private:
    void resolve_msaa_into_slot_locked(const SurfaceEntry& surface,
                                       std::size_t slot_index) noexcept {
        const GLboolean scissor_was_enabled = glIsEnabled(GL_SCISSOR_TEST);
        GLboolean color_mask[4]{GL_TRUE, GL_TRUE, GL_TRUE, GL_TRUE};
        glGetBooleanv(GL_COLOR_WRITEMASK, color_mask);
        if (scissor_was_enabled == GL_TRUE) {
            glDisable(GL_SCISSOR_TEST);
        }
        glColorMask(GL_TRUE, GL_TRUE, GL_TRUE, GL_TRUE);
        glBindFramebufferEXT(GL_READ_FRAMEBUFFER_EXT, surface.msaa_fbo);
        glBindFramebufferEXT(GL_DRAW_FRAMEBUFFER_EXT, surface.slots[slot_index].fbo);
        glBlitFramebufferEXT(0, 0, surface.width, surface.height, 0, 0, surface.width,
                             surface.height, GL_COLOR_BUFFER_BIT, GL_NEAREST);
        glColorMask(color_mask[0], color_mask[1], color_mask[2], color_mask[3]);
        if (scissor_was_enabled == GL_TRUE) {
            glEnable(GL_SCISSOR_TEST);
        }
    }

    std::expected<SurfaceEntry, SurfaceError>
    create_surface_entry_locked(const NativeSurfaceTarget& target) noexcept {
        id<JAWT_SurfaceLayers> host =
            (__bridge id<JAWT_SurfaceLayers>)reinterpret_cast<void*>(target.layer_host);
        if (host == nil) {
            return std::unexpected(SurfaceError::InvalidHandle);
        }

        const std::int32_t initial_w = std::max(1, target.width);
        const std::int32_t initial_h = std::max(1, target.height);

        auto state = std::make_shared<LayerHostState>();
        state->host = host;
        state->initial_x = target.x;
        state->initial_y = target.y;
        state->initial_width = initial_w;
        state->initial_height = initial_h;

        Open592GlContainerLayer* container = [[Open592GlContainerLayer alloc] init];
        container->logical_width_.store(initial_w, std::memory_order_release);
        container->logical_height_.store(initial_h, std::memory_order_release);
        state->container = container;

        auto attach_state = state;
        if ([NSThread isMainThread]) {
            attach_layer_on_main_thread(attach_state);
        } else {
            dispatch_async(dispatch_get_main_queue(), ^{
              attach_layer_on_main_thread(attach_state);
            });
        }

        SurfaceEntry entry{};
        entry.layer_state = std::move(state);
        entry.width = initial_w;
        entry.height = initial_h;
        return entry;
    }

    void present_iosurface_locked(const std::shared_ptr<LayerHostState>& state,
                                  IOSurfaceRef surface) noexcept {
        if (state == nullptr || surface == nullptr) {
            return;
        }
        CFRetain(surface);
        bool should_dispatch = false;
        {
            std::scoped_lock state_lock{state->mutex};
            if (state->released) {
                CFRelease(surface);
                return;
            }
            if (state->pending_surface != nullptr) {
                CFRelease(state->pending_surface);
            }
            state->pending_surface = surface;
            if (!state->flush_scheduled) {
                state->flush_scheduled = true;
                should_dispatch = true;
            }
        }
        if (should_dispatch) {
            std::shared_ptr<LayerHostState> state_copy = state;
            if ([NSThread isMainThread]) {
                flush_surface_on_main_thread(state_copy);
            } else {
                dispatch_async(dispatch_get_main_queue(), ^{
                  flush_surface_on_main_thread(state_copy);
                });
            }
        }
    }

    [[nodiscard]] bool ensure_surface_storage_locked(SurfaceEntry& surface) noexcept {
        std::int32_t desired_w = std::max(1, surface.width);
        std::int32_t desired_h = std::max(1, surface.height);
        if (surface.layer_state != nullptr && surface.layer_state->container != nil) {
            const std::int32_t layer_w =
                surface.layer_state->container->logical_width_.load(std::memory_order_acquire);
            const std::int32_t layer_h =
                surface.layer_state->container->logical_height_.load(std::memory_order_acquire);
            if (layer_w > 0 && layer_h > 0) {
                desired_w = layer_w;
                desired_h = layer_h;
            }
        }

        if (surface.slots[0].fbo != 0U && surface.slots[1].fbo != 0U &&
            surface.width == desired_w && surface.height == desired_h) {
            return true;
        }

        GLint prev_tex_rect = 0;
        GLint prev_rbo = 0;
        GLint prev_draw_fbo = 0;
        GLint prev_read_fbo = 0;
        glGetIntegerv(GL_TEXTURE_BINDING_RECTANGLE_ARB, &prev_tex_rect);
        glGetIntegerv(GL_RENDERBUFFER_BINDING_EXT, &prev_rbo);
        glGetIntegerv(GL_DRAW_FRAMEBUFFER_BINDING_EXT, &prev_draw_fbo);
        glGetIntegerv(GL_READ_FRAMEBUFFER_BINDING_EXT, &prev_read_fbo);

        const GLuint prev_default_fbo = surface.draw_fbo();
        destroy_surface_gl_resources_locked(surface);

        surface.width = desired_w;
        surface.height = desired_h;
        surface.back_index = 0U;

        const bool want_depth_stencil = descriptor_.depth_bits > 0 || descriptor_.stencil_bits > 0;
        const GLenum depth_format =
            descriptor_.stencil_bits > 0 ? GL_DEPTH24_STENCIL8_EXT : GL_DEPTH_COMPONENT24;

        bool ok = true;
        for (SwapSlot& slot : surface.slots) {
            slot.io_surface = create_bgra_iosurface(desired_w, desired_h);
            if (slot.io_surface == nullptr) {
                ok = false;
                break;
            }

            glGenTextures(1, &slot.texture);
            glBindTexture(GL_TEXTURE_RECTANGLE_ARB, slot.texture);
            glTexParameteri(GL_TEXTURE_RECTANGLE_ARB, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
            glTexParameteri(GL_TEXTURE_RECTANGLE_ARB, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
            glTexParameteri(GL_TEXTURE_RECTANGLE_ARB, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
            glTexParameteri(GL_TEXTURE_RECTANGLE_ARB, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);

            const CGLError tex_err = CGLTexImageIOSurface2D(
                cgl_context_, GL_TEXTURE_RECTANGLE_ARB, GL_RGBA, desired_w, desired_h, GL_BGRA,
                GL_UNSIGNED_INT_8_8_8_8_REV, slot.io_surface, 0);
            if (tex_err != kCGLNoError) {
                ok = false;
                break;
            }

            glGenFramebuffersEXT(1, &slot.fbo);
            glBindFramebufferEXT(GL_FRAMEBUFFER_EXT, slot.fbo);
            glFramebufferTexture2DEXT(GL_FRAMEBUFFER_EXT, GL_COLOR_ATTACHMENT0_EXT,
                                      GL_TEXTURE_RECTANGLE_ARB, slot.texture, 0);
        }

        if (ok && descriptor_.samples > 1) {
            GLint max_samples = 0;
            glGetIntegerv(GL_MAX_SAMPLES_EXT, &max_samples);
            const std::int32_t clamped_samples = std::min(descriptor_.samples, max_samples);
            if (clamped_samples > 1) {
                glGenFramebuffersEXT(1, &surface.msaa_fbo);
                glBindFramebufferEXT(GL_FRAMEBUFFER_EXT, surface.msaa_fbo);

                glGenRenderbuffersEXT(1, &surface.msaa_color_rbo);
                glBindRenderbufferEXT(GL_RENDERBUFFER_EXT, surface.msaa_color_rbo);
                glRenderbufferStorageMultisampleEXT(GL_RENDERBUFFER_EXT, clamped_samples, GL_RGBA8,
                                                    desired_w, desired_h);
                glFramebufferRenderbufferEXT(GL_FRAMEBUFFER_EXT, GL_COLOR_ATTACHMENT0_EXT,
                                             GL_RENDERBUFFER_EXT, surface.msaa_color_rbo);

                if (want_depth_stencil) {
                    glGenRenderbuffersEXT(1, &surface.msaa_depth_rbo);
                    glBindRenderbufferEXT(GL_RENDERBUFFER_EXT, surface.msaa_depth_rbo);
                    glRenderbufferStorageMultisampleEXT(GL_RENDERBUFFER_EXT, clamped_samples,
                                                        depth_format, desired_w, desired_h);
                    glFramebufferRenderbufferEXT(GL_FRAMEBUFFER_EXT, GL_DEPTH_ATTACHMENT_EXT,
                                                 GL_RENDERBUFFER_EXT, surface.msaa_depth_rbo);
                    if (descriptor_.stencil_bits > 0) {
                        glFramebufferRenderbufferEXT(GL_FRAMEBUFFER_EXT, GL_STENCIL_ATTACHMENT_EXT,
                                                     GL_RENDERBUFFER_EXT, surface.msaa_depth_rbo);
                    }
                }

                if (glCheckFramebufferStatusEXT(GL_FRAMEBUFFER_EXT) ==
                    GL_FRAMEBUFFER_COMPLETE_EXT) {
                    surface.active_samples = clamped_samples;
                } else {
                    glDeleteFramebuffersEXT(1, &surface.msaa_fbo);
                    glDeleteRenderbuffersEXT(1, &surface.msaa_color_rbo);
                    if (surface.msaa_depth_rbo != 0U) {
                        glDeleteRenderbuffersEXT(1, &surface.msaa_depth_rbo);
                    }
                    surface.msaa_fbo = 0U;
                    surface.msaa_color_rbo = 0U;
                    surface.msaa_depth_rbo = 0U;
                    surface.active_samples = 0;
                }
            }
        }

        if (ok && surface.msaa_fbo == 0U && want_depth_stencil) {
            glGenRenderbuffersEXT(1, &surface.depth_stencil_rbo);
            glBindRenderbufferEXT(GL_RENDERBUFFER_EXT, surface.depth_stencil_rbo);
            glRenderbufferStorageEXT(GL_RENDERBUFFER_EXT, depth_format, desired_w, desired_h);
            for (const SwapSlot& slot : surface.slots) {
                glBindFramebufferEXT(GL_FRAMEBUFFER_EXT, slot.fbo);
                glFramebufferRenderbufferEXT(GL_FRAMEBUFFER_EXT, GL_DEPTH_ATTACHMENT_EXT,
                                             GL_RENDERBUFFER_EXT, surface.depth_stencil_rbo);
                if (descriptor_.stencil_bits > 0) {
                    glFramebufferRenderbufferEXT(GL_FRAMEBUFFER_EXT, GL_STENCIL_ATTACHMENT_EXT,
                                                 GL_RENDERBUFFER_EXT, surface.depth_stencil_rbo);
                }
            }
        }

        if (ok) {
            for (const SwapSlot& slot : surface.slots) {
                glBindFramebufferEXT(GL_FRAMEBUFFER_EXT, slot.fbo);
                if (glCheckFramebufferStatusEXT(GL_FRAMEBUFFER_EXT) !=
                    GL_FRAMEBUFFER_COMPLETE_EXT) {
                    ok = false;
                    break;
                }
            }
        }

        glBindTexture(GL_TEXTURE_RECTANGLE_ARB, static_cast<GLuint>(prev_tex_rect));
        glBindRenderbufferEXT(GL_RENDERBUFFER_EXT, static_cast<GLuint>(prev_rbo));

        if (!ok) {
            destroy_surface_gl_resources_locked(surface);
            glBindFramebufferEXT(GL_DRAW_FRAMEBUFFER_EXT, static_cast<GLuint>(prev_draw_fbo));
            glBindFramebufferEXT(GL_READ_FRAMEBUFFER_EXT, static_cast<GLuint>(prev_read_fbo));
            return false;
        }

        const GLuint active_fbo = surface.draw_fbo();
        const bool bind_new_draw =
            prev_draw_fbo == 0 || static_cast<GLuint>(prev_draw_fbo) == prev_default_fbo;
        const bool bind_new_read =
            prev_read_fbo == 0 || static_cast<GLuint>(prev_read_fbo) == prev_default_fbo;

        glBindFramebufferEXT(GL_DRAW_FRAMEBUFFER_EXT,
                             bind_new_draw ? active_fbo : static_cast<GLuint>(prev_draw_fbo));
        glBindFramebufferEXT(GL_READ_FRAMEBUFFER_EXT,
                             bind_new_read ? active_fbo : static_cast<GLuint>(prev_read_fbo));

        if (!surface.initialized_viewport) {
            surface.initialized_viewport = true;
            glDrawBuffer(GL_COLOR_ATTACHMENT0_EXT);
            glReadBuffer(GL_COLOR_ATTACHMENT0_EXT);
            glViewport(0, 0, desired_w, desired_h);
            glScissor(0, 0, desired_w, desired_h);
            glClearColor(0.0F, 0.0F, 0.0F, 1.0F);
            glClear(GL_COLOR_BUFFER_BIT | GL_DEPTH_BUFFER_BIT);

            const auto* gl_version = reinterpret_cast<const char*>(glGetString(GL_VERSION));
            const auto* gl_renderer = reinterpret_cast<const char*>(glGetString(GL_RENDERER));
            logger_.info(
                "macos.gl_surface_ready",
                "Allocated macOS IOSurface-backed OpenGL framebuffer surface.",
                {
                    {.key = "width", .value = static_cast<std::int64_t>(desired_w)},
                    {.key = "height", .value = static_cast<std::int64_t>(desired_h)},
                    {.key = "samples", .value = static_cast<std::int64_t>(surface.active_samples)},
                    {.key = "gl_version",
                     .value = std::string(gl_version != nullptr ? gl_version : "unknown")},
                    {.key = "gl_renderer",
                     .value = std::string(gl_renderer != nullptr ? gl_renderer : "unknown")},
                });
        }

        return true;
    }

    void destroy_surface_gl_resources_locked(SurfaceEntry& surface) noexcept {
        const bool has_gl_resources =
            surface.msaa_fbo != 0U || surface.msaa_color_rbo != 0U ||
            surface.msaa_depth_rbo != 0U || surface.depth_stencil_rbo != 0U ||
            surface.slots[0].fbo != 0U || surface.slots[1].fbo != 0U ||
            surface.slots[0].texture != 0U || surface.slots[1].texture != 0U;

        if (has_gl_resources && cgl_context_ != nullptr) {
            CGLContextObj prev_ctx = CGLGetCurrentContext();
            const bool switched = prev_ctx != cgl_context_;
            if (!switched || CGLSetCurrentContext(cgl_context_) == kCGLNoError) {
                if (surface.msaa_fbo != 0U) {
                    glDeleteFramebuffersEXT(1, &surface.msaa_fbo);
                }
                if (surface.msaa_color_rbo != 0U) {
                    glDeleteRenderbuffersEXT(1, &surface.msaa_color_rbo);
                }
                if (surface.msaa_depth_rbo != 0U) {
                    glDeleteRenderbuffersEXT(1, &surface.msaa_depth_rbo);
                }
                if (surface.depth_stencil_rbo != 0U) {
                    glDeleteRenderbuffersEXT(1, &surface.depth_stencil_rbo);
                }
                for (SwapSlot& slot : surface.slots) {
                    if (slot.fbo != 0U) {
                        glDeleteFramebuffersEXT(1, &slot.fbo);
                    }
                    if (slot.texture != 0U) {
                        glDeleteTextures(1, &slot.texture);
                    }
                }
                if (switched) {
                    CGLSetCurrentContext(prev_ctx);
                }
            }
        }

        surface.msaa_fbo = 0U;
        surface.msaa_color_rbo = 0U;
        surface.msaa_depth_rbo = 0U;
        surface.depth_stencil_rbo = 0U;
        surface.active_samples = 0;

        for (SwapSlot& slot : surface.slots) {
            slot.fbo = 0U;
            slot.texture = 0U;
            if (slot.io_surface != nullptr) {
                CFRelease(slot.io_surface);
                slot.io_surface = nullptr;
            }
        }
    }

    void destroy_surface_entry_locked(SurfaceEntry& surface) noexcept {
        destroy_surface_gl_resources_locked(surface);

        if (surface.layer_state != nullptr) {
            auto state = surface.layer_state;
            {
                std::scoped_lock state_lock{state->mutex};
                state->released = true;
                if (state->pending_surface != nullptr) {
                    CFRelease(state->pending_surface);
                    state->pending_surface = nullptr;
                }
            }
            if ([NSThread isMainThread]) {
                detach_layer_on_main_thread(state);
            } else {
                dispatch_async(dispatch_get_main_queue(), ^{
                  detach_layer_on_main_thread(state);
                });
            }
            surface.layer_state.reset();
        }
    }

    void release_locked() noexcept {
        for (auto& [handle, entry] : surfaces_) {
            static_cast<void>(handle);
            destroy_surface_entry_locked(entry);
        }
        surfaces_.clear();
        if (cgl_context_ != nullptr && CGLGetCurrentContext() == cgl_context_) {
            CGLSetCurrentContext(nullptr);
        }
        if (cgl_context_ != nullptr) {
            CGLDestroyContext(cgl_context_);
            cgl_context_ = nullptr;
        }
        if (pixel_format_ != nullptr) {
            CGLDestroyPixelFormat(pixel_format_);
            pixel_format_ = nullptr;
        }
        if (opengl_framework_ != nullptr) {
            dlclose(opengl_framework_);
            opengl_framework_ = nullptr;
        }
        active_surface_ = 0U;
    }

    mutable std::mutex mutex_;
    open592::logging::Logger logger_;
    ContextDescriptor descriptor_{};
    CGLPixelFormatObj pixel_format_ = nullptr;
    CGLContextObj cgl_context_ = nullptr;
    void* opengl_framework_ = nullptr;
    GlSurfaceHandle active_surface_ = 0U;
    GlSurfaceHandle next_surface_handle_ = 1U;
    std::unordered_map<GlSurfaceHandle, SurfaceEntry> surfaces_;
};

}

std::unique_ptr<GlContext> create_platform_context(open592::logging::Logger logger) {
    return std::make_unique<CaLayerContext>(std::move(logger));
}

}
