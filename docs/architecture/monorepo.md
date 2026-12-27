---
title: Monorepo Architecture
description: Workspace layout, TypeScript package and service boundaries, Java client pipeline, native libraries, and dependency rules.
---

## Repository Overview

Open592 organizes its clean-room TypeScript backend, Java 27 client pipeline, C++23 native libraries, automation scripts, and Starlight documentation into a single monorepo while isolating immutable historical binaries in an external `open592-nonfree` corpus.

```mermaid
flowchart TD
  subgraph Shared["packages/* (Shared TypeScript Libraries)"]
    LOG["@open592/logging (NDJSON logs + build-info)"]
    PROTO["@open592/protocol (Wire codecs, RSA/ISAAC/XTEA, opcodes, PlayerSnapshot)"]
    ENG["@open592/engine (World, Player, ActionQueue, ContentRegistrar, collision, symbols)"]
    CONT["@open592/content (YAML 1.2 data loader, magic teleports, dev tools)"]
    API["@open592/coordinator-api (Cap'n Web RPC, InProcess + ws transports)"]
    STORE["@open592/storage (Kysely SQLite + PostgreSQL adapters & repos)"]
  end

  subgraph Services["services/* & server/ (Backend Runtimes)"]
    ASSETS["@open592/assets (HTTP jav_config.ws, client jars, re-deflated native .lib)"]
    COORD["@open592/coordinator (Auth, leases, world directory, account creation)"]
    WORLD["@open592/world (600ms tick loop, collision, GPI, JS5/JAGGRAB, login)"]
    DEV["@open592/server (Unified ClusterRuntime: just server / just server-live)"]
  end

  subgraph Other["Data, Client, Natives, Tooling & Docs"]
    DATA["data/ (Strict YAML 1.2 ids & landmarks)"]
    CLI["client/ (JDK 27 / Gradle 9.9 runtime & Stage 0-6 pipeline)"]
    NAT["natives/ (C++23 / CMake jagmisc, jaggl, sw3d, browsercontrol)"]
    SCR["scripts/ (Node 26 native TS fmt, lint, typecheck, test, build)"]
    DOC["docs/ + docs-site/ (Markdown + Astro Starlight)"]
  end

  PROTO --> LOG
  ENG --> PROTO
  ENG --> LOG
  CONT --> DATA
  CONT --> ENG
  CONT --> PROTO
  CONT --> LOG
  API --> PROTO
  API --> LOG
  STORE --> PROTO
  STORE --> LOG
  COORD --> API
  COORD --> STORE
  COORD --> PROTO
  WORLD --> ASSETS
  WORLD --> API
  WORLD --> CONT
  WORLD --> ENG
  WORLD --> PROTO
  DEV --> ASSETS
  DEV --> COORD
  DEV --> WORLD
```

## Workspace Directories

| Directory                  | Stack                                       | Responsibility                                                                                                                                                                          |
| -------------------------- | ------------------------------------------- | --------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `packages/logging`         | TypeScript 7, Node 26                       | Unified structured NDJSON logging and build provenance metadata                                                                                                                         |
| `packages/protocol`        | TypeScript 7, Node 26                       | Pure deterministic wire codecs, RSA/ISAAC/XTEA, rev-592 opcodes, world-list framing, and versioned `PlayerSnapshot` types                                                               |
| `packages/engine`          | TypeScript 7, Node 26                       | Pure deterministic simulation kernel (`World`, `Player`, synchronous generator `ActionQueue`, `ContentRegistrar`, `CommandRegistry`, `Coord`, collision, pathfinding, `SymbolRegistry`) |
| `packages/content`         | TypeScript 7, Node 26, `yaml`               | Pure gameplay modules (magic teleports, developer tools) and strict YAML 1.2 loader with typed symbol unions backed by `data/`                                                          |
| `data/`                    | Strict YAML 1.2 (Core schema)               | Declarative symbolic cache IDs (`data/ids/{anims,spotanims,sounds}.yaml`) and named world landmarks (`data/locations.yaml`) verified against the rev-592 cache at startup               |
| `packages/coordinator-api` | TypeScript 7, `capnweb`, `ws`               | Transport-agnostic `CoordinatorClient` / `CoordinatorServiceHandler` contracts with exact-parity in-process and WebSocket transports                                                    |
| `packages/storage`         | TypeScript 7, `kysely`, `node:sqlite`, `pg` | Dual-engine SQL migrations and repositories (`AccountRepository`, `LeaseRepository`, `PlayerSaveRepository`)                                                                            |
| `services/assets`          | TypeScript 7, Node 26                       | Static HTTP asset server (`jav_config.ws` with `modewhere`/`worldid` rewriting, client jars, high-ratio native `.lib` deflate)                                                          |
| `services/coordinator`     | TypeScript 7, Node 26                       | Authoritative Coordinator service (`CoordinatorService`, `WorldDirectory`, `CoordinatorRuntime`, `/healthz`, `/rpc`)                                                                    |
| `services/world`           | TypeScript 7, Node 26                       | Authoritative Game World runtime (`WorldRuntime`, 600ms tick loop, JS5/JAGGRAB, services `14`/`20-24`, checkpoints, graceful drain)                                                     |
| `server/`                  | TypeScript 7, Node 26                       | Thin unified cluster composition root (`just server` two-world `WTQA` default, `just server-live` single-world `LIVE`)                                                                  |
| `client/`                  | Java 27, Gradle 9.9                         | Clean-room runtime (`applet`, `logging`, `pack200`, `platform`), ZKM deobfuscation/mapping pipeline, and desktop launcher                                                               |
| `natives/`                 | C++23, CMake                                | Cross-platform 64-bit native rewrites (`jagmisc`, `jaggl`, `browsercontrol`, `sw3d`)                                                                                                    |
| `scripts/`                 | TypeScript 7, Node 26                       | Cross-OS build, formatting, typechecking, testing, and policy linters                                                                                                                   |
| `docs/` & `docs-site/`     | Markdown, Astro Starlight                   | Canonical architecture/engineering docs rendered to a static site                                                                                                                       |

## Enforced Module Boundaries

1. **Deterministic engine, content & layer boundaries (`packages/protocol`, `packages/engine`, `packages/content`):** Wall-clock timers (`setTimeout`, `setInterval`) are forbidden by `open592/no-timers-in-engine` inside `packages/protocol/src/`, `packages/engine/src/`, and `packages/content/src/`. One-way dependency direction and transport-free isolation are enforced mechanically by `open592/layer-boundaries` (forbidding sockets/HTTP/`ws`/`capnweb` in pure packages, forbidding reverse imports from `engine` to `content` or `services/*`, and forbidding `content` from importing `services/*`; see [Content and Engine Architecture](/architecture/content-and-engine/) and [Coding Standards and Linting](/engineering/coding-standards/)).
2. **SQL isolation (`packages/storage`):** Only `@open592/coordinator` (and `server/src/clusterRuntime.ts` when bootstrapping the embedded dev Coordinator's SQLite store, plus storage tests) imports `@open592/storage`. `@open592/world` is blocked from importing `@open592/storage` by `open592/layer-boundaries`; all player loads, checkpoints, and logout saves pass through `CoordinatorClient` with `leaseEpoch` fencing (see [Coordinator, RPC, and SQL Storage](/architecture/coordinator-and-storage/)).
3. **RPC encapsulation (`packages/coordinator-api`):** Only `@open592/coordinator-api` imports `capnweb` and `ws`. Its public entry point exports plain TypeScript interfaces and factories (`CoordinatorClient`, `CoordinatorWebSocketServer`, `createInProcessCoordinatorClient`, `createWebSocketCoordinatorClient`), keeping downstream packages decoupled and free of third-party `.d.ts` leakage.
4. **Version sync:** Root `VERSION` is the single source of truth enforced across `package.json`, every `packages/*/package.json`, every `services/*/package.json`, and `server/package.json` by `scripts/lint-repo.ts`.
5. **Private corpus isolation:** Historical revision-592 archives stay outside the repo in `open592-nonfree`: client binaries are verified against 46 SHA-256 digests (`ClientFiles.sha256`) in Stage 0 before builds run (see [Client Pipeline Architecture](/architecture/client-pipeline/)), while the immutable rev-592 cache (`cache/original/` tracked via Git LFS) and its audited `73`-square Archive 5 overlay (`cache/map-patches/`, documented in `cache/COVERAGE.md`) are verified by `Cache.sha256` (107 entries) and validated at runtime by `CacheStore`.
