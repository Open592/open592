#include "open592/sw3d/surface.hpp"

#include <algorithm>
#include <cstddef>
#include <cstdint>
#include <expected>
#include <memory>
#include <utility>

#define WIN32_LEAN_AND_MEAN
#define NOMINMAX
#include <windows.h>

namespace open592::sw3d {

namespace {

class GdiPresenter final : public SurfacePresenter {
  public:
    explicit GdiPresenter(open592::logging::Logger logger) : logger_(std::move(logger)) {
    }

    ~GdiPresenter() override {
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

        const auto hwnd = reinterpret_cast<HWND>(target.window);
        if (hwnd == nullptr || IsWindow(hwnd) == FALSE) {
            return std::unexpected(SurfaceError::SurfaceNotReady);
        }

        HDC hdc = reinterpret_cast<HDC>(target.device);
        bool owned_dc = false;
        if (hdc == nullptr) {
            hdc = GetDC(hwnd);
            if (hdc == nullptr) {
                return std::unexpected(SurfaceError::PlatformError);
            }
            owned_dc = true;
        }

        RECT client_rect{};
        std::int32_t dst_x = x;
        std::int32_t dst_y = y;
        std::int32_t dst_w = width;
        std::int32_t dst_h = height;

        if (GetClientRect(hwnd, &client_rect) != FALSE) {
            const std::int32_t phys_w =
                static_cast<std::int32_t>(client_rect.right - client_rect.left);
            const std::int32_t phys_h =
                static_cast<std::int32_t>(client_rect.bottom - client_rect.top);
            if (phys_w > 0 && phys_h > 0 && (phys_w != fb_width || phys_h != fb_height)) {
                dst_x =
                    static_cast<std::int32_t>((static_cast<std::int64_t>(x) * phys_w) / fb_width);
                dst_y =
                    static_cast<std::int32_t>((static_cast<std::int64_t>(y) * phys_h) / fb_height);
                const std::int32_t dst_x2 = static_cast<std::int32_t>(
                    (static_cast<std::int64_t>(x + width) * phys_w) / fb_width);
                const std::int32_t dst_y2 = static_cast<std::int32_t>(
                    (static_cast<std::int64_t>(y + height) * phys_h) / fb_height);
                dst_w = std::max(1, dst_x2 - dst_x);
                dst_h = std::max(1, dst_y2 - dst_y);
                SetStretchBltMode(hdc, COLORONCOLOR);
            }
        }

        BITMAPINFO bmi{};
        bmi.bmiHeader.biSize = sizeof(BITMAPINFOHEADER);
        bmi.bmiHeader.biWidth = fb_width;
        bmi.bmiHeader.biHeight = -height;
        bmi.bmiHeader.biPlanes = 1;
        bmi.bmiHeader.biBitCount = 32;
        bmi.bmiHeader.biCompression = BI_RGB;

        const std::uint32_t* slice =
            pixels + static_cast<std::size_t>(y) * static_cast<std::size_t>(fb_width);

        const int copied = StretchDIBits(hdc, dst_x, dst_y, dst_w, dst_h, x, 0, width, height,
                                         slice, &bmi, DIB_RGB_COLORS, SRCCOPY);
        if (owned_dc) {
            ReleaseDC(hwnd, hdc);
        }
        if (copied == GDI_ERROR) {
            return std::unexpected(SurfaceError::PlatformError);
        }
        return {};
    }

    void release() noexcept override {
    }

  private:
    open592::logging::Logger logger_;
};

}

std::unique_ptr<SurfacePresenter> create_platform_presenter(open592::logging::Logger logger) {
    return std::make_unique<GdiPresenter>(std::move(logger));
}

}
