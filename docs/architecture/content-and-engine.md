---
title: Content and Engine Architecture
description: Pure deterministic simulation kernel (@open592/engine), synchronous generator ActionQueue, declarative YAML 1.2 data registries, and composable content modules (@open592/content).
---

## Layer Boundaries & Separation of Concerns

Open592 separates the pure simulation kernel (`@open592/engine`), gameplay content (`@open592/content`), declarative cache registries (`data/`), and network/persistence adapters (`@open592/world`) behind strict, linter-enforced one-way boundaries (see [Monorepo Architecture](/architecture/monorepo/) and [Coding Standards and Linting](/engineering/coding-standards/)):

```mermaid
flowchart TD
  DATA["data/ (Strict YAML 1.2 ids & landmarks)"] --> CONT["@open592/content (Pure gameplay modules & dev tools)"]
  CONT --> ENG["@open592/engine (World, Player, ActionQueue, ContentRegistrar, collision, symbols)"]
  ENG --> PROTO["@open592/protocol (Wire codecs, opcodes, PlayerSnapshot, TickClock)"]
  WORLD["@open592/world (TCP/JS5/GPI adapters, symbolValidator, GameSession)"] --> CONT
  WORLD --> ENG
  WORLD --> PROTO
  WORLD -.->|"Cap'n Web RPC (never direct SQL)"| COORD["@open592/coordinator"]
```

- **Zero timers & zero I/O in pure layers:** `open592/no-timers-in-engine` forbids `setTimeout`/`setInterval` inside `packages/protocol/src/`, `packages/engine/src/`, and `packages/content/src/`. `open592/layer-boundaries` forbids sockets, HTTP, `ws`, and `capnweb` in those layers, prevents `@open592/engine` from importing `@open592/content` or `services/*`, and prevents `@open592/content` from importing `services/*`.
- **Headless testability:** Because neither `@open592/engine` nor `@open592/content` touches sockets, SQL, or wall-clock timers, entire multi-tick gameplay workflows (teleports, pathfinding, RBAC commands, interface locking, and logout fast-forwarding) execute deterministically in millisecond Vitest unit tests via `new World(...)` and `world.tick()`.

## Deterministic Simulation Kernel (`@open592/engine`)

### Canonical 5-Phase `World.tick()` Loop

Every `World` instance is self-contained (zero process-wide singletons) and advances all active players in deterministic slot order (`1..2047`) across five lockstep phases every 600 ms:

```mermaid
flowchart LR
  P1["1. Clock<br/>TickClock.advance()"] --> P2["2. Actions<br/>Player.queue.tick() + onActionTick"]
  P2 --> P3["3. Movement<br/>MovementQueue.stepTick() vs ClipMap"]
  P3 --> P4["4. Sync / GPI<br/>GameSession.onSync() + PlayerEffect flush"]
  P4 --> P5["5. Cleanup<br/>Player.markSynced() + clearTick()"]
```

1. **Clock:** Increments the monotonic `TickClock` cycle counter.
2. **Actions:** Steps each player's `ActionQueue` (`Player.queue.tick()`) and optional transport hook (`onActionTick`). Any player with an active `strong` action is recorded as movement-locked for the tick.
3. **Movement:** Steps `MovementQueue.stepTick(player, clipMap)` against the active 104×104 `ClipMap` for unlocked players, producing walk/run directions and deciding whether to clear the client's minimap flag.
4. **Sync / GPI:** Invokes each player's `onSync(player, clearMinimapFlag)` transport adapter (`GameSession` in `@open592/world`) after _every_ entity has finalized its tick position, flushing queued `PlayerEffect` intents, `REBUILD_NORMAL`, `SET_MAP_FLAG`, and 4-pass `PLAYER_INFO` updates.
5. **Cleanup:** Advances `lastSyncedX/Z/Plane` (`markSynced()`) and resets per-tick GPI flags, animations, spot-animations, and step buffers (`clearTick()`).

### Domain `Player` vs. Client `PlayerEntity`

The server's domain `Player` (`packages/engine/src/player.ts`) is distinct from the client's `PlayerEntity` (`lh.java`). Domain `Player` never holds a socket or packet buffer; instead it composes focused sub-objects (`PlayerState`, `PlayerInterfaces`, `MovementQueue`, `ActionQueue`, `PlayerMessenger`) and emits transport-agnostic **`PlayerEffect`** intents drained by `@open592/world`'s `encodePlayerEffects` during Phase 4:

| `PlayerEffect` Kind | Engine Trigger                               | Wire Packet (`@open592/world`)           |
| ------------------- | -------------------------------------------- | ---------------------------------------- |
| `message`           | `player.messages.sendGame` / `console.print` | `MESSAGE_GAME (26)` (CP1252 chunked)     |
| `stat`              | `player.setSkill` / `player.setAllSkills`    | `UPDATE_STAT (38)`                       |
| `varp`              | `player.setVarp`                             | `VARP_SMALL (35)` / `VARP_LARGE (39)`    |
| `varbit`            | `player.setVarbit`                           | `VARBIT_SMALL (2)` / `VARBIT_LARGE (84)` |
| `varc`              | `player.setVarc`                             | `VARC_SMALL (65)` / `VARC_LARGE (104)`   |
| `run_energy`        | `player.setRunEnergy`                        | `UPDATE_RUNENERGY (12)`                  |
| `sound`             | `player.playSound`                           | `SYNTH_SOUND (19)`                       |
| `minimap_flag`      | `player.setMinimapFlag` / `clearMinimapFlag` | `SET_MAP_FLAG (75)`                      |
| `rebuild_scene`     | `player.forceRebuildScene`                   | `REBUILD_NORMAL (72)`                    |
| `if_open_sub`       | `player.openInterface`                       | `IF_OPENSUB (62)`                        |
| `if_close_modal`    | `player.closeInterfaces`                     | `IF_CLOSESUB (82)`                       |
| `run_cs2`           | `player.interfaces.runClientScript`          | `RUNCLIENTSCRIPT (27)`                   |
| `debug_triggers`    | `player.interfaces.sendDebugTriggers`        | `DEBUG_SERVER_TRIGGERS (88)`             |
| `reboot_timer`      | Graceful drain (`UPDATE_REBOOT_TIMER`)       | `UPDATE_REBOOT_TIMER (92)`               |
| `logout`            | Clean logout / eviction disconnect           | `LOGOUT (33)`                            |

Visual GPI state (`anim`, `clearAnim`, `spotAnim`, `clearSpotAnim`, `telejump`, `setAppearance`) is staged directly on `Player` for Phase 4's `PlayerInfoEncoder` (see [Server Architecture](/architecture/server/)).

## Synchronous Generator `ActionQueue`

Multi-tick gameplay logic (teleports, skilling loops, cutscenes, dialogues) runs on `Player.queue` (`packages/engine/src/actionQueue.ts`) as **synchronous TypeScript generators** (`function*`) rather than `async`/`await` promises:

- **Deterministic execution order:** Each generator advances strictly inside Phase 2 of `World.tick()` with zero JS microtask queue interleaving.
- **Native cancellation & cleanup:** Calling `clearWeak()`, `clearByName()`, or `clearAll()` invokes `generator.return()`, running any `finally { ... }` blocks immediately to release locks or restore state.
- **Two suspension primitives:** `yield delay(ticks)` pauses for `N >= 1` 600 ms ticks; `yield waitUntil(predicate)` polls `predicate()` once per tick before resuming.

### Five-Priority Semantics

Matching Jagex RuneScript and Void queue semantics, every queued action declares one of five priorities:

| Priority | Enqueue Method | Closes Modals & Clears `weak` | Pauses While Modal Open | Locks Movement | On Logout (`World.removePlayer`) | Typical Use                                        |
| -------- | -------------- | ----------------------------- | ----------------------- | -------------- | -------------------------------- | -------------------------------------------------- |
| `weak`   | `queue.weak`   | No                            | Yes                     | No             | Cancelled (`return()`)           | Interruptible skilling, walking-cancelled actions  |
| `normal` | `queue.normal` | No                            | Yes                     | No             | Cancelled (`return()`)           | Standard interactions waiting for open dialogues   |
| `strong` | `queue.strong` | **Yes**                       | No                      | **Yes**        | Cancelled (`return()`)           | Teleports, agility obstacles, forced cutscenes     |
| `soft`   | `queue.soft`   | No                            | No                      | No             | Cancelled (`return()`)           | Passive timers, stat regen, background effects     |
| `long`   | `queue.long`   | No                            | Yes                     | No             | **Fast-forwarded to completion** | Must-complete grants/transitions before final save |

### Primitive Placement vs. Composable Presentation

The engine intentionally keeps `player.telejump(dest)` atomic—updating coordinates, clearing movement, flagging GPI type-3 delta teleport with `TEMP_MOVE_TYPE = 127`, and emitting `onTeleportLand`. All visual choreography (`tablet`, `standard`, `ancient`, `lunar`, `instant`) lives in `@open592/content` (`packages/content/src/magic/teleports.ts`) as composable `strong` generator presentations that evaluate `beforeTeleport` vetoes, play symbolic animations/spot-animations/sounds, `yield delay(...)`, call `player.telejump(dest)`, and clear arrival animations cleanly.

## Unified Content Registration (`ContentModule` & `ContentRegistrar`)

Every gameplay feature—including developer tools (`createDevToolsModule`)—implements `ContentModule` (`{ id, register(content) }`) and registers declaratively against a single `ContentRegistrar` without custom context bags:

| Hook                                                    | Purpose                                                                          |
| ------------------------------------------------------- | -------------------------------------------------------------------------------- |
| `onCommand(spec, handler)`                              | Registers a console/chat command with `STAFF_RIGHTS` RBAC and aliases            |
| `addCommandTriggerValidator(validator)`                 | Validates command names at registration time (e.g. `assertNoClientPrefixTrap`)   |
| `addIgnoredCommandPrefix(prefix)`                       | Silently ignores known client fallthrough prefixes (e.g. `"fps "`)               |
| `beforeTeleport(predicate)` / `onTeleportLand(handler)` | Vetoes teleports before costs/animations or reacts when any teleport lands       |
| `onLogin(handler)` / `onLogout(handler)`                | Runs domain initialization or cleanup when a player joins or leaves `World`      |
| `onLocOp(loc, option, handler)`                         | Binds scenery clicks (`Archive 16` symbol or ID) to synchronous or queued action |
| `onButton(interfaceId, componentId, handler)`           | Binds interface button clicks (`Archive 3` symbol or ID)                         |
| `onItemOp(item, option, handler)`                       | Binds inventory item interactions (`Archive 19` symbol or ID)                    |
| `onNpcOp(npc, option, handler)`                         | Binds NPC interactions (`Archive 18` symbol or ID)                               |

## Declarative YAML 1.2 Data & Startup Cache Validation

### Zero Magic Numbers (`data/` + Typed Unions)

Content modules never hardcode raw cache integers. Numeric IDs and named world landmarks live in strict **YAML 1.2** (Core schema) files under `data/`:

- `data/ids/anims.yaml` — Archive 20 `SeqType` IDs (e.g. `teleport_tablet_break: 9597`)
- `data/ids/spotanims.yaml` — Archive 21 `SpotAnimType` IDs (e.g. `teleport_tablet_glow: 1680`)
- `data/ids/sounds.yaml` — Archive 4 `SynthSound` IDs (e.g. `teleport_tablet_break: 965`)
- `data/locations.yaml` — Canonical landmarks and shorthand aliases (`lumbridge`, `grand_exchange` / `ge`, etc.)
- Future categories (`interfaces.yaml`, `varps.yaml`, `varbits.yaml`, `items.yaml`, `locs.yaml`, `npcs.yaml`) are loaded automatically by `populateSymbolsFromDataDir()` as soon as added.

`packages/content/src/data/yamlLoader.ts` parses every file with `yaml`'s `parseDocument(source, { schema: "core", uniqueKeys: true })`, rejecting duplicate keys, YAML 1.1 implicit booleans (`yes`/`no`/`on`/`off`), non-`snake_case` keys, and out-of-range coordinates. TypeScript constants (`ANIM_SYMBOL`, `SPOTANIM_SYMBOL`, `SOUND_SYMBOL`, `LANDMARK_SYMBOL` in `packages/content/src/data/symbols.ts`) provide compile-time autocomplete and type safety, while `packages/content/test/yamlData.test.ts` fails CI if the TypeScript constants drift from `data/**/*.yaml` in either direction.

### Startup Cache Verification (`symbolValidator.ts`)

When `WorldRuntime` boots with a revision-592 cache, `assertSymbolsValidInCache` (`services/world/src/cache/symbolValidator.ts`) verifies that every symbol registered in `world.symbols` resolves to an existing entry in the live JS5 reference tables before accepting logins, using the exact same bit-packing formulas as the deobfuscated client's `*TypeList` classes:

| Category    | JS5 Archive | Packing Formula                                           | Client Loader Reference |
| ----------- | ----------- | --------------------------------------------------------- | ----------------------- |
| `interface` | `3`         | Direct group (`groupId = id`)                             | `Component` loader      |
| `sound`     | `4`         | Direct group (`groupId = id`)                             | `SynthSound.decode`     |
| `varp`      | `2`         | Fixed group `16`, `fileId = id`                           | `VarPlayerTypeList.get` |
| `loc`       | `16`        | `groupId = id >>> 8`, `fileId = id & 0xFF` (256/group)    | `LocTypeList`           |
| `npc`       | `18`        | `groupId = id >>> 7`, `fileId = id & 0x7F` (128/group)    | `NpcTypeList`           |
| `item`      | `19`        | `groupId = id >>> 8`, `fileId = id & 0xFF` (256/group)    | `ObjTypeList`           |
| `anim`      | `20`        | `groupId = id >>> 7`, `fileId = id & 0x7F` (128/group)    | `SeqTypeList`           |
| `spotanim`  | `21`        | `groupId = id >>> 8`, `fileId = id & 0xFF` (256/group)    | `SpotAnimTypeList`      |
| `varbit`    | `22`        | `groupId = id >>> 10`, `fileId = id & 0x3FF` (1024/group) | `VarBitTypeList`        |

## Authoring a New Content Module

1. **Declare cache symbols:** Add any animation, spot-animation, sound, loc, NPC, item, or interface IDs to `data/ids/<category>.yaml` and mirror their names in `packages/content/src/data/symbols.ts`.
2. **Write a pure module:** Create `packages/content/src/<feature>/index.ts` exporting a `ContentModule` that registers hooks on `ContentRegistrar` and uses `player.queue.{weak,normal,strong,soft,long}` with `yield delay(n)` for multi-tick timing.
3. **Mount the module:** Add it to `createCoreContentModules()` in `packages/content/src/index.ts`.
4. **Test headlessly:** Write fast Vitest tests under `packages/content/test/` driving `new World({ symbols, modules })` tick-by-tick without booting TCP or SQL.
5. **Verify against cache & linters:** Run `just check` (enforcing `yamlData.test.ts`, `open592/no-timers-in-engine`, `open592/layer-boundaries`, and full typecheck/tests) and boot `just server` to confirm `assertSymbolsValidInCache` validates every new symbol against `open592-nonfree`.
