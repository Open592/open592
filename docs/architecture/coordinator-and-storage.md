---
title: Coordinator, RPC, and SQL Storage
description: Multi-world Coordinator architecture, Cap'n Web in-process and WebSocket RPC parity, dual-engine SQLite/PostgreSQL storage, and lease-epoch fencing.
---

## Multi-World Control Plane (`@open592/coordinator`)

Open592 separates cross-world authority from the 600ms game simulation loop (see [Monorepo Architecture](/architecture/monorepo/) and [Server Architecture](/architecture/server/)):

- **Coordinator (`services/coordinator`):** Implemented by `CoordinatorService`, `WorldDirectory`, `AccountAuthenticator` (`StrictAuthenticator` default vs. injected `DevAutoCreateAuthenticator`), and `CoordinatorRuntime`. Owns credential verification, account creation (`20-22`), exclusive player leases (`leaseEpoch`), the live `GWCWorld` directory (`23`), world suitability routing (`24`), periodic heartbeat-TTL world eviction, and SQL persistence. Exposes HTTP `/healthz` and Cap'n Web WebSocket `/rpc` when run standalone (`just coordinator`), or in-process Cap'n Web clients via `CoordinatorRuntime.createInProcessClient()`.
- **Game Worlds (`services/world`):** Implemented by `WorldRuntime`, `SessionCheckpointManager`, `TcpGameServer`, and `GameSession`. Own deterministic 600ms ticks, 4-plane collision/BFS pathing, `PlayerInfo` GPI framing, JS5 (`15`) / JAGGRAB (`17`), multiplexed TCP services `14`/`20-24`, off-tick fenced checkpointing, `UPDATE_REBOOT_TIMER (92)` graceful drain, and immediate self-fencing on Coordinator eviction. Run standalone via `just world` (`runStandaloneWorld`) or embedded via `just server` / `just server-live`.

## Transport-Agnostic Cap'n Web RPC (`@open592/coordinator-api`)

Worlds and entry services consume a single `CoordinatorClient` interface regardless of whether they run in one process or across separate hosts:

```mermaid
flowchart LR
  subgraph Dev["Dev / Tests (In-Process)"]
    W1["WorldRuntime"] --> M1["ManagedCoordinatorClient"]
    M1 --> S1["capnweb RpcSession"]
    S1 --> T1["InProcessTransport (serialized JSON queues + fault controls)"]
    T1 --> CS1["CoordinatorRpcRoot -> CoordinatorServiceHandler"]
  end

  subgraph Prod["Production / Browser Console (Networked)"]
    W2["WorldRuntime / Admin UI"] --> M2["ManagedCoordinatorClient"]
    M2 --> S2["capnweb RpcSession"]
    S2 --> T2["NodeWsRpcTransport (ws RFC 6455 + Bearer auth)"]
    T2 -.->|"WS / WSS"| CS2["CoordinatorWebSocketServer -> CoordinatorServiceHandler"]
  end
```

- **Exact wire parity:** `InProcessTransport` passes Cap'n Web's serialized JSON frames asynchronously across paired queues, preventing accidental shared-memory coupling and supporting deterministic `disconnect()`, `setLatencyMs()`, and `setBlackhole()` fault injection in Vitest.
- **Bidirectional control:** On `registerWorld(request, control)`, a World passes a `WorldControlHandler` capability by reference (`WorldControlRpcTarget`), letting the Coordinator invoke `kickPlayer(accountId, reason)` and `initiateShutdown(countdownTicks, reason)` directly without extra pub/sub plumbing.
- **Disconnect supervision:** Cap'n Web treats transport drops as fatal session terminations. `ManagedCoordinatorClient` listens to `onRpcBroken`, reconnects with exponential backoff, replays `registerWorld` with active leases, and invokes `onWorldEvicted` if the Coordinator already fenced the world.
- **WebSocket transport (`ws`):** Supports `Authorization: Bearer <token>` headers for World-to-Coordinator connections and `?token=` / RFC 6455 framing for L7 proxies and a future browser admin console.

## Dual-Engine SQL Storage (`@open592/storage`)

`@open592/storage` uses **Kysely** over two backends with zero custom SQL translation layer:

- **SQLite (`createSqliteStorage`):** Wraps Node 26's built-in `node:sqlite` (`DatabaseSync`) with zero native addon dependencies (`:memory:` for Vitest, WAL file mode with `PRAGMA foreign_keys = ON` for local dev).
- **PostgreSQL (`createPostgresStorage`):** Uses `pg.Pool` with `types.setTypeParser(types.builtins.INT8, Number)` so `BIGINT` epoch timestamps, `lease_epoch`, and `save_seq` return identical JS numbers on both engines.

```mermaid
erDiagram
  ACCOUNTS {
    text id PK
    text username_normalized UK
    text display_name
    text password_hash
    int rights
    int player_mod_level
    int is_under_13
    bigint member_until_ms
    bigint muted_until_ms
    bigint banned_until_ms
  }

  ACCOUNT_LEASES {
    text account_id PK,FK
    int world_id
    text world_instance_id
    bigint lease_epoch
    bigint acquired_at_ms
    bigint expires_at_ms
    bigint hop_block_until_ms
  }

  PLAYER_SAVES {
    text account_id PK,FK
    int schema_version
    bigint save_seq
    bigint lease_epoch
    int coord_x
    int coord_z
    int plane
    int total_level
    text payload_json
    bigint saved_at_ms
  }

  PLAYER_SAVE_HISTORY {
    text id PK
    text account_id FK
    bigint save_seq
    text reason
    text payload_json
    bigint saved_at_ms
  }

  ACCOUNTS ||--o| ACCOUNT_LEASES : "exclusive lock"
  ACCOUNTS ||--|| PLAYER_SAVES : "authoritative state"
  ACCOUNTS ||--o{ PLAYER_SAVE_HISTORY : "audit history"
```

- **Portability rules:** Time-ordered RFC 9562 UUIDv7 primary keys (`TEXT`), `scrypt` password hashes via `node:crypto`, integer `0`/`1` boolean flags, epoch-ms `BIGINT` timestamps, and versioned JSON `PlayerSnapshot` payloads (`@open592/protocol`).
- **Contract verification:** Every repository test runs against `:memory:` SQLite, file-backed WAL SQLite, and automatically against PostgreSQL when `OPEN592_TEST_DATABASE_URL` is set.

## World Lifecycle, Checkpointing, and `leaseEpoch` Fencing

```mermaid
stateDiagram-v2
  [*] --> STARTING : Boot & load cache
  STARTING --> ONLINE : registerWorld() accepted
  ONLINE --> ONLINE : Heartbeat + renewWorldLeases()
  ONLINE --> DRAINING : SIGTERM or initiateShutdown()
  DRAINING --> OFFLINE : UPDATE_REBOOT_TIMER (92), flush saves, LOGOUT (33), deregisterWorld()
  ONLINE --> EVICTED : Heartbeat TTL expired
  EVICTED --> OFFLINE : Mark world -1 (65535), evictWorldLeases() + hopBlock
  OFFLINE --> [*]
```

- **Atomic lease acquisition & strict monotonicity:** `LeaseRepository.acquireLease` executes a portable `INSERT INTO account_leases ... ON CONFLICT (account_id) DO UPDATE SET lease_epoch = lease_epoch + 1 ... WHERE expires_at_ms <= now AND hop_block_until_ms <= now RETURNING *`. Clean releases set `expires_at_ms = 0` rather than deleting the row so `lease_epoch` stays strictly monotonic across logouts, world hops, crashes, and Coordinator restarts, while `evictWorldLeases` expires only un-released leases (`expires_at_ms > 0`). Same-world `RECONNECT_LOGIN (18)` renews the existing `(worldId, instanceId)` lease in place; cross-world conflicts map to rev-592 status `5` (already logged in) or status `21` (hop-block countdown).
- **Split-brain protection:** Both `PlayerSaveRepository.checkpointFenced` and `LeaseRepository.releaseLeaseWithSave` verify `(account_id, world_id, world_instance_id, lease_epoch)` inside a SQL transaction before updating `player_saves` or appending `player_save_history`. A partitioned world waking up with an older epoch receives `STALE_LEASE` and self-fences without overwriting newer progress.
- **Standalone configuration (`just coordinator`):** Reads `OPEN592_COORDINATOR_HOST` (default `127.0.0.1`), `OPEN592_COORDINATOR_PORT` (default `43600`), `OPEN592_COORDINATOR_TOKEN` (optional Bearer/query secret), `OPEN592_AUTH_MODE` (`strict` default or `dev-auto-create` with optional `OPEN592_DEFAULT_RIGHTS`), and `OPEN592_DATABASE_URL` (PostgreSQL) or `OPEN592_SQLITE_PATH` (default `:memory:`).
- **Authenticator strategy & `ModeWhere` routing:** `CoordinatorService` defaults to `StrictAuthenticator` (secure by default) with zero dev-mode branches inside core session logic; dev clusters compose `DevAutoCreateAuthenticator` at the bootstrap edge (`server/src/topology.ts`). Servers remain `modewhere`-agnostic: `just server` defaults to two-world `modewhere=2` (`WTQA`) on `40000 + worldId` so macOS, Linux, and Windows can hop between worlds on `127.0.0.1` without `sudo` loopback aliases, while `just server-live` and production serve `modewhere=0` (`LIVE`) on `:43594`.
