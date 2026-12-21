---
title: Server Architecture
description: Authoritative TypeScript revision 592 server built on Node.js 26 LTS and TypeScript 7.
---

## Design Principles

The `server/` workspace implements the revision 592 game world, login handshake, and JS5 cache service in TypeScript targeting 2,000 concurrent players on a deterministic 600ms tick loop:

- **Strict `engine/` vs. `content/` boundary:** `server/src/engine/` owns networking, codecs, ISAAC, collision, pathfinding, GPI/GNI, persistence, and the tick scheduler. Content scripts live outside engine internals behind typed APIs.
- **Deterministic tick scheduling:** Wall-clock timers (`setTimeout`, `setInterval`) are forbidden inside `server/src/engine/` by the custom `open592/no-timers-in-engine` Oxlint rule.
- **Off-tick I/O:** JS5 cache serving, RSA login decryption, and database persistence stay isolated from the 600ms game tick loop.
