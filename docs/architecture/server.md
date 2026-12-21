---
title: Server Architecture
description: Authoritative TypeScript revision 592 server built on Node.js 26 LTS and TypeScript 7.
---

## Design Principles

The `server/` workspace implements the revision 592 game world, login handshake, HTTP asset server, and JS5 cache service in TypeScript targeting 2,000 concurrent players on a deterministic 600ms tick loop:

- **Strict `engine/` vs. `content/` boundary:** `server/src/engine/` owns packet buffers, CP-1252/bit codecs, ISAAC ciphers, textbook RSA decryption, XTEA map keys, opcodes, and tick scheduling. Runtime networking (`runtime/`), HTTP asset delivery (`http/`), JS5/JAGGRAB streaming (`cache/`, `js5/`), login (`login/`), and world sessions (`world/`) compose cleanly around the engine primitives.
- **Deterministic tick scheduling:** Wall-clock timers (`setTimeout`, `setInterval`) are forbidden inside `server/src/engine/` by the custom `open592/no-timers-in-engine` Oxlint rule.
- **Off-tick I/O:** JS5 cache serving, HTTP asset delivery, and RSA login decryption stay isolated from the 600ms game tick loop.

## Implemented Services

| Service           | Port    | Protocol & Behavior                                                                                                                  |
| ----------------- | ------- | ------------------------------------------------------------------------------------------------------------------------------------ |
| HTTP Asset Server | `8000`  | Serves rewritten `jav_config.ws`, client/loader jars, and historically bounded `.lib` assets (with pure-TS high-ratio deflate)       |
| JS5 Update Server | `43594` | Service `15` handshake (`build 592`), synthesized 30-archive master index (`255/255`), and priority/prefetch chunk framing           |
| JAGGRAB           | `43594` | Service `17` legacy fallback responder                                                                                               |
| World List        | `43594` | Service `23` world-list packet advertising the configured world ID and player count                                                  |
| Lobby & World     | `43594` | Service `24` lobby RSA redirect (`101`) and Service `14` RSA/ISAAC login into Lumbridge with 4-plane collision, BFS pathing, and GPI |

## Configuration

The server reads `OPEN592_HOST`, `OPEN592_PUBLIC_HOST`, `OPEN592_HTTP_PORT`, `OPEN592_GAME_PORT`, `OPEN592_WORLD_ID`, `OPEN592_NONFREE_DIR`, `OPEN592_CACHE_DIR`, `OPEN592_KEYS_PATH`, and optional `OPEN592_RSA_*` overrides via `server/src/config.ts`, defaulting to local loopback (`127.0.0.1`, HTTP `:8000`, TCP `:43594`, world `14`) with the development RSA-512 keypair matching the client pipeline's `protocol.rsa-key` transformer.
