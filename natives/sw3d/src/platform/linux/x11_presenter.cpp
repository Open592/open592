#include "open592/sw3d/surface.hpp"

#include <X11/Xlib.h>
#include <X11/Xutil.h>
#include <cstdint>
#include <expected>
#include <memory>
#include <utility>

namespace open592::sw3d {

namespace {

class X11Presenter final : public SurfacePresenter {
  public:
    explicit X11Presenter(open592::logging::Logger logger) : logger_(std::move(logger)) {
    }

    ~X11Presenter() override {
        release();
    }

    std::expected<void, SurfaceError> present(const NativeSurfaceTarget& target,
                                              const std::uint32_t* pixels, std::int32_t fb_width,
                                              std::int32_t fb_height, std::int32_t x,
                                              std::int32_t y, std::int32_t width,
                                              std::int32_t height) noexcept override {
        if (pixels == nullptr || fb_width <= 0 || fb_height <= 0 || width <= 0 || height <= 0) {
            return {};
        }

        auto* display = reinterpret_cast<Display*>(target.display);
        const auto drawable = static_cast<Drawable>(target.window);
        if (display == nullptr || drawable == 0U) {
            return std::unexpected(SurfaceError::SurfaceNotReady);
        }

        const int screen = DefaultScreen(display);
        Visual* visual = DefaultVisual(display, screen);
        const unsigned int depth = static_cast<unsigned int>(DefaultDepth(display, screen));
        GC gc = XCreateGC(display, drawable, 0U, nullptr);
        if (gc == nullptr) {
            return std::unexpected(SurfaceError::PlatformError);
        }

        XImage* image = XCreateImage(display, visual, depth, ZPixmap, 0,
                                     reinterpret_cast<char*>(const_cast<std::uint32_t*>(pixels)),
                                     static_cast<unsigned int>(fb_width),
                                     static_cast<unsigned int>(fb_height), 32, fb_width * 4);
        if (image == nullptr) {
            XFreeGC(display, gc);
            return std::unexpected(SurfaceError::PlatformError);
        }

        XPutImage(display, drawable, gc, image, x, y, x, y, static_cast<unsigned int>(width),
                  static_cast<unsigned int>(height));
        XFlush(display);

        image->data = nullptr;
        XDestroyImage(image);
        XFreeGC(display, gc);
        return {};
    }

    void release() noexcept override {
    }

  private:
    open592::logging::Logger logger_;
};

}

std::unique_ptr<SurfacePresenter> create_platform_presenter(open592::logging::Logger logger) {
    return std::make_unique<X11Presenter>(std::move(logger));
}

}
