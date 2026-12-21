#include "open592/jaggl/surface.hpp"

#include <array>
#include <cstdint>
#include <expected>
#include <memory>
#include <mutex>
#include <string>
#include <string_view>
#include <unordered_map>
#include <vector>

#define WIN32_LEAN_AND_MEAN
#define NOMINMAX
#include <windows.h>

#define OPEN592_WGL_OPENGL_HEADER 1
#include <gl/GL.h>

namespace open592::jaggl {

namespace {

struct WglPbufferOpaque;
using HpbufferArb = WglPbufferOpaque*;

using WglChoosePixelFormatArbFn = BOOL(WINAPI*)(HDC, const int*, const FLOAT*, UINT, int*, UINT*);
using WglSwapIntervalExtFn = BOOL(WINAPI*)(int);
using WglCreatePbufferArbFn = HpbufferArb(WINAPI*)(HDC, int, int, int, const int*);
using WglGetPbufferDcArbFn = HDC(WINAPI*)(HpbufferArb);
using WglReleasePbufferDcArbFn = int(WINAPI*)(HpbufferArb, HDC);
using WglDestroyPbufferArbFn = BOOL(WINAPI*)(HpbufferArb);

constexpr int kWglDrawToWindowArb = 0x2001;
constexpr int kWglAccelerationArb = 0x2003;
constexpr int kWglSupportOpenglArb = 0x2010;
constexpr int kWglDoubleBufferArb = 0x2011;
constexpr int kWglPixelTypeArb = 0x2013;
constexpr int kWglColorBitsArb = 0x2014;
constexpr int kWglRedBitsArb = 0x2015;
constexpr int kWglGreenBitsArb = 0x2017;
constexpr int kWglBlueBitsArb = 0x2019;
constexpr int kWglDepthBitsArb = 0x2022;
constexpr int kWglStencilBitsArb = 0x2023;
constexpr int kWglFullAccelerationArb = 0x2027;
constexpr int kWglTypeRgbaArb = 0x202B;
constexpr int kWglDrawToPbufferArb = 0x202D;
constexpr int kWglSampleBuffersArb = 0x2041;
constexpr int kWglSamplesArb = 0x2042;

[[nodiscard]] bool is_valid_wgl_proc(PROC proc) noexcept {
    const auto address = reinterpret_cast<std::uintptr_t>(proc);
    return address != 0U && address != 1U && address != 2U && address != 3U &&
           address != static_cast<std::uintptr_t>(-1);
}

[[nodiscard]] PIXELFORMATDESCRIPTOR make_legacy_pfd(const ContextDescriptor& descriptor) noexcept {
    PIXELFORMATDESCRIPTOR pfd{};
    pfd.nSize = sizeof(PIXELFORMATDESCRIPTOR);
    pfd.nVersion = 1;
    pfd.dwFlags = PFD_DRAW_TO_WINDOW | PFD_SUPPORT_OPENGL | PFD_DOUBLEBUFFER;
    pfd.iPixelType = PFD_TYPE_RGBA;
    const auto color_bits = descriptor.red_bits + descriptor.green_bits + descriptor.blue_bits;
    pfd.cColorBits = static_cast<BYTE>(color_bits > 0 ? color_bits : 24);
    pfd.cRedBits = static_cast<BYTE>(descriptor.red_bits > 0 ? descriptor.red_bits : 8);
    pfd.cGreenBits = static_cast<BYTE>(descriptor.green_bits > 0 ? descriptor.green_bits : 8);
    pfd.cBlueBits = static_cast<BYTE>(descriptor.blue_bits > 0 ? descriptor.blue_bits : 8);
    pfd.cDepthBits = static_cast<BYTE>(descriptor.depth_bits >= 0 ? descriptor.depth_bits : 24);
    pfd.cStencilBits =
        static_cast<BYTE>(descriptor.stencil_bits >= 0 ? descriptor.stencil_bits : 0);
    pfd.iLayerType = PFD_MAIN_PLANE;
    return pfd;
}

class WglContext final : public GlContext {
  public:
    explicit WglContext(open592::logging::Logger logger) : logger_(std::move(logger)) {
    }

    ~WglContext() override {
        release();
    }

    std::expected<GlSurfaceHandle, SurfaceError>
    initialize(const NativeSurfaceTarget& target,
               const ContextDescriptor& descriptor) noexcept override {
        std::scoped_lock lock{mutex_};
        if (target.window == 0U) {
            return std::unexpected(SurfaceError::InvalidHandle);
        }

        release_locked();
        descriptor_ = descriptor;

        opengl32_module_ = LoadLibraryW(L"opengl32.dll");
        bootstrap_extensions_locked();

        const auto hwnd = reinterpret_cast<HWND>(target.window);
        HDC hdc = GetDC(hwnd);
        if (hdc == nullptr) {
            logger_.error("wgl.get_dc_failed", "Failed to obtain Win32 device context for canvas.",
                          open592::logging::LogError{
                              .type = "Win32Error",
                              .message = "GetDC returned null.",
                              .code = std::to_string(GetLastError()),
                              .stack = std::nullopt,
                          });
            return std::unexpected(SurfaceError::SurfaceCreationFailed);
        }

        const int pixel_format = apply_pixel_format_locked(hdc, descriptor, true);
        if (pixel_format == 0) {
            ReleaseDC(hwnd, hdc);
            logger_.error("wgl.pixel_format_failed",
                          "Failed to choose and apply OpenGL pixel format on canvas.",
                          open592::logging::LogError{
                              .type = "Win32Error",
                              .message = "SetPixelFormat failed.",
                              .code = std::to_string(GetLastError()),
                              .stack = std::nullopt,
                          });
            return std::unexpected(SurfaceError::SurfaceCreationFailed);
        }

        HGLRC hglrc = wglCreateContext(hdc);
        if (hglrc == nullptr) {
            ReleaseDC(hwnd, hdc);
            logger_.error("wgl.create_context_failed", "wglCreateContext failed.",
                          open592::logging::LogError{
                              .type = "Win32Error",
                              .message = "wglCreateContext returned null.",
                              .code = std::to_string(GetLastError()),
                              .stack = std::nullopt,
                          });
            return std::unexpected(SurfaceError::ContextCreationFailed);
        }

        hglrc_ = hglrc;
        chosen_pixel_format_ = pixel_format;

        const GlSurfaceHandle handle = next_surface_handle_++;
        surfaces_.emplace(handle, WindowSurface{.hwnd = hwnd, .hdc = hdc});
        primary_surface_ = handle;
        active_surface_ = handle;
        active_hdc_ = hdc;
        active_pbuffer_ = 0U;

        logger_.info(
            "wgl.initialized", "Initialized Win32 WGL OpenGL context.",
            {
                {.key = "pixel_format", .value = static_cast<std::int64_t>(pixel_format)},
                {.key = "depth_bits", .value = static_cast<std::int64_t>(descriptor.depth_bits)},
                {.key = "stencil_bits",
                 .value = static_cast<std::int64_t>(descriptor.stencil_bits)},
                {.key = "samples", .value = static_cast<std::int64_t>(descriptor.samples)},
                {.key = "pbuffers_available", .value = pbuffers_available_locked()},
            });

        return handle;
    }

    std::expected<void, SurfaceError> make_current() noexcept override {
        std::scoped_lock lock{mutex_};
        if (hglrc_ == nullptr || active_hdc_ == nullptr) {
            return std::unexpected(SurfaceError::InvalidHandle);
        }
        if (wglMakeCurrent(active_hdc_, hglrc_) == FALSE) {
            logger_.error("wgl.make_current_failed", "wglMakeCurrent failed.",
                          open592::logging::LogError{
                              .type = "Win32Error",
                              .message = "wglMakeCurrent returned FALSE.",
                              .code = std::to_string(GetLastError()),
                              .stack = std::nullopt,
                          });
            return std::unexpected(SurfaceError::MakeCurrentFailed);
        }
        refresh_extensions_from_current_locked();
        return {};
    }

    void detach() noexcept override {
        std::scoped_lock lock{mutex_};
        if (hglrc_ != nullptr && wglGetCurrentContext() == hglrc_) {
            wglMakeCurrent(nullptr, nullptr);
        }
    }

    void swap_buffers() noexcept override {
        std::scoped_lock lock{mutex_};
        if (active_hdc_ != nullptr) {
            SwapBuffers(active_hdc_);
        }
    }

    void set_swap_interval(std::int32_t interval) noexcept override {
        std::scoped_lock lock{mutex_};
        if (wgl_swap_interval_ext_ != nullptr) {
            wgl_swap_interval_ext_(interval);
        }
    }

    std::expected<GlSurfaceHandle, SurfaceError>
    prepare_surface(const NativeSurfaceTarget& target) noexcept override {
        std::scoped_lock lock{mutex_};
        if (hglrc_ == nullptr || target.window == 0U) {
            return std::unexpected(SurfaceError::InvalidHandle);
        }

        const auto hwnd = reinterpret_cast<HWND>(target.window);
        HDC hdc = GetDC(hwnd);
        if (hdc == nullptr) {
            return std::unexpected(SurfaceError::SurfaceCreationFailed);
        }

        if (GetPixelFormat(hdc) == 0) {
            int applied = 0;
            if (chosen_pixel_format_ != 0) {
                PIXELFORMATDESCRIPTOR pfd{};
                pfd.nSize = sizeof(PIXELFORMATDESCRIPTOR);
                if (DescribePixelFormat(hdc, chosen_pixel_format_, sizeof(pfd), &pfd) != 0 &&
                    SetPixelFormat(hdc, chosen_pixel_format_, &pfd) != FALSE) {
                    applied = chosen_pixel_format_;
                }
            }
            if (applied == 0) {
                applied = apply_pixel_format_locked(hdc, descriptor_, false);
            }
            if (applied == 0) {
                ReleaseDC(hwnd, hdc);
                return std::unexpected(SurfaceError::SurfaceCreationFailed);
            }
        }

        const GlSurfaceHandle handle = next_surface_handle_++;
        surfaces_.emplace(handle, WindowSurface{.hwnd = hwnd, .hdc = hdc});
        return handle;
    }

    std::expected<void, SurfaceError> set_surface(GlSurfaceHandle surface) noexcept override {
        std::scoped_lock lock{mutex_};
        const auto iter = surfaces_.find(surface);
        if (iter == surfaces_.end()) {
            return std::unexpected(SurfaceError::InvalidHandle);
        }
        active_surface_ = surface;
        active_pbuffer_ = 0U;
        active_hdc_ = iter->second.hdc;
        if (hglrc_ != nullptr && wglGetCurrentContext() == hglrc_) {
            if (wglMakeCurrent(active_hdc_, hglrc_) == FALSE) {
                return std::unexpected(SurfaceError::MakeCurrentFailed);
            }
        }
        return {};
    }

    void release_surface(GlSurfaceHandle surface) noexcept override {
        std::scoped_lock lock{mutex_};
        const auto iter = surfaces_.find(surface);
        if (iter == surfaces_.end()) {
            return;
        }
        if (active_surface_ == surface) {
            if (hglrc_ != nullptr && wglGetCurrentContext() == hglrc_) {
                wglMakeCurrent(nullptr, nullptr);
            }
            active_surface_ = 0U;
            active_hdc_ = nullptr;
        }
        ReleaseDC(iter->second.hwnd, iter->second.hdc);
        surfaces_.erase(iter);
    }

    void surface_resized(GlSurfaceHandle surface) noexcept override {
        std::scoped_lock lock{mutex_};
        if (surfaces_.find(surface) == surfaces_.end()) {
            return;
        }
    }

    std::expected<GlPbufferHandle, SurfaceError>
    create_pbuffer(std::int32_t width, std::int32_t height) noexcept override {
        std::scoped_lock lock{mutex_};
        if (!pbuffers_available_locked() || active_hdc_ == nullptr || width <= 0 || height <= 0) {
            return std::unexpected(SurfaceError::PbufferCreationFailed);
        }

        const std::array<int, 19> attributes{
            kWglDrawToPbufferArb,
            GL_TRUE,
            kWglSupportOpenglArb,
            GL_TRUE,
            kWglAccelerationArb,
            kWglFullAccelerationArb,
            kWglPixelTypeArb,
            kWglTypeRgbaArb,
            kWglColorBitsArb,
            descriptor_.red_bits + descriptor_.green_bits + descriptor_.blue_bits,
            kWglDepthBitsArb,
            descriptor_.depth_bits,
            kWglStencilBitsArb,
            descriptor_.stencil_bits,
            0,
            0,
            0,
            0,
            0,
        };

        int pixel_format = 0;
        UINT format_count = 0U;
        if (wgl_choose_pixel_format_arb_(active_hdc_, attributes.data(), nullptr, 1U, &pixel_format,
                                         &format_count) == FALSE ||
            format_count == 0U) {
            return std::unexpected(SurfaceError::PbufferCreationFailed);
        }

        const std::array<int, 1> pbuffer_attrs{0};
        HpbufferArb pbuffer =
            wgl_create_pbuffer_arb_(active_hdc_, pixel_format, width, height, pbuffer_attrs.data());
        if (pbuffer == nullptr) {
            return std::unexpected(SurfaceError::PbufferCreationFailed);
        }

        HDC pbuffer_dc = wgl_get_pbuffer_dc_arb_(pbuffer);
        if (pbuffer_dc == nullptr) {
            wgl_destroy_pbuffer_arb_(pbuffer);
            return std::unexpected(SurfaceError::PbufferCreationFailed);
        }

        const GlPbufferHandle handle = next_pbuffer_handle_++;
        pbuffers_.emplace(handle, PbufferSurface{.pbuffer = pbuffer, .hdc = pbuffer_dc});
        return handle;
    }

    void set_pbuffer(GlPbufferHandle pbuffer) noexcept override {
        std::scoped_lock lock{mutex_};
        const auto iter = pbuffers_.find(pbuffer);
        if (iter == pbuffers_.end() || hglrc_ == nullptr) {
            return;
        }
        active_pbuffer_ = pbuffer;
        active_hdc_ = iter->second.hdc;
        wglMakeCurrent(active_hdc_, hglrc_);
    }

    void release_pbuffer(GlPbufferHandle pbuffer) noexcept override {
        std::scoped_lock lock{mutex_};
        const auto iter = pbuffers_.find(pbuffer);
        if (iter == pbuffers_.end()) {
            return;
        }
        if (active_pbuffer_ == pbuffer) {
            if (hglrc_ != nullptr && wglGetCurrentContext() == hglrc_) {
                wglMakeCurrent(nullptr, nullptr);
            }
            active_pbuffer_ = 0U;
            active_hdc_ = nullptr;
        }
        if (wgl_release_pbuffer_dc_arb_ != nullptr) {
            wgl_release_pbuffer_dc_arb_(iter->second.pbuffer, iter->second.hdc);
        }
        if (wgl_destroy_pbuffer_arb_ != nullptr) {
            wgl_destroy_pbuffer_arb_(iter->second.pbuffer);
        }
        pbuffers_.erase(iter);
    }

    bool pbuffers_available() const noexcept override {
        std::scoped_lock lock{mutex_};
        return pbuffers_available_locked();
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

        PROC proc = wglGetProcAddress(symbol.c_str());
        if (is_valid_wgl_proc(proc)) {
            return reinterpret_cast<GlProcAddress>(proc);
        }

        std::scoped_lock lock{mutex_};
        if (opengl32_module_ != nullptr) {
            FARPROC legacy_proc = GetProcAddress(opengl32_module_, symbol.c_str());
            if (legacy_proc != nullptr) {
                return reinterpret_cast<GlProcAddress>(legacy_proc);
            }
        }
        return nullptr;
    }

    void release() noexcept override {
        std::scoped_lock lock{mutex_};
        release_locked();
    }

  private:
    struct WindowSurface {
        HWND hwnd = nullptr;
        HDC hdc = nullptr;
    };

    struct PbufferSurface {
        HpbufferArb pbuffer = nullptr;
        HDC hdc = nullptr;
    };

    [[nodiscard]] bool pbuffers_available_locked() const noexcept {
        return wgl_choose_pixel_format_arb_ != nullptr && wgl_create_pbuffer_arb_ != nullptr &&
               wgl_get_pbuffer_dc_arb_ != nullptr && wgl_release_pbuffer_dc_arb_ != nullptr &&
               wgl_destroy_pbuffer_arb_ != nullptr;
    }

    void refresh_extensions_from_current_locked() noexcept {
        if (wgl_choose_pixel_format_arb_ == nullptr) {
            PROC proc = wglGetProcAddress("wglChoosePixelFormatARB");
            if (is_valid_wgl_proc(proc)) {
                wgl_choose_pixel_format_arb_ = reinterpret_cast<WglChoosePixelFormatArbFn>(proc);
            }
        }
        if (wgl_swap_interval_ext_ == nullptr) {
            PROC proc = wglGetProcAddress("wglSwapIntervalEXT");
            if (is_valid_wgl_proc(proc)) {
                wgl_swap_interval_ext_ = reinterpret_cast<WglSwapIntervalExtFn>(proc);
            }
        }
        if (wgl_create_pbuffer_arb_ == nullptr) {
            PROC proc = wglGetProcAddress("wglCreatePbufferARB");
            if (is_valid_wgl_proc(proc)) {
                wgl_create_pbuffer_arb_ = reinterpret_cast<WglCreatePbufferArbFn>(proc);
            }
        }
        if (wgl_get_pbuffer_dc_arb_ == nullptr) {
            PROC proc = wglGetProcAddress("wglGetPbufferDCARB");
            if (is_valid_wgl_proc(proc)) {
                wgl_get_pbuffer_dc_arb_ = reinterpret_cast<WglGetPbufferDcArbFn>(proc);
            }
        }
        if (wgl_release_pbuffer_dc_arb_ == nullptr) {
            PROC proc = wglGetProcAddress("wglReleasePbufferDCARB");
            if (is_valid_wgl_proc(proc)) {
                wgl_release_pbuffer_dc_arb_ = reinterpret_cast<WglReleasePbufferDcArbFn>(proc);
            }
        }
        if (wgl_destroy_pbuffer_arb_ == nullptr) {
            PROC proc = wglGetProcAddress("wglDestroyPbufferARB");
            if (is_valid_wgl_proc(proc)) {
                wgl_destroy_pbuffer_arb_ = reinterpret_cast<WglDestroyPbufferArbFn>(proc);
            }
        }
    }

    void bootstrap_extensions_locked() noexcept {
        HWND dummy_hwnd = CreateWindowExW(0, L"STATIC", L"Open592WglBootstrap", WS_POPUP, 0, 0, 1,
                                          1, nullptr, nullptr, nullptr, nullptr);
        if (dummy_hwnd == nullptr) {
            return;
        }
        HDC dummy_hdc = GetDC(dummy_hwnd);
        if (dummy_hdc == nullptr) {
            DestroyWindow(dummy_hwnd);
            return;
        }

        const PIXELFORMATDESCRIPTOR pfd = make_legacy_pfd(ContextDescriptor{});
        const int format = ChoosePixelFormat(dummy_hdc, &pfd);
        if (format == 0 || SetPixelFormat(dummy_hdc, format, &pfd) == FALSE) {
            ReleaseDC(dummy_hwnd, dummy_hdc);
            DestroyWindow(dummy_hwnd);
            return;
        }

        HGLRC dummy_rc = wglCreateContext(dummy_hdc);
        if (dummy_rc == nullptr) {
            ReleaseDC(dummy_hwnd, dummy_hdc);
            DestroyWindow(dummy_hwnd);
            return;
        }

        HDC previous_dc = wglGetCurrentDC();
        HGLRC previous_rc = wglGetCurrentContext();
        if (wglMakeCurrent(dummy_hdc, dummy_rc) != FALSE) {
            refresh_extensions_from_current_locked();
        }
        wglMakeCurrent(previous_dc, previous_rc);
        wglDeleteContext(dummy_rc);
        ReleaseDC(dummy_hwnd, dummy_hdc);
        DestroyWindow(dummy_hwnd);
    }

    [[nodiscard]] int apply_pixel_format_locked(HDC hdc, const ContextDescriptor& descriptor,
                                                bool allow_arb) noexcept {
        if (allow_arb && wgl_choose_pixel_format_arb_ != nullptr) {
            const auto try_arb = [&](std::int32_t sample_count) noexcept -> int {
                std::vector<int> attrs{
                    kWglDrawToWindowArb,  GL_TRUE,
                    kWglSupportOpenglArb, GL_TRUE,
                    kWglDoubleBufferArb,  GL_TRUE,
                    kWglAccelerationArb,  kWglFullAccelerationArb,
                    kWglPixelTypeArb,     kWglTypeRgbaArb,
                    kWglRedBitsArb,       descriptor.red_bits,
                    kWglGreenBitsArb,     descriptor.green_bits,
                    kWglBlueBitsArb,      descriptor.blue_bits,
                    kWglDepthBitsArb,     descriptor.depth_bits,
                    kWglStencilBitsArb,   descriptor.stencil_bits,
                };
                if (sample_count > 1) {
                    attrs.push_back(kWglSampleBuffersArb);
                    attrs.push_back(1);
                    attrs.push_back(kWglSamplesArb);
                    attrs.push_back(sample_count);
                }
                attrs.push_back(0);
                attrs.push_back(0);

                int chosen = 0;
                UINT count = 0U;
                if (wgl_choose_pixel_format_arb_(hdc, attrs.data(), nullptr, 1U, &chosen, &count) ==
                        FALSE ||
                    count == 0U || chosen == 0) {
                    return 0;
                }
                PIXELFORMATDESCRIPTOR pfd{};
                pfd.nSize = sizeof(PIXELFORMATDESCRIPTOR);
                if (DescribePixelFormat(hdc, chosen, sizeof(pfd), &pfd) == 0) {
                    return 0;
                }
                if (SetPixelFormat(hdc, chosen, &pfd) == FALSE) {
                    return 0;
                }
                return chosen;
            };

            try {
                if (descriptor.samples > 1) {
                    const int msaa_format = try_arb(descriptor.samples);
                    if (msaa_format != 0) {
                        return msaa_format;
                    }
                }
                const int arb_format = try_arb(0);
                if (arb_format != 0) {
                    return arb_format;
                }
            } catch (...) {
            }
        }

        const PIXELFORMATDESCRIPTOR legacy_pfd = make_legacy_pfd(descriptor);
        const int legacy_format = ChoosePixelFormat(hdc, &legacy_pfd);
        if (legacy_format == 0) {
            return 0;
        }
        if (SetPixelFormat(hdc, legacy_format, &legacy_pfd) == FALSE) {
            return 0;
        }
        return legacy_format;
    }

    void release_locked() noexcept {
        if (hglrc_ != nullptr && wglGetCurrentContext() == hglrc_) {
            wglMakeCurrent(nullptr, nullptr);
        }

        for (const auto& [handle, entry] : pbuffers_) {
            if (wgl_release_pbuffer_dc_arb_ != nullptr) {
                wgl_release_pbuffer_dc_arb_(entry.pbuffer, entry.hdc);
            }
            if (wgl_destroy_pbuffer_arb_ != nullptr) {
                wgl_destroy_pbuffer_arb_(entry.pbuffer);
            }
        }
        pbuffers_.clear();

        for (const auto& [handle, entry] : surfaces_) {
            ReleaseDC(entry.hwnd, entry.hdc);
        }
        surfaces_.clear();

        if (hglrc_ != nullptr) {
            wglDeleteContext(hglrc_);
            hglrc_ = nullptr;
            logger_.debug("wgl.released", "Released Win32 WGL OpenGL context.");
        }

        if (opengl32_module_ != nullptr) {
            FreeLibrary(opengl32_module_);
            opengl32_module_ = nullptr;
        }

        active_hdc_ = nullptr;
        primary_surface_ = 0U;
        active_surface_ = 0U;
        active_pbuffer_ = 0U;
        chosen_pixel_format_ = 0;
        wgl_choose_pixel_format_arb_ = nullptr;
        wgl_swap_interval_ext_ = nullptr;
        wgl_create_pbuffer_arb_ = nullptr;
        wgl_get_pbuffer_dc_arb_ = nullptr;
        wgl_release_pbuffer_dc_arb_ = nullptr;
        wgl_destroy_pbuffer_arb_ = nullptr;
    }

    mutable std::mutex mutex_;
    open592::logging::Logger logger_;
    ContextDescriptor descriptor_{};
    HMODULE opengl32_module_ = nullptr;
    HGLRC hglrc_ = nullptr;
    HDC active_hdc_ = nullptr;
    int chosen_pixel_format_ = 0;
    GlSurfaceHandle primary_surface_ = 0U;
    GlSurfaceHandle active_surface_ = 0U;
    GlPbufferHandle active_pbuffer_ = 0U;
    GlSurfaceHandle next_surface_handle_ = 1U;
    GlPbufferHandle next_pbuffer_handle_ = 1U;
    std::unordered_map<GlSurfaceHandle, WindowSurface> surfaces_;
    std::unordered_map<GlPbufferHandle, PbufferSurface> pbuffers_;
    WglChoosePixelFormatArbFn wgl_choose_pixel_format_arb_ = nullptr;
    WglSwapIntervalExtFn wgl_swap_interval_ext_ = nullptr;
    WglCreatePbufferArbFn wgl_create_pbuffer_arb_ = nullptr;
    WglGetPbufferDcArbFn wgl_get_pbuffer_dc_arb_ = nullptr;
    WglReleasePbufferDcArbFn wgl_release_pbuffer_dc_arb_ = nullptr;
    WglDestroyPbufferArbFn wgl_destroy_pbuffer_arb_ = nullptr;
};

}

std::unique_ptr<GlContext> create_platform_context(open592::logging::Logger logger) {
    return std::make_unique<WglContext>(std::move(logger));
}

}
