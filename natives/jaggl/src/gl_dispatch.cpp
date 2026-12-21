#include "open592/jaggl/gl_dispatch.hpp"

#include "gl_abi.hpp"

#include <array>
#include <cstddef>
#include <cstdint>

namespace open592::jaggl {

namespace {

thread_local const GlDispatch* g_current_dispatch = nullptr;

struct DispatchBinding {
    GlSymbolDescriptor symbol;
    void (*assign)(GlDispatch&, GlProcAddress) noexcept;
    bool (*is_loaded)(const GlDispatch&) noexcept;
};

template <auto MemberPtr>
consteval DispatchBinding make_binding(std::string_view primary_name,
                                       std::string_view fallback_name = {}) noexcept {
    return DispatchBinding{
        .symbol =
            GlSymbolDescriptor{
                .primary_name = primary_name,
                .fallback_name = fallback_name,
            },
        .assign =
            [](GlDispatch& dispatch, GlProcAddress proc) noexcept {
                using FieldType = std::remove_reference_t<decltype(dispatch.*MemberPtr)>;
                dispatch.*MemberPtr = reinterpret_cast<FieldType>(proc);
            },
        .is_loaded = [](const GlDispatch& dispatch) noexcept -> bool {
            return dispatch.*MemberPtr != nullptr;
        },
    };
}

constexpr auto kBindings = std::to_array<DispatchBinding>({
    make_binding<&GlDispatch::active_texture>("glActiveTexture", "glActiveTextureARB"),
    make_binding<&GlDispatch::alpha_func>("glAlphaFunc"),
    make_binding<&GlDispatch::attach_object_arb_proc>("glAttachObjectARB"),
    make_binding<&GlDispatch::begin>("glBegin"),
    make_binding<&GlDispatch::bind_buffer_arb>("glBindBufferARB", "glBindBuffer"),
    make_binding<&GlDispatch::bind_framebuffer_ext>("glBindFramebufferEXT", "glBindFramebuffer"),
    make_binding<&GlDispatch::bind_program_arb>("glBindProgramARB"),
    make_binding<&GlDispatch::bind_renderbuffer_ext>("glBindRenderbufferEXT", "glBindRenderbuffer"),
    make_binding<&GlDispatch::bind_texture>("glBindTexture"),
    make_binding<&GlDispatch::blend_func>("glBlendFunc"),
    make_binding<&GlDispatch::blit_framebuffer_ext>("glBlitFramebufferEXT", "glBlitFramebuffer"),
    make_binding<&GlDispatch::buffer_data_arb>("glBufferDataARB", "glBufferData"),
    make_binding<&GlDispatch::buffer_sub_data_arb>("glBufferSubDataARB", "glBufferSubData"),
    make_binding<&GlDispatch::call_list>("glCallList"),
    make_binding<&GlDispatch::check_framebuffer_status_ext>("glCheckFramebufferStatusEXT",
                                                            "glCheckFramebufferStatus"),
    make_binding<&GlDispatch::clear>("glClear"),
    make_binding<&GlDispatch::clear_color>("glClearColor"),
    make_binding<&GlDispatch::clear_depth>("glClearDepth"),
    make_binding<&GlDispatch::client_active_texture>("glClientActiveTexture",
                                                     "glClientActiveTextureARB"),
    make_binding<&GlDispatch::color_3f>("glColor3f"),
    make_binding<&GlDispatch::color_3ub>("glColor3ub"),
    make_binding<&GlDispatch::color_4f>("glColor4f"),
    make_binding<&GlDispatch::color_4ub>("glColor4ub"),
    make_binding<&GlDispatch::color_mask>("glColorMask"),
    make_binding<&GlDispatch::color_material>("glColorMaterial"),
    make_binding<&GlDispatch::color_pointer>("glColorPointer"),
    make_binding<&GlDispatch::compile_shader_arb_proc>("glCompileShaderARB"),
    make_binding<&GlDispatch::copy_pixels>("glCopyPixels"),
    make_binding<&GlDispatch::copy_tex_image_2d>("glCopyTexImage2D"),
    make_binding<&GlDispatch::copy_tex_sub_image_2d>("glCopyTexSubImage2D"),
    make_binding<&GlDispatch::copy_tex_sub_image_3d>("glCopyTexSubImage3D",
                                                     "glCopyTexSubImage3DEXT"),
    make_binding<&GlDispatch::create_program_object_arb_proc>("glCreateProgramObjectARB"),
    make_binding<&GlDispatch::create_shader_object_arb_proc>("glCreateShaderObjectARB"),
    make_binding<&GlDispatch::cull_face>("glCullFace"),
    make_binding<&GlDispatch::delete_buffers_arb>("glDeleteBuffersARB", "glDeleteBuffers"),
    make_binding<&GlDispatch::delete_framebuffers_ext>("glDeleteFramebuffersEXT",
                                                       "glDeleteFramebuffers"),
    make_binding<&GlDispatch::delete_lists>("glDeleteLists"),
    make_binding<&GlDispatch::delete_object_arb_proc>("glDeleteObjectARB"),
    make_binding<&GlDispatch::delete_programs_arb>("glDeleteProgramsARB"),
    make_binding<&GlDispatch::delete_renderbuffers_ext>("glDeleteRenderbuffersEXT",
                                                        "glDeleteRenderbuffers"),
    make_binding<&GlDispatch::delete_textures>("glDeleteTextures"),
    make_binding<&GlDispatch::depth_func>("glDepthFunc"),
    make_binding<&GlDispatch::depth_mask>("glDepthMask"),
    make_binding<&GlDispatch::detach_object_arb_proc>("glDetachObjectARB"),
    make_binding<&GlDispatch::disable>("glDisable"),
    make_binding<&GlDispatch::disable_client_state>("glDisableClientState"),
    make_binding<&GlDispatch::draw_arrays>("glDrawArrays"),
    make_binding<&GlDispatch::draw_buffer>("glDrawBuffer"),
    make_binding<&GlDispatch::draw_buffers_arb>("glDrawBuffersARB", "glDrawBuffers"),
    make_binding<&GlDispatch::draw_elements>("glDrawElements"),
    make_binding<&GlDispatch::draw_pixels>("glDrawPixels"),
    make_binding<&GlDispatch::enable>("glEnable"),
    make_binding<&GlDispatch::enable_client_state>("glEnableClientState"),
    make_binding<&GlDispatch::end>("glEnd"),
    make_binding<&GlDispatch::end_list>("glEndList"),
    make_binding<&GlDispatch::finish>("glFinish"),
    make_binding<&GlDispatch::flush>("glFlush"),
    make_binding<&GlDispatch::fogf>("glFogf"),
    make_binding<&GlDispatch::fogfv>("glFogfv"),
    make_binding<&GlDispatch::fogi>("glFogi"),
    make_binding<&GlDispatch::framebuffer_renderbuffer_ext>("glFramebufferRenderbufferEXT",
                                                            "glFramebufferRenderbuffer"),
    make_binding<&GlDispatch::framebuffer_texture_2d_ext>("glFramebufferTexture2DEXT",
                                                          "glFramebufferTexture2D"),
    make_binding<&GlDispatch::framebuffer_texture_3d_ext>("glFramebufferTexture3DEXT",
                                                          "glFramebufferTexture3D"),
    make_binding<&GlDispatch::frustum>("glFrustum"),
    make_binding<&GlDispatch::gen_buffers_arb>("glGenBuffersARB", "glGenBuffers"),
    make_binding<&GlDispatch::generate_mipmap_ext>("glGenerateMipmapEXT", "glGenerateMipmap"),
    make_binding<&GlDispatch::gen_framebuffers_ext>("glGenFramebuffersEXT", "glGenFramebuffers"),
    make_binding<&GlDispatch::gen_lists>("glGenLists"),
    make_binding<&GlDispatch::gen_programs_arb>("glGenProgramsARB"),
    make_binding<&GlDispatch::gen_renderbuffers_ext>("glGenRenderbuffersEXT", "glGenRenderbuffers"),
    make_binding<&GlDispatch::gen_textures>("glGenTextures"),
    make_binding<&GlDispatch::get_error>("glGetError"),
    make_binding<&GlDispatch::get_floatv>("glGetFloatv"),
    make_binding<&GlDispatch::get_info_log_arb_proc>("glGetInfoLogARB"),
    make_binding<&GlDispatch::get_integerv>("glGetIntegerv"),
    make_binding<&GlDispatch::get_object_parameteriv_arb_proc>("glGetObjectParameterivARB"),
    make_binding<&GlDispatch::get_programiv_arb>("glGetProgramivARB"),
    make_binding<&GlDispatch::get_string>("glGetString"),
    make_binding<&GlDispatch::get_uniform_location_arb_proc>("glGetUniformLocationARB"),
    make_binding<&GlDispatch::hint>("glHint"),
    make_binding<&GlDispatch::lightf>("glLightf"),
    make_binding<&GlDispatch::lightfv>("glLightfv"),
    make_binding<&GlDispatch::light_modelfv>("glLightModelfv"),
    make_binding<&GlDispatch::line_width>("glLineWidth"),
    make_binding<&GlDispatch::link_program_arb_proc>("glLinkProgramARB"),
    make_binding<&GlDispatch::load_identity>("glLoadIdentity"),
    make_binding<&GlDispatch::load_matrixf>("glLoadMatrixf"),
    make_binding<&GlDispatch::materialfv>("glMaterialfv"),
    make_binding<&GlDispatch::matrix_mode>("glMatrixMode"),
    make_binding<&GlDispatch::multi_tex_coord_2f>("glMultiTexCoord2f", "glMultiTexCoord2fARB"),
    make_binding<&GlDispatch::multi_tex_coord_2i>("glMultiTexCoord2i", "glMultiTexCoord2iARB"),
    make_binding<&GlDispatch::mult_matrixf>("glMultMatrixf"),
    make_binding<&GlDispatch::new_list>("glNewList"),
    make_binding<&GlDispatch::normal_3f>("glNormal3f"),
    make_binding<&GlDispatch::normal_pointer>("glNormalPointer"),
    make_binding<&GlDispatch::ortho>("glOrtho"),
    make_binding<&GlDispatch::pixel_storei>("glPixelStorei"),
    make_binding<&GlDispatch::pixel_transferf>("glPixelTransferf"),
    make_binding<&GlDispatch::pixel_zoom>("glPixelZoom"),
    make_binding<&GlDispatch::point_size>("glPointSize"),
    make_binding<&GlDispatch::polygon_mode>("glPolygonMode"),
    make_binding<&GlDispatch::pop_attrib>("glPopAttrib"),
    make_binding<&GlDispatch::pop_matrix>("glPopMatrix"),
    make_binding<&GlDispatch::program_local_parameter_4f_arb>("glProgramLocalParameter4fARB"),
    make_binding<&GlDispatch::program_local_parameter_4fv_arb>("glProgramLocalParameter4fvARB"),
    make_binding<&GlDispatch::program_string_arb>("glProgramStringARB"),
    make_binding<&GlDispatch::push_attrib>("glPushAttrib"),
    make_binding<&GlDispatch::push_matrix>("glPushMatrix"),
    make_binding<&GlDispatch::raster_pos_2i>("glRasterPos2i"),
    make_binding<&GlDispatch::read_buffer>("glReadBuffer"),
    make_binding<&GlDispatch::read_pixels>("glReadPixels"),
    make_binding<&GlDispatch::renderbuffer_storage_ext>("glRenderbufferStorageEXT",
                                                        "glRenderbufferStorage"),
    make_binding<&GlDispatch::renderbuffer_storage_multisample_ext>(
        "glRenderbufferStorageMultisampleEXT", "glRenderbufferStorageMultisample"),
    make_binding<&GlDispatch::rotatef>("glRotatef"),
    make_binding<&GlDispatch::scalef>("glScalef"),
    make_binding<&GlDispatch::scissor>("glScissor"),
    make_binding<&GlDispatch::shade_model>("glShadeModel"),
    make_binding<&GlDispatch::shader_source_arb_proc>("glShaderSourceARB"),
    make_binding<&GlDispatch::tex_coord_2f>("glTexCoord2f"),
    make_binding<&GlDispatch::tex_coord_2i>("glTexCoord2i"),
    make_binding<&GlDispatch::tex_coord_3f>("glTexCoord3f"),
    make_binding<&GlDispatch::tex_coord_pointer>("glTexCoordPointer"),
    make_binding<&GlDispatch::tex_envf>("glTexEnvf"),
    make_binding<&GlDispatch::tex_envfv>("glTexEnvfv"),
    make_binding<&GlDispatch::tex_envi>("glTexEnvi"),
    make_binding<&GlDispatch::tex_genfv>("glTexGenfv"),
    make_binding<&GlDispatch::tex_geni>("glTexGeni"),
    make_binding<&GlDispatch::tex_image_1d>("glTexImage1D"),
    make_binding<&GlDispatch::tex_image_2d>("glTexImage2D"),
    make_binding<&GlDispatch::tex_image_3d>("glTexImage3D", "glTexImage3DEXT"),
    make_binding<&GlDispatch::tex_parameterf>("glTexParameterf"),
    make_binding<&GlDispatch::tex_parameteri>("glTexParameteri"),
    make_binding<&GlDispatch::tex_sub_image_2d>("glTexSubImage2D"),
    make_binding<&GlDispatch::translatef>("glTranslatef"),
    make_binding<&GlDispatch::uniform_1f_arb>("glUniform1fARB", "glUniform1f"),
    make_binding<&GlDispatch::uniform_1i_arb>("glUniform1iARB", "glUniform1i"),
    make_binding<&GlDispatch::uniform_2f_arb>("glUniform2fARB", "glUniform2f"),
    make_binding<&GlDispatch::uniform_3f_arb>("glUniform3fARB", "glUniform3f"),
    make_binding<&GlDispatch::uniform_4f_arb>("glUniform4fARB", "glUniform4f"),
    make_binding<&GlDispatch::use_program_object_arb_proc>("glUseProgramObjectARB"),
    make_binding<&GlDispatch::vertex_2f>("glVertex2f"),
    make_binding<&GlDispatch::vertex_2i>("glVertex2i"),
    make_binding<&GlDispatch::vertex_3f>("glVertex3f"),
    make_binding<&GlDispatch::vertex_pointer>("glVertexPointer"),
    make_binding<&GlDispatch::viewport>("glViewport"),
});

constexpr auto kSymbols = []() consteval {
    std::array<GlSymbolDescriptor, kBindings.size()> result{};
    for (std::size_t index = 0U; index < kBindings.size(); ++index) {
        result[index] = kBindings[index].symbol;
    }
    return result;
}();

}

std::span<const GlSymbolDescriptor> GlDispatch::symbol_table() noexcept {
    return kSymbols;
}

std::size_t
GlDispatch::load(const std::function<GlProcAddress(std::string_view)>& resolver) noexcept {
    std::size_t loaded = 0U;
    for (const auto& binding : kBindings) {
        GlProcAddress proc = nullptr;
        if (resolver) {
            proc = resolver(binding.symbol.primary_name);
            if (proc == nullptr && !binding.symbol.fallback_name.empty()) {
                proc = resolver(binding.symbol.fallback_name);
            }
        }
        binding.assign(*this, proc);
        if (proc != nullptr) {
            loaded += 1U;
        }
    }
    return loaded;
}

std::size_t GlDispatch::load(const GlContext& context) noexcept {
    return load(
        [&context](std::string_view name) noexcept { return context.get_proc_address(name); });
}

std::size_t GlDispatch::loaded_entry_point_count() const noexcept {
    std::size_t count = 0U;
    for (const auto& binding : kBindings) {
        if (binding.is_loaded(*this)) {
            count += 1U;
        }
    }
    return count;
}

void GlDispatch::attach_object_arb(std::uint64_t container, std::uint64_t object) const noexcept {
    if (attach_object_arb_proc == nullptr) {
        return;
    }
    using Fn = void (*)(platform::GlHandleArb, platform::GlHandleArb);
    reinterpret_cast<Fn>(attach_object_arb_proc)(platform::to_gl_handle(container),
                                                 platform::to_gl_handle(object));
}

void GlDispatch::compile_shader_arb(std::uint64_t shader) const noexcept {
    if (compile_shader_arb_proc == nullptr) {
        return;
    }
    using Fn = void (*)(platform::GlHandleArb);
    reinterpret_cast<Fn>(compile_shader_arb_proc)(platform::to_gl_handle(shader));
}

std::uint64_t GlDispatch::create_program_object_arb() const noexcept {
    if (create_program_object_arb_proc == nullptr) {
        return 0U;
    }
    using Fn = platform::GlHandleArb (*)();
    return platform::from_gl_handle(reinterpret_cast<Fn>(create_program_object_arb_proc)());
}

std::uint64_t GlDispatch::create_shader_object_arb(std::uint32_t shader_type) const noexcept {
    if (create_shader_object_arb_proc == nullptr) {
        return 0U;
    }
    using Fn = platform::GlHandleArb (*)(std::uint32_t);
    return platform::from_gl_handle(
        reinterpret_cast<Fn>(create_shader_object_arb_proc)(shader_type));
}

void GlDispatch::delete_object_arb(std::uint64_t object) const noexcept {
    if (delete_object_arb_proc == nullptr) {
        return;
    }
    using Fn = void (*)(platform::GlHandleArb);
    reinterpret_cast<Fn>(delete_object_arb_proc)(platform::to_gl_handle(object));
}

void GlDispatch::detach_object_arb(std::uint64_t container, std::uint64_t attached) const noexcept {
    if (detach_object_arb_proc == nullptr) {
        return;
    }
    using Fn = void (*)(platform::GlHandleArb, platform::GlHandleArb);
    reinterpret_cast<Fn>(detach_object_arb_proc)(platform::to_gl_handle(container),
                                                 platform::to_gl_handle(attached));
}

void GlDispatch::get_info_log_arb(std::uint64_t object, std::int32_t max_length,
                                  std::int32_t* length, char* info_log) const noexcept {
    if (get_info_log_arb_proc == nullptr) {
        return;
    }
    using Fn = void (*)(platform::GlHandleArb, std::int32_t, std::int32_t*, char*);
    reinterpret_cast<Fn>(get_info_log_arb_proc)(platform::to_gl_handle(object), max_length, length,
                                                info_log);
}

void GlDispatch::get_object_parameteriv_arb(std::uint64_t object, std::uint32_t pname,
                                            std::int32_t* params) const noexcept {
    if (get_object_parameteriv_arb_proc == nullptr) {
        return;
    }
    using Fn = void (*)(platform::GlHandleArb, std::uint32_t, std::int32_t*);
    reinterpret_cast<Fn>(get_object_parameteriv_arb_proc)(platform::to_gl_handle(object), pname,
                                                          params);
}

std::int32_t GlDispatch::get_uniform_location_arb(std::uint64_t program,
                                                  const char* name) const noexcept {
    if (get_uniform_location_arb_proc == nullptr) {
        return -1;
    }
    using Fn = std::int32_t (*)(platform::GlHandleArb, const char*);
    return reinterpret_cast<Fn>(get_uniform_location_arb_proc)(platform::to_gl_handle(program),
                                                               name);
}

void GlDispatch::link_program_arb(std::uint64_t program) const noexcept {
    if (link_program_arb_proc == nullptr) {
        return;
    }
    using Fn = void (*)(platform::GlHandleArb);
    reinterpret_cast<Fn>(link_program_arb_proc)(platform::to_gl_handle(program));
}

void GlDispatch::shader_source_arb(std::uint64_t shader, std::int32_t count,
                                   const char* const* strings,
                                   const std::int32_t* lengths) const noexcept {
    if (shader_source_arb_proc == nullptr) {
        return;
    }
    using Fn =
        void (*)(platform::GlHandleArb, std::int32_t, const char* const*, const std::int32_t*);
    reinterpret_cast<Fn>(shader_source_arb_proc)(platform::to_gl_handle(shader), count, strings,
                                                 lengths);
}

void GlDispatch::use_program_object_arb(std::uint64_t program) const noexcept {
    if (use_program_object_arb_proc == nullptr) {
        return;
    }
    using Fn = void (*)(platform::GlHandleArb);
    reinterpret_cast<Fn>(use_program_object_arb_proc)(platform::to_gl_handle(program));
}

const GlDispatch* current_dispatch() noexcept {
    return g_current_dispatch;
}

void set_current_dispatch(const GlDispatch* dispatch) noexcept {
    g_current_dispatch = dispatch;
}

}
