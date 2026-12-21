#pragma once

#include "open592/jaggl/surface.hpp"

#include <cstddef>
#include <cstdint>
#include <functional>
#include <span>
#include <string_view>

namespace open592::jaggl {

/** Static metadata describing a single dynamically loaded OpenGL entry point. */
struct GlSymbolDescriptor {
    /** Primary OpenGL symbol name queried via {@code get_proc_address}. */
    std::string_view primary_name;
    /** Optional fallback symbol name queried when {@code primary_name} is unavailable. */
    std::string_view fallback_name;
};

/** Dynamically loaded OpenGL 1.2-2.1 and ARB/EXT dispatch table matching the rev 592 jaggl ABI. */
struct GlDispatch {
    /** Signature for {@code glActiveTexture}. */
    using ActiveTextureFn = void (*)(std::uint32_t);
    /** Signature for {@code glAlphaFunc}. */
    using AlphaFuncFn = void (*)(std::uint32_t, float);
    /** Signature for {@code glBegin}. */
    using BeginFn = void (*)(std::uint32_t);
    /** Signature for {@code glBindBufferARB}. */
    using BindBufferArbFn = void (*)(std::uint32_t, std::uint32_t);
    /** Signature for {@code glBindFramebufferEXT}. */
    using BindFramebufferExtFn = void (*)(std::uint32_t, std::uint32_t);
    /** Signature for {@code glBindProgramARB}. */
    using BindProgramArbFn = void (*)(std::uint32_t, std::uint32_t);
    /** Signature for {@code glBindRenderbufferEXT}. */
    using BindRenderbufferExtFn = void (*)(std::uint32_t, std::uint32_t);
    /** Signature for {@code glBindTexture}. */
    using BindTextureFn = void (*)(std::uint32_t, std::uint32_t);
    /** Signature for {@code glBlendFunc}. */
    using BlendFuncFn = void (*)(std::uint32_t, std::uint32_t);
    /** Signature for {@code glBlitFramebufferEXT}. */
    using BlitFramebufferExtFn = void (*)(std::int32_t, std::int32_t, std::int32_t, std::int32_t,
                                          std::int32_t, std::int32_t, std::int32_t, std::int32_t,
                                          std::uint32_t, std::uint32_t);
    /** Signature for {@code glBufferDataARB}. */
    using BufferDataArbFn = void (*)(std::uint32_t, std::ptrdiff_t, const void*, std::uint32_t);
    /** Signature for {@code glBufferSubDataARB}. */
    using BufferSubDataArbFn = void (*)(std::uint32_t, std::ptrdiff_t, std::ptrdiff_t, const void*);
    /** Signature for {@code glCallList}. */
    using CallListFn = void (*)(std::uint32_t);
    /** Signature for {@code glCheckFramebufferStatusEXT}. */
    using CheckFramebufferStatusExtFn = std::uint32_t (*)(std::uint32_t);
    /** Signature for {@code glClear}. */
    using ClearFn = void (*)(std::uint32_t);
    /** Signature for {@code glClearColor}. */
    using ClearColorFn = void (*)(float, float, float, float);
    /** Signature for {@code glClearDepth}. */
    using ClearDepthFn = void (*)(double);
    /** Signature for {@code glClientActiveTexture}. */
    using ClientActiveTextureFn = void (*)(std::uint32_t);
    /** Signature for {@code glColor3f}. */
    using Color3fFn = void (*)(float, float, float);
    /** Signature for {@code glColor3ub}. */
    using Color3ubFn = void (*)(std::uint8_t, std::uint8_t, std::uint8_t);
    /** Signature for {@code glColor4f}. */
    using Color4fFn = void (*)(float, float, float, float);
    /** Signature for {@code glColor4ub}. */
    using Color4ubFn = void (*)(std::uint8_t, std::uint8_t, std::uint8_t, std::uint8_t);
    /** Signature for {@code glColorMask}. */
    using ColorMaskFn = void (*)(std::uint8_t, std::uint8_t, std::uint8_t, std::uint8_t);
    /** Signature for {@code glColorMaterial}. */
    using ColorMaterialFn = void (*)(std::uint32_t, std::uint32_t);
    /** Signature for {@code glColorPointer}. */
    using ColorPointerFn = void (*)(std::int32_t, std::uint32_t, std::int32_t, const void*);
    /** Signature for {@code glCopyPixels}. */
    using CopyPixelsFn = void (*)(std::int32_t, std::int32_t, std::int32_t, std::int32_t,
                                  std::uint32_t);
    /** Signature for {@code glCopyTexImage2D}. */
    using CopyTexImage2DFn = void (*)(std::uint32_t, std::int32_t, std::uint32_t, std::int32_t,
                                      std::int32_t, std::int32_t, std::int32_t, std::int32_t);
    /** Signature for {@code glCopyTexSubImage2D}. */
    using CopyTexSubImage2DFn = void (*)(std::uint32_t, std::int32_t, std::int32_t, std::int32_t,
                                         std::int32_t, std::int32_t, std::int32_t, std::int32_t);
    /** Signature for {@code glCopyTexSubImage3D}. */
    using CopyTexSubImage3DFn = void (*)(std::uint32_t, std::int32_t, std::int32_t, std::int32_t,
                                         std::int32_t, std::int32_t, std::int32_t, std::int32_t,
                                         std::int32_t);
    /** Signature for {@code glCullFace}. */
    using CullFaceFn = void (*)(std::uint32_t);
    /** Signature for {@code glDeleteBuffersARB}. */
    using DeleteBuffersArbFn = void (*)(std::int32_t, const std::uint32_t*);
    /** Signature for {@code glDeleteFramebuffersEXT}. */
    using DeleteFramebuffersExtFn = void (*)(std::int32_t, const std::uint32_t*);
    /** Signature for {@code glDeleteLists}. */
    using DeleteListsFn = void (*)(std::uint32_t, std::int32_t);
    /** Signature for {@code glDeleteProgramsARB}. */
    using DeleteProgramsArbFn = void (*)(std::int32_t, const std::uint32_t*);
    /** Signature for {@code glDeleteRenderbuffersEXT}. */
    using DeleteRenderbuffersExtFn = void (*)(std::int32_t, const std::uint32_t*);
    /** Signature for {@code glDeleteTextures}. */
    using DeleteTexturesFn = void (*)(std::int32_t, const std::uint32_t*);
    /** Signature for {@code glDepthFunc}. */
    using DepthFuncFn = void (*)(std::uint32_t);
    /** Signature for {@code glDepthMask}. */
    using DepthMaskFn = void (*)(std::uint8_t);
    /** Signature for {@code glDisable}. */
    using DisableFn = void (*)(std::uint32_t);
    /** Signature for {@code glDisableClientState}. */
    using DisableClientStateFn = void (*)(std::uint32_t);
    /** Signature for {@code glDrawArrays}. */
    using DrawArraysFn = void (*)(std::uint32_t, std::int32_t, std::int32_t);
    /** Signature for {@code glDrawBuffer}. */
    using DrawBufferFn = void (*)(std::uint32_t);
    /** Signature for {@code glDrawBuffersARB}. */
    using DrawBuffersArbFn = void (*)(std::int32_t, const std::uint32_t*);
    /** Signature for {@code glDrawElements}. */
    using DrawElementsFn = void (*)(std::uint32_t, std::int32_t, std::uint32_t, const void*);
    /** Signature for {@code glDrawPixels}. */
    using DrawPixelsFn = void (*)(std::int32_t, std::int32_t, std::uint32_t, std::uint32_t,
                                  const void*);
    /** Signature for {@code glEnable}. */
    using EnableFn = void (*)(std::uint32_t);
    /** Signature for {@code glEnableClientState}. */
    using EnableClientStateFn = void (*)(std::uint32_t);
    /** Signature for {@code glEnd}. */
    using EndFn = void (*)();
    /** Signature for {@code glEndList}. */
    using EndListFn = void (*)();
    /** Signature for {@code glFinish}. */
    using FinishFn = void (*)();
    /** Signature for {@code glFlush}. */
    using FlushFn = void (*)();
    /** Signature for {@code glFogf}. */
    using FogfFn = void (*)(std::uint32_t, float);
    /** Signature for {@code glFogfv}. */
    using FogfvFn = void (*)(std::uint32_t, const float*);
    /** Signature for {@code glFogi}. */
    using FogiFn = void (*)(std::uint32_t, std::int32_t);
    /** Signature for {@code glFramebufferRenderbufferEXT}. */
    using FramebufferRenderbufferExtFn = void (*)(std::uint32_t, std::uint32_t, std::uint32_t,
                                                  std::uint32_t);
    /** Signature for {@code glFramebufferTexture2DEXT}. */
    using FramebufferTexture2DExtFn = void (*)(std::uint32_t, std::uint32_t, std::uint32_t,
                                               std::uint32_t, std::int32_t);
    /** Signature for {@code glFramebufferTexture3DEXT}. */
    using FramebufferTexture3DExtFn = void (*)(std::uint32_t, std::uint32_t, std::uint32_t,
                                               std::uint32_t, std::int32_t, std::int32_t);
    /** Signature for {@code glFrustum}. */
    using FrustumFn = void (*)(double, double, double, double, double, double);
    /** Signature for {@code glGenBuffersARB}. */
    using GenBuffersArbFn = void (*)(std::int32_t, std::uint32_t*);
    /** Signature for {@code glGenerateMipmapEXT}. */
    using GenerateMipmapExtFn = void (*)(std::uint32_t);
    /** Signature for {@code glGenFramebuffersEXT}. */
    using GenFramebuffersExtFn = void (*)(std::int32_t, std::uint32_t*);
    /** Signature for {@code glGenLists}. */
    using GenListsFn = std::uint32_t (*)(std::int32_t);
    /** Signature for {@code glGenProgramsARB}. */
    using GenProgramsArbFn = void (*)(std::int32_t, std::uint32_t*);
    /** Signature for {@code glGenRenderbuffersEXT}. */
    using GenRenderbuffersExtFn = void (*)(std::int32_t, std::uint32_t*);
    /** Signature for {@code glGenTextures}. */
    using GenTexturesFn = void (*)(std::int32_t, std::uint32_t*);
    /** Signature for {@code glGetError}. */
    using GetErrorFn = std::uint32_t (*)();
    /** Signature for {@code glGetFloatv}. */
    using GetFloatvFn = void (*)(std::uint32_t, float*);
    /** Signature for {@code glGetIntegerv}. */
    using GetIntegervFn = void (*)(std::uint32_t, std::int32_t*);
    /** Signature for {@code glGetProgramivARB}. */
    using GetProgramivArbFn = void (*)(std::uint32_t, std::uint32_t, std::int32_t*);
    /** Signature for {@code glGetString}. */
    using GetStringFn = const std::uint8_t* (*)(std::uint32_t);
    /** Signature for {@code glHint}. */
    using HintFn = void (*)(std::uint32_t, std::uint32_t);
    /** Signature for {@code glLightf}. */
    using LightfFn = void (*)(std::uint32_t, std::uint32_t, float);
    /** Signature for {@code glLightfv}. */
    using LightfvFn = void (*)(std::uint32_t, std::uint32_t, const float*);
    /** Signature for {@code glLightModelfv}. */
    using LightModelfvFn = void (*)(std::uint32_t, const float*);
    /** Signature for {@code glLineWidth}. */
    using LineWidthFn = void (*)(float);
    /** Signature for {@code glLoadIdentity}. */
    using LoadIdentityFn = void (*)();
    /** Signature for {@code glLoadMatrixf}. */
    using LoadMatrixfFn = void (*)(const float*);
    /** Signature for {@code glMaterialfv}. */
    using MaterialfvFn = void (*)(std::uint32_t, std::uint32_t, const float*);
    /** Signature for {@code glMatrixMode}. */
    using MatrixModeFn = void (*)(std::uint32_t);
    /** Signature for {@code glMultiTexCoord2f}. */
    using MultiTexCoord2fFn = void (*)(std::uint32_t, float, float);
    /** Signature for {@code glMultiTexCoord2i}. */
    using MultiTexCoord2iFn = void (*)(std::uint32_t, std::int32_t, std::int32_t);
    /** Signature for {@code glMultMatrixf}. */
    using MultMatrixfFn = void (*)(const float*);
    /** Signature for {@code glNewList}. */
    using NewListFn = void (*)(std::uint32_t, std::uint32_t);
    /** Signature for {@code glNormal3f}. */
    using Normal3fFn = void (*)(float, float, float);
    /** Signature for {@code glNormalPointer}. */
    using NormalPointerFn = void (*)(std::uint32_t, std::int32_t, const void*);
    /** Signature for {@code glOrtho}. */
    using OrthoFn = void (*)(double, double, double, double, double, double);
    /** Signature for {@code glPixelStorei}. */
    using PixelStoreiFn = void (*)(std::uint32_t, std::int32_t);
    /** Signature for {@code glPixelTransferf}. */
    using PixelTransferfFn = void (*)(std::uint32_t, float);
    /** Signature for {@code glPixelZoom}. */
    using PixelZoomFn = void (*)(float, float);
    /** Signature for {@code glPointSize}. */
    using PointSizeFn = void (*)(float);
    /** Signature for {@code glPolygonMode}. */
    using PolygonModeFn = void (*)(std::uint32_t, std::uint32_t);
    /** Signature for {@code glPopAttrib}. */
    using PopAttribFn = void (*)();
    /** Signature for {@code glPopMatrix}. */
    using PopMatrixFn = void (*)();
    /** Signature for {@code glProgramLocalParameter4fARB}. */
    using ProgramLocalParameter4fArbFn = void (*)(std::uint32_t, std::uint32_t, float, float, float,
                                                  float);
    /** Signature for {@code glProgramLocalParameter4fvARB}. */
    using ProgramLocalParameter4fvArbFn = void (*)(std::uint32_t, std::uint32_t, const float*);
    /** Signature for {@code glProgramStringARB}. */
    using ProgramStringArbFn = void (*)(std::uint32_t, std::uint32_t, std::int32_t, const void*);
    /** Signature for {@code glPushAttrib}. */
    using PushAttribFn = void (*)(std::uint32_t);
    /** Signature for {@code glPushMatrix}. */
    using PushMatrixFn = void (*)();
    /** Signature for {@code glRasterPos2i}. */
    using RasterPos2iFn = void (*)(std::int32_t, std::int32_t);
    /** Signature for {@code glReadBuffer}. */
    using ReadBufferFn = void (*)(std::uint32_t);
    /** Signature for {@code glReadPixels}. */
    using ReadPixelsFn = void (*)(std::int32_t, std::int32_t, std::int32_t, std::int32_t,
                                  std::uint32_t, std::uint32_t, void*);
    /** Signature for {@code glRenderbufferStorageEXT}. */
    using RenderbufferStorageExtFn = void (*)(std::uint32_t, std::uint32_t, std::int32_t,
                                              std::int32_t);
    /** Signature for {@code glRenderbufferStorageMultisampleEXT}. */
    using RenderbufferStorageMultisampleExtFn = void (*)(std::uint32_t, std::int32_t, std::uint32_t,
                                                         std::int32_t, std::int32_t);
    /** Signature for {@code glRotatef}. */
    using RotatefFn = void (*)(float, float, float, float);
    /** Signature for {@code glScalef}. */
    using ScalefFn = void (*)(float, float, float);
    /** Signature for {@code glScissor}. */
    using ScissorFn = void (*)(std::int32_t, std::int32_t, std::int32_t, std::int32_t);
    /** Signature for {@code glShadeModel}. */
    using ShadeModelFn = void (*)(std::uint32_t);
    /** Signature for {@code glTexCoord2f}. */
    using TexCoord2fFn = void (*)(float, float);
    /** Signature for {@code glTexCoord2i}. */
    using TexCoord2iFn = void (*)(std::int32_t, std::int32_t);
    /** Signature for {@code glTexCoord3f}. */
    using TexCoord3fFn = void (*)(float, float, float);
    /** Signature for {@code glTexCoordPointer}. */
    using TexCoordPointerFn = void (*)(std::int32_t, std::uint32_t, std::int32_t, const void*);
    /** Signature for {@code glTexEnvf}. */
    using TexEnvfFn = void (*)(std::uint32_t, std::uint32_t, float);
    /** Signature for {@code glTexEnvfv}. */
    using TexEnvfvFn = void (*)(std::uint32_t, std::uint32_t, const float*);
    /** Signature for {@code glTexEnvi}. */
    using TexEnviFn = void (*)(std::uint32_t, std::uint32_t, std::int32_t);
    /** Signature for {@code glTexGenfv}. */
    using TexGenfvFn = void (*)(std::uint32_t, std::uint32_t, const float*);
    /** Signature for {@code glTexGeni}. */
    using TexGeniFn = void (*)(std::uint32_t, std::uint32_t, std::int32_t);
    /** Signature for {@code glTexImage1D}. */
    using TexImage1DFn = void (*)(std::uint32_t, std::int32_t, std::int32_t, std::int32_t,
                                  std::int32_t, std::uint32_t, std::uint32_t, const void*);
    /** Signature for {@code glTexImage2D}. */
    using TexImage2DFn = void (*)(std::uint32_t, std::int32_t, std::int32_t, std::int32_t,
                                  std::int32_t, std::int32_t, std::uint32_t, std::uint32_t,
                                  const void*);
    /** Signature for {@code glTexImage3D}. */
    using TexImage3DFn = void (*)(std::uint32_t, std::int32_t, std::int32_t, std::int32_t,
                                  std::int32_t, std::int32_t, std::int32_t, std::uint32_t,
                                  std::uint32_t, const void*);
    /** Signature for {@code glTexParameterf}. */
    using TexParameterfFn = void (*)(std::uint32_t, std::uint32_t, float);
    /** Signature for {@code glTexParameteri}. */
    using TexParameteriFn = void (*)(std::uint32_t, std::uint32_t, std::int32_t);
    /** Signature for {@code glTexSubImage2D}. */
    using TexSubImage2DFn = void (*)(std::uint32_t, std::int32_t, std::int32_t, std::int32_t,
                                     std::int32_t, std::int32_t, std::uint32_t, std::uint32_t,
                                     const void*);
    /** Signature for {@code glTranslatef}. */
    using TranslatefFn = void (*)(float, float, float);
    /** Signature for {@code glUniform1fARB}. */
    using Uniform1fArbFn = void (*)(std::int32_t, float);
    /** Signature for {@code glUniform1iARB}. */
    using Uniform1iArbFn = void (*)(std::int32_t, std::int32_t);
    /** Signature for {@code glUniform2fARB}. */
    using Uniform2fArbFn = void (*)(std::int32_t, float, float);
    /** Signature for {@code glUniform3fARB}. */
    using Uniform3fArbFn = void (*)(std::int32_t, float, float, float);
    /** Signature for {@code glUniform4fARB}. */
    using Uniform4fArbFn = void (*)(std::int32_t, float, float, float, float);
    /** Signature for {@code glVertex2f}. */
    using Vertex2fFn = void (*)(float, float);
    /** Signature for {@code glVertex2i}. */
    using Vertex2iFn = void (*)(std::int32_t, std::int32_t);
    /** Signature for {@code glVertex3f}. */
    using Vertex3fFn = void (*)(float, float, float);
    /** Signature for {@code glVertexPointer}. */
    using VertexPointerFn = void (*)(std::int32_t, std::uint32_t, std::int32_t, const void*);
    /** Signature for {@code glViewport}. */
    using ViewportFn = void (*)(std::int32_t, std::int32_t, std::int32_t, std::int32_t);

    /** Function pointer for {@code glActiveTexture}. */
    ActiveTextureFn active_texture = nullptr;
    /** Function pointer for {@code glAlphaFunc}. */
    AlphaFuncFn alpha_func = nullptr;
    /** Function pointer for {@code glBegin}. */
    BeginFn begin = nullptr;
    /** Function pointer for {@code glBindBufferARB}. */
    BindBufferArbFn bind_buffer_arb = nullptr;
    /** Function pointer for {@code glBindFramebufferEXT}. */
    BindFramebufferExtFn bind_framebuffer_ext = nullptr;
    /** Function pointer for {@code glBindProgramARB}. */
    BindProgramArbFn bind_program_arb = nullptr;
    /** Function pointer for {@code glBindRenderbufferEXT}. */
    BindRenderbufferExtFn bind_renderbuffer_ext = nullptr;
    /** Function pointer for {@code glBindTexture}. */
    BindTextureFn bind_texture = nullptr;
    /** Function pointer for {@code glBlendFunc}. */
    BlendFuncFn blend_func = nullptr;
    /** Function pointer for {@code glBlitFramebufferEXT}. */
    BlitFramebufferExtFn blit_framebuffer_ext = nullptr;
    /** Function pointer for {@code glBufferDataARB}. */
    BufferDataArbFn buffer_data_arb = nullptr;
    /** Function pointer for {@code glBufferSubDataARB}. */
    BufferSubDataArbFn buffer_sub_data_arb = nullptr;
    /** Function pointer for {@code glCallList}. */
    CallListFn call_list = nullptr;
    /** Function pointer for {@code glCheckFramebufferStatusEXT}. */
    CheckFramebufferStatusExtFn check_framebuffer_status_ext = nullptr;
    /** Function pointer for {@code glClear}. */
    ClearFn clear = nullptr;
    /** Function pointer for {@code glClearColor}. */
    ClearColorFn clear_color = nullptr;
    /** Function pointer for {@code glClearDepth}. */
    ClearDepthFn clear_depth = nullptr;
    /** Function pointer for {@code glClientActiveTexture}. */
    ClientActiveTextureFn client_active_texture = nullptr;
    /** Function pointer for {@code glColor3f}. */
    Color3fFn color_3f = nullptr;
    /** Function pointer for {@code glColor3ub}. */
    Color3ubFn color_3ub = nullptr;
    /** Function pointer for {@code glColor4f}. */
    Color4fFn color_4f = nullptr;
    /** Function pointer for {@code glColor4ub}. */
    Color4ubFn color_4ub = nullptr;
    /** Function pointer for {@code glColorMask}. */
    ColorMaskFn color_mask = nullptr;
    /** Function pointer for {@code glColorMaterial}. */
    ColorMaterialFn color_material = nullptr;
    /** Function pointer for {@code glColorPointer}. */
    ColorPointerFn color_pointer = nullptr;
    /** Function pointer for {@code glCopyPixels}. */
    CopyPixelsFn copy_pixels = nullptr;
    /** Function pointer for {@code glCopyTexImage2D}. */
    CopyTexImage2DFn copy_tex_image_2d = nullptr;
    /** Function pointer for {@code glCopyTexSubImage2D}. */
    CopyTexSubImage2DFn copy_tex_sub_image_2d = nullptr;
    /** Function pointer for {@code glCopyTexSubImage3D}. */
    CopyTexSubImage3DFn copy_tex_sub_image_3d = nullptr;
    /** Function pointer for {@code glCullFace}. */
    CullFaceFn cull_face = nullptr;
    /** Function pointer for {@code glDeleteBuffersARB}. */
    DeleteBuffersArbFn delete_buffers_arb = nullptr;
    /** Function pointer for {@code glDeleteFramebuffersEXT}. */
    DeleteFramebuffersExtFn delete_framebuffers_ext = nullptr;
    /** Function pointer for {@code glDeleteLists}. */
    DeleteListsFn delete_lists = nullptr;
    /** Function pointer for {@code glDeleteProgramsARB}. */
    DeleteProgramsArbFn delete_programs_arb = nullptr;
    /** Function pointer for {@code glDeleteRenderbuffersEXT}. */
    DeleteRenderbuffersExtFn delete_renderbuffers_ext = nullptr;
    /** Function pointer for {@code glDeleteTextures}. */
    DeleteTexturesFn delete_textures = nullptr;
    /** Function pointer for {@code glDepthFunc}. */
    DepthFuncFn depth_func = nullptr;
    /** Function pointer for {@code glDepthMask}. */
    DepthMaskFn depth_mask = nullptr;
    /** Function pointer for {@code glDisable}. */
    DisableFn disable = nullptr;
    /** Function pointer for {@code glDisableClientState}. */
    DisableClientStateFn disable_client_state = nullptr;
    /** Function pointer for {@code glDrawArrays}. */
    DrawArraysFn draw_arrays = nullptr;
    /** Function pointer for {@code glDrawBuffer}. */
    DrawBufferFn draw_buffer = nullptr;
    /** Function pointer for {@code glDrawBuffersARB}. */
    DrawBuffersArbFn draw_buffers_arb = nullptr;
    /** Function pointer for {@code glDrawElements}. */
    DrawElementsFn draw_elements = nullptr;
    /** Function pointer for {@code glDrawPixels}. */
    DrawPixelsFn draw_pixels = nullptr;
    /** Function pointer for {@code glEnable}. */
    EnableFn enable = nullptr;
    /** Function pointer for {@code glEnableClientState}. */
    EnableClientStateFn enable_client_state = nullptr;
    /** Function pointer for {@code glEnd}. */
    EndFn end = nullptr;
    /** Function pointer for {@code glEndList}. */
    EndListFn end_list = nullptr;
    /** Function pointer for {@code glFinish}. */
    FinishFn finish = nullptr;
    /** Function pointer for {@code glFlush}. */
    FlushFn flush = nullptr;
    /** Function pointer for {@code glFogf}. */
    FogfFn fogf = nullptr;
    /** Function pointer for {@code glFogfv}. */
    FogfvFn fogfv = nullptr;
    /** Function pointer for {@code glFogi}. */
    FogiFn fogi = nullptr;
    /** Function pointer for {@code glFramebufferRenderbufferEXT}. */
    FramebufferRenderbufferExtFn framebuffer_renderbuffer_ext = nullptr;
    /** Function pointer for {@code glFramebufferTexture2DEXT}. */
    FramebufferTexture2DExtFn framebuffer_texture_2d_ext = nullptr;
    /** Function pointer for {@code glFramebufferTexture3DEXT}. */
    FramebufferTexture3DExtFn framebuffer_texture_3d_ext = nullptr;
    /** Function pointer for {@code glFrustum}. */
    FrustumFn frustum = nullptr;
    /** Function pointer for {@code glGenBuffersARB}. */
    GenBuffersArbFn gen_buffers_arb = nullptr;
    /** Function pointer for {@code glGenerateMipmapEXT}. */
    GenerateMipmapExtFn generate_mipmap_ext = nullptr;
    /** Function pointer for {@code glGenFramebuffersEXT}. */
    GenFramebuffersExtFn gen_framebuffers_ext = nullptr;
    /** Function pointer for {@code glGenLists}. */
    GenListsFn gen_lists = nullptr;
    /** Function pointer for {@code glGenProgramsARB}. */
    GenProgramsArbFn gen_programs_arb = nullptr;
    /** Function pointer for {@code glGenRenderbuffersEXT}. */
    GenRenderbuffersExtFn gen_renderbuffers_ext = nullptr;
    /** Function pointer for {@code glGenTextures}. */
    GenTexturesFn gen_textures = nullptr;
    /** Function pointer for {@code glGetError}. */
    GetErrorFn get_error = nullptr;
    /** Function pointer for {@code glGetFloatv}. */
    GetFloatvFn get_floatv = nullptr;
    /** Function pointer for {@code glGetIntegerv}. */
    GetIntegervFn get_integerv = nullptr;
    /** Function pointer for {@code glGetProgramivARB}. */
    GetProgramivArbFn get_programiv_arb = nullptr;
    /** Function pointer for {@code glGetString}. */
    GetStringFn get_string = nullptr;
    /** Function pointer for {@code glHint}. */
    HintFn hint = nullptr;
    /** Function pointer for {@code glLightf}. */
    LightfFn lightf = nullptr;
    /** Function pointer for {@code glLightfv}. */
    LightfvFn lightfv = nullptr;
    /** Function pointer for {@code glLightModelfv}. */
    LightModelfvFn light_modelfv = nullptr;
    /** Function pointer for {@code glLineWidth}. */
    LineWidthFn line_width = nullptr;
    /** Function pointer for {@code glLoadIdentity}. */
    LoadIdentityFn load_identity = nullptr;
    /** Function pointer for {@code glLoadMatrixf}. */
    LoadMatrixfFn load_matrixf = nullptr;
    /** Function pointer for {@code glMaterialfv}. */
    MaterialfvFn materialfv = nullptr;
    /** Function pointer for {@code glMatrixMode}. */
    MatrixModeFn matrix_mode = nullptr;
    /** Function pointer for {@code glMultiTexCoord2f}. */
    MultiTexCoord2fFn multi_tex_coord_2f = nullptr;
    /** Function pointer for {@code glMultiTexCoord2i}. */
    MultiTexCoord2iFn multi_tex_coord_2i = nullptr;
    /** Function pointer for {@code glMultMatrixf}. */
    MultMatrixfFn mult_matrixf = nullptr;
    /** Function pointer for {@code glNewList}. */
    NewListFn new_list = nullptr;
    /** Function pointer for {@code glNormal3f}. */
    Normal3fFn normal_3f = nullptr;
    /** Function pointer for {@code glNormalPointer}. */
    NormalPointerFn normal_pointer = nullptr;
    /** Function pointer for {@code glOrtho}. */
    OrthoFn ortho = nullptr;
    /** Function pointer for {@code glPixelStorei}. */
    PixelStoreiFn pixel_storei = nullptr;
    /** Function pointer for {@code glPixelTransferf}. */
    PixelTransferfFn pixel_transferf = nullptr;
    /** Function pointer for {@code glPixelZoom}. */
    PixelZoomFn pixel_zoom = nullptr;
    /** Function pointer for {@code glPointSize}. */
    PointSizeFn point_size = nullptr;
    /** Function pointer for {@code glPolygonMode}. */
    PolygonModeFn polygon_mode = nullptr;
    /** Function pointer for {@code glPopAttrib}. */
    PopAttribFn pop_attrib = nullptr;
    /** Function pointer for {@code glPopMatrix}. */
    PopMatrixFn pop_matrix = nullptr;
    /** Function pointer for {@code glProgramLocalParameter4fARB}. */
    ProgramLocalParameter4fArbFn program_local_parameter_4f_arb = nullptr;
    /** Function pointer for {@code glProgramLocalParameter4fvARB}. */
    ProgramLocalParameter4fvArbFn program_local_parameter_4fv_arb = nullptr;
    /** Function pointer for {@code glProgramStringARB}. */
    ProgramStringArbFn program_string_arb = nullptr;
    /** Function pointer for {@code glPushAttrib}. */
    PushAttribFn push_attrib = nullptr;
    /** Function pointer for {@code glPushMatrix}. */
    PushMatrixFn push_matrix = nullptr;
    /** Function pointer for {@code glRasterPos2i}. */
    RasterPos2iFn raster_pos_2i = nullptr;
    /** Function pointer for {@code glReadBuffer}. */
    ReadBufferFn read_buffer = nullptr;
    /** Function pointer for {@code glReadPixels}. */
    ReadPixelsFn read_pixels = nullptr;
    /** Function pointer for {@code glRenderbufferStorageEXT}. */
    RenderbufferStorageExtFn renderbuffer_storage_ext = nullptr;
    /** Function pointer for {@code glRenderbufferStorageMultisampleEXT}. */
    RenderbufferStorageMultisampleExtFn renderbuffer_storage_multisample_ext = nullptr;
    /** Function pointer for {@code glRotatef}. */
    RotatefFn rotatef = nullptr;
    /** Function pointer for {@code glScalef}. */
    ScalefFn scalef = nullptr;
    /** Function pointer for {@code glScissor}. */
    ScissorFn scissor = nullptr;
    /** Function pointer for {@code glShadeModel}. */
    ShadeModelFn shade_model = nullptr;
    /** Function pointer for {@code glTexCoord2f}. */
    TexCoord2fFn tex_coord_2f = nullptr;
    /** Function pointer for {@code glTexCoord2i}. */
    TexCoord2iFn tex_coord_2i = nullptr;
    /** Function pointer for {@code glTexCoord3f}. */
    TexCoord3fFn tex_coord_3f = nullptr;
    /** Function pointer for {@code glTexCoordPointer}. */
    TexCoordPointerFn tex_coord_pointer = nullptr;
    /** Function pointer for {@code glTexEnvf}. */
    TexEnvfFn tex_envf = nullptr;
    /** Function pointer for {@code glTexEnvfv}. */
    TexEnvfvFn tex_envfv = nullptr;
    /** Function pointer for {@code glTexEnvi}. */
    TexEnviFn tex_envi = nullptr;
    /** Function pointer for {@code glTexGenfv}. */
    TexGenfvFn tex_genfv = nullptr;
    /** Function pointer for {@code glTexGeni}. */
    TexGeniFn tex_geni = nullptr;
    /** Function pointer for {@code glTexImage1D}. */
    TexImage1DFn tex_image_1d = nullptr;
    /** Function pointer for {@code glTexImage2D}. */
    TexImage2DFn tex_image_2d = nullptr;
    /** Function pointer for {@code glTexImage3D}. */
    TexImage3DFn tex_image_3d = nullptr;
    /** Function pointer for {@code glTexParameterf}. */
    TexParameterfFn tex_parameterf = nullptr;
    /** Function pointer for {@code glTexParameteri}. */
    TexParameteriFn tex_parameteri = nullptr;
    /** Function pointer for {@code glTexSubImage2D}. */
    TexSubImage2DFn tex_sub_image_2d = nullptr;
    /** Function pointer for {@code glTranslatef}. */
    TranslatefFn translatef = nullptr;
    /** Function pointer for {@code glUniform1fARB}. */
    Uniform1fArbFn uniform_1f_arb = nullptr;
    /** Function pointer for {@code glUniform1iARB}. */
    Uniform1iArbFn uniform_1i_arb = nullptr;
    /** Function pointer for {@code glUniform2fARB}. */
    Uniform2fArbFn uniform_2f_arb = nullptr;
    /** Function pointer for {@code glUniform3fARB}. */
    Uniform3fArbFn uniform_3f_arb = nullptr;
    /** Function pointer for {@code glUniform4fARB}. */
    Uniform4fArbFn uniform_4f_arb = nullptr;
    /** Function pointer for {@code glVertex2f}. */
    Vertex2fFn vertex_2f = nullptr;
    /** Function pointer for {@code glVertex2i}. */
    Vertex2iFn vertex_2i = nullptr;
    /** Function pointer for {@code glVertex3f}. */
    Vertex3fFn vertex_3f = nullptr;
    /** Function pointer for {@code glVertexPointer}. */
    VertexPointerFn vertex_pointer = nullptr;
    /** Function pointer for {@code glViewport}. */
    ViewportFn viewport = nullptr;

    /** Type-erased entry point for {@code glAttachObjectARB}. */
    GlProcAddress attach_object_arb_proc = nullptr;
    /** Type-erased entry point for {@code glCompileShaderARB}. */
    GlProcAddress compile_shader_arb_proc = nullptr;
    /** Type-erased entry point for {@code glCreateProgramObjectARB}. */
    GlProcAddress create_program_object_arb_proc = nullptr;
    /** Type-erased entry point for {@code glCreateShaderObjectARB}. */
    GlProcAddress create_shader_object_arb_proc = nullptr;
    /** Type-erased entry point for {@code glDeleteObjectARB}. */
    GlProcAddress delete_object_arb_proc = nullptr;
    /** Type-erased entry point for {@code glDetachObjectARB}. */
    GlProcAddress detach_object_arb_proc = nullptr;
    /** Type-erased entry point for {@code glGetInfoLogARB}. */
    GlProcAddress get_info_log_arb_proc = nullptr;
    /** Type-erased entry point for {@code glGetObjectParameterivARB}. */
    GlProcAddress get_object_parameteriv_arb_proc = nullptr;
    /** Type-erased entry point for {@code glGetUniformLocationARB}. */
    GlProcAddress get_uniform_location_arb_proc = nullptr;
    /** Type-erased entry point for {@code glLinkProgramARB}. */
    GlProcAddress link_program_arb_proc = nullptr;
    /** Type-erased entry point for {@code glShaderSourceARB}. */
    GlProcAddress shader_source_arb_proc = nullptr;
    /** Type-erased entry point for {@code glUseProgramObjectARB}. */
    GlProcAddress use_program_object_arb_proc = nullptr;

    /** Returns the complete static descriptor table of all OpenGL entry points managed by this
     * dispatch table. */
    [[nodiscard]] static std::span<const GlSymbolDescriptor> symbol_table() noexcept;

    /** Loads all OpenGL entry points using {@code resolver} and returns the count of resolved
     * symbols. */
    std::size_t load(const std::function<GlProcAddress(std::string_view)>& resolver) noexcept;

    /** Loads all OpenGL entry points from an active {@link GlContext} and returns the count of
     * resolved symbols. */
    std::size_t load(const GlContext& context) noexcept;

    /** Returns the count of non-null function pointers currently loaded in this dispatch table. */
    [[nodiscard]] std::size_t loaded_entry_point_count() const noexcept;

    /** Invokes {@code glAttachObjectARB} using the active platform's {@code GLhandleARB} ABI. */
    void attach_object_arb(std::uint64_t container, std::uint64_t object) const noexcept;

    /** Invokes {@code glCompileShaderARB} using the active platform's {@code GLhandleARB} ABI. */
    void compile_shader_arb(std::uint64_t shader) const noexcept;

    /** Invokes {@code glCreateProgramObjectARB} and widens the handle to 64 bits. */
    [[nodiscard]] std::uint64_t create_program_object_arb() const noexcept;

    /** Invokes {@code glCreateShaderObjectARB} and widens the handle to 64 bits. */
    [[nodiscard]] std::uint64_t create_shader_object_arb(std::uint32_t shader_type) const noexcept;

    /** Invokes {@code glDeleteObjectARB} using the active platform's {@code GLhandleARB} ABI. */
    void delete_object_arb(std::uint64_t object) const noexcept;

    /** Invokes {@code glDetachObjectARB} using the active platform's {@code GLhandleARB} ABI. */
    void detach_object_arb(std::uint64_t container, std::uint64_t attached) const noexcept;

    /** Invokes {@code glGetInfoLogARB} using the active platform's {@code GLhandleARB} ABI. */
    void get_info_log_arb(std::uint64_t object, std::int32_t max_length, std::int32_t* length,
                          char* info_log) const noexcept;

    /** Invokes {@code glGetObjectParameterivARB} using the active platform's {@code GLhandleARB}
     * ABI. */
    void get_object_parameteriv_arb(std::uint64_t object, std::uint32_t pname,
                                    std::int32_t* params) const noexcept;

    /** Invokes {@code glGetUniformLocationARB} using the active platform's {@code GLhandleARB} ABI.
     */
    [[nodiscard]] std::int32_t get_uniform_location_arb(std::uint64_t program,
                                                        const char* name) const noexcept;

    /** Invokes {@code glLinkProgramARB} using the active platform's {@code GLhandleARB} ABI. */
    void link_program_arb(std::uint64_t program) const noexcept;

    /** Invokes {@code glShaderSourceARB} using the active platform's {@code GLhandleARB} ABI. */
    void shader_source_arb(std::uint64_t shader, std::int32_t count, const char* const* strings,
                           const std::int32_t* lengths) const noexcept;

    /** Invokes {@code glUseProgramObjectARB} using the active platform's {@code GLhandleARB} ABI.
     */
    void use_program_object_arb(std::uint64_t program) const noexcept;
};

/** Returns the OpenGL dispatch table bound to the calling thread, or {@code nullptr} if detached.
 */
[[nodiscard]] const GlDispatch* current_dispatch() noexcept;

/** Binds {@code dispatch} as the active OpenGL dispatch table for the calling thread. */
void set_current_dispatch(const GlDispatch* dispatch) noexcept;

}
