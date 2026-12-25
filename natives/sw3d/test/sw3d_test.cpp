#include "open592/logging/logger.hpp"
#include "open592/sw3d/clip_mask.hpp"
#include "open592/sw3d/floor.hpp"
#include "open592/sw3d/font.hpp"
#include "open592/sw3d/heap.hpp"
#include "open592/sw3d/math.hpp"
#include "open592/sw3d/model.hpp"
#include "open592/sw3d/shadow.hpp"
#include "open592/sw3d/sprite.hpp"
#include "open592/sw3d/surface.hpp"
#include "open592/sw3d/toolkit.hpp"

#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <memory>
#include <span>
#include <vector>

namespace {

using namespace open592::sw3d;

class NullPresenter final : public SurfacePresenter {
  public:
    std::expected<void, SurfaceError> present(const NativeSurfaceTarget&, const std::uint32_t*,
                                              std::int32_t, std::int32_t, std::int32_t,
                                              std::int32_t, std::int32_t,
                                              std::int32_t) noexcept override {
        ++present_calls_;
        return {};
    }

    void release() noexcept override {
        released_ = true;
    }

    [[nodiscard]] std::int32_t present_calls() const noexcept {
        return present_calls_;
    }

    [[nodiscard]] bool released() const noexcept {
        return released_;
    }

  private:
    std::int32_t present_calls_ = 0;
    bool released_ = false;
};

int g_failures = 0;

void expect(bool condition, const char* message) {
    if (!condition) {
        std::fprintf(stderr, "FAIL: %s\n", message);
        ++g_failures;
    }
}

void test_math_and_matrix() {
    expect(sin_fixed(0) == 0, "sin(0) == 0");
    expect(cos_fixed(0) == kTrigScale, "cos(0) == 32768");
    expect(std::abs(sin_fixed(4096) - kTrigScale) <= 2, "sin(90deg) == 32768");
    expect(std::abs(cos_fixed(4096)) <= 2, "cos(90deg) == 0");

    const std::uint32_t rgb = hsl_to_argb(0x0040);
    expect((rgb & 0xFF000000U) == 0xFF000000U, "hsl_to_argb sets opaque alpha");
    expect(hsl_to_hsv(0x0040) != 0U, "hsl_to_hsv non-zero for mid luminance");
    expect(blend_alpha(0xFF000000U, 0xFFFFFFFFU, 128U) != 0xFF000000U, "blend_alpha blends");
    expect((blend_additive(0xFF808080U, 0xFFA0A0A0U) & 0x00FFFFFFU) == 0x00FFFFFFU,
           "blend_additive saturates");

    Matrix m{};
    m.set_translation(100, -50, 200);
    std::int32_t ox = 0;
    std::int32_t oy = 0;
    std::int32_t oz = 0;
    m.transform_point(10, 20, 30, ox, oy, oz);
    expect(ox == 110 && oy == -30 && oz == 230, "matrix translation transform");

    m.set_rotation_y(4096);
    m.translate(10, 20, 30);
    m.transform_point(100, 0, 0, ox, oy, oz);
    expect(std::abs(ox - 10) <= 2 && oy == 20 && std::abs(oz - (-70)) <= 2,
           "matrix Y rotation + translation");

    m.inverse_transform_point(ox, oy, oz);
    expect(std::abs(ox - 100) <= 2 && std::abs(oy) <= 2 && std::abs(oz) <= 2,
           "matrix inverse rigid transform roundtrip");

    Matrix cam{};
    cam.set_camera(0, -100, -500, 0, 0, 0);
    cam.transform_point(0, -100, 0, ox, oy, oz);
    expect(std::abs(ox) <= 2 && std::abs(oy) <= 2 && std::abs(oz - 500) <= 2,
           "camera transform places origin in front");
}

void test_heap_and_clip_mask() {
    MemoryHeap heap{4096U};
    expect(heap.capacity_bytes() == 4096U, "heap capacity");
    heap.track_allocation(512U);
    expect(heap.tracked_bytes() == 512U, "heap tracks allocation");
    heap.track_deallocation(128U);
    expect(heap.tracked_bytes() == 384U, "heap tracks deallocation");
    heap.maintain();
    heap.reset();
    expect(heap.tracked_bytes() == 0U, "heap reset clears tracked bytes");

    const std::array<std::int32_t, 4> offsets{1, 2, 1, 0};
    const std::array<std::int32_t, 4> widths{2, 2, 3, 4};
    ClipMask mask{4, 4, offsets, widths};
    expect(mask.width() == 4 && mask.height() == 4, "clip mask dimensions");
    expect(mask.row_offsets()[1] == 2 && mask.row_widths()[2] == 3, "clip mask spans");
}

[[nodiscard]] open592::logging::Logger make_test_logger() {
    open592::logging::LogConfig cfg{};
    cfg.service = "sw3d_test";
    cfg.level = open592::logging::LogLevel::Error;
    cfg.console_mode = open592::logging::ConsoleLogMode::Off;
    return open592::logging::Logger{std::move(cfg), "sw3d_test", {}};
}

void test_2d_primitives_and_sprites() {
    auto logger = make_test_logger();
    SoftwareToolkit tk{logger};
    auto presenter = std::make_unique<NullPresenter>();
    auto* presenter_raw = presenter.get();
    SoftwareSurface surface{128, 128, std::move(presenter)};
    tk.bind_surface(&surface);

    tk.clear(0xFF102030U);
    expect(surface.pixels()[0] == 0xFF102030U, "clear fills top-left pixel");

    tk.set_clip_rect(4, 4, 24, 20);
    tk.clear(0xFFC6B999U);
    expect(surface.pixels()[4 * 128 + 4] == 0xFFC6B999U, "clipped clear fills inside clip rect");
    expect(surface.pixels()[19 * 128 + 23] == 0xFFC6B999U,
           "clipped clear fills bottom-right corner inside clip rect");
    expect(surface.pixels()[3 * 128 + 4] == 0xFF102030U, "clipped clear preserves pixels above");
    expect(surface.pixels()[4 * 128 + 3] == 0xFF102030U, "clipped clear preserves pixels left");
    expect(surface.pixels()[20 * 128 + 24] == 0xFF102030U,
           "clipped clear preserves pixels outside bottom-right");
    tk.reset_clip_rect();
    tk.clear(0xFF102030U);

    tk.fill_rect(10, 10, 20, 15, 0xFFFF0000U, 0);
    expect(surface.pixels()[10 * 128 + 10] == 0xFFFF0000U, "fill_rect inside");
    expect(surface.pixels()[9 * 128 + 10] == 0xFF102030U, "fill_rect outside");

    tk.draw_hline(0, 5, 16, 0xFF00FF00U, 0);
    expect(surface.pixels()[5 * 128 + 8] == 0xFF00FF00U, "draw_hline");

    tk.draw_vline(7, 0, 16, 0xFF0000FFU, 0);
    expect(surface.pixels()[8 * 128 + 7] == 0xFF0000FFU, "draw_vline");

    tk.draw_line(40, 40, 60, 60, 0xFFFFFF00U, 0);
    expect(surface.pixels()[50 * 128 + 50] == 0xFFFFFF00U, "draw_line diagonal");

    tk.fill_circle(90, 90, 8, 0xFF00FFFFU, 0);
    expect(surface.pixels()[90 * 128 + 90] == 0xFF00FFFFU, "fill_circle center");

    const std::array<std::int32_t, 4> m_off{1, 1, 1, 1};
    const std::array<std::int32_t, 4> m_wid{2, 2, 2, 2};
    ClipMask mask{4, 4, m_off, m_wid};
    tk.fill_mask(0xFFFF00FFU, &mask, 2, 2);
    expect(surface.pixels()[3 * 128 + 3] == 0xFFFF00FFU, "fill_mask inside");
    expect(surface.pixels()[3 * 128 + 2] == 0xFF102030U, "fill_mask outside");

    const std::vector<std::int32_t> readback = tk.read_pixels(10, 10, 4, 4);
    expect(readback.size() == 16U && static_cast<std::uint32_t>(readback[0]) == 0xFFFF0000U,
           "read_pixels matches framebuffer");

    constexpr auto px = [](std::uint32_t v) noexcept { return static_cast<std::int32_t>(v); };
    const std::array<std::int32_t, 16> spr_px{
        0,
        px(0xFF112233U),
        px(0xFF445566U),
        0,
        px(0xFF778899U),
        px(0xFFAABBCCU),
        px(0xFFDDEEFFU),
        px(0xFF010203U),
        px(0xFF112233U),
        px(0xFF445566U),
        px(0xFF778899U),
        px(0xFFAABBCCU),
        0,
        px(0xFF112233U),
        px(0xFF445566U),
        0,
    };
    Sprite opaque_spr{&tk, SpriteFormat::OpaqueRgb, spr_px, 0, 4, 4, 4};
    opaque_spr.set_padding(1, 2, 3, 4);
    expect(opaque_spr.inner_width() == 4 && opaque_spr.inner_height() == 4, "sprite inner dims");
    expect(opaque_spr.total_width() == 8 && opaque_spr.total_height() == 10, "sprite total dims");
    opaque_spr.draw(50, 10, 1, 0, 1);
    expect(surface.pixels()[12 * 128 + 52] == 0xFF112233U, "opaque sprite draw");
    expect(surface.pixels()[12 * 128 + 51] == 0xFF102030U, "opaque sprite color-key skip");

    const std::array<std::int32_t, 2> pal{0, px(0xFF22CC44U)};
    const std::array<std::int8_t, 4> idx{0, 1, 1, 0};
    Sprite pal_spr{&tk, pal, idx, 0, 2, 2, 2};
    pal_spr.draw(70, 10, 1, 0, 1);
    expect(surface.pixels()[10 * 128 + 71] == 0xFF22CC44U, "paletted sprite draw");

    const std::array<std::int32_t, 4> alpha_px{
        static_cast<std::int32_t>(0x80FFFFFFU),
        static_cast<std::int32_t>(0xFFFFFFFFU),
        static_cast<std::int32_t>(0x00FFFFFFU),
        static_cast<std::int32_t>(0x80FF0000U),
    };
    Sprite alpha_spr{&tk, SpriteFormat::AlphaArgb, alpha_px, 0, 2, 2, 2};
    alpha_spr.draw(80, 10, 1, 0, 1);
    expect(surface.pixels()[10 * 128 + 81] == 0xFFFFFFFFU, "alpha sprite opaque pixel");
    expect(surface.pixels()[11 * 128 + 80] == 0xFF102030U, "alpha sprite zero-alpha skip");
    alpha_spr.draw_parallelogram(20.0F, 70.0F, 36.0F, 70.0F, 20.0F, 86.0F, 1, 0, 1);

    std::vector<Glyph> glyphs(66U);
    glyphs[65U].width = 2;
    glyphs[65U].height = 2;
    glyphs[65U].data = {1U, 1U, 1U, 0U};
    Font mono_font{&tk, FontMode::Monochrome, glyphs, {}};
    mono_font.draw_char(65U, 100, 10, 0xFFABCDEFU, true);
    expect(surface.pixels()[10 * 128 + 100] == 0xFFABCDEFU, "monochrome font draw_char");

    Font pal_font{&tk, FontMode::Paletted, glyphs, pal};
    pal_font.draw_char(65U, 106, 10, 0xFF000000U, false);
    expect(surface.pixels()[10 * 128 + 106] == 0xFF22CC44U, "paletted font draw_char");

    NativeSurfaceTarget target{};
    auto res = surface.present(target, 0, 0, 128, 128);
    expect(res.has_value() && presenter_raw->present_calls() == 1,
           "surface present invokes backend");
    surface.release();
    expect(presenter_raw->released(), "surface release invokes backend");

    expect(compute_aligned_bgra_row_stride(0) == 0U, "zero width row stride is zero");
    expect(compute_aligned_bgra_row_stride(-1) == 0U, "negative width row stride is zero");
    expect(compute_aligned_bgra_row_stride(765) == 3072U,
           "fixed mode 765px width aligns from 3060 to 3072 bytes");
    expect(compute_aligned_bgra_row_stride(765, 3072U) == 3072U,
           "fixed mode preserves 128-byte platform-aligned stride");
    expect(compute_aligned_bgra_row_stride(1200, 4864U) == 4864U,
           "1200px width honors larger 128-byte platform-aligned stride");
    expect(compute_aligned_bgra_row_stride(1) == 64U,
           "1px width aligns to 64-byte minimum row stride");
}

void test_3d_model_floor_and_picking() {
    auto logger = make_test_logger();
    SoftwareToolkit tk{logger};
    SoftwareSurface surface{256, 256, std::make_unique<NullPresenter>()};
    tk.bind_surface(&surface);
    tk.set_projection(128, 128, 256, 256);
    tk.set_clip_planes(50, 3500);
    tk.set_ambient(1.0F);
    tk.set_sun(0xFFFFFF, 0.7F, 1.2F, -1.0F, -1.0F, -1.0F);

    auto cam = std::make_shared<Matrix>();
    cam->set_camera(0, -120, -400, 0, 0, 0);
    tk.set_camera_matrix(cam);

    std::int32_t tex_cb_count = 0;
    ToolkitCallbacks cb{};
    cb.request_texture_meta = [&](std::int16_t id) {
        ++tex_cb_count;
        tk.upload_texture_meta(id, true, false, 0, 0, 0, 0x2040);
        return true;
    };
    cb.request_texture_pixels = [&](std::int16_t id) {
        ++tex_cb_count;
        std::vector<std::int32_t> pixels(16384U, static_cast<std::int32_t>(0xFF33AA55U));
        tk.upload_texture_pixels(id, true, false, 0, 0, 0, 0x2040, pixels);
        return true;
    };
    tk.set_callbacks(std::move(cb));

    const std::array<std::int32_t, 4> vx{-64, 64, 64, -64};
    const std::array<std::int32_t, 4> vy{-180, -180, -60, -60};
    const std::array<std::int32_t, 4> vz{0, 0, 0, 0};
    const std::array<std::int16_t, 2> fa{0, 0};
    const std::array<std::int16_t, 2> fb{2, 3};
    const std::array<std::int16_t, 2> fc{1, 2};
    const std::array<std::int16_t, 2> fcol{0x2840, 0x2840};
    const std::array<std::int16_t, 2> ftex{-1, 5};
    const std::array<std::int8_t, 2> ftc{-1, 0};
    const std::array<std::int8_t, 1> tmt{0};
    const std::array<std::int16_t, 1> tp{0};
    const std::array<std::int16_t, 1> tm{1};
    const std::array<std::int16_t, 1> tn{3};

    ModelDescriptor desc{};
    desc.total_vertices = 4;
    desc.real_vertices = 4;
    desc.vx = vx;
    desc.vy = vy;
    desc.vz = vz;
    desc.num_faces = 2;
    desc.face_a = fa;
    desc.face_b = fb;
    desc.face_c = fc;
    desc.face_colors = fcol;
    desc.face_textures = ftex;
    desc.face_tex_coords = ftc;
    desc.num_tex_maps = 1;
    desc.tex_map_types = tmt;
    desc.tex_p = tp;
    desc.tex_m = tm;
    desc.tex_n = tn;
    desc.function_mask = 0xFFFF;
    desc.ambient = 64;
    desc.contrast = 768;

    Model model{&tk, desc};
    expect(model.min_x() == -64 && model.max_x() == 64, "model X bounds");
    expect(model.min_y() == -180 && model.max_y() == -60, "model Y bounds");
    expect(model.xz_radius() >= 64, "model XZ radius");

    Model copy_target{&tk};
    model.copy_to(copy_target, 0xFFFF, true);
    expect(copy_target.face_count() == 2 && copy_target.real_vertices() == 4, "model copy_to");

    ShadowMap shadow{};
    model.build_shadow(shadow);
    expect(shadow.width() > 0 && shadow.height() > 0, "model build_shadow produces bitmap");

    tk.clear(0xFF000000U);
    RasterizerContext rast{&tk, 4096, 4096};
    Matrix identity{};
    const Model* model_ptrs[1]{&model};
    std::int32_t picking[6]{};
    rast.render_models(model_ptrs, identity, picking, -1, 0, nullptr, {});

    expect(picking[5] == 1, "render_models fills valid picking capsule");
    expect(tk.take_drawn_triangles() >= 2, "render_models increments triangle counter");
    expect(tk.take_drawn_vertices() == 4, "render_models increments vertex counter");
    expect(tex_cb_count >= 1, "textured face invoked texture upload callback");
    expect(surface.pixels()[128 * 256 + 128] != 0xFF000000U,
           "rendered model drew visible pixels at screen center");
    expect(rast.hit_test_model(model, 128, 128, identity, false),
           "hit_test_model detects click at center of rendered model");
    expect(!rast.hit_test_model(model, 5, 5, identity, false),
           "hit_test_model rejects click outside model");

    std::vector<std::int32_t> heights(9U, 0);
    Floor floor{&tk, 2, 2, heights, heights, 128, 0};
    const std::array<std::int32_t, 6> f_vx{0, 128, 128, 0, 128, 0};
    const std::array<std::int32_t, 6> f_vz{0, 0, 128, 0, 128, 128};
    const std::array<std::int32_t, 6> f_col{0x2840, 0x2840, 0x2840, 0x2840, 0x2840, 0x2840};
    const std::array<std::int32_t, 6> f_tex{-1, -1, -1, -1, -1, -1};
    const std::array<std::int32_t, 6> f_ts{128, 128, 128, 128, 128, 128};
    floor.set_tile_geometry(0, 0, f_vx, {}, f_vz, {}, f_col, {}, f_tex, f_ts, 0, 0, 0, true);
    floor.finalize_build();
    floor.apply_shadow(shadow, 64, 0, 64, true);

    tk.clear(0xFF000000U);
    cam->set_camera(64, -200, -200, -1024, 0, 0);
    rast.render_floor_tile(floor, 0, 0);
    bool any_floor_pixel = false;
    for (std::uint32_t px : std::span<const std::uint32_t>{surface.pixels(), 256U * 256U}) {
        if (px != 0xFF000000U) {
            any_floor_pixel = true;
            break;
        }
    }
    expect(any_floor_pixel, "render_floor_tile draws visible terrain pixels");

    tk.clear(0xFF000000U);
    const std::array<std::uint8_t, 4> vis{1U, 1U, 1U, 1U};
    rast.render_floor_minimap(floor, 16, 16, 1024, 0, 0, 2, 2, vis);
    expect(surface.pixels()[22 * 256 + 18] != 0xFF000000U,
           "render_floor_minimap draws visible minimap pixels");
}

void test_3d_depth_priority_and_local_player_flags() {
    auto logger = make_test_logger();
    SoftwareToolkit tk{logger};
    SoftwareSurface surface{128, 128, std::make_unique<NullPresenter>()};
    tk.bind_surface(&surface);
    tk.set_projection(64, 64, 256, 256);
    tk.set_clip_planes(50, 3500);
    tk.set_ambient(1.0F);
    tk.set_sun(0xFFFFFF, 0.7F, 1.2F, 0.0F, 0.0F, -1.0F);

    auto cam = std::make_shared<Matrix>();
    cam->set_camera(0, 0, -400, 0, 0, 0);
    tk.set_camera_matrix(cam);

    const std::array<std::int32_t, 6> vx{-48, 48, 0, -48, 48, 0};
    const std::array<std::int32_t, 6> vy{-48, -48, 48, -48, -48, 48};
    const std::array<std::int32_t, 6> vz{-100, -100, -100, 100, 100, 100};
    const std::array<std::int16_t, 2> fa{0, 3};
    const std::array<std::int16_t, 2> fb{2, 5};
    const std::array<std::int16_t, 2> fc{1, 4};
    const std::array<std::int8_t, 2> rtype{1, 1};
    const std::array<std::int8_t, 2> prio{1, 10};
    const std::array<std::int16_t, 2> fcol{0x57C0, 0x03C0};

    ModelDescriptor cross_prio_desc{};
    cross_prio_desc.total_vertices = 6;
    cross_prio_desc.real_vertices = 6;
    cross_prio_desc.vx = vx;
    cross_prio_desc.vy = vy;
    cross_prio_desc.vz = vz;
    cross_prio_desc.num_faces = 2;
    cross_prio_desc.face_a = fa;
    cross_prio_desc.face_b = fb;
    cross_prio_desc.face_c = fc;
    cross_prio_desc.face_render_types = rtype;
    cross_prio_desc.face_priorities = prio;
    cross_prio_desc.face_colors = fcol;
    cross_prio_desc.function_mask = 0xFFFF;
    cross_prio_desc.ambient = 64;
    cross_prio_desc.contrast = 768;

    Model cross_prio_model{&tk, cross_prio_desc};
    RasterizerContext rast{&tk, 256, 256};
    Matrix identity{};

    const auto render_single = [&](const Model& m, std::int32_t flags) {
        tk.clear(0xFF000000U);
        const Model* ptrs[1]{&m};
        rast.render_models(ptrs, identity, nullptr, -1, flags, nullptr, {});
        return surface.pixels()[64 * 128 + 64];
    };

    const std::array<std::int16_t, 1> fa_only{0};
    const std::array<std::int16_t, 1> fb_only{2};
    const std::array<std::int16_t, 1> fc_only{1};
    const std::array<std::int8_t, 1> rt_only{1};
    const std::array<std::int16_t, 1> col_near{0x57C0};
    const std::array<std::int16_t, 1> col_far{0x03C0};

    ModelDescriptor near_only_desc{};
    near_only_desc.total_vertices = 3;
    near_only_desc.real_vertices = 3;
    near_only_desc.vx = std::span<const std::int32_t>{vx}.subspan(0, 3);
    near_only_desc.vy = std::span<const std::int32_t>{vy}.subspan(0, 3);
    near_only_desc.vz = std::span<const std::int32_t>{vz}.subspan(0, 3);
    near_only_desc.num_faces = 1;
    near_only_desc.face_a = fa_only;
    near_only_desc.face_b = fb_only;
    near_only_desc.face_c = fc_only;
    near_only_desc.face_render_types = rt_only;
    near_only_desc.face_colors = col_near;
    near_only_desc.function_mask = 0xFFFF;
    near_only_desc.ambient = 64;
    near_only_desc.contrast = 768;
    const Model near_only_model{&tk, near_only_desc};

    ModelDescriptor far_only_desc = near_only_desc;
    far_only_desc.face_colors = col_far;
    const Model far_only_model{&tk, far_only_desc};

    const std::uint32_t expected_near = render_single(near_only_model, 0);
    const std::uint32_t expected_far = render_single(far_only_model, 0);
    expect(expected_near != 0xFF000000U && expected_near != expected_far,
           "near and far reference face colors are distinct and visible");

    expect(render_single(cross_prio_model, 0) == expected_near,
           "closer priority-1 face occludes farther priority-10 face (flags=0)");
    expect(render_single(cross_prio_model, 1) == expected_near,
           "closer priority-1 face occludes farther priority-10 face for local player (flags=1)");

    const std::array<std::int32_t, 6> coplanar_vz{0, 0, 0, 0, 0, 0};
    ModelDescriptor coplanar_desc = cross_prio_desc;
    coplanar_desc.vz = coplanar_vz;
    const Model coplanar_model{&tk, coplanar_desc};
    expect(render_single(coplanar_model, 1) == expected_far,
           "coplanar higher-priority decal overwrites lower-priority base face");

    const std::array<std::int8_t, 2> transp_prio{1, 6};
    const std::array<std::int8_t, 2> transp_alpha{120, 0};
    ModelDescriptor transp_desc = cross_prio_desc;
    transp_desc.face_priorities = transp_prio;
    transp_desc.face_alphas = transp_alpha;
    const Model transp_model{&tk, transp_desc};
    const std::uint32_t blended = render_single(transp_model, 1);
    expect(blended != expected_far && blended != expected_near && blended != 0xFF000000U,
           "closer translucent low-priority face blends over farther opaque high-priority face");

    const std::array<std::int8_t, 2> occluded_transp_alpha{0, 120};
    ModelDescriptor occluded_transp_desc = cross_prio_desc;
    occluded_transp_desc.face_alphas = occluded_transp_alpha;
    const Model occluded_transp_model{&tk, occluded_transp_desc};
    expect(render_single(occluded_transp_model, 1) == expected_near,
           "closer opaque low-priority face occludes farther translucent high-priority face");

    const std::array<std::int32_t, 6> persp_vx{-80, -80, 240, -64, 64, 0};
    const std::array<std::int32_t, 6> persp_vy{-40, 40, 0, -64, -64, 64};
    const std::array<std::int32_t, 6> persp_vz{-300, -300, 100, -125, -125, -125};
    const std::array<std::int16_t, 2> persp_fa{0, 3};
    const std::array<std::int16_t, 2> persp_fb{1, 5};
    const std::array<std::int16_t, 2> persp_fc{2, 4};
    ModelDescriptor persp_desc = cross_prio_desc;
    persp_desc.vx = persp_vx;
    persp_desc.vy = persp_vy;
    persp_desc.vz = persp_vz;
    persp_desc.face_a = persp_fa;
    persp_desc.face_b = persp_fb;
    persp_desc.face_c = persp_fc;
    const Model persp_model{&tk, persp_desc};
    ModelDescriptor persp_near_desc = near_only_desc;
    persp_near_desc.vx = std::span<const std::int32_t>{persp_vx}.subspan(0, 3);
    persp_near_desc.vy = std::span<const std::int32_t>{persp_vy}.subspan(0, 3);
    persp_near_desc.vz = std::span<const std::int32_t>{persp_vz}.subspan(0, 3);
    const std::array<std::int16_t, 1> persp_fa_only{0};
    const std::array<std::int16_t, 1> persp_fb_only{1};
    const std::array<std::int16_t, 1> persp_fc_only{2};
    persp_near_desc.face_a = persp_fa_only;
    persp_near_desc.face_b = persp_fb_only;
    persp_near_desc.face_c = persp_fc_only;
    const Model persp_near_model{&tk, persp_near_desc};
    const std::uint32_t expected_tilted = render_single(persp_near_model, 1);
    expect(expected_tilted != 0xFF000000U && expected_tilted != expected_far,
           "tilted reference face is visible and distinct from flat far plane");
    expect(render_single(persp_model, 1) == expected_tilted,
           "perspective-correct 1/z depth occludes plane behind tilted face midpoint");
}

}

int main() {
    test_math_and_matrix();
    test_heap_and_clip_mask();
    test_2d_primitives_and_sprites();
    test_3d_model_floor_and_picking();
    test_3d_depth_priority_and_local_player_flags();
    if (g_failures > 0) {
        std::fprintf(stderr, "open592_sw3d_test failed with %d error(s)\n", g_failures);
        return EXIT_FAILURE;
    }
    return EXIT_SUCCESS;
}
