---
title: Server Architecture
description: Authoritative TypeScript revision 592 backend services (Assets, Coordinator, World) and dev runners built on Node.js 26 LTS and TypeScript 7.
---

## Design Principles

The TypeScript backend targets 2,000 concurrent players per world on a deterministic 600ms tick loop. Shared protocol primitives, the pure simulation kernel, content modules, Cap'n Web RPC contracts, and SQL storage live under `packages/`, standalone deployable services live under `services/`, and `server/` acts as a thin dev composition root (see [Monorepo Architecture](/architecture/monorepo/), [Content and Engine Architecture](/architecture/content-and-engine/), [Coordinator, RPC, and SQL Storage](/architecture/coordinator-and-storage/), and [Networking Architecture](/architecture/networking/)):

- **Strict service boundaries:** `@open592/protocol` owns pure wire codecs, RSA/ISAAC/XTEA, opcodes, world-list framing, `PlayerSnapshot` types, and `TickClock`. `@open592/engine` owns the pure transport-free simulation kernel (`World`, canonical multi-phase `World.tick()`, domain `Player`, synchronous generator `ActionQueue`, unified `ContentRegistrar`/`ContentModule` API, `CommandRegistry`, `Coord`, `ClipMap`, `findPath`, `MovementQueue`, `SymbolRegistry`). `@open592/content` hosts pure gameplay modules and developer tools backed by strict YAML 1.2 symbol/location tables under `data/` (zero magic cache IDs in content code). `@open592/assets` serves HTTP assets and `jav_config.ws`, `@open592/coordinator` owns SQL persistence and cross-world leases, and `@open592/world` mounts `@open592/engine` + `@open592/content` behind TCP/JS5/login/GPI adapters (`GameSession`, `encodePlayerEffects`)—validating every registered YAML symbol against the revision-592 cache reference tables at startup and never touching SQL directly.
- **Deterministic multi-phase tick scheduling & synchronous `ActionQueue`:** Wall-clock timers (`setTimeout`, `setInterval`) are forbidden inside `packages/protocol/src/`, `packages/engine/src/`, and `packages/content/src/` by `open592/no-timers-in-engine`. Each 600ms `World.tick()` advances in lockstep phases (`Clock` → `Actions` → `Movement` → `Sync/GPI` → `Cleanup`) so all entities finalize positions before any client encodes `PLAYER_INFO`. Multi-tick gameplay actions (teleports, skilling, dialogues, cutscenes) run as synchronous TypeScript generators (`function*` + `yield delay(n)` / `yield waitUntil(pred)`) on `Player.queue` with `weak`, `normal`, `strong`, `soft`, and `long` priorities.
- **Off-tick I/O:** JS5 cache serving, HTTP asset delivery, RSA login decryption, periodic player checkpoints, and graceful shutdown flushes stay isolated from the 600ms game tick loop.

## Implemented Services

| Service         | Package                | Default Port(s)                                | Protocol & Behavior                                                                                                                         |
| --------------- | ---------------------- | ---------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------- |
| Asset Server    | `@open592/assets`      | `8000`                                         | Serves rewritten `jav_config.ws` (`modewhere` / `worldid` overrides), client/loader jars, and historically bounded re-deflated `.lib` files |
| Coordinator     | `@open592/coordinator` | `43600` (`/healthz`, `/rpc`)                   | Authoritative SQLite/PostgreSQL accounts, exclusive `leaseEpoch` locks, live world directory, suitability routing, and eviction sweeping    |
| Game World      | `@open592/world`       | `43594` (`LIVE`) or `40000 + worldId` (`WTQA`) | Multiplexes JS5 (`15`), JAGGRAB (`17`), account creation (`20-22`), world list (`23`), lobby (`24`), and world login (`14`) + GPI/collision |
| Dev Composition | `@open592/server`      | `8000` + `40001`/`40002` or `43594`            | `ClusterRuntime` (`just server` defaults to 2-world `WTQA`; `just server-live` runs single-world `LIVE`)                                    |

## Topologies & Configuration

`server/src/main.ts` hosts a single unified `ClusterRuntime` (1 embedded Coordinator, 1 optional `AssetServer`, and `N >= 1` `WorldRuntime`s over Cap'n Web `InProcessTransport` or WebSocket RPC) configured by `server/src/topology.ts`:

- **Multi-world `WTQA` dev default (`just server` / `--preset wtqa-multi`):** Boots one Coordinator with `DevAutoCreateAuthenticator`, one `WTQA` (`modewhere=2`, `worldid=1`) `AssetServer` on `:8000`, World 1 (`127.0.0.1:40001`, Members), and World 2 (`127.0.0.1:40002`, Free) so macOS, Linux, and Windows can hop between worlds on loopback with FPS overlay and dev console enabled out of the box.
- **Single-world `LIVE` preset (`just server-live` / `--preset single-live`):** Boots one Coordinator, `AssetServer` (`modewhere=0`), and one `WorldRuntime` on `:43594`.
- **Shared `ClusterTopology` environment overrides:** Both presets honor `OPEN592_PRESET`, `OPEN592_HOST`, `OPEN592_PUBLIC_HOST`, `OPEN592_HTTP_PORT`, `OPEN592_GAME_PORT`, `OPEN592_WORLD_ID`, `OPEN592_AUTH_MODE` (`dev-auto-create` | `strict`), `OPEN592_SQLITE_PATH`, `OPEN592_MODEWHERE`, `OPEN592_DEFAULT_RIGHTS` (defaults to `2` JMod on `LOCAL`/`WTQA` dev auto-create, `0` otherwise; see [Developer Tools Architecture](/architecture/developer-tools/)), `OPEN592_NONFREE_DIR`, `OPEN592_CACHE_DIR` (defaults to `open592-nonfree/cache/original`), `OPEN592_KEYS_PATH` (defaults to `<cacheDir>/keys.json`), `OPEN592_MAP_PATCHES_DIR` (defaults to `<cacheDir>/../map-patches`), `OPEN592_ORIGINAL_CACHE_ONLY` (`1`/`true` disables the map-patch overlay), and optional `OPEN592_RSA_*` overrides.
- **Standalone distributed deployment (`just coordinator` + `just world`):** Run `just coordinator` with `OPEN592_COORDINATOR_PORT`, `OPEN592_COORDINATOR_TOKEN`, and `OPEN592_DATABASE_URL` (PostgreSQL) or `OPEN592_SQLITE_PATH`, then connect one or more `just world` processes via `OPEN592_WORLD_ID`, `OPEN592_GAME_PORT`, `OPEN592_WORLD_MEMBERS`, `OPEN592_COORDINATOR_URL`, `OPEN592_COORDINATOR_TOKEN`, `OPEN592_CACHE_DIR`, and optional `OPEN592_MAP_PATCHES_DIR` / `OPEN592_ORIGINAL_CACHE_ONLY`.

## Revision-592 Cache & Map-Patch Overlay

`CacheStore` reads the unmodified historical revision-592 disk store from `open592-nonfree/cache/original/` (`main_file_cache.dat2` + `.idx0..29` + `.idx255` + `keys.json`, byte-identical to OpenRS2 `runescape/261`, where `80,341 / 80,448` groups — `99.867%` — are cryptographically original rev-592 bytes) without ever mutating on-disk archives:

- **Audited in-memory overlay (`map-patches/`):** The `73` surface `l<x>_<z>` scenery groups lacking original rev-592 XTEA keys (`11` mathematically proven empty 21-byte rev-592 containers + `62` audited RS2 donor reconstructions verified against rev-592 Archive 16 `LocType` IDs and Archive 23 world-map data) live alongside the original cache in `open592-nonfree/cache/map-patches/`. On startup, `loadMapPatchOverlay()` verifies each `.dat` container's SHA-256 and wire CRC-32 against `manifest.json`, bringing surface map coverage to `1,376 / 1,376` (`100.00%`).
- **Synthesized reference table & zero XTEA keys:** `CacheStore` serves patched Archive 5 groups from memory, synthesizes an updated `(255, 5)` reference table (`version 887 -> 888`, preserving all group/file name hashes while updating patched CRCs and versions) that propagates automatically into `(255, 255)`, and clears any XTEA key overrides on patched map squares so both `MapSquareStore` and `REBUILD_NORMAL` treat them as unencrypted (`[0, 0, 0, 0]`). Set `OPEN592_ORIGINAL_CACHE_ONLY=1` to serve strictly raw `cache/original/` bytes.
- **Extended-smart loc decoding:** `decodePlacedLocs()` uses `32767`-chained extended smarts matching rev-592 client `Packet.gSmartsExtend()` (`MapSquare.java`), ensuring regions with large `locId` deltas (such as `l55_89`) decode cleanly for server collision.

## Collision & Pathfinding

`@open592/engine` implements the 4-plane 104×104 scene collision grid (`ClipMap`) and BFS pathfinder (`findPath`, `canStep`), fed by `@open592/world`'s `ClipSource` from the same Archive 5 terrain/loc streams and Archive 16 `LocType` definitions as the revision-592 client, using three bit tiers per tile:

| Tier   | Shift   | Bits                        | Populated When                                                                 | Purpose                                                              |
| ------ | ------- | --------------------------- | ------------------------------------------------------------------------------ | -------------------------------------------------------------------- |
| Tier 1 | `<< 0`  | `0x1..0x80`, `0x100`        | Any wall/solid loc with `clipType != 0`                                        | Authoritative physical movement (`findPath`, `canStep`, `isBlocked`) |
| Tier 2 | `<< 9`  | `0x200..0x10000`, `0x20000` | `blockProjectile` is true (not cleared by opcode 17 or 18)                     | Projectile and line-of-sight obstruction                             |
| Tier 3 | `<< 22` | `0x400000..0x40000000`      | `blockRoute` is true (not cleared by Archive 16 opcode 74 `breakroutefinding`) | Client-style route-blocker layer used for across-counter routing     |

Tile-wide bits `0x40000` (`FLOOR_DECORATION`, written for shape-22 locs with `clipType === 1`) and `0x200000` (`BLOCKED_TILE`, terrain flag bit 0) block movement across both Tier 1 and Tier 3.

### Archive 16 Opcode 74 (`breakroutefinding`)

Interactable bank booths (e.g. Falador `11758`, Lumbridge `36786`, Draynor `2213`, Varrock `11402`, Al Kharid `35647`), pub bars, shop counters, closed border-guard doors/gates, and invisible chasm barriers carry Archive 16 opcode 74. On the client, `LocTypeList.get()` zeroes `clipType` for opcode-74 locs so local route prediction does not reject clicks aimed at NPCs behind a counter. On the authoritative server, `decodeLocDefinition` keeps `clipType` and `blockProjectile` intact and clears only `blockRoute` (omitting Tier 3 while preserving Tier 1 `OCCUPIED` / wall flags). Both `findPath` and `canStep` enforce Tier 1 flags, stopping players cleanly adjacent to bank booths and immediately reconciling any client-predicted minimap flag via `SET_MAP_FLAG`.

## GPI Player Synchronization (`PLAYER_INFO`)

`PlayerInfoEncoder` emits 4-pass skip-encoded `PLAYER_INFO` (opcode `97`) updates matching `PlayerInfo.decodeLocalPlayerUpdate` and `decodePlayerUpdateMask`:

- **Modular delta teleports (movement mode `3`):** Both the compact 12-bit form (`dx, dz` in `[-16, +15]`) and 30-bit form (`(dPlane << 28) | (dX << 14) | dZ`) encode deltas relative to the player's last synchronized position (`lastSyncedX/Z/Plane`), which stays invariant even when `REBUILD_NORMAL` shifts `sceneBaseX`/`sceneBaseZ` on the same tick.
- **Instant snap vs. interpolated move (`TEMP_MOVE_TYPE = 127`):** When extended masks are present on a movement tick, the client defers position updates into `PlayerEntity.deferredMoveX`/`deferredMoveZ` (client `lh.java`, distinct from `@open592/engine`'s domain `Player`) and snaps via `PlayerEntity.teleport(...)` only when mask `0x200` carries `MOVE_TYPE.TELEPORT` (`127`); without it, the client calls `PlayerEntity.move(...)` and slides across tiles.
- **Extended-update mask order:** Multi-byte masks chain through continuation bits `0x4` (byte 2) and `0x2000` (byte 3), serialized in client decode order:

| Mask      | Name             | Wire Encoding                                                       |
| --------- | ---------------- | ------------------------------------------------------------------- |
| `0x40`    | `FACE_DIRECTION` | `p2(yaw)` (14-bit facing angle)                                     |
| `0x400`   | `SAY`            | `pjstr(text)` (overhead chat)                                       |
| `0x40000` | `SPOTANIM_2`     | `p2Alt1(id)`, `p4Alt3((height << 16) \| delay)`, `p1Alt2(rotation)` |
| `0x1`     | `MOVE_TYPE`      | `p1Alt2(speed)` (`0` crawl, `1` walk, `2` run)                      |
| `0x1000`  | `SPOTANIM_1`     | `p2Alt1(id)`, `p4((height << 16) \| delay)`, `p1Alt3(rotation)`     |
| `0x8`     | `ANIM`           | `p2(seqId)` (`0xFFFF` resets), `p1(delay)`                          |
| `0x200`   | `TEMP_MOVE_TYPE` | `p1Alt2(speed)` (`127` = instant teleport snap)                     |
| `0x20`    | `APPEARANCE`     | `p1(len)`, `pbytes(blob)`                                           |
