#pragma once

#include <array>
#include <cstdint>

namespace open592::sw3d {

/** Number of discrete angle units representing a full circle in RuneTek 5 fixed-point math. */
inline constexpr std::int32_t kAngleCount = 16384;

/** Bitmask wrapping integer angles into the canonical {@code [0, 16383]} range. */
inline constexpr std::int32_t kAngleMask = kAngleCount - 1;

/** Fixed-point fractional scale used by 3x4 affine matrices and trigonometric tables ({@code
 * 2^15}).
 */
inline constexpr std::int32_t kTrigScale = 32768;

/** Fixed-point shift corresponding to {@link kTrigScale}. */
inline constexpr std::int32_t kTrigShift = 15;

/** Precomputed 16384-entry sine and cosine tables plus 65536-entry HSL/HSV-to-RGB color lookup
 * tables. */
struct MathTables final {
    /** Fixed-point sine table scaled by {@link kTrigScale}. */
    std::array<std::int32_t, kAngleCount> sin_table{};
    /** Fixed-point cosine table scaled by {@link kTrigScale}. */
    std::array<std::int32_t, kAngleCount> cos_table{};
    /** 65536-entry 16-bit HSL to 32-bit ARGB lookup table matching RuneTek 5 gamma 0.7 shading. */
    std::array<std::uint32_t, 65536> hsl_to_rgb{};
    /** 65536-entry 16-bit HSV to 32-bit ARGB lookup table for software terrain and model lighting.
     */
    std::array<std::uint32_t, 65536> hsv_to_rgb{};
    /** Reciprocal lookup table {@code (1 << 16) / i} for fast near-plane interpolation. */
    std::array<std::int32_t, 4096> reciprocal_table{};
};

/** Returns the lazily initialized singleton {@link MathTables} instance. */
[[nodiscard]] const MathTables& math_tables() noexcept;

/** Returns the fixed-point sine ({@code 2^15} scale) of a RuneTek 5 angle. */
[[nodiscard]] inline std::int32_t sin_fixed(std::int32_t angle) noexcept {
    return math_tables().sin_table[static_cast<std::size_t>(angle & kAngleMask)];
}

/** Returns the fixed-point cosine ({@code 2^15} scale) of a RuneTek 5 angle. */
[[nodiscard]] inline std::int32_t cos_fixed(std::int32_t angle) noexcept {
    return math_tables().cos_table[static_cast<std::size_t>(angle & kAngleMask)];
}

/** Converts a 16-bit RuneTek 5 HSL value into a 16-bit HSV index. */
[[nodiscard]] std::uint16_t hsl_to_hsv(std::int32_t hsl) noexcept;

/** Adjusts the luminance/value channel of a 16-bit HSL/HSV color by a 0..127 lighting factor. */
[[nodiscard]] std::uint16_t multiply_lightness(std::uint16_t color, std::int32_t light) noexcept;

/** Converts a 16-bit HSL value directly to a 32-bit {@code 0xFFRRGGBB} pixel. */
[[nodiscard]] inline std::uint32_t hsl_to_argb(std::int32_t hsl) noexcept {
    return math_tables().hsl_to_rgb[static_cast<std::size_t>(hsl & 0xFFFF)];
}

/** Scales an RGB pixel's channels by an integer brightness factor in {@code [0, 128]}. */
[[nodiscard]] std::uint32_t shade_rgb(std::uint32_t rgb, std::int32_t light) noexcept;

/** Blends {@code src} over {@code dst} using an 8-bit alpha weight in {@code [0, 255]}. */
[[nodiscard]] std::uint32_t blend_alpha(std::uint32_t dst, std::uint32_t src,
                                        std::uint32_t alpha) noexcept;

/** Performs channel-clamped additive blending of {@code src} onto {@code dst}. */
[[nodiscard]] std::uint32_t blend_additive(std::uint32_t dst, std::uint32_t src) noexcept;

/** Multiplies {@code src} RGB channels by the RGB channels of {@code tint}. */
[[nodiscard]] std::uint32_t modulate_rgb(std::uint32_t src, std::uint32_t tint) noexcept;

/** Linearly interpolates between {@code base_rgb} and {@code fog_rgb} by {@code fog_factor} in
 * {@code [0, 255]}. */
[[nodiscard]] std::uint32_t blend_fog(std::uint32_t base_rgb, std::uint32_t fog_rgb,
                                      std::int32_t fog_factor) noexcept;

/** Fixed-point 3x4 affine transformation matrix corresponding to client class {@code i}. */
struct Matrix final {
    /** Row 0, column 0 rotation entry ({@code 2^15} scale). */
    std::int32_t m00 = kTrigScale;
    /** Row 0, column 1 rotation entry ({@code 2^15} scale). */
    std::int32_t m01 = 0;
    /** Row 0, column 2 rotation entry ({@code 2^15} scale). */
    std::int32_t m02 = 0;
    /** X translation component in world units. */
    std::int32_t tx = 0;

    /** Row 1, column 0 rotation entry ({@code 2^15} scale). */
    std::int32_t m10 = 0;
    /** Row 1, column 1 rotation entry ({@code 2^15} scale). */
    std::int32_t m11 = kTrigScale;
    /** Row 1, column 2 rotation entry ({@code 2^15} scale). */
    std::int32_t m12 = 0;
    /** Y translation component in world units. */
    std::int32_t ty = 0;

    /** Row 2, column 0 rotation entry ({@code 2^15} scale). */
    std::int32_t m20 = 0;
    /** Row 2, column 1 rotation entry ({@code 2^15} scale). */
    std::int32_t m21 = 0;
    /** Row 2, column 2 rotation entry ({@code 2^15} scale). */
    std::int32_t m22 = kTrigScale;
    /** Z translation component in world units. */
    std::int32_t tz = 0;

    /** Resets this matrix to the 3x4 identity transform. */
    void set_identity() noexcept;

    /** Copies all 12 entries from {@code other}. */
    void copy_from(const Matrix& other) noexcept;

    /** Sets this matrix to a pure translation by {@code (x, y, z)}. */
    void set_translation(std::int32_t x, std::int32_t y, std::int32_t z) noexcept;

    /** Translates this matrix in-place by {@code (dx, dy, dz)}. */
    void translate(std::int32_t dx, std::int32_t dy, std::int32_t dz) noexcept;

    /** Sets this matrix to a rotation around the X axis by {@code angle}. */
    void set_rotation_x(std::int32_t angle) noexcept;

    /** Sets this matrix to a rotation around the Y axis by {@code angle}. */
    void set_rotation_y(std::int32_t angle) noexcept;

    /** Sets this matrix to a rotation around the Z axis by {@code angle}. */
    void set_rotation_z(std::int32_t angle) noexcept;

    /** Pre-multiplies this matrix by a rotation around the X axis by {@code angle}. */
    void rotate_x(std::int32_t angle) noexcept;

    /** Pre-multiplies this matrix by a rotation around the Y axis by {@code angle}. */
    void rotate_y(std::int32_t angle) noexcept;

    /** Builds a camera view transform from eye position {@code (x, y, z)} and Euler angles. */
    void set_camera(std::int32_t x, std::int32_t y, std::int32_t z, std::int32_t rx,
                    std::int32_t ry, std::int32_t rz) noexcept;

    /** Transforms point {@code (x, y, z)} including translation into {@code out_x, out_y, out_z}.
     */
    void transform_point(std::int32_t x, std::int32_t y, std::int32_t z, std::int32_t& out_x,
                         std::int32_t& out_y, std::int32_t& out_z) const noexcept;

    /** Transforms direction vector {@code (x, y, z)} without translation. */
    void transform_vector(std::int32_t x, std::int32_t y, std::int32_t z, std::int32_t& out_x,
                          std::int32_t& out_y, std::int32_t& out_z) const noexcept;

    /** Applies the inverse rigid transform in-place to {@code (io_x, io_y, io_z)}. */
    void inverse_transform_point(std::int32_t& io_x, std::int32_t& io_y,
                                 std::int32_t& io_z) const noexcept;

    /** Returns the composed matrix {@code parent * child}. */
    [[nodiscard]] static Matrix multiply(const Matrix& parent, const Matrix& child) noexcept;

    /** Returns true when the upper 3x3 rotation block is the exact identity matrix. */
    [[nodiscard]] bool is_identity_rotation() const noexcept;
};

}
