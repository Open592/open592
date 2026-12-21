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

- **`:runtime:applet` (`org.open592.runtime.applet`):** AWT `Panel`-based `CompatApplet`, `CompatAppletStub`, and `CompatAppletContext` replacing the removed `java.applet.Applet` type closure cleanly on JDK 27.
- **`:runtime:pack200` (`org.open592.runtime.pack200`):** Clean-room JSR 200 / GZIP-header-restoring container reader tailored to revision 592's Pack200 delivery and cross-checked structurally against the JS5/`unpackclass` oracle (537/537 classes).

## Native ABI Protection

All 18 native-bearing client classes (363 native methods), `nativeid`/`peer` `long` handles, `qa` JNI callbacks (`R`, `sa`, `ha`, `SA`), and the 4 `nativeadvert/browsercontrol` viewer methods are protected by manifest contracts before any bytecode cleanup or remapping executes.
