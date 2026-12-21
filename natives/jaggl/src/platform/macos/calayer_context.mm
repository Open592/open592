#include "open592/jaggl/surface.hpp"

#import <Cocoa/Cocoa.h>
#import <OpenGL/OpenGL.h>
#import <QuartzCore/QuartzCore.h>
#include <cstdint>
#include <dlfcn.h>
#include <expected>
#include <memory>
#include <mutex>
#include <string>
#include <string_view>
#include <unordered_map>

namespace open592::jaggl {

namespace {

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
        release_locked();

        const CGLPixelFormatAttribute attrs[] = {
            kCGLPFAAccelerated,
            kCGLPFADoubleBuffer,
            kCGLPFAColorSize,
            static_cast<CGLPixelFormatAttribute>(descriptor.red_bits + descriptor.green_bits +
                                                 descriptor.blue_bits),
            kCGLPFADepthSize,
            static_cast<CGLPixelFormatAttribute>(descriptor.depth_bits),
            kCGLPFAStencilSize,
            static_cast<CGLPixelFormatAttribute>(descriptor.stencil_bits),
            static_cast<CGLPixelFormatAttribute>(0),
        };

        GLint format_count = 0;
        if (CGLChoosePixelFormat(attrs, &pixel_format_, &format_count) != kCGLNoError ||
            pixel_format_ == nullptr) {
            return std::unexpected(SurfaceError::ContextCreationFailed);
        }

        if (CGLCreateContext(pixel_format_, nullptr, &cgl_context_) != kCGLNoError ||
            cgl_context_ == nullptr) {
            CGLDestroyPixelFormat(pixel_format_);
            pixel_format_ = nullptr;
            return std::unexpected(SurfaceError::ContextCreationFailed);
        }

        opengl_framework_ = dlopen("/System/Library/Frameworks/OpenGL.framework/OpenGL", RTLD_LAZY);

        const GlSurfaceHandle handle = next_surface_handle_++;
        surfaces_.emplace(handle, target.layer_host);
        active_surface_ = handle;

        logger_.info("macos.cgl_initialized", "Initialized macOS CGL/CALayer OpenGL context.");
        return handle;
    }

    std::expected<void, SurfaceError> make_current() noexcept override {
        std::scoped_lock lock{mutex_};
        if (cgl_context_ == nullptr) {
            return std::unexpected(SurfaceError::InvalidHandle);
        }
        if (CGLSetCurrentContext(cgl_context_) != kCGLNoError) {
            return std::unexpected(SurfaceError::MakeCurrentFailed);
        }
        return {};
    }

    void detach() noexcept override {
        std::scoped_lock lock{mutex_};
        if (cgl_context_ != nullptr && CGLGetCurrentContext() == cgl_context_) {
            CGLSetCurrentContext(nullptr);
        }
    }

    void swap_buffers() noexcept override {
        std::scoped_lock lock{mutex_};
        if (cgl_context_ != nullptr) {
            CGLFlushDrawable(cgl_context_);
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
        if (cgl_context_ == nullptr) {
            return std::unexpected(SurfaceError::InvalidHandle);
        }
        const GlSurfaceHandle handle = next_surface_handle_++;
        surfaces_.emplace(handle, target.layer_host);
        return handle;
    }

    std::expected<void, SurfaceError> set_surface(GlSurfaceHandle surface) noexcept override {
        std::scoped_lock lock{mutex_};
        if (surfaces_.find(surface) == surfaces_.end()) {
            return std::unexpected(SurfaceError::InvalidHandle);
        }
        active_surface_ = surface;
        return {};
    }

    void release_surface(GlSurfaceHandle surface) noexcept override {
        std::scoped_lock lock{mutex_};
        if (active_surface_ == surface) {
            active_surface_ = 0U;
        }
        surfaces_.erase(surface);
    }

    void surface_resized(GlSurfaceHandle) noexcept override {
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
        release_locked();
    }

  private:
    void release_locked() noexcept {
        if (cgl_context_ != nullptr && CGLGetCurrentContext() == cgl_context_) {
            CGLSetCurrentContext(nullptr);
        }
        surfaces_.clear();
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
    CGLPixelFormatObj pixel_format_ = nullptr;
    CGLContextObj cgl_context_ = nullptr;
    void* opengl_framework_ = nullptr;
    GlSurfaceHandle active_surface_ = 0U;
    GlSurfaceHandle next_surface_handle_ = 1U;
    std::unordered_map<GlSurfaceHandle, std::uintptr_t> surfaces_;
};

}

std::unique_ptr<GlContext> create_platform_context(open592::logging::Logger logger) {
    return std::make_unique<CaLayerContext>(std::move(logger));
}

}
