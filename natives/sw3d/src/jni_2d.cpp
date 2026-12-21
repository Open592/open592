#include "jni_internal.hpp"

#include <algorithm>
#include <cstddef>
#include <cstdint>
#include <jni.h>
#include <memory>
#include <span>
#include <utility>
#include <vector>

using namespace open592::sw3d;
using namespace open592::sw3d::jni;

namespace {

void create_argb_sprite(JNIEnv* env, jobject self, PeerKind kind, SpriteFormat format,
                        jobject qa_obj, jintArray pixels, jint offset, jint scan_stride, jint width,
                        jint height) {
    destroy_peer<SpritePeer>(env, self, kind);
    auto* tk_peer = read_peer<ToolkitPeer>(env, qa_obj, PeerKind::Qa);
    if (tk_peer == nullptr || tk_peer->toolkit == nullptr) {
        return;
    }
    ScopedIntArray px{env, pixels};
    auto* peer = new SpritePeer();
    peer->toolkit_keepalive = tk_peer->toolkit;
    peer->sprite = std::make_unique<Sprite>(tk_peer->toolkit.get(), format, px.span(), offset,
                                            scan_stride, width, height);
    write_peer(env, self, kind, peer);
}

void create_captured_sprite(JNIEnv* env, jobject self, PeerKind kind, SpriteFormat format,
                            jobject qa_obj, jint src_x, jint src_y, jint width, jint height) {
    destroy_peer<SpritePeer>(env, self, kind);
    auto* tk_peer = read_peer<ToolkitPeer>(env, qa_obj, PeerKind::Qa);
    if (tk_peer == nullptr || tk_peer->toolkit == nullptr) {
        return;
    }
    auto* peer = new SpritePeer();
    peer->toolkit_keepalive = tk_peer->toolkit;
    peer->sprite =
        std::make_unique<Sprite>(tk_peer->toolkit.get(), format, src_x, src_y, width, height);
    write_peer(env, self, kind, peer);
}

[[nodiscard]] std::vector<Glyph> read_glyphs(JNIEnv* env, jobjectArray glyph_bytes_2d,
                                             jintArray widths_arr, jintArray heights_arr,
                                             jintArray ox_arr, jintArray oy_arr) {
    std::vector<Glyph> glyphs;
    if (glyph_bytes_2d == nullptr) {
        return glyphs;
    }
    const auto count =
        static_cast<std::size_t>(std::max<jsize>(0, env->GetArrayLength(glyph_bytes_2d)));
    ScopedIntArray widths{env, widths_arr};
    ScopedIntArray heights{env, heights_arr};
    ScopedIntArray oxs{env, ox_arr};
    ScopedIntArray oys{env, oy_arr};
    const auto w_span = widths.span();
    const auto h_span = heights.span();
    const auto ox_span = oxs.span();
    const auto oy_span = oys.span();

    glyphs.resize(count);
    for (std::size_t i = 0U; i < count; ++i) {
        Glyph& g = glyphs[i];
        g.width = i < w_span.size() ? w_span[i] : 0;
        g.height = i < h_span.size() ? h_span[i] : 0;
        g.offset_x = i < ox_span.size() ? ox_span[i] : 0;
        g.offset_y = i < oy_span.size() ? oy_span[i] : 0;
        auto* row_arr = static_cast<jbyteArray>(
            env->GetObjectArrayElement(glyph_bytes_2d, static_cast<jsize>(i)));
        if (row_arr != nullptr) {
            const auto row_len =
                static_cast<std::size_t>(std::max<jsize>(0, env->GetArrayLength(row_arr)));
            if (row_len > 0U) {
                g.data.resize(row_len);
                env->GetByteArrayRegion(row_arr, 0, static_cast<jsize>(row_len),
                                        reinterpret_cast<jbyte*>(g.data.data()));
            }
            env->DeleteLocalRef(row_arr);
        }
    }
    return glyphs;
}

}

extern "C" {

JNIEXPORT void JNICALL Java_ia_I(JNIEnv* env, jobject self, jobject qa_obj, jobject,
                                 jintArray pixels, jint offset, jint scan_stride, jint width,
                                 jint height) {
    create_argb_sprite(env, self, PeerKind::Ia, SpriteFormat::OpaqueRgb, qa_obj, pixels, offset,
                       scan_stride, width, height);
}

JNIEXPORT void JNICALL Java_ia_H(JNIEnv* env, jobject self, jobject qa_obj, jobject, jint src_x,
                                 jint src_y, jint width, jint height) {
    create_captured_sprite(env, self, PeerKind::Ia, SpriteFormat::OpaqueRgb, qa_obj, src_x, src_y,
                           width, height);
}

JNIEXPORT void JNICALL Java_ia_EA(JNIEnv* env, jobject self) {
    destroy_peer<SpritePeer>(env, self, PeerKind::Ia);
}

JNIEXPORT void JNICALL Java_ia_MA(JNIEnv* env, jobject self, jint left, jint top, jint right,
                                  jint bottom) {
    auto* peer = read_peer<SpritePeer>(env, self, PeerKind::Ia);
    if (peer != nullptr && peer->sprite != nullptr) {
        peer->sprite->set_padding(left, top, right, bottom);
    }
}

JNIEXPORT jint JNICALL Java_ia_j(JNIEnv* env, jobject self) {
    auto* peer = read_peer<SpritePeer>(env, self, PeerKind::Ia);
    return (peer != nullptr && peer->sprite != nullptr) ? peer->sprite->total_width() : 0;
}

JNIEXPORT jint JNICALL Java_ia_T(JNIEnv* env, jobject self) {
    auto* peer = read_peer<SpritePeer>(env, self, PeerKind::Ia);
    return (peer != nullptr && peer->sprite != nullptr) ? peer->sprite->total_height() : 0;
}

JNIEXPORT jint JNICALL Java_ia_la(JNIEnv* env, jobject self) {
    auto* peer = read_peer<SpritePeer>(env, self, PeerKind::Ia);
    return (peer != nullptr && peer->sprite != nullptr) ? peer->sprite->inner_width() : 0;
}

JNIEXPORT jint JNICALL Java_ia_ma(JNIEnv* env, jobject self) {
    auto* peer = read_peer<SpritePeer>(env, self, PeerKind::Ia);
    return (peer != nullptr && peer->sprite != nullptr) ? peer->sprite->inner_height() : 0;
}

JNIEXPORT void JNICALL Java_ia_r(JNIEnv* env, jobject self, jint x, jint y, jint color_mode,
                                 jint color, jint blend_mode) {
    auto* peer = read_peer<SpritePeer>(env, self, PeerKind::Ia);
    if (peer != nullptr && peer->sprite != nullptr) {
        peer->sprite->draw(x, y, color_mode, static_cast<std::uint32_t>(color), blend_mode);
    }
}

JNIEXPORT void JNICALL Java_ia_WA(JNIEnv* env, jobject self, jint x, jint y, jobject mask_obj,
                                  jint mask_x, jint mask_y) {
    auto* peer = read_peer<SpritePeer>(env, self, PeerKind::Ia);
    auto* mask_peer = read_peer<ClipMaskPeer>(env, mask_obj, PeerKind::Sa);
    if (peer != nullptr && peer->sprite != nullptr) {
        peer->sprite->draw_masked(x, y, mask_peer != nullptr ? mask_peer->mask.get() : nullptr,
                                  mask_x, mask_y);
    }
}

JNIEXPORT void JNICALL Java_ia_s(JNIEnv* env, jobject self, jint x, jint y, jint dst_w, jint dst_h,
                                 jint color_mode, jint color, jint blend_mode) {
    auto* peer = read_peer<SpritePeer>(env, self, PeerKind::Ia);
    if (peer != nullptr && peer->sprite != nullptr) {
        peer->sprite->draw_scaled(x, y, dst_w, dst_h, color_mode, static_cast<std::uint32_t>(color),
                                  blend_mode);
    }
}

JNIEXPORT void JNICALL Java_ia_JA(JNIEnv* env, jobject self, jint x, jint y, jint area_w,
                                  jint area_h, jint color_mode, jint color, jint blend_mode) {
    auto* peer = read_peer<SpritePeer>(env, self, PeerKind::Ia);
    if (peer != nullptr && peer->sprite != nullptr) {
        peer->sprite->draw_tiled(x, y, area_w, area_h, color_mode,
                                 static_cast<std::uint32_t>(color), blend_mode);
    }
}

JNIEXPORT void JNICALL Java_ia_a(JNIEnv* env, jobject self, jfloat x0, jfloat y0, jfloat x1,
                                 jfloat y1, jfloat x2, jfloat y2, jint color_mode, jint color,
                                 jint blend_mode) {
    auto* peer = read_peer<SpritePeer>(env, self, PeerKind::Ia);
    if (peer != nullptr && peer->sprite != nullptr) {
        peer->sprite->draw_parallelogram(x0, y0, x1, y1, x2, y2, color_mode,
                                         static_cast<std::uint32_t>(color), blend_mode);
    }
}

JNIEXPORT void JNICALL Java_ia_A(JNIEnv* env, jobject self, jfloat x0, jfloat y0, jfloat x1,
                                 jfloat y1, jfloat x2, jfloat y2, jobject mask_obj, jint mask_x,
                                 jint mask_y) {
    auto* peer = read_peer<SpritePeer>(env, self, PeerKind::Ia);
    auto* mask_peer = read_peer<ClipMaskPeer>(env, mask_obj, PeerKind::Sa);
    if (peer != nullptr && peer->sprite != nullptr) {
        peer->sprite->draw_parallelogram_masked(
            x0, y0, x1, y1, x2, y2, mask_peer != nullptr ? mask_peer->mask.get() : nullptr, mask_x,
            mask_y);
    }
}

JNIEXPORT void JNICALL Java_ia_t(JNIEnv* env, jobject self, jint dst_x, jint dst_y, jint width,
                                 jint height, jint src_x, jint src_y) {
    auto* peer = read_peer<SpritePeer>(env, self, PeerKind::Ia);
    if (peer != nullptr && peer->sprite != nullptr) {
        peer->sprite->copy_from_framebuffer(dst_x, dst_y, width, height, src_x, src_y);
    }
}

JNIEXPORT void JNICALL Java_ra_p(JNIEnv* env, jobject self, jobject qa_obj, jobject,
                                 jintArray pixels, jint offset, jint scan_stride, jint width,
                                 jint height) {
    create_argb_sprite(env, self, PeerKind::Ra, SpriteFormat::AlphaArgb, qa_obj, pixels, offset,
                       scan_stride, width, height);
}

JNIEXPORT void JNICALL Java_ra_X(JNIEnv* env, jobject self, jobject qa_obj, jobject, jint src_x,
                                 jint src_y, jint width, jint height) {
    create_captured_sprite(env, self, PeerKind::Ra, SpriteFormat::AlphaArgb, qa_obj, src_x, src_y,
                           width, height);
}

JNIEXPORT void JNICALL Java_ra_EA(JNIEnv* env, jobject self) {
    destroy_peer<SpritePeer>(env, self, PeerKind::Ra);
}

JNIEXPORT void JNICALL Java_ra_MA(JNIEnv* env, jobject self, jint left, jint top, jint right,
                                  jint bottom) {
    auto* peer = read_peer<SpritePeer>(env, self, PeerKind::Ra);
    if (peer != nullptr && peer->sprite != nullptr) {
        peer->sprite->set_padding(left, top, right, bottom);
    }
}

JNIEXPORT jint JNICALL Java_ra_j(JNIEnv* env, jobject self) {
    auto* peer = read_peer<SpritePeer>(env, self, PeerKind::Ra);
    return (peer != nullptr && peer->sprite != nullptr) ? peer->sprite->total_width() : 0;
}

JNIEXPORT jint JNICALL Java_ra_T(JNIEnv* env, jobject self) {
    auto* peer = read_peer<SpritePeer>(env, self, PeerKind::Ra);
    return (peer != nullptr && peer->sprite != nullptr) ? peer->sprite->total_height() : 0;
}

JNIEXPORT jint JNICALL Java_ra_la(JNIEnv* env, jobject self) {
    auto* peer = read_peer<SpritePeer>(env, self, PeerKind::Ra);
    return (peer != nullptr && peer->sprite != nullptr) ? peer->sprite->inner_width() : 0;
}

JNIEXPORT jint JNICALL Java_ra_ma(JNIEnv* env, jobject self) {
    auto* peer = read_peer<SpritePeer>(env, self, PeerKind::Ra);
    return (peer != nullptr && peer->sprite != nullptr) ? peer->sprite->inner_height() : 0;
}

JNIEXPORT void JNICALL Java_ra_r(JNIEnv* env, jobject self, jint x, jint y, jint color_mode,
                                 jint color, jint blend_mode) {
    auto* peer = read_peer<SpritePeer>(env, self, PeerKind::Ra);
    if (peer != nullptr && peer->sprite != nullptr) {
        peer->sprite->draw(x, y, color_mode, static_cast<std::uint32_t>(color), blend_mode);
    }
}

JNIEXPORT void JNICALL Java_ra_f(JNIEnv* env, jobject self, jint x, jint y, jobject mask_obj,
                                 jint mask_x, jint mask_y) {
    auto* peer = read_peer<SpritePeer>(env, self, PeerKind::Ra);
    auto* mask_peer = read_peer<ClipMaskPeer>(env, mask_obj, PeerKind::Sa);
    if (peer != nullptr && peer->sprite != nullptr) {
        peer->sprite->draw_masked(x, y, mask_peer != nullptr ? mask_peer->mask.get() : nullptr,
                                  mask_x, mask_y);
    }
}

JNIEXPORT void JNICALL Java_ra_s(JNIEnv* env, jobject self, jint x, jint y, jint dst_w, jint dst_h,
                                 jint color_mode, jint color, jint blend_mode) {
    auto* peer = read_peer<SpritePeer>(env, self, PeerKind::Ra);
    if (peer != nullptr && peer->sprite != nullptr) {
        peer->sprite->draw_scaled(x, y, dst_w, dst_h, color_mode, static_cast<std::uint32_t>(color),
                                  blend_mode);
    }
}

JNIEXPORT void JNICALL Java_ra_JA(JNIEnv* env, jobject self, jint x, jint y, jint area_w,
                                  jint area_h, jint color_mode, jint color, jint blend_mode) {
    auto* peer = read_peer<SpritePeer>(env, self, PeerKind::Ra);
    if (peer != nullptr && peer->sprite != nullptr) {
        peer->sprite->draw_tiled(x, y, area_w, area_h, color_mode,
                                 static_cast<std::uint32_t>(color), blend_mode);
    }
}

JNIEXPORT void JNICALL Java_ra_a(JNIEnv* env, jobject self, jfloat x0, jfloat y0, jfloat x1,
                                 jfloat y1, jfloat x2, jfloat y2, jint color_mode, jint color,
                                 jint blend_mode) {
    auto* peer = read_peer<SpritePeer>(env, self, PeerKind::Ra);
    if (peer != nullptr && peer->sprite != nullptr) {
        peer->sprite->draw_parallelogram(x0, y0, x1, y1, x2, y2, color_mode,
                                         static_cast<std::uint32_t>(color), blend_mode);
    }
}

JNIEXPORT void JNICALL Java_ra_g(JNIEnv* env, jobject self, jfloat x0, jfloat y0, jfloat x1,
                                 jfloat y1, jfloat x2, jfloat y2, jobject mask_obj, jint mask_x,
                                 jint mask_y) {
    auto* peer = read_peer<SpritePeer>(env, self, PeerKind::Ra);
    auto* mask_peer = read_peer<ClipMaskPeer>(env, mask_obj, PeerKind::Sa);
    if (peer != nullptr && peer->sprite != nullptr) {
        peer->sprite->draw_parallelogram_masked(
            x0, y0, x1, y1, x2, y2, mask_peer != nullptr ? mask_peer->mask.get() : nullptr, mask_x,
            mask_y);
    }
}

JNIEXPORT void JNICALL Java_ra_t(JNIEnv* env, jobject self, jint dst_x, jint dst_y, jint width,
                                 jint height, jint src_x, jint src_y) {
    auto* peer = read_peer<SpritePeer>(env, self, PeerKind::Ra);
    if (peer != nullptr && peer->sprite != nullptr) {
        peer->sprite->copy_from_framebuffer(dst_x, dst_y, width, height, src_x, src_y);
    }
}

JNIEXPORT void JNICALL Java_ra_BA(JNIEnv* env, jobject self, jint src_x, jint src_y, jint channel) {
    auto* peer = read_peer<SpritePeer>(env, self, PeerKind::Ra);
    if (peer != nullptr && peer->sprite != nullptr) {
        peer->sprite->copy_alpha_from_framebuffer(src_x, src_y, channel);
    }
}

JNIEXPORT void JNICALL Java_k_ra(JNIEnv* env, jobject self, jobject qa_obj, jobject,
                                 jintArray palette, jbyteArray indices, jint offset,
                                 jint scan_stride, jint width, jint height) {
    destroy_peer<SpritePeer>(env, self, PeerKind::K);
    auto* tk_peer = read_peer<ToolkitPeer>(env, qa_obj, PeerKind::Qa);
    if (tk_peer == nullptr || tk_peer->toolkit == nullptr) {
        return;
    }
    ScopedIntArray pal{env, palette};
    ScopedByteArray idx{env, indices};
    auto* peer = new SpritePeer();
    peer->toolkit_keepalive = tk_peer->toolkit;
    peer->sprite = std::make_unique<Sprite>(tk_peer->toolkit.get(), pal.span(), idx.span(), offset,
                                            scan_stride, width, height);
    write_peer(env, self, PeerKind::K, peer);
}

JNIEXPORT void JNICALL Java_k_EA(JNIEnv* env, jobject self) {
    destroy_peer<SpritePeer>(env, self, PeerKind::K);
}

JNIEXPORT void JNICALL Java_k_MA(JNIEnv* env, jobject self, jint left, jint top, jint right,
                                 jint bottom) {
    auto* peer = read_peer<SpritePeer>(env, self, PeerKind::K);
    if (peer != nullptr && peer->sprite != nullptr) {
        peer->sprite->set_padding(left, top, right, bottom);
    }
}

JNIEXPORT jint JNICALL Java_k_j(JNIEnv* env, jobject self) {
    auto* peer = read_peer<SpritePeer>(env, self, PeerKind::K);
    return (peer != nullptr && peer->sprite != nullptr) ? peer->sprite->total_width() : 0;
}

JNIEXPORT jint JNICALL Java_k_T(JNIEnv* env, jobject self) {
    auto* peer = read_peer<SpritePeer>(env, self, PeerKind::K);
    return (peer != nullptr && peer->sprite != nullptr) ? peer->sprite->total_height() : 0;
}

JNIEXPORT jint JNICALL Java_k_la(JNIEnv* env, jobject self) {
    auto* peer = read_peer<SpritePeer>(env, self, PeerKind::K);
    return (peer != nullptr && peer->sprite != nullptr) ? peer->sprite->inner_width() : 0;
}

JNIEXPORT jint JNICALL Java_k_ma(JNIEnv* env, jobject self) {
    auto* peer = read_peer<SpritePeer>(env, self, PeerKind::K);
    return (peer != nullptr && peer->sprite != nullptr) ? peer->sprite->inner_height() : 0;
}

JNIEXPORT void JNICALL Java_k_r(JNIEnv* env, jobject self, jint x, jint y, jint color_mode,
                                jint color, jint blend_mode) {
    auto* peer = read_peer<SpritePeer>(env, self, PeerKind::K);
    if (peer != nullptr && peer->sprite != nullptr) {
        peer->sprite->draw(x, y, color_mode, static_cast<std::uint32_t>(color), blend_mode);
    }
}

JNIEXPORT void JNICALL Java_k_Z(JNIEnv* env, jobject self, jint x, jint y, jobject mask_obj,
                                jint mask_x, jint mask_y) {
    auto* peer = read_peer<SpritePeer>(env, self, PeerKind::K);
    auto* mask_peer = read_peer<ClipMaskPeer>(env, mask_obj, PeerKind::Sa);
    if (peer != nullptr && peer->sprite != nullptr) {
        peer->sprite->draw_masked(x, y, mask_peer != nullptr ? mask_peer->mask.get() : nullptr,
                                  mask_x, mask_y);
    }
}

JNIEXPORT void JNICALL Java_k_s(JNIEnv* env, jobject self, jint x, jint y, jint dst_w, jint dst_h,
                                jint color_mode, jint color, jint blend_mode) {
    auto* peer = read_peer<SpritePeer>(env, self, PeerKind::K);
    if (peer != nullptr && peer->sprite != nullptr) {
        peer->sprite->draw_scaled(x, y, dst_w, dst_h, color_mode, static_cast<std::uint32_t>(color),
                                  blend_mode);
    }
}

JNIEXPORT void JNICALL Java_k_JA(JNIEnv* env, jobject self, jint x, jint y, jint area_w,
                                 jint area_h, jint color_mode, jint color, jint blend_mode) {
    auto* peer = read_peer<SpritePeer>(env, self, PeerKind::K);
    if (peer != nullptr && peer->sprite != nullptr) {
        peer->sprite->draw_tiled(x, y, area_w, area_h, color_mode,
                                 static_cast<std::uint32_t>(color), blend_mode);
    }
}

JNIEXPORT void JNICALL Java_k_a(JNIEnv* env, jobject self, jfloat x0, jfloat y0, jfloat x1,
                                jfloat y1, jfloat x2, jfloat y2, jint color_mode, jint color,
                                jint blend_mode) {
    auto* peer = read_peer<SpritePeer>(env, self, PeerKind::K);
    if (peer != nullptr && peer->sprite != nullptr) {
        peer->sprite->draw_parallelogram(x0, y0, x1, y1, x2, y2, color_mode,
                                         static_cast<std::uint32_t>(color), blend_mode);
    }
}

JNIEXPORT void JNICALL Java_k_S(JNIEnv* env, jobject self, jfloat x0, jfloat y0, jfloat x1,
                                jfloat y1, jfloat x2, jfloat y2, jobject mask_obj, jint mask_x,
                                jint mask_y) {
    auto* peer = read_peer<SpritePeer>(env, self, PeerKind::K);
    auto* mask_peer = read_peer<ClipMaskPeer>(env, mask_obj, PeerKind::Sa);
    if (peer != nullptr && peer->sprite != nullptr) {
        peer->sprite->draw_parallelogram_masked(
            x0, y0, x1, y1, x2, y2, mask_peer != nullptr ? mask_peer->mask.get() : nullptr, mask_x,
            mask_y);
    }
}

JNIEXPORT void JNICALL Java_ka_ta(JNIEnv* env, jobject self, jobject qa_obj, jobject,
                                  jobjectArray glyph_bytes, jintArray palette, jintArray widths,
                                  jintArray heights, jintArray oxs, jintArray oys) {
    destroy_peer<FontPeer>(env, self, PeerKind::Ka);
    auto* tk_peer = read_peer<ToolkitPeer>(env, qa_obj, PeerKind::Qa);
    if (tk_peer == nullptr || tk_peer->toolkit == nullptr) {
        return;
    }
    ScopedIntArray pal{env, palette};
    std::vector<Glyph> glyphs = read_glyphs(env, glyph_bytes, widths, heights, oxs, oys);
    auto* peer = new FontPeer();
    peer->toolkit_keepalive = tk_peer->toolkit;
    peer->font = std::make_unique<Font>(tk_peer->toolkit.get(), FontMode::Paletted,
                                        std::move(glyphs), pal.span());
    write_peer(env, self, PeerKind::Ka, peer);
}

JNIEXPORT void JNICALL Java_ka_OA(JNIEnv* env, jobject self, jchar ch, jint x, jint y, jint color,
                                  jboolean use_color_override) {
    auto* peer = read_peer<FontPeer>(env, self, PeerKind::Ka);
    if (peer != nullptr && peer->font != nullptr) {
        peer->font->draw_char(static_cast<std::uint16_t>(ch), x, y,
                              static_cast<std::uint32_t>(color), use_color_override == JNI_TRUE);
    }
}

JNIEXPORT void JNICALL Java_ka_ya(JNIEnv* env, jobject self, jchar ch, jint x, jint y, jint color,
                                  jboolean use_color_override, jobject mask_obj, jint mask_x,
                                  jint mask_y) {
    auto* peer = read_peer<FontPeer>(env, self, PeerKind::Ka);
    auto* mask_peer = read_peer<ClipMaskPeer>(env, mask_obj, PeerKind::Sa);
    if (peer != nullptr && peer->font != nullptr) {
        peer->font->draw_char_masked(
            static_cast<std::uint16_t>(ch), x, y, static_cast<std::uint32_t>(color),
            use_color_override == JNI_TRUE, mask_peer != nullptr ? mask_peer->mask.get() : nullptr,
            mask_x, mask_y);
    }
}

JNIEXPORT void JNICALL Java_ka_EA(JNIEnv* env, jobject self) {
    destroy_peer<FontPeer>(env, self, PeerKind::Ka);
}

JNIEXPORT void JNICALL Java_s_NA(JNIEnv* env, jobject self, jobject qa_obj, jobject,
                                 jobjectArray glyph_bytes, jintArray widths, jintArray heights,
                                 jintArray oxs, jintArray oys) {
    destroy_peer<FontPeer>(env, self, PeerKind::S);
    auto* tk_peer = read_peer<ToolkitPeer>(env, qa_obj, PeerKind::Qa);
    if (tk_peer == nullptr || tk_peer->toolkit == nullptr) {
        return;
    }
    std::vector<Glyph> glyphs = read_glyphs(env, glyph_bytes, widths, heights, oxs, oys);
    auto* peer = new FontPeer();
    peer->toolkit_keepalive = tk_peer->toolkit;
    peer->font = std::make_unique<Font>(tk_peer->toolkit.get(), FontMode::Monochrome,
                                        std::move(glyphs), std::span<const std::int32_t>{});
    write_peer(env, self, PeerKind::S, peer);
}

JNIEXPORT void JNICALL Java_s_OA(JNIEnv* env, jobject self, jchar ch, jint x, jint y, jint color,
                                 jboolean use_color_override) {
    auto* peer = read_peer<FontPeer>(env, self, PeerKind::S);
    if (peer != nullptr && peer->font != nullptr) {
        peer->font->draw_char(static_cast<std::uint16_t>(ch), x, y,
                              static_cast<std::uint32_t>(color), use_color_override == JNI_TRUE);
    }
}

JNIEXPORT void JNICALL Java_s_A(JNIEnv* env, jobject self, jchar ch, jint x, jint y, jint color,
                                jboolean use_color_override, jobject mask_obj, jint mask_x,
                                jint mask_y) {
    auto* peer = read_peer<FontPeer>(env, self, PeerKind::S);
    auto* mask_peer = read_peer<ClipMaskPeer>(env, mask_obj, PeerKind::Sa);
    if (peer != nullptr && peer->font != nullptr) {
        peer->font->draw_char_masked(
            static_cast<std::uint16_t>(ch), x, y, static_cast<std::uint32_t>(color),
            use_color_override == JNI_TRUE, mask_peer != nullptr ? mask_peer->mask.get() : nullptr,
            mask_x, mask_y);
    }
}

JNIEXPORT void JNICALL Java_s_EA(JNIEnv* env, jobject self) {
    destroy_peer<FontPeer>(env, self, PeerKind::S);
}

JNIEXPORT void JNICALL Java_sa_E(JNIEnv* env, jobject self, jobject, jobject, jint width,
                                 jint height, jintArray row_offsets, jintArray row_widths) {
    destroy_peer<ClipMaskPeer>(env, self, PeerKind::Sa);
    ScopedIntArray off{env, row_offsets};
    ScopedIntArray wid{env, row_widths};
    auto* peer = new ClipMaskPeer();
    peer->mask = std::make_unique<ClipMask>(width, height, off.span(), wid.span());
    write_peer(env, self, PeerKind::Sa, peer);
}

JNIEXPORT void JNICALL Java_sa_EA(JNIEnv* env, jobject self) {
    destroy_peer<ClipMaskPeer>(env, self, PeerKind::Sa);
}

JNIEXPORT void JNICALL Java_p_EA(JNIEnv* env, jobject self) {
    destroy_peer<ShadowPeer>(env, self, PeerKind::P);
}
}
