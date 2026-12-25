#pragma once

#include "open592/logging/logger.hpp"
#include "open592/sw3d/clip_mask.hpp"
#include "open592/sw3d/floor.hpp"
#include "open592/sw3d/heap.hpp"
#include "open592/sw3d/math.hpp"
#include "open592/sw3d/model.hpp"
#include "open592/sw3d/surface.hpp"

#include <atomic>
#include <cstdint>
#include <functional>
#include <memory>
#include <mutex>
#include <span>
#include <unordered_map>
#include <vector>

namespace open592::sw3d {

/** Cached texture metadata and optional 128x128 ARGB texels uploaded via {@code qa.aa} and {@code
 * qa.q}. */
struct TextureMaterial final {
    /** Texture identifier. */
    std::int16_t id = -1;
    /** Average 16-bit HSL color. */
    std::uint16_t avg_hsl = 0;
    /** Precomputed 24-bit average RGB color. */
    std::uint32_t avg_rgb = 0;
    /** Whether pixels have been uploaded via {@code qa.q}. */
    bool has_pixels = false;
    /** Whether metadata has been uploaded via {@code qa.aa} or {@code qa.q}. */
    bool has_meta = false;
    /** Opaque flag ({@code vf.f}). */
    bool opaque = true;
    /** Skip-texture fallback flag ({@code vf.e}). */
    bool skip_texture = false;
    /** Horizontal scroll speed ({@code vf.k}). */
    std::int8_t u_speed = 0;
    /** Vertical scroll speed ({@code vf.p}). */
    std::int8_t v_speed = 0;
    /** Effect type ({@code vf.i}; 4, 8, 9 denote translucent water effects). */
    std::int8_t effect = 0;
    /** Current accumulated U scroll offset in texels. */
    std::int32_t u_offset = 0;
    /** Current accumulated V scroll offset in texels. */
    std::int32_t v_offset = 0;
    /** 128x128 ARGB texel buffer (16384 entries when loaded). */
    std::vector<std::uint32_t> texels;
};

/** Dynamic point light active for the current model render call ({@code qa.za}). */
struct ActivePointLight final {
    /** World X coordinate. */
    std::int32_t x = 0;
    /** World Y coordinate. */
    std::int32_t y = 0;
    /** World Z coordinate. */
    std::int32_t z = 0;
    /** Radius in world units. */
    std::int32_t radius = 1;
    /** 24-bit RGB color. */
    std::uint32_t color = 0;
    /** Intensity multiplier. */
    float intensity = 0.0F;
};

/** Generation-stamped depth cell allowing O(1) depth buffer clears per render pass. */
struct DepthCell final {
    /** Perspective-correct inverse view-space depth ({@code 1 / z}) of the closest fragment. */
    float inv_z = 0.0F;
    /** Generation stamp matching the active render pass. */
    std::uint32_t generation = 0U;
};

/** Off-screen ARGB software framebuffer and depth buffer backing client class {@code za}. */
class SoftwareSurface final {
  public:
    /** Constructs a software surface with initial dimensions and platform presenter. */
    SoftwareSurface(std::int32_t width, std::int32_t height,
                    std::unique_ptr<SurfacePresenter> presenter);

    /** Releases presenter and pixel buffers. */
    ~SoftwareSurface() noexcept;

    SoftwareSurface(const SoftwareSurface&) = delete;
    SoftwareSurface& operator=(const SoftwareSurface&) = delete;

    /** Resizes backing color and depth buffers (clamped to at least 1x1). */
    void resize(std::int32_t width, std::int32_t height);

    /** Presents a sub-rectangle of the framebuffer onto {@code target}. */
    [[nodiscard]] std::expected<void, SurfaceError> present(const NativeSurfaceTarget& target,
                                                            std::int32_t x, std::int32_t y,
                                                            std::int32_t width,
                                                            std::int32_t height) noexcept;

    /** Releases platform presenter resources. */
    void release() noexcept;

    /** Advances the depth generation stamp in O(1) time to logically clear the depth buffer. */
    void reset_depth_pass() noexcept;

    /** Returns framebuffer width in pixels. */
    [[nodiscard]] std::int32_t width() const noexcept {
        return width_;
    }

    /** Returns framebuffer height in pixels. */
    [[nodiscard]] std::int32_t height() const noexcept {
        return height_;
    }

    /** Returns mutable pointer to top-down {@code 0xAARRGGBB} framebuffer pixels. */
    [[nodiscard]] std::uint32_t* pixels() noexcept {
        return pixels_.data();
    }

    /** Returns read-only pointer to top-down {@code 0xAARRGGBB} framebuffer pixels. */
    [[nodiscard]] const std::uint32_t* pixels() const noexcept {
        return pixels_.data();
    }

    /** Returns mutable pointer to generation-stamped depth cells. */
    [[nodiscard]] DepthCell* depth_cells() noexcept {
        return depth_.data();
    }

    /** Returns the active depth generation stamp. */
    [[nodiscard]] std::uint32_t depth_generation() const noexcept {
        return depth_generation_;
    }

  private:
    std::int32_t width_ = 1;
    std::int32_t height_ = 1;
    std::vector<std::uint32_t> pixels_;
    std::vector<DepthCell> depth_;
    std::uint32_t depth_generation_ = 1U;
    std::unique_ptr<SurfacePresenter> presenter_;
};

/** Callback hooks allowing native code to request texture metadata and pixels from Java {@code qa}.
 */
struct ToolkitCallbacks final {
    /** Requests texture metadata via {@code qa.R(short)}. */
    std::function<bool(std::int16_t)> request_texture_meta;
    /** Requests full 128x128 texture pixels via {@code qa.sa(short)}. */
    std::function<bool(std::int16_t)> request_texture_pixels;
    /** Triggers JVM finalization / GC via {@code qa.ha()}. */
    std::function<void()> request_gc;
};

/** Core software 3D renderer state corresponding to client class {@code qa}. */
class SoftwareToolkit final {
  public:
    /** Constructs a software toolkit bound to {@code logger}. */
    explicit SoftwareToolkit(open592::logging::Logger logger);

    /** Tears down toolkit state. */
    ~SoftwareToolkit() noexcept;

    SoftwareToolkit(const SoftwareToolkit&) = delete;
    SoftwareToolkit& operator=(const SoftwareToolkit&) = delete;

    /** Installs texture/GC callback hooks invoked during rasterization. */
    void set_callbacks(ToolkitCallbacks callbacks) noexcept;

    /** Shuts down toolkit state (called from {@code qa.FA()}). */
    void shutdown() noexcept;

    /** Registers a surface owned by this toolkit so shutdown releases its presenter. */
    void register_surface(SoftwareSurface* surface);

    /** Unregisters a previously registered surface prior to destruction. */
    void unregister_surface(SoftwareSurface* surface) noexcept;

    /** Binds or unbinds the active render target {@link SoftwareSurface}. */
    void bind_surface(SoftwareSurface* surface) noexcept;

    /** Returns the currently bound {@link SoftwareSurface}, or null. */
    [[nodiscard]] SoftwareSurface* active_surface() const noexcept {
        return active_surface_;
    }

    /** Binds the active {@link MemoryHeap}. */
    void bind_heap(MemoryHeap* heap) noexcept {
        active_heap_ = heap;
    }

    /** Sets the active camera view {@link Matrix} shared with Java {@code i}. */
    void set_camera_matrix(std::shared_ptr<Matrix> matrix) noexcept;

    /** Returns the active camera view matrix. */
    [[nodiscard]] const Matrix& camera_matrix() const noexcept;

    /** Sets projection center {@code (cx, cy)} and focal scales {@code (sx, sy)}. */
    void set_projection(std::int32_t cx, std::int32_t cy, std::int32_t sx,
                        std::int32_t sy) noexcept;

    /** Sets clip rectangle clamped to framebuffer bounds. */
    void set_clip_rect(std::int32_t left, std::int32_t top, std::int32_t right,
                       std::int32_t bottom) noexcept;

    /** Intersects the current clip rectangle with the supplied bounds. */
    void intersect_clip_rect(std::int32_t left, std::int32_t top, std::int32_t right,
                             std::int32_t bottom) noexcept;

    /** Resets clip rectangle to the full active surface bounds. */
    void reset_clip_rect() noexcept;

    /** Writes {@code [left, top, right, bottom]} clip bounds into {@code out}. */
    void get_clip_rect(std::int32_t out[4]) const noexcept;

    /** Sets near and far clipping plane distances. */
    void set_clip_planes(std::int32_t near_z, std::int32_t far_z) noexcept;

    /** Sets horizon / depth curve parameters ({@code qa.g}). */
    void set_depth_curve(float l_param, float bb_param) noexcept;

    /** Sets global ambient lighting intensity ({@code qa.B}). */
    void set_ambient(float ambient) noexcept;

    /** Sets directional sunlight color, diffuse/back-diffuse scales, and direction vector. */
    void set_sun(std::int32_t color, float diffuse, float back_diffuse, float dx, float dy,
                 float dz) noexcept;

    /** Updates active point lights for dynamic model illumination ({@code qa.za}). */
    void set_point_lights(std::int32_t count, std::span<const std::int32_t> packed5,
                          std::span<const float> intensities);

    /** Configures linear distance fog color and depth ({@code qa.UA}). */
    void set_fog(std::int32_t color, std::int32_t depth, std::int32_t param3) noexcept;

    /** Enables underwater fog/clipping mode ({@code qa.AA}). */
    void begin_underwater(std::int32_t water_y, std::int32_t color, std::int32_t depth,
                          std::int32_t param4) noexcept;

    /** Updates underwater water-plane parameters ({@code qa.GA}). */
    void update_underwater(std::int32_t water_y, std::int32_t color, std::int32_t depth,
                           std::int32_t param4) noexcept;

    /** Disables underwater fog mode ({@code qa.l}). */
    void end_underwater() noexcept;

    /** Configures shadow darkness parameter ({@code qa.MA}). */
    void set_shadow_mode(std::int32_t value) noexcept {
        shadow_mode_ = value;
    }

    /** Advances animated texture scroll offsets to {@code tick_ms}. */
    void advance_texture_clock(std::int32_t tick_ms) noexcept;

    /** Stores texture metadata uploaded via {@code qa.aa}. */
    void upload_texture_meta(std::int16_t id, bool opaque, bool skip_texture, std::int8_t u_speed,
                             std::int8_t v_speed, std::int8_t effect, std::int32_t avg_hsl);

    /** Stores texture metadata and 128x128 texels uploaded via {@code qa.q}. */
    void upload_texture_pixels(std::int16_t id, bool opaque, bool skip_texture, std::int8_t u_speed,
                               std::int8_t v_speed, std::int8_t effect, std::int32_t avg_hsl,
                               std::span<const std::int32_t> pixels);

    /** Looks up texture metadata, invoking {@code qa.R} if not yet cached. */
    [[nodiscard]] const TextureMaterial* ensure_texture_meta(std::int16_t id);

    /** Looks up full texture pixels, invoking {@code qa.sa} if not yet loaded. */
    [[nodiscard]] const TextureMaterial* ensure_texture_pixels(std::int16_t id);

    /** Clears the active clip rectangle on the bound surface to {@code argb} and resets the depth
     * pass. */
    void clear(std::uint32_t argb) noexcept;

    /** Fills a clipped 2D rectangle with {@code argb} using {@code blend_mode}. */
    void fill_rect(std::int32_t x, std::int32_t y, std::int32_t w, std::int32_t h,
                   std::uint32_t argb, std::int32_t blend_mode) noexcept;

    /** Draws a clipped horizontal line segment. */
    void draw_hline(std::int32_t x, std::int32_t y, std::int32_t length, std::uint32_t argb,
                    std::int32_t blend_mode) noexcept;

    /** Draws a clipped vertical line segment. */
    void draw_vline(std::int32_t x, std::int32_t y, std::int32_t length, std::uint32_t argb,
                    std::int32_t blend_mode) noexcept;

    /** Draws a clipped 2D line segment between {@code (x1, y1)} and {@code (x2, y2)}. */
    void draw_line(std::int32_t x1, std::int32_t y1, std::int32_t x2, std::int32_t y2,
                   std::uint32_t argb, std::int32_t blend_mode) noexcept;

    /** Draws a 2D line segment clipped to {@code mask}. */
    void draw_line_masked(std::int32_t x1, std::int32_t y1, std::int32_t x2, std::int32_t y2,
                          std::uint32_t argb, std::int32_t blend_mode, const ClipMask* mask,
                          std::int32_t mask_x, std::int32_t mask_y) noexcept;

    /** Draws a filled circle centered at {@code (cx, cy)} with radius {@code radius}. */
    void fill_circle(std::int32_t cx, std::int32_t cy, std::int32_t radius, std::uint32_t argb,
                     std::int32_t blend_mode) noexcept;

    /** Fills all unmasked pixels of {@code mask} positioned at {@code (mask_x, mask_y)}. */
    void fill_mask(std::uint32_t argb, const ClipMask* mask, std::int32_t mask_x,
                   std::int32_t mask_y) noexcept;

    /** Draws a scaled 2-color bitmap rectangle ({@code qa.DA}). */
    void draw_bitmap_rect(std::int32_t x, std::int32_t y, std::int32_t w, std::int32_t h,
                          std::uint32_t color0, std::uint32_t color1,
                          std::span<const std::int8_t> mask_bytes, std::int32_t mask_width,
                          std::int32_t blend_mode) noexcept;

    /** Reads pixels from rectangle {@code (x, y, w, h)} of the active framebuffer. */
    [[nodiscard]] std::vector<std::int32_t> read_pixels(std::int32_t x, std::int32_t y,
                                                        std::int32_t w, std::int32_t h) const;

    /** Projects world point {@code (wx, wy, wz)} to clip-relative screen coordinates. */
    void project_point(std::int32_t wx, std::int32_t wy, std::int32_t wz,
                       std::int32_t out3[3]) const noexcept;

    /** Tests whether 3D segment {@code (x1, y1, z1)-(x2, y2, z2)} intersects the view frustum. */
    [[nodiscard]] bool is_segment_visible(std::int32_t x1, std::int32_t y1, std::int32_t z1,
                                          std::int32_t x2, std::int32_t y2,
                                          std::int32_t z2) const noexcept;

    /** Returns framebuffer width in pixels. */
    [[nodiscard]] std::int32_t width() const noexcept {
        return width_;
    }

    /** Returns framebuffer height in pixels. */
    [[nodiscard]] std::int32_t height() const noexcept {
        return height_;
    }

    /** Returns active clip left bound (inclusive). */
    [[nodiscard]] std::int32_t clip_left() const noexcept {
        return clip_left_;
    }

    /** Returns active clip top bound (inclusive). */
    [[nodiscard]] std::int32_t clip_top() const noexcept {
        return clip_top_;
    }

    /** Returns active clip right bound (exclusive). */
    [[nodiscard]] std::int32_t clip_right() const noexcept {
        return clip_right_;
    }

    /** Returns active clip bottom bound (exclusive). */
    [[nodiscard]] std::int32_t clip_bottom() const noexcept {
        return clip_bottom_;
    }

    /** Returns projection center X. */
    [[nodiscard]] std::int32_t center_x() const noexcept {
        return center_x_;
    }

    /** Returns projection center Y. */
    [[nodiscard]] std::int32_t center_y() const noexcept {
        return center_y_;
    }

    /** Returns horizontal focal length scale. */
    [[nodiscard]] std::int32_t scale_x() const noexcept {
        return scale_x_;
    }

    /** Returns vertical focal length scale. */
    [[nodiscard]] std::int32_t scale_y() const noexcept {
        return scale_y_;
    }

    /** Returns near clip plane Z distance. */
    [[nodiscard]] std::int32_t near_z() const noexcept {
        return near_z_;
    }

    /** Returns far clip plane Z distance. */
    [[nodiscard]] std::int32_t far_z() const noexcept {
        return far_z_;
    }

    /** Returns effective horizon far distance adjusted by {@link set_depth_curve}. */
    [[nodiscard]] std::int32_t effective_far_z() const noexcept {
        return effective_far_z_;
    }

    /** Returns horizon curve {@code L} parameter. */
    [[nodiscard]] float depth_curve_l() const noexcept {
        return depth_curve_l_;
    }

    /** Returns horizon curve {@code bb} parameter. */
    [[nodiscard]] float depth_curve_bb() const noexcept {
        return depth_curve_bb_;
    }

    /** Returns fixed-point ambient intensity ({@code ambient * 65535}). */
    [[nodiscard]] std::int32_t ambient_fixed() const noexcept {
        return ambient_fixed_;
    }

    /** Returns fixed-point sun diffuse intensity. */
    [[nodiscard]] std::int32_t sun_diffuse_fixed() const noexcept {
        return sun_diffuse_fixed_;
    }

    /** Returns fixed-point sun back-diffuse intensity. */
    [[nodiscard]] std::int32_t sun_back_diffuse_fixed() const noexcept {
        return sun_back_diffuse_fixed_;
    }

    /** Returns fixed-point sun direction X ({@code 65535} unit scale). */
    [[nodiscard]] std::int32_t sun_dx_fixed() const noexcept {
        return sun_dx_fixed_;
    }

    /** Returns fixed-point sun direction Y ({@code 65535} unit scale). */
    [[nodiscard]] std::int32_t sun_dy_fixed() const noexcept {
        return sun_dy_fixed_;
    }

    /** Returns fixed-point sun direction Z ({@code 65535} unit scale). */
    [[nodiscard]] std::int32_t sun_dz_fixed() const noexcept {
        return sun_dz_fixed_;
    }

    /** Returns whether distance fog is active. */
    [[nodiscard]] bool fog_enabled() const noexcept {
        return fog_enabled_;
    }

    /** Returns 24-bit fog RGB color. */
    [[nodiscard]] std::uint32_t fog_color() const noexcept {
        return fog_color_;
    }

    /** Returns fog start Z distance. */
    [[nodiscard]] std::int32_t fog_start_z() const noexcept {
        return fog_start_z_;
    }

    /** Returns whether underwater depth fog mode is active. */
    [[nodiscard]] bool underwater_enabled() const noexcept {
        return underwater_enabled_;
    }

    /** Returns underwater water surface Y coordinate. */
    [[nodiscard]] std::int32_t underwater_y() const noexcept {
        return underwater_y_;
    }

    /** Returns underwater full-opacity depth Y coordinate. */
    [[nodiscard]] std::int32_t underwater_depth() const noexcept {
        return underwater_depth_;
    }

    /** Returns the list of currently active point lights. */
    [[nodiscard]] const std::vector<ActivePointLight>& point_lights() const noexcept {
        return point_lights_;
    }

    /** Increments drawn triangle statistics counter. */
    void add_drawn_triangles(std::int32_t count) noexcept {
        drawn_triangles_.fetch_add(count, std::memory_order_relaxed);
    }

    /** Increments drawn model/vertex statistics counter. */
    void add_drawn_vertices(std::int32_t count) noexcept {
        drawn_vertices_.fetch_add(count, std::memory_order_relaxed);
    }

    /** Reads and resets the drawn triangle counter ({@code qa.ZA}). */
    [[nodiscard]] std::int32_t take_drawn_triangles() noexcept {
        return drawn_triangles_.exchange(0, std::memory_order_relaxed);
    }

    /** Reads and resets the drawn vertex/model counter ({@code qa.w}). */
    [[nodiscard]] std::int32_t take_drawn_vertices() noexcept {
        return drawn_vertices_.exchange(0, std::memory_order_relaxed);
    }

    /** Returns the active logger instance. */
    [[nodiscard]] const open592::logging::Logger& logger() const noexcept {
        return logger_;
    }

  private:
    void recompute_horizon() noexcept;

    open592::logging::Logger logger_;
    ToolkitCallbacks callbacks_{};
    SoftwareSurface* active_surface_ = nullptr;
    MemoryHeap* active_heap_ = nullptr;
    std::shared_ptr<Matrix> camera_matrix_;

    std::int32_t width_ = 0;
    std::int32_t height_ = 0;
    std::int32_t clip_left_ = 0;
    std::int32_t clip_top_ = 0;
    std::int32_t clip_right_ = 0;
    std::int32_t clip_bottom_ = 0;
    std::int32_t center_x_ = 0;
    std::int32_t center_y_ = 0;
    std::int32_t scale_x_ = 512;
    std::int32_t scale_y_ = 512;
    std::int32_t near_z_ = 50;
    std::int32_t far_z_ = 3500;
    std::int32_t effective_far_z_ = 3500;
    float depth_curve_l_ = 0.0F;
    float depth_curve_bb_ = 0.0F;

    std::int32_t ambient_fixed_ = 75518;
    std::int32_t sun_diffuse_fixed_ = 45823;
    std::int32_t sun_back_diffuse_fixed_ = 78642;
    std::int32_t sun_dx_fixed_ = -37837;
    std::int32_t sun_dy_fixed_ = -37837;
    std::int32_t sun_dz_fixed_ = -37837;

    bool fog_enabled_ = false;
    std::uint32_t fog_color_ = 0U;
    std::uint32_t saved_fog_color_ = 0U;
    std::int32_t fog_start_z_ = 3245;
    std::int32_t fog_depth_ = 255;

    bool underwater_enabled_ = false;
    std::int32_t underwater_y_ = 0;
    std::int32_t underwater_depth_ = 0;
    std::int32_t shadow_mode_ = 0;

    std::int32_t last_texture_tick_ = 0;
    mutable std::mutex texture_mutex_;
    std::vector<SoftwareSurface*> registered_surfaces_;
    std::unordered_map<std::int16_t, TextureMaterial> textures_;
    std::vector<ActivePointLight> point_lights_;

    std::atomic<std::int32_t> drawn_triangles_{0};
    std::atomic<std::int32_t> drawn_vertices_{0};
};

/** Optional particle batch passed into {@link RasterizerContext::render_models}. */
struct ParticleBatch final {
    /** Packed world XYZ coordinates (shifted {@code << 12}), length {@code 3 * count}. */
    std::span<const std::int32_t> xyz;
    /** Packed ARGB colors, length {@code count}. */
    std::span<const std::int32_t> colors;
    /** Packed world sizes, length {@code count}. */
    std::span<const std::int32_t> sizes;
    /** Texture IDs ({@code -1} for solid circle), length {@code count}. */
    std::span<const std::int16_t> textures;
    /** Optional render priority bytes, length {@code count}. */
    std::span<const std::int8_t> priorities;
    /** Active particle count. */
    std::int32_t count = 0;
};

/** Per-thread software 3D rasterizer context corresponding to client class {@code n}. */
class RasterizerContext final {
  public:
    /** Constructs a rasterizer worker context bound to {@code toolkit}. */
    RasterizerContext(SoftwareToolkit* toolkit, std::int32_t max_verts, std::int32_t max_faces);

    /** Binds this context to the calling worker thread ({@code n.IA}). */
    void bind_thread() noexcept;

    /** Unbinds this context from the calling worker thread ({@code n.c}). */
    void unbind_thread() noexcept;

    /** Renders one or more models with optional particles, picking capsule, and emitter output. */
    void render_models(std::span<const Model* const> models, const Matrix& model_matrix,
                       std::int32_t* out_picking6, std::int32_t fixed_z, std::int32_t flags,
                       const ParticleBatch* particles, std::span<std::int32_t> out_emitter_coords);

    /** Tests whether screen point {@code (screen_x, screen_y)} hits {@code model}. */
    [[nodiscard]] bool hit_test_model(const Model& model, std::int32_t screen_x,
                                      std::int32_t screen_y, const Matrix& model_matrix,
                                      bool bbox_only) const noexcept;

    /** Renders a single 3D terrain tile of {@code floor} at grid coordinate {@code (tx, tz)}. */
    void render_floor_tile(const Floor& floor, std::int32_t tx, std::int32_t tz);

    /** Renders top-down 2D minimap tiles of {@code floor}. */
    void render_floor_minimap(const Floor& floor, std::int32_t dst_x, std::int32_t dst_y,
                              std::int32_t tile_scale_256, std::int32_t min_x, std::int32_t min_z,
                              std::int32_t max_x, std::int32_t max_z,
                              std::span<const std::uint8_t> visible_grid);

    /** Renders standalone 3D particles ({@code n.G}). */
    void render_particles(const ParticleBatch& particles);

    /** Draws a thick 2D line segment ({@code n.va}). */
    void draw_thick_line(std::int32_t x1, std::int32_t y1, std::int32_t x2, std::int32_t y2,
                         std::uint32_t argb, std::int32_t thickness,
                         std::int32_t blend_mode) noexcept;

  private:
    struct ProjectedVertex final {
        float sx = 0.0F;
        float sy = 0.0F;
        float vx = 0.0F;
        float vy = 0.0F;
        float vz = 0.0F;
        std::int32_t world_y = 0;
        bool behind_near = false;
    };

    struct DrawTri final {
        std::int32_t model_index = 0;
        std::int32_t face_index = 0;
        std::int32_t priority = 0;
        std::int32_t avg_z = 0;
        bool is_transparent = false;
        bool is_particle = false;
        std::int32_t particle_index = -1;
    };

    void rasterize_flat_triangle(float x0, float y0, float z0, float x1, float y1, float z1,
                                 float x2, float y2, float z2, std::uint32_t rgb,
                                 std::uint32_t alpha, bool use_depth, bool write_depth) noexcept;

    void rasterize_gouraud_triangle(float x0, float y0, float z0, std::uint32_t c0, float x1,
                                    float y1, float z1, std::uint32_t c1, float x2, float y2,
                                    float z2, std::uint32_t c2, std::uint32_t alpha, bool use_depth,
                                    bool write_depth) noexcept;

    void rasterize_textured_triangle(float x0, float y0, float z0, float u0, float v0,
                                     std::int32_t l0, float x1, float y1, float z1, float u1,
                                     float v1, std::int32_t l1, float x2, float y2, float z2,
                                     float u2, float v2, std::int32_t l2,
                                     const TextureMaterial& tex, std::uint32_t alpha,
                                     std::int32_t fog0, std::int32_t fog1, std::int32_t fog2,
                                     bool use_depth, bool write_depth) noexcept;

    void draw_particle_billboard(std::int32_t sx, std::int32_t sy, std::int32_t diameter,
                                 std::uint32_t color, std::int16_t tex_id);

    SoftwareToolkit* toolkit_ = nullptr;
    std::vector<ProjectedVertex> vertex_scratch_;
    std::vector<std::size_t> model_vertex_offsets_;
    std::vector<DrawTri> draw_queue_;
};

}
