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

`TransformPipeline.standard()` applies seven deterministic ASM 9.11.1 compatibility passes protected by `NativeAbiGuard` and validated via `CheckClassAdapter` and `BasicVerifier`:

1. **`bytecode.jsr-inliner`:** Inlines legacy `JSR`/`RET` subroutines using ASM `JSRInlinerAdapter` for JDK 27 bytecode verification.
2. **`lifecycle.compat-applet`:** Migrates the entire `java.applet.*` type closure to `org.open592.runtime.applet.Compat*`.
3. **`platform.jsobject-bridge`:** Rewrites `netscape.javascript.JSObject` calls in `client!hn` to `HostBrowserBridge`.
4. **`platform.modern-java-version`:** Replaces legacy 1.x version slicing (`java.version.substring(2, 3)`) with `HostPlatform.isModernJavaVersion`.
5. **`platform.native-resolution`:** Routes `jaggl`, `jagmisc`, and `sw3d` loading to `NativeLibraryResolver`, removes private `Runtime.load0` and `ClassLoader.nativeLibraries` reflection, and removes the `sun.awt.Win32GraphicsDevice.valid` hack.
6. **`platform.host-check`:** Routes `client!o` document-base origin validation to `ClientLaunchConfig.isAllowedHost`.
7. **`protocol.rsa-key`:** Substitutes the 2010 `BigInteger` RSA exponent (`ed.L`) and modulus (`pn.g`) constants with the configured development or deployment server keypair (or preserves the originals with `--preserve-rsa`).

### Behavior-Preserving ZKM 4.5.0 Deobfuscation & Remapping

`TransformPipeline.deobfuscated(MappingRepository)` layers fifteen behavior-preserving ZKM 4.5.0 bytecode cleanup passes (`org.open592.pipeline.deob.*`) and hierarchy-aware remapping (`mapping.remap`) on top of the compatibility chain without altering revision 592 gameplay semantics:

- **Control-flow & exception cleanup:** `OpaquePredicateTransformer`, `ExceptionObfuscationTransformer`, `ExceptionTracingTransformer`, `MonitorTransformer`, `DeadCodeTransformer`, `ControlFlowTransformer`, and `RedundantGotoTransformer` (also stripping unreferenced block labels, degenerate conditional jumps, and dead pure `POP`/`POP2` expressions) reduce Vineflower 1.12.0 decompilation errors from 55+ down to **0 errors** across all 537 client classes and 7 SignLink classes.
- **Expression, parameter & member normalization:** `ClassLiteralTransformer`, `BitwiseComparisonTransformer` (both 32-bit `int` and 64-bit `long` / widened `(long)(~int)` complement comparisons and `~~x` double complements), `BitShiftTransformer` (shift-count masking, zero-shift removal, and exact integer/long algebraic identities), `CounterFieldTransformer`, `DeadAllocationTransformer`, pre- and post-dummy `ShadowingDisambiguatorTransformer` passes (disambiguating return-type and same-arity overloads before dummy-parameter elimination so `*_mN` methods do not cause false hierarchy collisions), `DummyParameterTransformer` (opaque guards, flow-sensitive backward-liveness dead `IDIV`/`IREM` traps across reused local slots, XOR-chained and bitwise-substituted constant dummy parameters, dead scratch-store cleanup in `ParameterRewriter`, and newly-dead sink fields), and `ExpressionOrderTransformer` (pure scratch-local spill-swap collapsing, nested `a - (-b - c) -> a + b + c` and `a + (-b * c) -> a - b * c` unwrapping, swapped `int`/`long` commutative operands, `(-a) + b -> b - a`, negative constants, `null == x`, inverted boolean ternaries, and member ordering) normalize legacy Java 1.4/ZKM idioms and disambiguate JLS shadowing and overload collisions.
- **Versioned YAML mappings (`client/mappings/`):** `client/mappings/client.yaml` (252 structurally verified classes, 1,487 fields, and 669 methods/constructors with NXT and 592 cross-reference provenance, including constructor (`<init>`) and method argument naming, declarative `param_order` parameter reordering via `ParameterRewriter`, and declarative `move_to` static field/method relocation—including `NEWARRAY`, `ANEWARRAY`, and `MULTIANEWARRAY` `<clinit>` initializers—via `StaticMemberRelocator`) and `client/mappings/signlink.yaml` (all 7 SignLink classes, synchronized across `client`, `loader`, and `signlink`) are validated by `MappingValidator` and `MappingHarvester`.

## Stage 4–6 Decompilation, AST Normalization & JDK 27 Recompilation

- **Stage 4 (`VineflowerDecompiler`):** Decompiles all 544 client classes (537 corpus classes plus synthesized `move_to` targets such as `ClientConsole` and `ChatMessage`, emitted as 539 `.java` compilation units) and 7 SignLink classes with tuned 2010-bytecode options and Open592 runtime context libraries.
- **Stage 5 (`AstPostProcessor`):** Parses every emitted `.java` file with JavaParser 3.29.0, strips non-doc decompiler comments, injects Javadoc + provenance from `MappingSet`, fixes Vineflower JLS §15.26.2 narrow-integer local bugs (widening compound-mutated and fabricated-cast `byte`/`short` locals back to `int`), normalizes control flow via `ControlFlowNormalizer` (switch recovery, inverted boolean ternaries, reversed `for`-loop bounds, dead pure boolean branches, and duplicated constant-boolean ternary returns), and formats bitwise masks and 32-bit ARGB/magic integer constants in hexadecimal.
- **Stage 6 (`SourceCompiler`):** Compiles all client and SignLink sources with `javac --release 27` (0 compile errors) into deterministic `client-recompiled.jar` (544 compiled class entries) and `signlink-recompiled.jar` (7 compiled class entries), verified live on JDK 27 with `jagmisc`, `jaggl`, and `sw3d` (see [SignLink Architecture](/architecture/signlink/), [Graphics Architecture](/architecture/graphics/), and [Native Libraries](/architecture/natives/)).

## Isolated SignLink and Client Class Loading

`PipelineRunner` emits paired client and SignLink archives (`client-transformed.jar` + `signlink-transformed.jar`, or `client-recompiled.jar` + `signlink-recompiled.jar`). At launch, `PipelineRunner` mirrors revision 592's two-tier isolation: shared SignLink ABI types (`et`/`SignLink`, `of`/`MonotonicClock`, `qn`/`AudioPlayer`, `qt`/`SignLinkTask`, `rp`/`BufferedFile`) delegate to the SignLink class loader while `client!f` and `client!g` remain isolated from `loader!f` and `loader!g`. `ClassLoaderNativeBridge` is defined directly inside the client class loader so `System.load` binds `jaggl`, `jagmisc`, and `sw3d` to the exact class loader defining the native JNI classes with zero `--add-opens` flags.

## Native ABI Protection

All 18 native-bearing client classes (363 native methods), `jaggl/memory/NativeBuffer`, the 8 `sw3d` native-descriptor-referenced types (`ba`, `c`, `ga`, `ma`, `t`, `ta`, `u`, `ya`), `nativeid`/`peer` `long` handles, `qa` JNI callbacks (`R`, `sa`, `ha`, `SA`), and the 4 `nativeadvert/browsercontrol` viewer methods are protected by `NativeAbiGuard` snapshots before and after every bytecode transformer and remapping pass.
