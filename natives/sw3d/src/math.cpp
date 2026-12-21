#include "open592/sw3d/math.hpp"

#include <algorithm>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <memory>

namespace open592::sw3d {

namespace {

std::unique_ptr<MathTables> build_math_tables() {
    auto ptr = std::make_unique<MathTables>();
    MathTables& tables = *ptr;
    constexpr double kAngleStep = 3.834951969714103e-4;
    for (std::int32_t i = 0; i < kAngleCount; ++i) {
        const double radians = kAngleStep * static_cast<double>(i);
        tables.sin_table[static_cast<std::size_t>(i)] =
            static_cast<std::int32_t>(std::sin(radians) * 32768.0);
        tables.cos_table[static_cast<std::size_t>(i)] =
            static_cast<std::int32_t>(std::cos(radians) * 32768.0);
    }

    constexpr double kGamma = 0.7;
    for (std::int32_t hsl = 0; hsl < 65536; ++hsl) {
        const double hue = static_cast<double>((hsl >> 10) & 63) / 64.0 + 0.0078125;
        const double sat = static_cast<double>((hsl >> 7) & 7) / 8.0 + 0.0625;
        const double lum = static_cast<double>(hsl & 127) / 128.0;

        double r = lum;
        double g = lum;
        double b = lum;
        if (sat != 0.0) {
            const double q = (lum < 0.5) ? (lum * (1.0 + sat)) : (lum + sat - lum * sat);
            const double p = 2.0 * lum - q;
            double tr = hue + 1.0 / 3.0;
            if (tr > 1.0) {
                tr -= 1.0;
            }
            double tb = hue - 1.0 / 3.0;
            if (tb < 0.0) {
                tb += 1.0;
            }
            const auto channel = [p, q](double t) noexcept -> double {
                if (t * 6.0 < 1.0) {
                    return p + (q - p) * 6.0 * t;
                }
                if (t * 2.0 < 1.0) {
                    return q;
                }
                if (t * 3.0 < 2.0) {
                    return p + (q - p) * (2.0 / 3.0 - t) * 6.0;
                }
                return p;
            };
            r = channel(tr);
            g = channel(hue);
            b = channel(tb);
        }

        const auto ri = std::clamp(static_cast<std::int32_t>(std::pow(r, kGamma) * 256.0), 0, 255);
        const auto gi = std::clamp(static_cast<std::int32_t>(std::pow(g, kGamma) * 256.0), 0, 255);
        const auto bi = std::clamp(static_cast<std::int32_t>(std::pow(b, kGamma) * 256.0), 0, 255);
        tables.hsl_to_rgb[static_cast<std::size_t>(hsl)] =
            0xFF000000U | (static_cast<std::uint32_t>(ri) << 16U) |
            (static_cast<std::uint32_t>(gi) << 8U) | static_cast<std::uint32_t>(bi);
    }

    std::size_t idx = 0U;
    for (std::int32_t hs = 0; hs < 512; ++hs) {
        const double hue = (static_cast<double>(hs >> 3) / 64.0 + 0.0078125) * 360.0;
        const double sat = static_cast<double>(hs & 7) / 8.0 + 0.0625;
        for (std::int32_t v = 0; v < 128; ++v) {
            const double val = static_cast<double>(v) / 128.0;
            double r = 0.0;
            double g = 0.0;
            double b = 0.0;
            const double sector = hue / 60.0;
            const auto sector_i = static_cast<std::int32_t>(sector);
            const double f = sector - static_cast<double>(sector_i);
            const double p = val * (1.0 - sat);
            const double q = val * (1.0 - sat * f);
            const double t = val * (1.0 - sat * (1.0 - f));
            switch (sector_i % 6) {
            case 0:
                r = val;
                g = t;
                b = p;
                break;
            case 1:
                r = q;
                g = val;
                b = p;
                break;
            case 2:
                r = p;
                g = val;
                b = t;
                break;
            case 3:
                r = p;
                g = q;
                b = val;
                break;
            case 4:
                r = t;
                g = p;
                b = val;
                break;
            default:
                r = val;
                g = p;
                b = q;
                break;
            }
            const auto ri =
                std::clamp(static_cast<std::int32_t>(std::pow(r, kGamma) * 256.0), 0, 255);
            const auto gi =
                std::clamp(static_cast<std::int32_t>(std::pow(g, kGamma) * 256.0), 0, 255);
            const auto bi =
                std::clamp(static_cast<std::int32_t>(std::pow(b, kGamma) * 256.0), 0, 255);
            tables.hsv_to_rgb[idx++] = 0xFF000000U | (static_cast<std::uint32_t>(ri) << 16U) |
                                       (static_cast<std::uint32_t>(gi) << 8U) |
                                       static_cast<std::uint32_t>(bi);
        }
    }

    tables.reciprocal_table[0] = 65536;
    for (std::int32_t i = 1; i < 4096; ++i) {
        tables.reciprocal_table[static_cast<std::size_t>(i)] = 65536 / i;
    }

    return ptr;
}

[[nodiscard]] std::int32_t mul_shift15(std::int32_t a, std::int32_t b) noexcept {
    return static_cast<std::int32_t>(
        (static_cast<std::int64_t>(a) * static_cast<std::int64_t>(b)) >> kTrigShift);
}

}

const MathTables& math_tables() noexcept {
    static const std::unique_ptr<MathTables> tables = build_math_tables();
    return *tables;
}

std::uint16_t hsl_to_hsv(std::int32_t hsl) noexcept {
    const std::int32_t h = (hsl >> 10) & 63;
    std::int32_t s = (hsl >> 3) & 112;
    const std::int32_t l = hsl & 127;
    s = (l <= 64) ? ((l * s) >> 7) : (((127 - l) * s) >> 7);
    const std::int32_t v = l + s;
    const std::int32_t sv = (v != 0) ? ((s << 8) / v) : (s << 1);
    return static_cast<std::uint16_t>((h << 10) | ((sv >> 4) << 7) | (v & 127));
}

std::uint16_t multiply_lightness(std::uint16_t color, std::int32_t light) noexcept {
    std::int32_t l = (light * static_cast<std::int32_t>(color & 127U)) >> 7;
    l = std::clamp(l, 2, 126);
    return static_cast<std::uint16_t>((color & 0xFF80U) | static_cast<std::uint16_t>(l));
}

std::uint32_t shade_rgb(std::uint32_t rgb, std::int32_t light) noexcept {
    const std::int32_t clamped = std::clamp(light, 0, 128);
    const auto r =
        std::clamp(((static_cast<std::int32_t>((rgb >> 16U) & 0xFFU) * clamped) >> 7), 0, 255);
    const auto g =
        std::clamp(((static_cast<std::int32_t>((rgb >> 8U) & 0xFFU) * clamped) >> 7), 0, 255);
    const auto b = std::clamp(((static_cast<std::int32_t>(rgb & 0xFFU) * clamped) >> 7), 0, 255);
    return 0xFF000000U | (static_cast<std::uint32_t>(r) << 16U) |
           (static_cast<std::uint32_t>(g) << 8U) | static_cast<std::uint32_t>(b);
}

std::uint32_t blend_alpha(std::uint32_t dst, std::uint32_t src, std::uint32_t alpha) noexcept {
    if (alpha == 0U) {
        return dst;
    }
    if (alpha >= 255U) {
        return 0xFF000000U | (src & 0x00FFFFFFU);
    }
    const std::uint32_t inv = 256U - alpha;
    const std::uint32_t rb =
        (((src & 0x00FF00FFU) * alpha + (dst & 0x00FF00FFU) * inv) >> 8U) & 0x00FF00FFU;
    const std::uint32_t g =
        (((src & 0x0000FF00U) * alpha + (dst & 0x0000FF00U) * inv) >> 8U) & 0x0000FF00U;
    return 0xFF000000U | rb | g;
}

std::uint32_t blend_additive(std::uint32_t dst, std::uint32_t src) noexcept {
    const std::uint32_t r = std::min(255U, ((dst >> 16U) & 0xFFU) + ((src >> 16U) & 0xFFU));
    const std::uint32_t g = std::min(255U, ((dst >> 8U) & 0xFFU) + ((src >> 8U) & 0xFFU));
    const std::uint32_t b = std::min(255U, (dst & 0xFFU) + (src & 0xFFU));
    return 0xFF000000U | (r << 16U) | (g << 8U) | b;
}

std::uint32_t modulate_rgb(std::uint32_t src, std::uint32_t tint) noexcept {
    const std::uint32_t r = (((src >> 16U) & 0xFFU) * ((tint >> 16U) & 0xFFU)) >> 8U;
    const std::uint32_t g = (((src >> 8U) & 0xFFU) * ((tint >> 8U) & 0xFFU)) >> 8U;
    const std::uint32_t b = ((src & 0xFFU) * (tint & 0xFFU)) >> 8U;
    return (src & 0xFF000000U) | (r << 16U) | (g << 8U) | b;
}

std::uint32_t blend_fog(std::uint32_t base_rgb, std::uint32_t fog_rgb,
                        std::int32_t fog_factor) noexcept {
    if (fog_factor <= 0) {
        return 0xFF000000U | (base_rgb & 0x00FFFFFFU);
    }
    if (fog_factor >= 255) {
        return 0xFF000000U | (fog_rgb & 0x00FFFFFFU);
    }
    return blend_alpha(base_rgb, fog_rgb, static_cast<std::uint32_t>(fog_factor));
}

void Matrix::set_identity() noexcept {
    m00 = kTrigScale;
    m01 = 0;
    m02 = 0;
    tx = 0;
    m10 = 0;
    m11 = kTrigScale;
    m12 = 0;
    ty = 0;
    m20 = 0;
    m21 = 0;
    m22 = kTrigScale;
    tz = 0;
}

void Matrix::copy_from(const Matrix& other) noexcept {
    *this = other;
}

void Matrix::set_translation(std::int32_t x, std::int32_t y, std::int32_t z) noexcept {
    set_identity();
    tx = x;
    ty = y;
    tz = z;
}

void Matrix::translate(std::int32_t dx, std::int32_t dy, std::int32_t dz) noexcept {
    tx += dx;
    ty += dy;
    tz += dz;
}

void Matrix::set_rotation_x(std::int32_t angle) noexcept {
    const std::int32_t c = cos_fixed(angle);
    const std::int32_t s = sin_fixed(angle);
    m00 = kTrigScale;
    m01 = 0;
    m02 = 0;
    tx = 0;
    m10 = 0;
    m11 = c;
    m12 = -s;
    ty = 0;
    m20 = 0;
    m21 = s;
    m22 = c;
    tz = 0;
}

void Matrix::set_rotation_y(std::int32_t angle) noexcept {
    const std::int32_t c = cos_fixed(angle);
    const std::int32_t s = sin_fixed(angle);
    m00 = c;
    m01 = 0;
    m02 = s;
    tx = 0;
    m10 = 0;
    m11 = kTrigScale;
    m12 = 0;
    ty = 0;
    m20 = -s;
    m21 = 0;
    m22 = c;
    tz = 0;
}

void Matrix::set_rotation_z(std::int32_t angle) noexcept {
    const std::int32_t c = cos_fixed(angle);
    const std::int32_t s = sin_fixed(angle);
    m00 = c;
    m01 = -s;
    m02 = 0;
    tx = 0;
    m10 = s;
    m11 = c;
    m12 = 0;
    ty = 0;
    m20 = 0;
    m21 = 0;
    m22 = kTrigScale;
    tz = 0;
}

void Matrix::rotate_x(std::int32_t angle) noexcept {
    const std::int32_t c = cos_fixed(angle);
    const std::int32_t s = sin_fixed(angle);
    const std::int32_t r10 = m10;
    const std::int32_t r11 = m11;
    const std::int32_t r12 = m12;
    const std::int32_t rty = ty;
    m10 = static_cast<std::int32_t>(
        (static_cast<std::int64_t>(r10) * c - static_cast<std::int64_t>(m20) * s) >> kTrigShift);
    m20 = static_cast<std::int32_t>(
        (static_cast<std::int64_t>(r10) * s + static_cast<std::int64_t>(m20) * c) >> kTrigShift);
    m11 = static_cast<std::int32_t>(
        (static_cast<std::int64_t>(r11) * c - static_cast<std::int64_t>(m21) * s) >> kTrigShift);
    m21 = static_cast<std::int32_t>(
        (static_cast<std::int64_t>(r11) * s + static_cast<std::int64_t>(m21) * c) >> kTrigShift);
    m12 = static_cast<std::int32_t>(
        (static_cast<std::int64_t>(r12) * c - static_cast<std::int64_t>(m22) * s) >> kTrigShift);
    m22 = static_cast<std::int32_t>(
        (static_cast<std::int64_t>(r12) * s + static_cast<std::int64_t>(m22) * c) >> kTrigShift);
    ty = static_cast<std::int32_t>(
        (static_cast<std::int64_t>(rty) * c - static_cast<std::int64_t>(tz) * s) >> kTrigShift);
    tz = static_cast<std::int32_t>(
        (static_cast<std::int64_t>(rty) * s + static_cast<std::int64_t>(tz) * c) >> kTrigShift);
}

void Matrix::rotate_y(std::int32_t angle) noexcept {
    const std::int32_t c = cos_fixed(angle);
    const std::int32_t s = sin_fixed(angle);
    const std::int32_t r00 = m00;
    const std::int32_t r01 = m01;
    const std::int32_t r02 = m02;
    const std::int32_t rtx = tx;
    m00 = static_cast<std::int32_t>(
        (static_cast<std::int64_t>(r00) * c + static_cast<std::int64_t>(m20) * s) >> kTrigShift);
    m20 = static_cast<std::int32_t>(
        (static_cast<std::int64_t>(m20) * c - static_cast<std::int64_t>(r00) * s) >> kTrigShift);
    m01 = static_cast<std::int32_t>(
        (static_cast<std::int64_t>(r01) * c + static_cast<std::int64_t>(m21) * s) >> kTrigShift);
    m21 = static_cast<std::int32_t>(
        (static_cast<std::int64_t>(m21) * c - static_cast<std::int64_t>(r01) * s) >> kTrigShift);
    m02 = static_cast<std::int32_t>(
        (static_cast<std::int64_t>(r02) * c + static_cast<std::int64_t>(m22) * s) >> kTrigShift);
    m22 = static_cast<std::int32_t>(
        (static_cast<std::int64_t>(m22) * c - static_cast<std::int64_t>(r02) * s) >> kTrigShift);
    tx = static_cast<std::int32_t>(
        (static_cast<std::int64_t>(rtx) * c + static_cast<std::int64_t>(tz) * s) >> kTrigShift);
    tz = static_cast<std::int32_t>(
        (static_cast<std::int64_t>(tz) * c - static_cast<std::int64_t>(rtx) * s) >> kTrigShift);
}

void Matrix::set_camera(std::int32_t x, std::int32_t y, std::int32_t z, std::int32_t rx,
                        std::int32_t ry, std::int32_t rz) noexcept {
    const std::int32_t cx = cos_fixed(rx);
    const std::int32_t sx = sin_fixed(rx);
    const std::int32_t cy = cos_fixed(ry);
    const std::int32_t sy = sin_fixed(ry);
    const std::int32_t cz = cos_fixed(rz);
    const std::int32_t sz = sin_fixed(rz);

    const std::int32_t sxc = mul_shift15(sx, cz);
    const std::int32_t sxs = mul_shift15(sx, sz);

    m00 = static_cast<std::int32_t>(
        (static_cast<std::int64_t>(cy) * cz + static_cast<std::int64_t>(sy) * sxs) >> kTrigShift);
    m10 = static_cast<std::int32_t>(
        (-static_cast<std::int64_t>(cy) * sz + static_cast<std::int64_t>(sy) * sxc) >> kTrigShift);
    m20 = mul_shift15(sy, cx);

    m01 = mul_shift15(cx, sz);
    m11 = mul_shift15(cx, cz);
    m21 = -sx;

    m02 = static_cast<std::int32_t>(
        (-static_cast<std::int64_t>(sy) * cz + static_cast<std::int64_t>(cy) * sxs) >> kTrigShift);
    m12 = static_cast<std::int32_t>(
        (static_cast<std::int64_t>(sy) * sz + static_cast<std::int64_t>(cy) * sxc) >> kTrigShift);
    m22 = mul_shift15(cy, cx);

    tx = static_cast<std::int32_t>((-static_cast<std::int64_t>(x) * m00 -
                                    static_cast<std::int64_t>(y) * m01 -
                                    static_cast<std::int64_t>(z) * m02) >>
                                   kTrigShift);
    ty = static_cast<std::int32_t>((-static_cast<std::int64_t>(x) * m10 -
                                    static_cast<std::int64_t>(y) * m11 -
                                    static_cast<std::int64_t>(z) * m12) >>
                                   kTrigShift);
    tz = static_cast<std::int32_t>((-static_cast<std::int64_t>(x) * m20 -
                                    static_cast<std::int64_t>(y) * m21 -
                                    static_cast<std::int64_t>(z) * m22) >>
                                   kTrigShift);
}

void Matrix::transform_point(std::int32_t x, std::int32_t y, std::int32_t z, std::int32_t& out_x,
                             std::int32_t& out_y, std::int32_t& out_z) const noexcept {
    out_x = tx + static_cast<std::int32_t>((static_cast<std::int64_t>(m00) * x +
                                            static_cast<std::int64_t>(m01) * y +
                                            static_cast<std::int64_t>(m02) * z) >>
                                           kTrigShift);
    out_y = ty + static_cast<std::int32_t>((static_cast<std::int64_t>(m10) * x +
                                            static_cast<std::int64_t>(m11) * y +
                                            static_cast<std::int64_t>(m12) * z) >>
                                           kTrigShift);
    out_z = tz + static_cast<std::int32_t>((static_cast<std::int64_t>(m20) * x +
                                            static_cast<std::int64_t>(m21) * y +
                                            static_cast<std::int64_t>(m22) * z) >>
                                           kTrigShift);
}

void Matrix::transform_vector(std::int32_t x, std::int32_t y, std::int32_t z, std::int32_t& out_x,
                              std::int32_t& out_y, std::int32_t& out_z) const noexcept {
    out_x = static_cast<std::int32_t>((static_cast<std::int64_t>(m00) * x +
                                       static_cast<std::int64_t>(m01) * y +
                                       static_cast<std::int64_t>(m02) * z) >>
                                      kTrigShift);
    out_y = static_cast<std::int32_t>((static_cast<std::int64_t>(m10) * x +
                                       static_cast<std::int64_t>(m11) * y +
                                       static_cast<std::int64_t>(m12) * z) >>
                                      kTrigShift);
    out_z = static_cast<std::int32_t>((static_cast<std::int64_t>(m20) * x +
                                       static_cast<std::int64_t>(m21) * y +
                                       static_cast<std::int64_t>(m22) * z) >>
                                      kTrigShift);
}

void Matrix::inverse_transform_point(std::int32_t& io_x, std::int32_t& io_y,
                                     std::int32_t& io_z) const noexcept {
    const std::int64_t dx = static_cast<std::int64_t>(io_x) - tx;
    const std::int64_t dy = static_cast<std::int64_t>(io_y) - ty;
    const std::int64_t dz = static_cast<std::int64_t>(io_z) - tz;
    io_x = static_cast<std::int32_t>((m00 * dx + m10 * dy + m20 * dz) >> kTrigShift);
    io_y = static_cast<std::int32_t>((m01 * dx + m11 * dy + m21 * dz) >> kTrigShift);
    io_z = static_cast<std::int32_t>((m02 * dx + m12 * dy + m22 * dz) >> kTrigShift);
}

Matrix Matrix::multiply(const Matrix& p, const Matrix& c) noexcept {
    Matrix out{};
    out.m00 = static_cast<std::int32_t>((static_cast<std::int64_t>(p.m00) * c.m00 +
                                         static_cast<std::int64_t>(p.m01) * c.m10 +
                                         static_cast<std::int64_t>(p.m02) * c.m20) >>
                                        kTrigShift);
    out.m01 = static_cast<std::int32_t>((static_cast<std::int64_t>(p.m00) * c.m01 +
                                         static_cast<std::int64_t>(p.m01) * c.m11 +
                                         static_cast<std::int64_t>(p.m02) * c.m21) >>
                                        kTrigShift);
    out.m02 = static_cast<std::int32_t>((static_cast<std::int64_t>(p.m00) * c.m02 +
                                         static_cast<std::int64_t>(p.m01) * c.m12 +
                                         static_cast<std::int64_t>(p.m02) * c.m22) >>
                                        kTrigShift);
    out.tx = p.tx + static_cast<std::int32_t>((static_cast<std::int64_t>(p.m00) * c.tx +
                                               static_cast<std::int64_t>(p.m01) * c.ty +
                                               static_cast<std::int64_t>(p.m02) * c.tz) >>
                                              kTrigShift);

    out.m10 = static_cast<std::int32_t>((static_cast<std::int64_t>(p.m10) * c.m00 +
                                         static_cast<std::int64_t>(p.m11) * c.m10 +
                                         static_cast<std::int64_t>(p.m12) * c.m20) >>
                                        kTrigShift);
    out.m11 = static_cast<std::int32_t>((static_cast<std::int64_t>(p.m10) * c.m01 +
                                         static_cast<std::int64_t>(p.m11) * c.m11 +
                                         static_cast<std::int64_t>(p.m12) * c.m21) >>
                                        kTrigShift);
    out.m12 = static_cast<std::int32_t>((static_cast<std::int64_t>(p.m10) * c.m02 +
                                         static_cast<std::int64_t>(p.m11) * c.m12 +
                                         static_cast<std::int64_t>(p.m12) * c.m22) >>
                                        kTrigShift);
    out.ty = p.ty + static_cast<std::int32_t>((static_cast<std::int64_t>(p.m10) * c.tx +
                                               static_cast<std::int64_t>(p.m11) * c.ty +
                                               static_cast<std::int64_t>(p.m12) * c.tz) >>
                                              kTrigShift);

    out.m20 = static_cast<std::int32_t>((static_cast<std::int64_t>(p.m20) * c.m00 +
                                         static_cast<std::int64_t>(p.m21) * c.m10 +
                                         static_cast<std::int64_t>(p.m22) * c.m20) >>
                                        kTrigShift);
    out.m21 = static_cast<std::int32_t>((static_cast<std::int64_t>(p.m20) * c.m01 +
                                         static_cast<std::int64_t>(p.m21) * c.m11 +
                                         static_cast<std::int64_t>(p.m22) * c.m21) >>
                                        kTrigShift);
    out.m22 = static_cast<std::int32_t>((static_cast<std::int64_t>(p.m20) * c.m02 +
                                         static_cast<std::int64_t>(p.m21) * c.m12 +
                                         static_cast<std::int64_t>(p.m22) * c.m22) >>
                                        kTrigShift);
    out.tz = p.tz + static_cast<std::int32_t>((static_cast<std::int64_t>(p.m20) * c.tx +
                                               static_cast<std::int64_t>(p.m21) * c.ty +
                                               static_cast<std::int64_t>(p.m22) * c.tz) >>
                                              kTrigShift);
    return out;
}

bool Matrix::is_identity_rotation() const noexcept {
    return m00 == kTrigScale && m01 == 0 && m02 == 0 && m10 == 0 && m11 == kTrigScale && m12 == 0 &&
           m20 == 0 && m21 == 0 && m22 == kTrigScale;
}

}
