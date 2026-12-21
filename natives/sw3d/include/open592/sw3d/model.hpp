#pragma once

#include "open592/sw3d/math.hpp"
#include "open592/sw3d/shadow.hpp"

#include <cstdint>
#include <span>
#include <vector>

namespace open592::sw3d {

class Floor;
class SoftwareToolkit;

/** Accumulated vertex normal vector used for Gouraud lighting and normal sharing. */
struct VertexNormal final {
    /** Summed X normal component. */
    std::int32_t x = 0;
    /** Summed Y normal component. */
    std::int32_t y = 0;
    /** Summed Z normal component. */
    std::int32_t z = 0;
    /** Number of contributing faces (magnitude divisor). */
    std::int32_t count = 0;
};

/** Face normal vector used for flat-shaded faces. */
struct FaceNormal final {
    /** Normalized X component (256 scale). */
    std::int32_t x = 0;
    /** Normalized Y component (256 scale). */
    std::int32_t y = 0;
    /** Normalized Z component (256 scale). */
    std::int32_t z = 0;
};

/** Planar texture-coordinate mapping triangle referencing model vertex indices. */
struct TexMapping final {
    /** Origin vertex index P. */
    std::int32_t p = 0;
    /** U-axis vertex index M. */
    std::int32_t m = 0;
    /** V-axis vertex index N. */
    std::int32_t n = 0;
    /** Mapping type byte (0 = planar triangle). */
    std::int8_t type = 0;
};

/** Billboard quad attached to a model face. */
struct ModelBillboard final {
    /** Attached face index. */
    std::int32_t face_index = 0;
    /** Texture identifier or -1 for solid circle. */
    std::int32_t texture_id = -1;
    /** Billboard width in world units. */
    std::int32_t width = 0;
    /** Billboard height in world units. */
    std::int32_t height = 0;
    /** Color modulation mode. */
    std::int32_t color_mode = 0;
    /** Blend mode. */
    std::int32_t blend_mode = 1;
    /** Whether the underlying face should be hidden. */
    bool hide_face = false;
    /** Skin group index for billboard animations. */
    std::int32_t skin_group = -1;
    /** Animated X screen/world offset. */
    std::int32_t offset_x = 0;
    /** Animated Y screen/world offset. */
    std::int32_t offset_y = 0;
    /** Animated scale X (128 = 1.0). */
    std::int32_t scale_x = 128;
    /** Animated scale Y (128 = 1.0). */
    std::int32_t scale_y = 128;
    /** Animated rotation angle (0..16383). */
    std::int32_t rotation = 0;
    /** Cached ARGB color derived from face color and alpha. */
    std::uint32_t argb = 0xFFFFFFFFU;
};

/** Raw model geometry descriptor passed from Java {@code da.q(...)}. */
struct ModelDescriptor final {
    /** Total vertex count including auxiliary texture vertices. */
    std::int32_t total_vertices = 0;
    /** Primary mesh vertex count used for bounds and normals. */
    std::int32_t real_vertices = 0;
    /** Vertex X coordinates. */
    std::span<const std::int32_t> vx;
    /** Vertex Y coordinates. */
    std::span<const std::int32_t> vy;
    /** Vertex Z coordinates. */
    std::span<const std::int32_t> vz;
    /** Optional per-vertex skin group indices. */
    std::span<const std::int32_t> vert_skins;
    /** Optional per-vertex skin bitmask flags. */
    std::span<const std::int16_t> vert_skin_flags;
    /** Number of triangle faces. */
    std::int32_t num_faces = 0;
    /** First vertex index of each face. */
    std::span<const std::int16_t> face_a;
    /** Second vertex index of each face. */
    std::span<const std::int16_t> face_b;
    /** Third vertex index of each face. */
    std::span<const std::int16_t> face_c;
    /** Optional per-face render types (0=smooth, 1=flat, 2=hidden, 3=unlit). */
    std::span<const std::int8_t> face_render_types;
    /** Optional per-face priority values (0..11). */
    std::span<const std::int8_t> face_priorities;
    /** Optional per-face alpha transparency values (0=opaque, 1..255). */
    std::span<const std::int8_t> face_alphas;
    /** Optional per-face texture-mapping triangle index (-1=none). */
    std::span<const std::int8_t> face_tex_coords;
    /** Per-face 16-bit HSL colors. */
    std::span<const std::int16_t> face_colors;
    /** Optional per-face texture IDs (-1=untextured). */
    std::span<const std::int16_t> face_textures;
    /** Optional per-face skin group indices. */
    std::span<const std::int32_t> face_skins;
    /** Model-wide default face priority when {@code face_priorities} is empty. */
    std::int8_t default_priority = 0;
    /** Optional per-face skin bitmask flags. */
    std::span<const std::int16_t> face_skin_flags;
    /** Number of texture mapping descriptors. */
    std::int32_t num_tex_maps = 0;
    /** Texture mapping type bytes. */
    std::span<const std::int8_t> tex_map_types;
    /** Planar mapping origin vertex indices. */
    std::span<const std::int16_t> tex_p;
    /** Planar mapping U vertex indices. */
    std::span<const std::int16_t> tex_m;
    /** Planar mapping V vertex indices. */
    std::span<const std::int16_t> tex_n;
    /** Packed emitter vertex triples followed by effector vertex indices. */
    std::span<const std::int32_t> emitter_effector_verts;
    /** Number of particle emitters ({@code bu}). */
    std::int32_t num_emitters = 0;
    /** Number of particle effectors ({@code pf}). */
    std::int32_t num_effectors = 0;
    /** Mutable capability bitmask ({@code u}). */
    std::int32_t function_mask = 0;
    /** Ambient lighting contribution (typically 64). */
    std::int32_t ambient = 64;
    /** Specular/diffuse contrast divisor (typically 768). */
    std::int32_t contrast = 768;
    /** Packed billboard descriptor integers (8 per billboard). */
    std::span<const std::int32_t> billboard_data;
};

/** 3D mesh object corresponding to client class {@code da}. */
class Model final {
  public:
    /** Constructs an empty scratch model bound to {@code toolkit}. */
    explicit Model(SoftwareToolkit* toolkit) noexcept;

    /** Constructs a populated 3D model from {@code desc}. */
    Model(SoftwareToolkit* toolkit, const ModelDescriptor& desc);

    /** Copies geometry and lighting buffers into {@code dst} according to capability {@code mask}.
     */
    void copy_to(Model& dst, std::int32_t mask, bool compute_normals) const;

    /** Returns the capability bitmask. */
    [[nodiscard]] std::int32_t function_mask() const noexcept {
        return function_mask_;
    }

    /** Updates the capability bitmask. */
    void set_function_mask(std::int32_t mask) noexcept;

    /** Returns the model ambient light parameter. */
    [[nodiscard]] std::int32_t ambient() const noexcept {
        return ambient_;
    }

    /** Updates the model ambient light parameter and invalidates baked shading. */
    void set_ambient(std::int32_t ambient) noexcept;

    /** Returns the model contrast parameter. */
    [[nodiscard]] std::int32_t contrast() const noexcept {
        return contrast_;
    }

    /** Updates the model contrast parameter and invalidates baked shading. */
    void set_contrast(std::int32_t contrast) noexcept;

    /** Lazily computes axis-aligned bounds and XZ bounding radius. */
    void ensure_bounds() const noexcept;

    /** Lazily computes vertex and face normals from current vertex positions. */
    void ensure_normals() const;

    /** Lazily computes per-face Gouraud and flat lighting colors using toolkit sun settings. */
    void ensure_lit() const;

    /** Returns minimum vertex X coordinate. */
    [[nodiscard]] std::int32_t min_x() const noexcept {
        ensure_bounds();
        return min_x_;
    }

    /** Returns maximum vertex X coordinate. */
    [[nodiscard]] std::int32_t max_x() const noexcept {
        ensure_bounds();
        return max_x_;
    }

    /** Returns minimum vertex Y coordinate. */
    [[nodiscard]] std::int32_t min_y() const noexcept {
        ensure_bounds();
        return min_y_;
    }

    /** Returns maximum vertex Y coordinate. */
    [[nodiscard]] std::int32_t max_y() const noexcept {
        ensure_bounds();
        return max_y_;
    }

    /** Returns minimum vertex Z coordinate. */
    [[nodiscard]] std::int32_t min_z() const noexcept {
        ensure_bounds();
        return min_z_;
    }

    /** Returns maximum vertex Z coordinate. */
    [[nodiscard]] std::int32_t max_z() const noexcept {
        ensure_bounds();
        return max_z_;
    }

    /** Returns horizontal XZ bounding radius. */
    [[nodiscard]] std::int32_t xz_radius() const noexcept {
        ensure_bounds();
        return xz_radius_;
    }

    /** Translates all vertices by {@code (dx, dy, dz)}. */
    void translate(std::int32_t dx, std::int32_t dy, std::int32_t dz) noexcept;

    /** Scales all vertices by {@code (sx/128, sy/128, sz/128)}. */
    void scale(std::int32_t sx, std::int32_t sy, std::int32_t sz) noexcept;

    /** Rotates vertices around the Y axis and invalidates normals. */
    void rotate_y(std::int32_t angle) noexcept;

    /** Rotates vertices and cached normals around the Y axis. */
    void rotate_y_with_normals(std::int32_t angle) noexcept;

    /** Rotates vertices around the X axis. */
    void rotate_x(std::int32_t angle) noexcept;

    /** Rotates vertices around the Z axis. */
    void rotate_z(std::int32_t angle) noexcept;

    /** Mirrors vertices across the Z plane and reverses face winding. */
    void mirror_z() noexcept;

    /** Replaces all faces matching {@code from_hsl} with {@code to_hsl}. */
    void recolor(std::int16_t from_hsl, std::int16_t to_hsl) noexcept;

    /** Replaces all faces matching {@code from_tex} with {@code to_tex}. */
    void retexture(std::int16_t from_tex, std::int16_t to_tex) noexcept;

    /** Prepares skeletal animation state and returns whether vertex skin groups exist. */
    [[nodiscard]] bool begin_animation() noexcept;

    /** Applies a skeletal animation transform with optional skin mask and 15-int matrix. */
    void animate_masked(std::int32_t type, std::span<const std::int32_t> groups, std::int32_t dx,
                        std::int32_t dy, std::int32_t dz, bool flag, std::int32_t skin_mask,
                        std::span<const std::int32_t> matrix15) noexcept;

    /** Applies an unmasked skeletal animation transform. */
    void animate(std::int32_t type, std::span<const std::int32_t> groups, std::int32_t dx,
                 std::int32_t dy, std::int32_t dz, std::int32_t rot_order, bool flag) noexcept;

    /** Applies a whole-model animation transform without skin group filtering. */
    void animate_all(std::int32_t type, std::int32_t dx, std::int32_t dy, std::int32_t dz) noexcept;

    /** Finalizes animation state, restores vertex precision, and updates lighting/bounds. */
    void end_animation() noexcept;

    /** Contours vertex heights against terrain {@code floor_below} and optional {@code
     * floor_above}. */
    void contour_ground(std::int32_t mode, std::int32_t param, const Floor* floor_below,
                        const Floor* floor_above, std::int32_t world_x, std::int32_t world_y,
                        std::int32_t world_z) noexcept;

    /** Merges normals of shared vertices with {@code other} at relative offset {@code (dx, dy,
     * dz)}. */
    void merge_normals(Model& other, std::int32_t dx, std::int32_t dy, std::int32_t dz,
                       bool hide_shared_faces);

    /** Projects this model onto a 2D ground shadow bitmap along the toolkit's sun direction. */
    void build_shadow(ShadowMap& out_shadow) const;

    /** Returns owning toolkit pointer. */
    [[nodiscard]] SoftwareToolkit* toolkit() const noexcept {
        return toolkit_;
    }

    /** Returns total vertex count. */
    [[nodiscard]] std::int32_t total_vertices() const noexcept {
        return total_vertices_;
    }

    /** Returns primary mesh vertex count. */
    [[nodiscard]] std::int32_t real_vertices() const noexcept {
        return real_vertices_;
    }

    /** Returns triangle face count. */
    [[nodiscard]] std::int32_t face_count() const noexcept {
        return num_faces_;
    }

    /** Returns vertex X array. */
    [[nodiscard]] const std::vector<std::int32_t>& vx() const noexcept {
        return vx_;
    }

    /** Returns vertex Y array. */
    [[nodiscard]] const std::vector<std::int32_t>& vy() const noexcept {
        return vy_;
    }

    /** Returns vertex Z array. */
    [[nodiscard]] const std::vector<std::int32_t>& vz() const noexcept {
        return vz_;
    }

    /** Returns face vertex A index array. */
    [[nodiscard]] const std::vector<std::int16_t>& face_a() const noexcept {
        return face_a_;
    }

    /** Returns face vertex B index array. */
    [[nodiscard]] const std::vector<std::int16_t>& face_b() const noexcept {
        return face_b_;
    }

    /** Returns face vertex C index array. */
    [[nodiscard]] const std::vector<std::int16_t>& face_c() const noexcept {
        return face_c_;
    }

    /** Returns optional per-face render type array. */
    [[nodiscard]] const std::vector<std::int8_t>& face_render_types() const noexcept {
        return face_render_types_;
    }

    /** Returns optional per-face priority array. */
    [[nodiscard]] const std::vector<std::int8_t>& face_priorities() const noexcept {
        return face_priorities_;
    }

    /** Returns default face priority. */
    [[nodiscard]] std::int8_t default_priority() const noexcept {
        return default_priority_;
    }

    /** Returns optional per-face alpha transparency array. */
    [[nodiscard]] const std::vector<std::int8_t>& face_alphas() const noexcept {
        return face_alphas_;
    }

    /** Returns per-face 16-bit HSL color array. */
    [[nodiscard]] const std::vector<std::int16_t>& face_colors() const noexcept {
        return face_colors_;
    }

    /** Returns optional per-face texture ID array. */
    [[nodiscard]] const std::vector<std::int16_t>& face_textures() const noexcept {
        return face_textures_;
    }

    /** Returns optional per-face texture mapping index array. */
    [[nodiscard]] const std::vector<std::int8_t>& face_tex_coords() const noexcept {
        return face_tex_coords_;
    }

    /** Returns planar texture mappings. */
    [[nodiscard]] const std::vector<TexMapping>& tex_mappings() const noexcept {
        return tex_mappings_;
    }

    /** Returns baked face color/light A array. */
    [[nodiscard]] const std::vector<std::int32_t>& lit_a() const noexcept {
        return lit_a_;
    }

    /** Returns baked face color/light B array. */
    [[nodiscard]] const std::vector<std::int32_t>& lit_b() const noexcept {
        return lit_b_;
    }

    /** Returns baked face color/light C array ({@code -1} flat, {@code -2} hidden). */
    [[nodiscard]] const std::vector<std::int32_t>& lit_c() const noexcept {
        return lit_c_;
    }

    /** Returns emitter vertex triples (3 vertex indices per emitter). */
    [[nodiscard]] const std::vector<std::int32_t>& emitter_verts() const noexcept {
        return emitter_verts_;
    }

    /** Returns effector vertex indices (1 vertex index per effector). */
    [[nodiscard]] const std::vector<std::int32_t>& effector_verts() const noexcept {
        return effector_verts_;
    }

    /** Returns attached model billboards. */
    [[nodiscard]] const std::vector<ModelBillboard>& billboards() const noexcept {
        return billboards_;
    }

  private:
    void invalidate_normals_and_bounds() noexcept;
    void ensure_shifted_for_animation() noexcept;
    void refresh_billboard_colors() noexcept;

    SoftwareToolkit* toolkit_ = nullptr;
    std::int32_t function_mask_ = 0;
    std::int32_t ambient_ = 64;
    std::int32_t contrast_ = 768;

    std::int32_t total_vertices_ = 0;
    std::int32_t real_vertices_ = 0;
    std::vector<std::int32_t> vx_;
    std::vector<std::int32_t> vy_;
    std::vector<std::int32_t> vz_;
    std::vector<std::vector<std::int32_t>> vert_skin_groups_;
    std::vector<std::int16_t> vert_skin_flags_;

    std::int32_t num_faces_ = 0;
    std::vector<std::int16_t> face_a_;
    std::vector<std::int16_t> face_b_;
    std::vector<std::int16_t> face_c_;
    std::vector<std::int8_t> face_render_types_;
    std::vector<std::int8_t> face_priorities_;
    std::int8_t default_priority_ = 0;
    std::vector<std::int8_t> face_alphas_;
    std::vector<std::int8_t> face_tex_coords_;
    std::vector<std::int16_t> face_colors_;
    std::vector<std::int16_t> face_textures_;
    std::vector<std::vector<std::int32_t>> face_skin_groups_;
    std::vector<std::int16_t> face_skin_flags_;

    std::vector<TexMapping> tex_mappings_;
    std::vector<std::int32_t> emitter_verts_;
    std::vector<std::int32_t> effector_verts_;
    std::vector<ModelBillboard> billboards_;
    std::vector<std::vector<std::int32_t>> billboard_skin_groups_;

    mutable bool bounds_valid_ = false;
    mutable std::int16_t min_x_ = 0;
    mutable std::int16_t max_x_ = 0;
    mutable std::int16_t min_y_ = 0;
    mutable std::int16_t max_y_ = 0;
    mutable std::int16_t min_z_ = 0;
    mutable std::int16_t max_z_ = 0;
    mutable std::int16_t xz_radius_ = 0;

    mutable bool normals_valid_ = false;
    mutable std::vector<VertexNormal> vert_normals_;
    mutable std::vector<VertexNormal> merged_normals_;
    mutable std::vector<FaceNormal> face_normals_;

    mutable std::int32_t lighting_state_ = 0;
    mutable std::vector<std::int32_t> lit_a_;
    mutable std::vector<std::int32_t> lit_b_;
    mutable std::vector<std::int32_t> lit_c_;

    bool anim_shifted_ = false;
    bool anim_origin_local_ = false;
    bool anim_recolor_dirty_ = false;
    std::int32_t anim_origin_x_ = 0;
    std::int32_t anim_origin_y_ = 0;
    std::int32_t anim_origin_z_ = 0;
};

}
