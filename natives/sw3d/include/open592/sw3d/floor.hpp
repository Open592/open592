#pragma once

#include "open592/sw3d/shadow.hpp"

#include <cstdint>
#include <span>
#include <vector>

namespace open592::sw3d {

class SoftwareToolkit;

/** Single triangle belonging to a terrain tile in {@link Floor}. */
struct FloorTriangle final {
    /** Tile-local vertex X coordinates ({@code 0..tile_size}). */
    std::int16_t lx[3]{};
    /** World vertex Y heights. */
    std::int16_t wy[3]{};
    /** Tile-local vertex Z coordinates ({@code 0..tile_size}). */
    std::int16_t lz[3]{};
    /** Optional underwater depths per vertex. */
    std::int16_t water_depth[3]{};
    /** Baked 24-bit RGB vertex colors (or lighting intensity 0..127 when textured). */
    std::uint32_t color[3]{};
    /** Baked 24-bit RGB minimap vertex colors. */
    std::uint32_t minimap_color[3]{};
    /** Texture ID or -1 for untextured Gouraud shading. */
    std::int16_t texture_id = -1;
    /** Texture scale in world units. */
    std::int16_t texture_scale = 128;
    /** True when this triangle has valid foreground color/texture. */
    bool has_foreground = false;
    /** True when this triangle has a valid overlay/minimap color. */
    bool has_overlay = false;
};

/** Stored geometry for a single terrain grid tile. */
struct FloorTile final {
    /** Triangles comprising this tile. */
    std::vector<FloorTriangle> triangles;
    /** True when the tile casts a ground shadow. */
    bool casts_shadow = false;
};

/** Point light attached to a terrain floor plane. */
struct FloorLight final {
    /** Light identifier. */
    std::int32_t id = 0;
    /** World X position. */
    std::int32_t x = 0;
    /** World Y position. */
    std::int32_t y = 0;
    /** World Z position. */
    std::int32_t z = 0;
    /** Attenuation radius in world units. */
    std::int32_t radius = 0;
    /** RGB color. */
    std::uint32_t color = 0;
    /** Dynamic intensity scale updated per frame. */
    float intensity = 1.0F;
};

/** 3D terrain plane corresponding to client class {@code ha}. */
class Floor final {
  public:
    /** Constructs a terrain plane from corner heightmaps and tile parameters. */
    Floor(SoftwareToolkit* toolkit, std::int32_t grid_w, std::int32_t grid_h,
          std::vector<std::int32_t> heights, std::vector<std::int32_t> light_heights,
          std::int32_t tile_size, std::int32_t flags);

    /** Returns the corner height at tile grid coordinate {@code (tx, tz)}. */
    [[nodiscard]] std::int32_t corner_height(std::int32_t tx, std::int32_t tz) const noexcept;

    /** Returns the bilinearly interpolated height at world coordinate {@code (wx, wz)}. */
    [[nodiscard]] std::int32_t sample_height(std::int32_t wx, std::int32_t wz) const noexcept;

    /** Sets the per-corner shadow darkening value at grid coordinate {@code (vx, vz)}. */
    void set_corner_shadow(std::int32_t vx, std::int32_t vz, std::int32_t value) noexcept;

    /** Populates geometry for tile {@code (tx, tz)} from flat triangle vertex arrays. */
    void set_tile_geometry(std::int32_t tx, std::int32_t tz, std::span<const std::int32_t> vx,
                           std::span<const std::int32_t> vy_offset,
                           std::span<const std::int32_t> vz,
                           std::span<const std::int32_t> water_depths,
                           std::span<const std::int32_t> colors,
                           std::span<const std::int32_t> overlay_colors,
                           std::span<const std::int32_t> textures,
                           std::span<const std::int32_t> tex_scales, std::int32_t water_color,
                           std::int32_t water_scale, std::int32_t water_blend, bool casts_shadow);

    /** Finalizes terrain construction after all tiles and shadows have been populated. */
    void finalize_build() noexcept;

    /** Builds a tile shadow bitmap for tile {@code (tx, tz)} if the tile casts shadows. */
    [[nodiscard]] bool build_tile_shadow(std::int32_t tx, std::int32_t tz,
                                         ShadowMap& out_shadow) const;

    /** Adds or removes a projected ground {@link ShadowMap} onto this floor's shadow grid. */
    void apply_shadow(const ShadowMap& shadow, std::int32_t world_x, std::int32_t world_y,
                      std::int32_t world_z, bool add) noexcept;

    /** Registers a dynamic point light on this terrain plane. */
    void add_point_light(std::int32_t id, std::int32_t x, std::int32_t y, std::int32_t z,
                         std::int32_t radius, std::uint32_t color);

    /** Updates per-frame intensities for registered floor point lights. */
    void update_light_intensities(std::span<const float> intensities) noexcept;

    /** Returns grid width in tiles. */
    [[nodiscard]] std::int32_t grid_w() const noexcept {
        return grid_w_;
    }

    /** Returns grid height in tiles. */
    [[nodiscard]] std::int32_t grid_h() const noexcept {
        return grid_h_;
    }

    /** Returns tile size in world units (power of two). */
    [[nodiscard]] std::int32_t tile_size() const noexcept {
        return tile_size_;
    }

    /** Returns log2 of {@link tile_size}. */
    [[nodiscard]] std::int32_t tile_shift() const noexcept {
        return tile_shift_;
    }

    /** Returns floor creation feature flags. */
    [[nodiscard]] std::int32_t flags() const noexcept {
        return flags_;
    }

    /** Returns terrain tile data at {@code (tx, tz)} or null if out of bounds. */
    [[nodiscard]] const FloorTile* tile(std::int32_t tx, std::int32_t tz) const noexcept;

    /** Returns dynamic ground shadow attenuation factor in {@code [0, 255]} at world {@code (wx,
     * wz)}. */
    [[nodiscard]] std::uint8_t sample_dynamic_shadow(std::int32_t wx,
                                                     std::int32_t wz) const noexcept;

    /** Returns the list of dynamic point lights registered on this floor. */
    [[nodiscard]] const std::vector<FloorLight>& lights() const noexcept {
        return lights_;
    }

  private:
    [[nodiscard]] std::int32_t corner_light(std::int32_t vx, std::int32_t vz) const noexcept;
    [[nodiscard]] std::int32_t sample_tile_light(std::int32_t tx, std::int32_t tz, std::int32_t lx,
                                                 std::int32_t lz) const noexcept;

    SoftwareToolkit* toolkit_ = nullptr;
    std::int32_t grid_w_ = 0;
    std::int32_t grid_h_ = 0;
    std::int32_t tile_size_ = 128;
    std::int32_t tile_shift_ = 7;
    std::int32_t flags_ = 0;
    std::vector<std::int32_t> heights_;
    std::vector<std::uint8_t> light_grid_;
    std::vector<std::uint8_t> corner_shadows_;
    std::vector<FloorTile> tiles_;
    std::int32_t shadow_res_shift_ = 2;
    std::int32_t shadow_grid_w_ = 0;
    std::int32_t shadow_grid_h_ = 0;
    std::vector<std::uint16_t> dynamic_shadow_counts_;
    std::vector<FloorLight> lights_;
};

}
