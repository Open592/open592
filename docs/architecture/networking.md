---
title: Networking Architecture
description: Revision 592 multiplexed TCP services, JS5 cache streaming and local disk storage, RSA/ISAAC login handshakes, and framed game packets.
---

## Transport & Service Multiplexing

Revision 592 uses two endpoints: an HTTP asset server (`:8000` in dev) serving `jav_config.ws` and client jars, and a single multiplexed TCP port (`:43594`, fallback `:443` in `LIVE`, or `40000 + worldId` such as `:40001`/`:40002` in `WTQA` dev) routed by the first handshake byte (`LoginProt`):

```mermaid
flowchart TD
  Client["Client (BufferedSocket + PingRequester)"] -->|"HTTP :8000"| HTTP["HTTP Asset Server (jav_config.ws, jars, .lib)"]
  Client -->|"TCP :43594 / :40000+id"| Mux["First-Byte Service Demux (TcpGameServer)"]
  Mux -->|"15"| JS5["JS5 Update Stream (Js5NetQueue)"]
  Mux -->|"17"| JAG["JAGGRAB Fallback (ASCII path fetch)"]
  Mux -->|"20-22"| Create["Account Creation (AccountCreationManager)"]
  Mux -->|"23"| WL["World List (GWCWorld / GWCLocation)"]
  Mux -->|"24"| Lobby["World Suitability Check (RSA -> 101 redirect)"]
  Mux -->|"14"| World["World Login (16/18 -> ISAAC GameSession)"]
```

| Byte    | `LoginProt`                 | Payload                  | Purpose                                                                                                                            |
| ------- | --------------------------- | ------------------------ | ---------------------------------------------------------------------------------------------------------------------------------- |
| `14`    | `INIT_GAME_CONNECTION`      | `u8 nameHash`            | Requests 8-byte login seed before opcode `16` (`GAMELOGIN`) or `18` (`RECONNECT_LOGIN`)                                            |
| `15`    | `INIT_JS5REMOTE_CONNECTION` | `u32 build (592)`        | Opens persistent 4-byte-request / 512-byte-block JS5 cache stream                                                                  |
| `17`    | _(JAGGRAB)_                 | `"JAGGRAB /<file>\n\n"`  | Legacy non-HTTP fallback for client pack200/library archives                                                                       |
| `20–22` | `CREATE_*`                  | DOB / Base37 / RSA+XTEA  | Account creation validation and registration (`AccountCreationManager`: `CREATE_CHECK_DOB`, `CREATE_CHECK_NAME`, `CREATE_ACCOUNT`) |
| `23`    | `REQUEST_WORLDLIST`         | `u32 checksum`           | Downloads GWC country table (`GWCLocation`) and world entries (`GWCWorld.fetchWorldList`)                                          |
| `24`    | `CHECK_WORLD_SUITABILITY`   | `u8 len`, `u16 592`, RSA | Authenticates lobby credentials (`LoginManager.processWorldSuitability`) and redirects via status `101` + `u16 worldId`            |

**Client socket transport:** `BufferedSocket` wraps `java.net.Socket` (`TCP_NODELAY`, 30 s `SO_TIMEOUT`) with a 5,000-byte circular outbound ring drained by a `SignLink` writer thread. On shutdown or fault, `breakConnection()` swaps in `BreakInputStream` / `BreakOutputStream`. `PingRequester` measures per-world latency asynchronously via `jagmisc.ping`.

## JS5 Cache Delivery & Local Disk Store

All 30 game archives (`0..29`) flow through a two-tier disk-and-network pipeline bootstrapped by `Js5MasterIndex` fetching `(255, 255)` for per-archive `{crc32, version}` pairs:

```mermaid
flowchart LR
  App["Client Loaders (Js5[0..29])"] --> Unpack["Decompress (Raw/BZip2/GZIP) + XTEA + ce DirectBuffer"]
  Unpack --> Prov["Js5CachedResourceProvider (CRC32 + version verify)"]
  Prov -->|"Disk hit / write-back"| DiskQ["Js5DiskCache (worker thread)"]
  DiskQ --> Local["Js5LocalCache (.idx 6B -> .dat2 520B sectors)"]
  Local --> BRAF["BufferedRandomAccessFile -> SignLink BufferedFile"]
  Prov -->|"Miss / prefetch"| NetQ["Js5NetQueue (20 urgent + 20 prefetch)"]
  NetQ <-->|"4B req / 512B chunks + XOR"| Server["JS5 Server (Service 15)"]
```

- **Wire framing:** Client requests are 4 bytes `[op, archive, groupHi, groupLo]`: `0` prefetch, `1` urgent, `2`/`3` logged-in/out state, `4` XOR obfuscation key, `6` connection start, `7` drop active requests. Responses carry an 8-byte header (`archive`, `group`, `compression | (prefetch ? 0x80 : 0)`, `u32 length`) with `0xFF` separator bytes every 512 bytes.
- **CRC & XOR recovery:** Every downloaded container is checked against `Js5Index.groupChecksums`. On mismatch, `Js5NetQueue.recordCrcFailure()` closes the socket, picks a random non-zero `xorKey`, reconnects, and sends opcode `4` so subsequent bytes are XOR-obfuscated against transparent proxies.
- **Local storage & unpacking:** `Js5LocalCache` stores 6-byte `[u24 len, u24 firstSector]` index records in `main_file_cache.idx*` linked into 520-byte sectors (`8B` header + `512B` payload) inside `main_file_cache.dat2`. `wu.decompressJs5Container` unpacks raw (`0`), BZip2 (`1`), and GZIP (`2` via `GzipDecompressor`) containers; map scenery (`l<x>_<z>`) decrypts first with 32-round XTEA (`Packet.tinyKeyDecrypt`). Buffers > 136 bytes are wrapped off-heap via reflective `Class.forName("ce")` (`ByteArrayCopier`).
- **In-memory Archive 5 map-patch synthesis:** When `CacheStore` loads `open592-nonfree/cache/map-patches/`, it substitutes the `73` unencrypted `l<x>_<z>` containers in memory, increments their per-group versions and wire CRC-32 checksums in a synthesized `(255, 5)` reference table (`version 887 -> 888`), propagates the updated table CRC/version into `(255, 255)`, and sends `[0, 0, 0, 0]` XTEA keys in `REBUILD_NORMAL` so clients automatically invalidate stale encrypted disk copies and stream the patched squares cleanly without mutating `cache/original/`.

## Login Handshake & ISAAC Keying

```mermaid
sequenceDiagram
  participant C as Client
  participant S as Server (:43594)
  C->>S: [24] len, build=592, RSA(magic=10, user, pass)
  S-->>C: [101] u16 worldId (14)
  C->>S: [14] u8 nameHash
  S-->>C: [0] u64 serverSeed
  C->>S: [16/18] u16 len, build=592, display, UID, 30 CRCs, RSA(10, isaacSeed[4], user, pass)
  Note over C,S: Client->Server ISAAC = isaacSeed[4]<br/>Server->Client ISAAC = isaacSeed[4] + 50
  S-->>C: [2] OK + 10 info bytes (rights, selfIndex, member)
  S-->>C: [REBUILD_NORMAL] 4608B GPI init + region XTEA keys
  S-->>C: Login burst (IF_OPENTOP, IF_OPENSUB, CS2, 24x UPDATE_STAT, varps, PLAYER_INFO)
```

- **Client login & host split:** `LoginManager` maintains two endpoint pairs: `worldHost:activeEntryPort` for world-list (`23`) and world-suitability (`24`), and `js5Host:activeGamePort` (updated by `GWCWorld.switchWorld`) for JS5 (`client.processJs5Connection`), world login (`LoginManager.processLogin`), and account creation (`AccountCreationManager.process`). Each retries across primary/fallback ports (`43594`/`443` live, `40000+id`/`50000+id` dev).
- **RSA substitution:** `ed.rsaExponent` and `ClientTriggerType.rsaModulus` are rewritten at build time by the pipeline's `protocol.rsa-key` transformer to match the development/deployment server's RSA-512 keypair.
- **Strict stream sync:** Both sides advance their `Isaac` PRNG on every packet opcode. On the server, `InboundPacketReader` validates every deciphered opcode against `CLIENT_PACKET_SIZES` and closes immediately on desynchronization.

## In-Game Packet Framing & 600ms Tick Loop

- **Codec hierarchy:** `Packet` implements 59 wire codecs (big/little/middle-endian `_alt1..3`, unsigned/signed smarts, 7-bit varints, CP1252 strings, `gjstr2`, `pSize1/2/4`, CRC-32, XTEA, RSA). `IsaacPacket` adds opcode encryption (`p1Enc`, `isNextOpcodeTwoBytes`, `gSmart1or2Enc`), `gArrayBufferEncrypted`, and bit-level access (`initBitAccess`/`gBit`/`bitsLeft`/`finishBitAccess`) for GPI updates. `Huffman` (archive 10) compresses chat text.
- **Protocol descriptors:**
  - `ClientProt` (`0..81`, written via `PingRequester.writePacket` into `ab.outBuffer`): 1-byte ISAAC-masked opcode, fixed or `u8` var-byte payload (`MOVE_GAMECLICK`, `MOVE_MINIMAPCLICK`, `IF_BUTTON1..10`, `OPLOC1..5`, `WINDOW_STATUS`, `NO_TIMEOUT`).
  - `ServerProt` (`0..109`, table in `ServerProt.values`, read into `hh.inBuffer`): 1-or-2-byte ISAAC-masked opcode (`>= 128` spans two bytes), sized as fixed (`>= 0`), `u8` (`-1`), or `u16` (`-2`).
  - `ZoneProt` (`15` sub-opcodes): zone-relative map/object/projectile updates batched inside `UPDATE_ZONE_PARTIAL_ENCLOSED` (`ServerProt` 8).
- **Tick loop:** Once logged in, `WorldRuntime` drives `@open592/engine`'s deterministic 600 ms `World.tick()` across all players (`Clock` → `Actions` → `Movement` → `Sync/GPI` → `Cleanup`; see [Content and Engine Architecture](/architecture/content-and-engine/) and [Server Architecture](/architecture/server/)), while each player's `GameSession` drains `PlayerEffect` intents, emits `SET_MAP_FLAG` / `REBUILD_NORMAL` on scene thresholds, and streams 4-pass skip-encoded `PLAYER_INFO` GPI frames decoded by `PlayerInfo` (`decodeGpiLogin`, `decodePlayerPositions`, `decodeLocalPlayerUpdate`, `decodeOutsidePlayerUpdate`, `decodePlayerMasks`) and `ExternalPlayerInfo`. See [SignLink Architecture](/architecture/signlink/) for socket thread delegation and [Client Pipeline Architecture](/architecture/client-pipeline/) for Stage 3 RSA key substitution.
