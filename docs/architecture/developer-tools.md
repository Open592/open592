---
title: Developer Tools Architecture
description: Revision 592 staff/moderator access levels, drop-down developer console, built-in client commands, diagnostic HUD overlays, and client-server cheat protocol.
---

## Access Levels & Environment Gates

Four independent axes control developer, QA, and moderator capabilities in the revision 592 client:

```mermaid
flowchart TD
  Where["ModeWhere (jav_config.ws)"] -->|"!= LIVE (WTQA/WTRC/WTWIP/LOCAL)"| Console["ClientConsole Unlocked + fpson Auto-On"]
  Where -->|"LIVE"| RightsGate["LoginManager.playerRights (Info Byte 0)"]
  RightsGate -->|"0 (Player)"| Locked["Console Locked"]
  RightsGate -->|"1 (PMod, &lt;img=0&gt;)"| PMod["Chat Mute Bypass + Teleport Hook Blocked on LIVE"]
  RightsGate -->|"&gt;= 2 (JMod, &lt;img=1&gt;)"| JMod["Console Unlocked + CS2 staffmodlevel (3316)"]
  ModByte["LoginManager.playerModLevel (Info Byte 1)"] -->|"5..6"| JuniorPMod["CS2 playermod (3323)=1 + Suggest 48h Mute"]
  ModByte -->|"7..9"| SeniorPMod["CS2 playermod (3323)=1 + Direct 48h Mute"]
  What["ModeWhat (jav_config.ws)"] -->|"WIP (2)"| WipOps["CS2 if_debug_* Opcodes (6700..6717)"]
```

| Axis                          | Source              | Values  | Client & CS2 Effects                                                                                                                                                               |
| ----------------------------- | ------------------- | ------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `LoginManager.playerRights`   | Login info byte `0` | `0`     | Normal player; no crown, subject to QuickChat and mute gates.                                                                                                                      |
| `LoginManager.playerRights`   | Login info byte `0` | `1`     | Player Moderator (`<img=0>` silver crown in chat packets); bypasses QuickChat/mute gates; satisfies `playerRights > 0` shortcut checks, though `executeCommand` blocks on `LIVE`.  |
| `LoginManager.playerRights`   | Login info byte `0` | `>= 2`  | Jagex Moderator (`<img=1>` gold crown); unlocks `ClientConsole` even on `ModeWhere.LIVE`; exposed to CS2 via opcode `3316` (`staffmodlevel`, else `0`).                            |
| `LoginManager.playerModLevel` | Login info byte `1` | `5..6`  | Junior PMod: CS2 `3323` (`playermod`) returns `1` (adds chat right-click `Report abuse` in scripts `84`/`89`); scripts `134`/`508` label interface `594` **"Suggest to mute..."**. |
| `LoginManager.playerModLevel` | Login info byte `1` | `7..9`  | Full PMod: CS2 `3324` (`playermodlevel`) returns `7..9`; Report Abuse interface `594` labels the checkbox **"Mute this player for 48 hours"**.                                     |
| `ModeWhere`                   | `jav_config.ws`     | `!= 0`  | `WTRC`, `WTQA`, `WTWIP`, `LOCAL`, `WTI` unlock `ClientConsole` for all players regardless of `playerRights` and auto-enable `ClientConsole.displayFps` on startup.                 |
| `ModeWhat`                    | `jav_config.ws`     | `WIP=2` | Unlocks CS2 `if_debug_*` opcodes `6700..6717` (`if_debug_getopenifcount`, `if_debug_getname`, `if_debug_getservertriggers`, `if_debug_button1..10`, `if_debug_target`).            |

## Developer Console (`ClientConsole`) & Wire Protocol

Revision 592 marks Jagex's transition from chatbox `::command` entry to the native drop-down console (`ClientConsole`, mapped from NXT `jag::RS2ClientConsole`):

```mermaid
sequenceDiagram
  participant User as Developer
  participant Con as ClientConsole
  participant Net as Game Server
  User->>Con: Press ` or section sign (167)
  Con->>Con: open() -> acquire Clipboard, fade alpha 0..102
  User->>Con: Type / Ctrl+V batch / PageUp history + Enter
  Con->>Con: print("--> " + cmd) then executeCommand(cmd, false)
  alt Built-in Client Command (63 handlers)
    Con->>Con: Execute locally -> print(result)
  else Unrecognized Command (gameState == 30) or JMod Shortcut
    Con->>Net: ClientProt.CLIENT_CHEAT (78): u8 fromShortcut, cp1252 cmd
    Net-->>Con: ServerProt.MESSAGE_GAME (26), kind=99, text (with \b tabs)
    Con->>Con: print(text) -> 500-line ring buffer (columnar \b layout)
  end
  opt WIP Interface Trigger Inspection
    Net-->>Con: ServerProt.DEBUG_SERVER_TRIGGERS (88) -> Component.serverTriggers
  end
```

- **Rendering & ring buffer (`ClientConsole.draw`, `ClientConsole.print`):** Renders a 350 px translucent indigo-slate overlay (`alpha << 24 | 0x332277`, fading in by `+6`/tick to `102`) with a 12 px right-hand scrollbar, blinking prompt cursor (`"--> "`), and 500-line ring buffer (`lines[0]` newest). `print()` splits on `\n`; `draw()` splits each line on `\b` (`0x08`) to render equal-width clipped columns automatically. CS2 runtime exceptions also print their stack trace here (`ScriptRunner.executeScript`).
- **Controls (`ClientConsole.processInput`, `ClientConsole.recallHistory`):**
  - **Open/Close:** Backtick `` ` `` or section sign `§` (`167`).
  - **History:** `Page Up` / `Page Down` (Jagex keycodes `104`/`105`, not Up/Down arrows) cycle prior `"--> "` lines.
  - **Clipboard:** `Ctrl+C` copies the entire console history (oldest to newest) to the AWT system clipboard; `Ctrl+V` appends a single line or **executes every `\n`-delimited line immediately as a batch macro**.
  - **Editing & Scroll:** `Enter` submits; `Left`/`Right`/`Home`/`End`/`Backspace`/`Delete` edit the caret; mouse wheel scrolls 5 lines per detent. Direct typing accepts `[0-9A-Za-z]` plus `:`, `,`, space, `_`, `-`, `+`, `[`, `]` (`Ctrl+V` bypasses this filter).
- **No built-in `--help` or Tab completion:** `VK_TAB` (keycode `80`) is ignored and no local `help` command exists—Jagex developers worked from memory, internal wikis, and clipboard macros. While logged out, unknown commands print `"Unrecogonised commmand when not logged in: <cmd>"`; while logged in, they fall through to `CLIENT_CHEAT`, enabling servers to provide `help` transparently.
- **Chatbox `::` transition:** CS2 `script_73` intercepts `::` prefixes in chat for JMods (`staffmodlevel() > 0`) and displays a red reminder to press `` ` `` (plus enables `Page Up`/`Page Down` chat history via `script_75`/`script_76`). Leftover QA `script_213` still emits `::setstat`/`::advancestat` through `MESSAGE_PUBLIC`.
- **Wire packets:**
  - **`ClientProt.CLIENT_CHEAT` (opcode `78`, varbyte `-1`):** `[u8 fromShortcut (0|1)][cp1252-nul command]`. `fromShortcut` is `1` for JMod world/map shortcuts and `0` for typed commands or CS2 opcode `5429` (`_docheat`).
  - **`ServerProt.MESSAGE_GAME` (opcode `26`, varbyte `-1`):** `[smart1or2 kind=99][u32 flags=0][u8 senderMask=0][cp1252-nul text]`. Payloads must stay `<= 255` bytes per packet; split long or multi-line server responses into multiple packets.
  - **`ServerProt.DEBUG_SERVER_TRIGGERS` (opcode `88`, varbyte `-1`):** `[u16 seq][u16 interfaceId][u16 startComp][u16 endComp][u24 triggerMask]...` writing `Component.serverTriggers` for WIP CS2 `if_debug_getservertriggers` (`6705`).

## JMod World Shortcuts & Diagnostic Overlays

### Interactive Teleport Shortcuts (`ClientConsole.sendTeleport`)

When `LoginManager.playerRights > 0`, three modifier interactions synthesize `"tele plane,mx,mz,lx,lz"` (`mx = x >> 6`, `mz = z >> 6`, `lx = x & 63`, `lz = z & 63`), log it to `stdout`, and call `executeCommand(cmd, true)` (requiring `rights >= 2` or non-`LIVE` to transmit):

| Shortcut                 | Surface               | Action                                                                       |
| ------------------------ | --------------------- | ---------------------------------------------------------------------------- |
| `Ctrl+Shift+Click`       | 3D scene or minimap   | Teleports to clicked tile on current plane (`GlFramebuffer`).                |
| `Ctrl+Click`             | Full-screen World Map | Teleports to clicked world-map coordinate (`client`).                        |
| `Ctrl+Shift+Mouse Wheel` | In-game viewport      | Steps player `plane` up or down (clamped `0..3`) at current `(x, z)` (`wa`). |

### On-Screen HUD & Visual Debuggers

| Toggle                      | State Field                            | Visual / Diagnostic Behavior                                                                                                                                                          |
| --------------------------- | -------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `fpson` / `fpsoff`          | `ClientConsole.displayFps`             | Top-right HUD: `Fps`, `Mem` (red `> 64 MiB`), `In`/`Out B/s`, `Offheap` (red `> 64 MiB`), `Cache` verified/progress %, `Particles active / total`. World Map shows `Fps` + `Mem`.     |
| `renderprofile` / `rp`      | `ClientConsole.renderProfile`          | Enables toolkit profiler counters and appends `Polys`, `Models`, `Ls` (static locs), `La` (animated locs), `NPC`, and `Pl` counts to the HUD.                                         |
| `showcolmap` / `hidecolmap` | `MiniMap.showCollisionMap`             | Paints Tier 3 collision tiles in magenta on the rebuilt minimap sprite.                                                                                                               |
| `rect_debug <0..3>`         | `ClientConsole.rectDebug`              | `0`: dirty-rect partial swap (Fixed mode); `1`: force full `swapBuffers()`; `2`: redraw all components every frame; `3`: tint active/pending dirty rects blue/red.                    |
| `qa_op_test`                | `ClientConsole.qaOpTest`               | One-way latch (`= true`): unhides interactive/container components, clamps size `>= 5x5` and bounds inside parent, caps transparency at `127`, reveals `Hidden-*` / `Hidden-use` ops. |
| `showocc` / `wallocc`       | `showOcclusion` / `forceWallOcclusion` | Toggles occlusion box visualization and forces wall occlusion volumes on map rebuild.                                                                                                 |
| `clipcomponents`            | `ClientConsole.clipComponents`         | Applies strict per-component scissor rectangles to UI text and 3D model widgets.                                                                                                      |
| `tween` / `nonpcs`          | `forceTween` / `hideNpcs`              | Forces sequence frame interpolation everywhere (`tween`) or hides all NPCs from rendering (`nonpcs`).                                                                                 |
| `shiftclick`                | `ClientConsole.shiftClickEnabled`      | Holding `Shift` left-clicks the second menu entry (default on in Stellar Dawn).                                                                                                       |

## Built-In Client Commands (63 Handlers)

`ClientConsole.executeCommand` implements **63** built-in command handlers (62 pre-`CLIENT_CHEAT` interceptors plus `fps <n>`, covering 64 command strings including the `rp` alias for `renderprofile`):

| Category         | Commands                                                                                                                                                                                                                                                                  | Notes & Quirks                                                                                                                                                                              |
| ---------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| **Performance**  | `fpson`, `fpsoff`, `fps <n>`, `renderprofile` (`rp`), `profilecpu`, `cpuusage <0..4>`, `mc <1..4>`, `performancetest`, `csprofileclear`, `csprofileoutputc`, `csprofileoutputt`                                                                                           | `fps <n>` is checked _after_ `CLIENT_CHEAT` (both sends to server and sets `1000 / n` ms locally outside `LIVE`). `performancetest` and `csprofile*` are stripped stubs in the release jar. |
| **Memory/Cache** | `systemmem`, `heap`, `gc`, `compact`, `pcachesize`, `cachespace`, `resetcache`, `resetminimap`                                                                                                                                                                            | `gc`/`compact` run 10x `System.gc()` and report heap KB; `cachespace` prints `I(s)`, `I(m)`, `O(s)` LRU occupancy.                                                                          |
| **Graphics/UI**  | `wm1`, `wm2`, `wm3`, `tk0`, `tk1`, `tk2`, `tk3`, `ot`, `gb`, `shadows <0..2>`, `textures`, `bloom`, `setba <n>`, `setparticles <n>`, `texsize <n>`, `rebuild`, `rect_debug <0..3>`, `qa_op_test`, `clipcomponents`, `tween`, `showocc`, `wallocc`, `nonpcs`, `shiftclick` | `wm1/2/3` select Fixed, Resizable, 1024x768 Fullscreen; `tk0..3` switch SafeMode, OpenGL, sw3d, D3D.                                                                                        |
| **World/Audio**  | `getcgcoord`, `getheight`, `getcamerapos`, `showcolmap`, `hidecolmap`, `cleartext`, `cls`, `soundstreamcount`                                                                                                                                                             | `getcamerapos` prints camera position & look target in `plane,mx,mz,lx,lz` + height format.                                                                                                 |
| **Network/Vars** | `clientdrop`, `clientjs5drop`, `serverjs5drop`, `breakcon`, `autoworld`, `pc <name> <msg>`, `savevarcs`, `scramblevarcs`, `getclientvarp <id>`, `getclientvarpbit <id>`                                                                                                   | `breakcon` faults sockets for 5 s across SignLink, game, and JS5; `scramblevarcs` fuzzes persistent varcs for QA.                                                                           |
| **Fault Tests**  | `errortest`, `nativememerror`                                                                                                                                                                                                                                             | Intentionally throws `RuntimeException` or `OutOfMemoryError("native(MPR")` (triggers SafeMode fallback).                                                                                   |

> **Server command naming constraint:** Sixteen client handlers match with `String.startsWith(...)` (`shadows`, `textures`, `setba`, `setparticles`, `rect_debug`, `bloom`, `mc`, `cachespace`, `pc`, `cpuusage`, `getclientvarpbit`, `getclientvarp`, `csprofileclear`, `csprofileoutputc`, `csprofileoutputt`, `texsize`). Never name a server command starting with any of these prefixes (especially `pc` or `mc`), or the client intercepts it before `CLIENT_CHEAT` is emitted.

## Open592 Server Implementation

### Privileges, RBAC & Unified Messaging

- **Single-path RBAC (`@open592/protocol/rights`):** `Player.privileges` wraps login info bytes `0` (`STAFF_RIGHTS`: `0` player, `1` PMod, `2` JMod) and `1` (`PLAYER_MOD_LEVEL`: `5..6` suggest mute, `7..9` direct mute) behind `player.hasRights(required)`, `player.isPlayerMod()`, and `player.isJagexMod()`. Every server command enforces `player.hasRights(cmd.minRights)` uniformly with zero environment-specific bypasses; `server/src/topology.ts` injects `DevAutoCreateAuthenticator` with `defaultRights = 2` (JMod) on `LOCAL` (`4`) and `WTQA` (`2`) (overridable via `OPEN592_DEFAULT_RIGHTS`; strictly `0` on `LIVE` or `StrictAuthenticator`).
- **Unified messaging (`PlayerMessenger` / `ConsoleOutput`):** Both chatbox lines (`sendGame`, `sendTyped`) and console output (`console.print`, `console.columns`, `console.table`, `console.error`) share varbyte-safe CP1252 chunking (`<= 235 B` payload per packet) over `MESSAGE_GAME` (`26`), with `kind = 99` and `\b` column delimiters for console tables.

### Unified Teleportation & Generator `ActionQueue`

`performTeleport` and `TELEPORT_PRESENTATIONS` (`packages/content/src/magic/teleports.ts`) separate atomic engine placement (`player.telejump(dest)`) from composable presentation generators (`function*` + `yield delay(n)`) executed on `Player.queue` (`@open592/engine` `ActionQueue`, see [Content and Engine Architecture](/architecture/content-and-engine/)) as `strong` actions. Every animation, spot-animation, synth sound, and landmark coordinate is loaded from strict YAML 1.2 registries under `data/` (`data/ids/{anims,spotanims,sounds}.yaml`, `data/locations.yaml`), referenced via compile-time typed symbol unions (`ANIM_SYMBOL`, `SPOTANIM_SYMBOL`, `SOUND_SYMBOL`, `LANDMARK_SYMBOL`), and validated against the revision-592 cache JS5 reference tables at world startup (`assertSymbolsValidInCache`). Instant JMod teleports, Magic Teletabs, and Spellbook teleports share the same `beforeTeleport` / `onTeleportLand` hooks, GPI type-3 modular deltas, `TEMP_MOVE_TYPE (0x200) = 127`, `ANIM (0x8)`, `SPOTANIM_1 (0x1000)`, and `SYNTH_SOUND (19)` while automatically closing modal interfaces, cancelling `weak` actions, and locking movement until arrival unlocks:

| Style      | Tick `0` (Depart)                                      | Mid Tick                                                     | Transfer & Arrival Tick                                           | Unlock         |
| ---------- | ------------------------------------------------------ | ------------------------------------------------------------ | ----------------------------------------------------------------- | -------------- |
| `instant`  | _(immediate)_                                          | —                                                            | Tick `0`: GPI delta + `TEMP_MOVE_TYPE=127`                        | `0`            |
| `tablet`   | `seq 9597` (71c) + `spot 1680` (71c) + `synth 965`     | Tick `1`: `seq 4731` (41c shrink into fire, finishes at 71c) | Tick `3`: GPI delta + `seq 9598` (52c emerge at destination)      | `5` (`seq -1`) |
| `standard` | `seq 8939` (190c) + `spot 1576` (190c) + `synth 200`   | —                                                            | Tick `3`: GPI delta + `seq 8941` (90c) + `spot 1577` (90c)        | `5`            |
| `ancient`  | `seq 9599` (172c, embedded synth) + `spot 1681` (167c) | —                                                            | Tick `6`: GPI delta + `TEMP_MOVE_TYPE=127` + `spot -1` + `seq -1` | `7`            |
| `lunar`    | `seq 9606` (219c) + `spot 1685` (219c)                 | —                                                            | Tick `6`: GPI delta + `TEMP_MOVE_TYPE=127` + `spot -1` + `seq -1` | `7`            |

### Built-In Server Commands (`@open592/content` + `CommandRegistry`)

`createDevToolsModule()` (`packages/content/src/devTools/`) registers all server console commands against `@open592/engine`'s unified `ContentRegistrar` (`onCommand` receiving `{ player, world, args, raw, fromShortcut }`, with zero custom context containers or session dependencies). Its `assertNoClientPrefixTrap` trigger validator rejects registrations colliding with any of the 16 `CLIENT_PREFIX_TRAPS` at startup, and client `fps <n>` fallthrough packets are silently ignored:

| Category        | Commands                                                                                                                                                                                      |
| --------------- | --------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| **Help**        | `help` (`--help`, `?`, `commands`), `help client` (lists all 63 client built-ins & shortcuts in columns)                                                                                      |
| **Navigation**  | `tele` (`tp`) `<x z [p] \| p,mx,mz,lx,lz \| landmark> [style]`, `tele list`, `pos` (`coords`), `up`, `down`                                                                                   |
| **Diagnostics** | `clip [x z [p]]`, `anim` (`seq`) `<id\|symbol\|reset> [delay]`, `gfx` (`spotanim`) `<id\|symbol\|reset> [h] [d] [slot]`, `sound` (`synth`) `<id\|symbol>`, `serverstats` (`stats`), `rebuild` |
| **Player / UI** | `setstat` (`advancestat`), `master`, `varp`, `varbit`, `varc`, `runenergy` (`energy`), `ifopen` (`inter`), `ifclose`, `cs2`, `triggers`                                                       |
