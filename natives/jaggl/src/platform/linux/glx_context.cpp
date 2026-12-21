#include "open592/jaggl/surface.hpp"

#include <GL/glx.h>
#include <X11/Xlib.h>
#include <array>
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

using GlxSwapIntervalExtFn = void (*)(Display*, GLXDrawable, int);
using GlxSwapIntervalMesaFn = int (*)(unsigned int);

class GlxContext final : public GlContext {
  public:
    explicit GlxContext(open592::logging::Logger logger) : logger_(std::move(logger)) {
    }

    ~GlxContext() override {
        release();
    }

    std::expected<GlSurfaceHandle, SurfaceError>
    initialize(const NativeSurfaceTarget& target,
               const ContextDescriptor& descriptor) noexcept override {
        std::scoped_lock lock{mutex_};
        if (target.display == 0U || target.window == 0U) {
            return std::unexpected(SurfaceError::InvalidHandle);
        }

        release_locked();

        display_ = reinterpret_cast<Display*>(target.display);
        const int screen = DefaultScreen(display_);
        const std::array<int, 17> fb_attrs{
            GLX_X_RENDERABLE,
            True,
            GLX_DRAWABLE_TYPE,
            GLX_WINDOW_BIT | GLX_PBUFFER_BIT,
            GLX_RENDER_TYPE,
            GLX_RGBA_BIT,
            GLX_DOUBLEBUFFER,
            True,
            GLX_RED_SIZE,
            descriptor.red_bits,
            GLX_GREEN_SIZE,
            descriptor.green_bits,
            GLX_BLUE_SIZE,
            descriptor.blue_bits,
            GLX_DEPTH_SIZE,
            descriptor.depth_bits,
            None,
        };

        int config_count = 0;
        GLXFBConfig* configs = glXChooseFBConfig(display_, screen, fb_attrs.data(), &config_count);
        if (configs == nullptr || config_count == 0) {
            return std::unexpected(SurfaceError::ContextCreationFailed);
        }
        fb_config_ = configs[0];
        XFree(configs);

        context_ = glXCreateNewContext(display_, fb_config_, GLX_RGBA_TYPE, nullptr, True);
        if (context_ == nullptr) {
            return std::unexpected(SurfaceError::ContextCreationFailed);
        }

        swap_interval_ext_ = reinterpret_cast<GlxSwapIntervalExtFn>(
            glXGetProcAddressARB(reinterpret_cast<const GLubyte*>("glXSwapIntervalEXT")));
        swap_interval_mesa_ = reinterpret_cast<GlxSwapIntervalMesaFn>(
            glXGetProcAddressARB(reinterpret_cast<const GLubyte*>("glXSwapIntervalMESA")));

        const auto drawable = static_cast<GLXDrawable>(target.window);
        const GlSurfaceHandle handle = next_surface_handle_++;
        surfaces_.emplace(handle, drawable);
        active_drawable_ = drawable;
        active_surface_ = handle;

        logger_.info("glx.initialized", "Initialized Linux X11/GLX OpenGL context.");
        return handle;
    }

    std::expected<void, SurfaceError> make_current() noexcept override {
        std::scoped_lock lock{mutex_};
        if (display_ == nullptr || context_ == nullptr || active_drawable_ == 0U) {
            return std::unexpected(SurfaceError::InvalidHandle);
        }
        if (glXMakeCurrent(display_, active_drawable_, context_) == False) {
            return std::unexpected(SurfaceError::MakeCurrentFailed);
        }
        return {};
    }

    void detach() noexcept override {
        std::scoped_lock lock{mutex_};
        if (display_ != nullptr && context_ != nullptr && glXGetCurrentContext() == context_) {
            glXMakeCurrent(display_, None, nullptr);
        }
    }

    void swap_buffers() noexcept override {
        std::scoped_lock lock{mutex_};
        if (display_ != nullptr && active_drawable_ != 0U) {
            glXSwapBuffers(display_, active_drawable_);
        }
    }

    void set_swap_interval(std::int32_t interval) noexcept override {
        std::scoped_lock lock{mutex_};
        if (display_ == nullptr || active_drawable_ == 0U) {
            return;
        }
        if (swap_interval_ext_ != nullptr) {
            swap_interval_ext_(display_, active_drawable_, interval);
        } else if (swap_interval_mesa_ != nullptr && interval >= 0) {
            swap_interval_mesa_(static_cast<unsigned int>(interval));
        }
    }

    std::expected<GlSurfaceHandle, SurfaceError>
    prepare_surface(const NativeSurfaceTarget& target) noexcept override {
        std::scoped_lock lock{mutex_};
        if (context_ == nullptr || target.window == 0U) {
            return std::unexpected(SurfaceError::InvalidHandle);
        }
        const GlSurfaceHandle handle = next_surface_handle_++;
        surfaces_.emplace(handle, static_cast<GLXDrawable>(target.window));
        return handle;
    }

    std::expected<void, SurfaceError> set_surface(GlSurfaceHandle surface) noexcept override {
        std::scoped_lock lock{mutex_};
        const auto iter = surfaces_.find(surface);
        if (iter == surfaces_.end()) {
            return std::unexpected(SurfaceError::InvalidHandle);
        }
        active_surface_ = surface;
        active_drawable_ = iter->second;
        if (display_ != nullptr && context_ != nullptr && glXGetCurrentContext() == context_) {
            if (glXMakeCurrent(display_, active_drawable_, context_) == False) {
                return std::unexpected(SurfaceError::MakeCurrentFailed);
            }
        }
        return {};
    }

    void release_surface(GlSurfaceHandle surface) noexcept override {
        std::scoped_lock lock{mutex_};
        if (active_surface_ == surface) {
            active_surface_ = 0U;
            active_drawable_ = 0U;
        }
        surfaces_.erase(surface);
    }

    void surface_resized(GlSurfaceHandle) noexcept override {
    }

    std::expected<GlPbufferHandle, SurfaceError>
    create_pbuffer(std::int32_t width, std::int32_t height) noexcept override {
        std::scoped_lock lock{mutex_};
        if (display_ == nullptr || fb_config_ == nullptr || width <= 0 || height <= 0) {
            return std::unexpected(SurfaceError::PbufferCreationFailed);
        }
        const std::array<int, 5> attrs{
            GLX_PBUFFER_WIDTH, width, GLX_PBUFFER_HEIGHT, height, None,
        };
        const GLXPbuffer pbuffer = glXCreatePbuffer(display_, fb_config_, attrs.data());
        if (pbuffer == 0U) {
            return std::unexpected(SurfaceError::PbufferCreationFailed);
        }
        const GlPbufferHandle handle = next_pbuffer_handle_++;
        pbuffers_.emplace(handle, pbuffer);
        return handle;
    }

    void set_pbuffer(GlPbufferHandle pbuffer) noexcept override {
        std::scoped_lock lock{mutex_};
        const auto iter = pbuffers_.find(pbuffer);
        if (iter == pbuffers_.end() || display_ == nullptr || context_ == nullptr) {
            return;
        }
        active_drawable_ = iter->second;
        glXMakeCurrent(display_, active_drawable_, context_);
    }

    void release_pbuffer(GlPbufferHandle pbuffer) noexcept override {
        std::scoped_lock lock{mutex_};
        const auto iter = pbuffers_.find(pbuffer);
        if (iter == pbuffers_.end()) {
            return;
        }
        if (display_ != nullptr) {
            glXDestroyPbuffer(display_, iter->second);
        }
        pbuffers_.erase(iter);
    }

    bool pbuffers_available() const noexcept override {
        std::scoped_lock lock{mutex_};
        return display_ != nullptr && fb_config_ != nullptr;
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
        auto proc = glXGetProcAddressARB(reinterpret_cast<const GLubyte*>(symbol.c_str()));
        if (proc != nullptr) {
            return reinterpret_cast<GlProcAddress>(proc);
        }
        void* sym = dlsym(RTLD_DEFAULT, symbol.c_str());
        return reinterpret_cast<GlProcAddress>(sym);
    }

    void release() noexcept override {
        std::scoped_lock lock{mutex_};
        release_locked();
    }

  private:
    void release_locked() noexcept {
        if (display_ != nullptr && context_ != nullptr && glXGetCurrentContext() == context_) {
            glXMakeCurrent(display_, None, nullptr);
        }
        for (const auto& [handle, pbuffer] : pbuffers_) {
            if (display_ != nullptr) {
                glXDestroyPbuffer(display_, pbuffer);
            }
        }
        pbuffers_.clear();
        surfaces_.clear();
        if (display_ != nullptr && context_ != nullptr) {
            glXDestroyContext(display_, context_);
            context_ = nullptr;
        }
        display_ = nullptr;
        fb_config_ = nullptr;
        active_drawable_ = 0U;
        active_surface_ = 0U;
    }

    mutable std::mutex mutex_;
    open592::logging::Logger logger_;
    Display* display_ = nullptr;
    GLXFBConfig fb_config_ = nullptr;
    GLXContext context_ = nullptr;
    GLXDrawable active_drawable_ = 0U;
    GlSurfaceHandle active_surface_ = 0U;
    GlSurfaceHandle next_surface_handle_ = 1U;
    GlPbufferHandle next_pbuffer_handle_ = 1U;
    std::unordered_map<GlSurfaceHandle, GLXDrawable> surfaces_;
    std::unordered_map<GlPbufferHandle, GLXPbuffer> pbuffers_;
    GlxSwapIntervalExtFn swap_interval_ext_ = nullptr;
    GlxSwapIntervalMesaFn swap_interval_mesa_ = nullptr;
};

}

std::unique_ptr<GlContext> create_platform_context(open592::logging::Logger logger) {
    return std::make_unique<GlxContext>(std::move(logger));
}

}
