---
title: Client Pipeline Architecture
description: Clean-room revision 592 Pack200 and Applet runtimes, deterministic deobfuscation, and declarative patching on JDK 27.
---

## Overview

The `client/` workspace consumes SHA-256-verified revision 592 archives from `open592-nonfree` and compiles a native 64-bit JDK 27 desktop client without relying on removed Java platform APIs or legacy 32-bit binaries.

```mermaid
flowchart TD
  I["open592-nonfree (SHA-256 locked)"] --> S0["Stage 0: Clean-room GZIP + Pack200 & JS5 unwrap"]
  S0 --> S1["Stage 1: Component linking & SignLink reconciliation"]
  S1 --> S2["Stage 2: Declarative patch binding & JNI ABI protection"]
  S2 --> S3["Stage 3: Bytecode transforms & Applet type-closure migration"]
  S3 --> S4["Stage 4: Vineflower decompilation + provenance plugin"]
  S4 --> S5["Stage 5: AST transforms, Javadoc injection & Spotless JDT"]
  S5 --> S6["Stage 6: javac (JDK 27) + ArchUnit / ABI verification"]
```

## Clean-Room Runtime Modules

Instead of bundling third-party compatibility libraries or shipping compile-only stubs, Open592 builds tailored clean-room runtime modules directly inside `client/runtime/`:

- **`:runtime:applet` (`org.open592.runtime.applet`):** AWT `Panel`-based `CompatApplet`, `CompatAppletStub`, `CompatAppletContext`, and `DesktopAppletHost` replacing the removed `java.applet.Applet` type closure cleanly on JDK 27 with HiDPI logical sizing and lifecycle telemetry.
- **`:runtime:pack200` (`org.open592.runtime.pack200`):** Clean-room JSR 200 multi-segment Pack200 decoder and stripped-GZIP unwrapper (`Pack200Archive.unpackStrippedGzip`) verified structurally against all 537 classes of `runescape_gl.pack200`.
- **`:runtime:platform` (`org.open592.runtime.platform`):** Normalized `HostPlatform` (`windows-x86_64`, `linux-x86_64`, `macos-aarch64`), SHA-256-verifying `NativeLibraryResolver`, `ClassLoaderNativeBridge` for isolated class-loader JNI binding without private JDK reflection, `HostBrowserBridge` replacing `netscape.javascript.JSObject`, and `ClientLaunchConfig`.
- **`:runtime:logging` (`org.open592.runtime.logging`):** Zero-dependency structured NDJSON (`schema: 1`) logger with rotating file sinks and service lifecycle instrumentation.

## Stage 3 Bytecode Transformers

`TransformPipeline.standard()` applies seven deterministic ASM 9.11.1 passes protected by `NativeAbiGuard` and validated via `CheckClassAdapter` and `BasicVerifier`:

1. **`bytecode.jsr-inliner`:** Inlines legacy `JSR`/`RET` subroutines using ASM `JSRInlinerAdapter` for JDK 27 bytecode verification.
2. **`lifecycle.compat-applet`:** Migrates the entire `java.applet.*` type closure to `org.open592.runtime.applet.Compat*`.
3. **`platform.jsobject-bridge`:** Rewrites `netscape.javascript.JSObject` calls in `client!hn` to `HostBrowserBridge`.
4. **`platform.modern-java-version`:** Replaces legacy 1.x version slicing (`java.version.substring(2, 3)`) with `HostPlatform.isModernJavaVersion`.
5. **`platform.native-resolution`:** Routes `jaggl`, `jagmisc`, and `sw3d` loading to `NativeLibraryResolver`, removes private `Runtime.load0` and `ClassLoader.nativeLibraries` reflection, and removes the `sun.awt.Win32GraphicsDevice.valid` hack.
6. **`platform.host-check`:** Routes `client!o` document-base origin validation to `ClientLaunchConfig.isAllowedHost`.
7. **`protocol.rsa-key`:** Substitutes the 2010 `BigInteger` RSA exponent (`ed.L`) and modulus (`pn.g`) constants with the configured development or deployment server keypair (or preserves the originals with `--preserve-rsa`).

## Isolated SignLink and Client Class Loading

`PipelineRunner` emits both `client-transformed.jar` (537 client classes) and `signlink-transformed.jar` (the 7 transformed signed SignLink classes `et`, `f`, `g`, `of`, `qn`, `qt`, `rp` from `loader.jar`). At launch, `PipelineRunner` mirrors revision 592's two-tier isolation: `et`, `of`, `qn`, `qt`, and `rp` delegate to the SignLink class loader while `client!f` and `client!g` remain isolated from `loader!f` and `loader!g`. `ClassLoaderNativeBridge` is defined directly inside the client class loader so `System.load` binds `jaggl` and `jagmisc` to the exact class loader defining the native JNI classes with zero `--add-opens` flags.

## Native ABI Protection

All 18 native-bearing client classes (363 native methods), `nativeid`/`peer` `long` handles, `qa` JNI callbacks (`R`, `sa`, `ha`, `SA`), and the 4 `nativeadvert/browsercontrol` viewer methods are protected by `NativeAbiGuard` snapshots before and after every bytecode transformer executes.
