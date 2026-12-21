---
title: Build System
description: Cross-language task orchestration with mise, just, native Node 26 TypeScript scripts, Gradle, pnpm, and CMake.
---

## Architecture

Open592 separates version management, top-level task discovery, cross-platform automation logic, and language-native build tools into four clean layers:

```mermaid
flowchart LR
  M["mise.toml (pinned toolchains)"] --> J["justfile (command surface)"]
  J --> S["scripts/*.ts (Node 26 native TS)"]
  S --> P["pnpm / TypeScript 7 (server & docs-site)"]
  S --> G["Gradle 9.9 / JDK 27 (client)"]
  S --> C["CMake / C++23 (natives)"]
```

### Why `just` and Native TypeScript Instead of GNU Make

GNU Make depends on POSIX shells and tab-sensitive syntax that diverge subtly between Windows, macOS, and Linux. Instead:

- **`justfile`** provides a thin, formatted (`just --fmt --check`), self-documenting (`just --list`) command surface with identical behavior on all three platforms.
- **`scripts/*.ts`** runs directly under Node.js 26 LTS native type stripping (`node scripts/<task>.ts`) with zero build step. Every script invokes child processes via `scripts/lib/proc.ts` using explicit `argv` arrays (`shell: false`), eliminating cross-OS shell quoting bugs while reusing the exact same `oxlint`, `oxfmt`, and TypeScript 7 (`tsc`) rules as `server/`.

## Core Commands

| Command           | Purpose                                                                                                           |
| ----------------- | ----------------------------------------------------------------------------------------------------------------- |
| `just setup`      | Configure repo-local git settings, hooks, and install pnpm dependencies                                           |
| `just fmt`        | Auto-format TypeScript, Java, C/C++, `justfile`, JSON, YAML, and Markdown                                         |
| `just fmt-check`  | Verify formatting across every language without modifying files                                                   |
| `just lint`       | Run Oxlint (with custom `open592` plugin), Checkstyle, Markdownlint, C/C++ comment linter, and repo policy checks |
| `just typecheck`  | Run TypeScript 7 (`tsc --noEmit`) across `scripts/` and `server/`                                                 |
| `just test`       | Execute Vitest and Gradle JUnit/ArchUnit suites                                                                   |
| `just build`      | Build `server/`, `client/`, `natives/`, and `docs-site/`                                                          |
| `just check`      | Full verification gate (`fmt-check`, `lint`, `typecheck`, `test`, `docs-build`)                                   |
| `just docs-dev`   | Serve the live Astro Starlight documentation site locally                                                         |
| `just docs-build` | Build the static documentation site into `docs-site/dist/`                                                        |

## Private Corpus Boundary

Historical revision 592 binaries and cache files live outside this repository in `open592-nonfree`. Build tasks that inspect or unwrap original inputs read from an explicit configured `inputsDir` path and validate SHA-256 digests before touching any bytes.
