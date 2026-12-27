---
title: Open592
description: Clean-room revision 592 server emulator, client pipeline, and cross-platform native libraries.
template: splash
hero:
  tagline: Clean-room revision 592 game server, deterministic client deobfuscation pipeline, and modern 64-bit native runtime.
  actions:
    - text: Development Environment
      link: /getting-started/development-environment/
      icon: right-arrow
    - text: Build System
      link: /engineering/build-system/
      icon: document
      variant: minimal
---

## Monorepo Architecture

Open592 keeps all clean-room source code, build tooling, native rewrites, and documentation in one repository while isolating immutable historical binaries inside the private `open592-nonfree` corpus.

| Directory    | Stack                         | Responsibility                                                                                                                                      |
| ------------ | ----------------------------- | --------------------------------------------------------------------------------------------------------------------------------------------------- |
| `packages/`  | TypeScript 7, Node 26 LTS     | Shared libraries (`@open592/logging`, `@open592/protocol`, `@open592/engine`, `@open592/content`, `@open592/coordinator-api`, `@open592/storage`)   |
| `data/`      | Strict YAML 1.2 (Core schema) | Declarative symbolic cache IDs (`data/ids/*.yaml`) and named world landmarks (`data/locations.yaml`) validated against the rev-592 cache at startup |
| `services/`  | TypeScript 7, Node 26 LTS     | Standalone deployable backend services (`@open592/assets`, `@open592/coordinator`, `@open592/world`)                                                |
| `server/`    | TypeScript 7, Node 26 LTS     | Thin unified `ClusterRuntime` composition root (`just server` two-world `WTQA` default; `just server-live` single-world `LIVE`)                     |
| `client/`    | Java 27, Gradle 9.9           | Clean-room runtime (`applet`, `logging`, `pack200`, `platform`), deterministic transformation/decompilation pipeline, and desktop launcher          |
| `natives/`   | C++23, CMake                  | 64-bit cross-platform rewrites of `jagmisc`, `jaggl`, `browsercontrol`, and `sw3d`                                                                  |
| `scripts/`   | TypeScript 7, Node 26 LTS     | Platform-independent workspace automation and repository policy linters                                                                             |
| `docs/`      | Markdown                      | Single source of truth for behavioral, structural, and engineering documentation                                                                    |
| `docs-site/` | Astro Starlight               | Static documentation generator rendering `docs/`                                                                                                    |

See [Monorepo Architecture](/architecture/monorepo/), [Server Architecture](/architecture/server/), [Content and Engine Architecture](/architecture/content-and-engine/), and [Client Pipeline Architecture](/architecture/client-pipeline/) for deep-dive system guides.

## Supported 64-bit Platforms

Open592 targets modern 64-bit desktop environments on JDK 27 and Node 26 LTS:

- **Windows 11 (`x86_64`)**
- **Linux Ubuntu (`x86_64`)**
- **macOS Apple Silicon (`arm64`)**
