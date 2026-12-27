---
title: Graphics Architecture
description: Revision 592 rendering abstraction and the Safe Mode, OpenGL (jaggl), and Software 3D (sw3d) backends across Windows, Linux, and macOS.
---

## Toolkit Abstraction

All 2D UI and 3D scene rendering flows through one abstract toolkit interface (`ya`, pinned by the `sw3d` JNI ABI; see [Native Libraries](/architecture/natives/) and [Client Pipeline Architecture](/architecture/client-pipeline/)). `ya.createToolkit` allocates one of 8 toolkit slots and instantiates the active backend for `nt.gameCanvas`:

```mermaid
flowchart TD
  Game["Client Loop & Scene Graph"] --> API["Abstract Toolkit (ya)"]
  API -->|"mode 0"| SM["SafeModeToolkit (Pure Java)"]
  API -->|"mode 1"| GL["OpenGLToolkit (Java + jaggl JNI)"]
  API -->|"mode 2"| SW["qa Toolkit (Java + sw3d JNI)"]

  SM --> SMOut["hs / re (BufferedImage + DataBufferInt -> AWT Graphics)"]
  GL --> GLWin["Windows: WGL (HWND/HDC)"]
  GL --> GLLin["Linux: GLX (X11 Drawable)"]
  GL --> GLMac["macOS: CGL + Double-Buffered IOSurface FBO -> CALayer"]
  SW --> SWWin["Windows: GDI StretchDIBits"]
  SW --> SWLin["Linux: X11 XPutImage"]
  SW --> SWMac["macOS: BGRA IOSurface -> CALayer"]
```

## Rendering Modes at a Glance

| Property       | Safe Mode (`0`)                       | OpenGL / `jaggl` (`1`)                | Software 3D / `sw3d` (`2`)                   |
| -------------- | ------------------------------------- | ------------------------------------- | -------------------------------------------- |
| Java Toolkit   | `SafeModeToolkit`                     | `OpenGLToolkit`                       | `qa` (ABI-pinned)                            |
| Native Library | None (Tier 0 pure Java)               | `jaggl` (175 JNI methods)             | `sw3d` (182 JNI methods, 4 callbacks)        |
| Rasterization  | CPU scanline (`SafeModeRasterizer`)   | GPU OpenGL 1.2–2.1 fixed + shaders    | Native C++23 CPU rasterizer + Z-buffer       |
| Memory / Heap  | JVM heap (`int[]` pixel buffer)       | Off-heap `NativeHeap` + VBOs/textures | Native off-heap `u` / `na` (100 or 140 MiB)  |
| Lighting & FX  | Basic Gouraud, no bloom/water shaders | 9 material shaders, MSAA, HDR bloom   | Dynamic point lights, shadows, scrolling tex |
| Presentation   | AWT `BufferedImage` / `ImageProducer` | JAWT WGL / GLX / CGL+IOSurface        | JAWT GDI / X11 / IOSurface                   |
| Role           | Guaranteed crash-recovery fallback    | Primary high-detail renderer          | Standard-detail native CPU renderer          |

## Mode Selection, Switching & Fallback

`ClientOptions` (`ClientOptionsBase`) persists the preferred `toolkitMode` (`0`, `1`, or `2`), `safeMode` recovery flag, `activeAntialiasingMode`, and per-tier shadow/water/fog toggles. `Packet.activeToolkitMode` tracks the currently live backend.

```mermaid
flowchart LR
  Req["Switch to mode M"] --> Check{"M != 0?"}
  Check -->|"No (0)"| Init0["Create SafeModeToolkit"]
  Check -->|"Yes (1 or 2)"| Splash["Optional mode-0 loading splash"]
  Splash --> Create["ya.createToolkit(M)"]
  Create --> Heap{"Requires native heap?"}
  Heap -->|"Yes (sw3d)"| Alloc["Allocate 140 MiB (>256 MiB RAM) or 100 MiB"]
  Heap -->|"No"| Ready["Configure matrices, lights & bloom"]
  Alloc --> Ready
  Create -.->|"Throwable"| Fallback["Fallback to SafeModeToolkit (mode 0)"]
```

- **Safe recovery:** If `ya.createToolkit` or native heap setup throws during a switch (`LocTypeList.a`), the client silently recovers by instantiating `SafeModeToolkit` (`mode 0`).
- **Heap sizing:** Native `sw3d` queries `jagmisc.getTotalPhysicalMemory()` to size its off-heap buffer to `146,800,640` bytes (~140 MiB) when RAM exceeds 256 MiB, or `104,857,600` bytes (~100 MiB) otherwise.

## Mode 0: Safe Mode (`SafeModeToolkit`)

Pure-Java fallback requiring zero native libraries and running identically across every JDK 27 host:

- **Rasterizer & scene primitives:** `SafeModeRasterizer` performs fixed-point Gouraud and perspective-corrected textured triangle rasterization into an `int[]` color buffer for `SafeModeModel`, `SafeModeFloor`, `SafeModeClipMask`, `SafeModeMatrix`, `SafeModeSprite` (`Opaque`/`Alpha`/`Paletted`), and `SafeModeFont` (`Mono`/`Alpha`/`Paletted`).
- **Presentation:** `hs` wraps the pixel `int[]` in a `DataBufferInt`-backed `BufferedImage` (`DirectColorModel` 32-bit RGB) and blits dirty regions via `Graphics.drawImage`, with `re` (`ImageProducer`) as legacy fallback.

## Mode 1: Hardware OpenGL (`OpenGLToolkit` + `jaggl`)

Hardware-accelerated OpenGL 1.2–2.1 backend pairing Java scene/material management with Open592's C++23 `jaggl` library:

```mermaid
flowchart LR
  Scene["3D Geometry & Particles"] --> Mat["GlMaterialManager (9 material slots)"]
  Mat --> VBO["VBO / NativeStream + GlTextureCache"]
  VBO --> Target{"MSAA / Bloom?"}
  Target -->|"Off"| DefaultFB["Default Framebuffer (FBO 0)"]
  Target -->|"On"| Post["GlPostProcessor (msaaFramebuffer -> resolveFramebuffer -> GlBloomFilter)"]
  Post --> DefaultFB
  DefaultFB --> Present["OpenGL.swapBuffers()"]
```

- **Java pipeline:** `GlMaterialManager` dispatches nine material effects (`GlSpecularMaterial`, `GlAnimatedWaterMaterial`, `GlUnderwaterMaterial`, `GlFlowingWaterMaterial`, `GlLavaMaterial`, `GlEmissiveMaterial`, `GlReflectionMaterial`, `GlShaderWaterMaterial`, `GlShaderWaveWaterMaterial`), gracefully downgrading shader water (`8`/`9`) to fixed-function water (`4`/`2`) when extensions are absent. `GlPostProcessor` manages multisample renderbuffers, resolve blits, and `GlBloomFilter`. Geometry streams through `NativeHeap`, `NativeStream`, and `GlPacket` (`pFloat`/`pFloatLE`).
- **Native `jaggl` bridge:** `GlDispatch` resolves OpenGL core, ARB, and EXT entry points once per context with automatic core/extension fallback (`glBindFramebufferEXT`/`glBindFramebuffer`, `glBindBufferARB`/`glBindBuffer`).
- **Platform surfaces (`GlContext`):**
  - **Windows (`wgl_context.cpp`):** JAWT `HWND`/`HDC` with WGL pixel-format negotiation, MSAA, pbuffers, and `wglSwapIntervalEXT`.
  - **Linux (`glx_context.cpp`):** JAWT X11 `Display`/`Drawable` with `GLXFBConfig` and `glXSwapIntervalEXT`/`MESA`.
  - **macOS (`calayer_context.mm`):** AWT on macOS exposes `JAWT_SurfaceLayers` rather than an attachable `NSView`. `jaggl` renders into a double-buffered pair of BGRA `IOSurface`-backed OpenGL FBOs (`CGLTexImageIOSurface2D`), swaps the finished `IOSurface` onto a Y-flipped `CALayer` on the main thread, and transparently remaps client `glBindFramebufferEXT(0)`, `GL_BACK`/`GL_FRONT` buffer selectors, and `GL_FRAMEBUFFER_BINDING` queries to the internal FBO so minimap `glCopyTexImage2D`/`glReadPixels` captures work unmodified.

## Mode 2: Native Software 3D (`qa` + `sw3d`)

Standard-detail native C++23 software rasterizer (`toolkit 2`) exposing 182 JNI methods and 4 `qa` callbacks (`R`, `sa`, `ha`, `SA`):

- **Strict ABI pinning:** `NativeAbiGuard` preserves the binary names of all 14 `sw3d` JNI classes, the 8 descriptor-referenced base types (`ba`, `c`, `ga`, `ma`, `t`, `ta`, `u`, `ya`), and `long nativeid` pointers across every deobfuscation pass.
- **Native rasterizer:** `SoftwareSurface` owns a 32-bit ARGB color buffer and a generation-stamped `DepthCell` Z-buffer (allowing O(1) depth clears per pass). `TextureMaterial` caches 128×128 ARGB texels with scroll velocities and translucent water effects, paired with `ActivePointLight` per-model lighting and off-heap vertex/heap allocations.
- **JAWT presentation (`SurfacePresenter`):** Dirty rectangles (`qa.a_m11` → `za.d`) lock the canvas via JAWT and present via Win32 GDI `StretchDIBits` (with HiDPI scaling), Linux X11 `XPutImage`, or macOS BGRA `IOSurface` attached to a `JAWT_SurfaceLayers` `CALayer`.
