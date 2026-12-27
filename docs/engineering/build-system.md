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
  S --> P["pnpm / TypeScript 7 (packages, services, server, docs-site)"]
  S --> G["Gradle 9.9 / JDK 27 (client)"]
  S --> C["CMake / C++23 (natives)"]
```

### Why `just` and Native TypeScript Instead of GNU Make

GNU Make depends on POSIX shells and tab-sensitive syntax that diverge subtly between Windows, macOS, and Linux. Instead:

- **`justfile`** provides a thin, formatted (`just --fmt --check --unstable`), self-documenting (`just --list`) command surface with identical behavior on all three platforms.
- **`scripts/*.ts`** runs directly under Node.js 26 LTS native type stripping (`node scripts/<task>.ts`) with zero build step. Every script invokes child processes via `scripts/lib/proc.ts` using explicit `argv` arrays (`shell: false`), eliminating cross-OS shell quoting bugs while reusing the exact same `oxlint`, `oxfmt`, and TypeScript 7 (`tsc`) rules as the workspace packages and services (see [Development Environment](/getting-started/development-environment/) and [Coding Standards and Linting](/engineering/coding-standards/)).

## Core Commands

| Command                                | Purpose                                                                                                                                                                              |
| -------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| `just setup`                           | Configure repo-local git settings, hooks, and install pnpm dependencies                                                                                                              |
| `just fmt`                             | Auto-format TypeScript, Java, C++23, `justfile`, JSON, YAML, and Markdown                                                                                                            |
| `just fmt-check`                       | Verify formatting across every language without modifying files                                                                                                                      |
| `just lint`                            | Run Oxlint (with custom `open592` plugin), Checkstyle, Markdownlint, C++23 policy linter, and repo policy checks                                                                     |
| `just typecheck`                       | Run TypeScript 7 (`tsc --noEmit`) across `packages/*`, `services/*`, `scripts/`, and `server/`                                                                                       |
| `just test`                            | Execute Vitest (`packages/*`, `services/*`, `server/`, `scripts/`), Gradle JUnit/ArchUnit, and CTest native suites                                                                   |
| `just build`                           | Build `packages/*`, `services/*`, `server/`, `client/`, `natives/` (staged to `natives/build/dist/<os>-<arch>/`), and `docs-site/`                                                   |
| `just build-info`                      | Print the canonical `VERSION`, git `HEAD` commit, dirty flag, and SHA-256 dirty checkout hash as JSON                                                                                |
| `just check`                           | Full verification gate (`fmt-check`, `lint`, `typecheck`, `test`, `docs-build`)                                                                                                      |
| `just coordinator`                     | Start the standalone TypeScript Coordinator service (`/healthz` and Cap'n Web WebSocket `/rpc` on `:43600`)                                                                          |
| `just world`                           | Start a standalone Game World connected to a remote Coordinator over WebSocket RPC (`OPEN592_COORDINATOR_URL`)                                                                       |
| `just server [args]`                   | Start the local two-world `WTQA` dev cluster by default (HTTP `:8000`, World 1 `:40001` Members, World 2 `:40002` Free; accepts `--preset single-live`)                              |
| `just server-live`                     | Start the single-world `LIVE` server preset (`modewhere=0` on `:43594` and HTTP assets on `:8000`)                                                                                   |
| `just client-verify [args]`            | Verify SHA-256 checksums across all 46 entries in the immutable revision 592 binary corpus                                                                                           |
| `just client-build [args]`             | Decode `runescape_gl.pack200`, run Stage 3 transforms/validation, and emit `client-transformed.jar` + SignLink JAR                                                                   |
| `just client-decompile [args]`         | Decompile transformed revision 592 client classes with Vineflower 1.12.0                                                                                                             |
| `just client-deob [args]`              | Deobfuscate, remap with `client/mappings/`, decompile, and inject Javadoc into clean Java sources                                                                                    |
| `just client-recompile [args]`         | Run the full Stage 0–6 ZKM deobfuscation, mapping, Vineflower, AST cleanup, and JDK 27 recompilation pipeline                                                                        |
| `just client-validate-mappings [args]` | Validate `client/mappings/*.yaml` against revision 592 bytecode and `NativeAbiGuard` rules                                                                                           |
| `just client-run [args]`               | Build and launch the revision 592 desktop client on JDK 27 (auto-discovers `worldid`/`modewhere` from `<codebase>/jav_config.ws`; supports `--recompiled`, `--world`, `--modewhere`) |
| `just docs-dev`                        | Serve the live Astro Starlight documentation site locally                                                                                                                            |
| `just docs-build`                      | Build the static documentation site into `docs-site/dist/`                                                                                                                           |
| `just clean`                           | Remove local build artifacts (`packages/*/dist`, `services/*/dist`, `server/dist`, `natives/build`, `docs-site/dist`, `docs-site/.astro`, `client/build`)                            |

## Running Locally

Start the default multi-world (`WTQA`) or single-world (`LIVE`) server in one terminal and launch the client in another:

```sh
just server           # two-world WTQA default (:40001 Members, :40002 Free + FPS/dev console)
# or: just server-live   # single-world LIVE (:43594)
just client-run
```

On launch, `just client-run` probes `<codebase>/jav_config.ws` (default `http://127.0.0.1:8000/jav_config.ws`) to adopt `param=worldid` and `param=modewhere` automatically unless overridden with `--world` or `--modewhere`. Running against `just server` activates `ModeWhere.WTQA` (`modewhere=2`), which enables world switching on `127.0.0.1:40000+worldId` alongside the client's built-in FPS overlay and developer console.

Environment variables such as `OPEN592_NONFREE_DIR`, `OPEN592_CACHE_DIR`, `OPEN592_MAP_PATCHES_DIR`, `OPEN592_ORIGINAL_CACHE_ONLY`, `OPEN592_LOG_DIR`, `OPEN592_LOG_LEVEL`, and `OPEN592_LOG_CONSOLE` control corpus/cache discovery and unified NDJSON logging across the server, client pipeline, and native libraries.

## Private Corpus Boundary

Historical revision 592 binaries and cache files live outside this repository in `open592-nonfree`. Build and run tasks locate the corpus via `--nonfree` or `OPEN592_NONFREE_DIR` (falling back to sibling `../open592-nonfree`), verify all 46 `ClientFiles.sha256` digests in Stage 0 before client builds, and default the server to `open592-nonfree/cache/original/` (tracked via Git LFS and verified by `Cache.sha256`) overlaid in memory with `open592-nonfree/cache/map-patches/`.
