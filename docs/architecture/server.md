---
title: Server Architecture
description: Authoritative TypeScript revision 592 backend services (Assets, Coordinator, World) and dev runners built on Node.js 26 LTS and TypeScript 7.
---

## Design Principles

The TypeScript backend targets 2,000 concurrent players per world on a deterministic 600ms tick loop. Shared protocol primitives, Cap'n Web RPC contracts, and SQL storage live under `packages/`, standalone deployable services live under `services/`, and `server/` acts as a thin dev composition root (see [Monorepo Architecture](/architecture/monorepo/) and [Coordinator, RPC, and SQL Storage](/architecture/coordinator-and-storage/)):

- **Strict service boundaries:** `@open592/protocol` owns pure wire codecs, RSA/ISAAC/XTEA, opcodes, world-list framing, `PlayerSnapshot` types, and `TickClock`. `@open592/assets` serves HTTP assets and `jav_config.ws`, `@open592/coordinator` owns SQL persistence and cross-world leases, and `@open592/world` owns the 600ms world simulation, JS5/JAGGRAB streaming, and multiplexed TCP login routing—never touching SQL directly.
- **Deterministic tick scheduling:** Wall-clock timers (`setTimeout`, `setInterval`) are forbidden inside `packages/protocol/src/`, `services/world/src/engine/`, and `server/src/engine/` by `open592/no-timers-in-engine`.
- **Off-tick I/O:** JS5 cache serving, HTTP asset delivery, RSA login decryption, periodic player checkpoints, and graceful shutdown flushes stay isolated from the 600ms game tick loop.

## Implemented Services

| Service         | Package                | Default Port(s)                                | Protocol & Behavior                                                                                                                         |
| --------------- | ---------------------- | ---------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------- |
| Asset Server    | `@open592/assets`      | `8000`                                         | Serves rewritten `jav_config.ws` (`modewhere` / `worldid` overrides), client/loader jars, and historically bounded re-deflated `.lib` files |
| Coordinator     | `@open592/coordinator` | `43600` (`/healthz`, `/rpc`)                   | Authoritative SQLite/PostgreSQL accounts, exclusive `leaseEpoch` locks, live world directory, suitability routing, and eviction sweeping    |
| Game World      | `@open592/world`       | `43594` (`LIVE`) or `40000 + worldId` (`WTQA`) | Multiplexes JS5 (`15`), JAGGRAB (`17`), account creation (`20-22`), world list (`23`), lobby (`24`), and world login (`14`) + GPI/collision |
| Dev Composition | `@open592/server`      | `8000` + `43594` or `40001`/`40002`            | `just server` boots embedded single-world `LIVE`; `just server-multi` boots 1 Coordinator + 1 `WTQA` AssetServer + 2 WorldRuntimes          |

## Topologies & Configuration

- **Single-world dev (`just server`):** Composes an embedded SQLite Coordinator, `AssetServer` (`modewhere=0`), and one `WorldRuntime` over Cap'n Web `InProcessTransport`. Reads `OPEN592_HOST`, `OPEN592_PUBLIC_HOST`, `OPEN592_HTTP_PORT`, `OPEN592_GAME_PORT`, `OPEN592_WORLD_ID`, `OPEN592_AUTH_MODE` (`dev-auto-create` | `strict`), `OPEN592_SQLITE_PATH`, `OPEN592_MODEWHERE`, `OPEN592_NONFREE_DIR`, `OPEN592_CACHE_DIR`, `OPEN592_KEYS_PATH`, and optional `OPEN592_RSA_*` overrides via `server/src/config.ts`.
- **Multi-world dev (`just server-multi`):** Boots one Coordinator, one `WTQA` (`modewhere=2`, `worldid=1`) `AssetServer` on `:8000`, World 1 (`127.0.0.1:40001`, Members), and World 2 (`127.0.0.1:40002`, Free) so macOS, Linux, and Windows can hop between worlds on loopback without extra IP aliases.
- **Standalone distributed deployment (`just coordinator` + `just world`):** Run `just coordinator` with `OPEN592_COORDINATOR_PORT`, `OPEN592_COORDINATOR_TOKEN`, and `OPEN592_DATABASE_URL` (PostgreSQL) or `OPEN592_SQLITE_PATH`, then connect one or more `just world` processes via `OPEN592_WORLD_ID`, `OPEN592_GAME_PORT`, `OPEN592_WORLD_MEMBERS`, `OPEN592_COORDINATOR_URL`, and `OPEN592_COORDINATOR_TOKEN`.
