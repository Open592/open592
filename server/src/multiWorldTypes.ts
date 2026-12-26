import type { CoordinatorAuthMode } from "@open592/coordinator";
import type { RsaKeyPair, StaffRights } from "@open592/protocol";

/** Per-world entry descriptor for {@link MultiWorldRuntime}. */
export interface MultiWorldEntryConfig {
  /** Unique numeric RuneScape world ID (in WTQA mode, port defaults to {@code 40000 + worldId}). */
  readonly worldId: number;
  /** Local TCP listen port (0 selects an ephemeral port). */
  readonly port: number;
  /** Bitmask of {@link WORLD_FLAGS} advertised in service 23. */
  readonly flags: number;
  /** Activity label shown in the client world selector. */
  readonly activity: string;
  /** Maximum concurrent player capacity (defaults to 2000). */
  readonly maxPlayers?: number;
}

/** Configuration for a local multi-world dev or test cluster. */
export interface MultiWorldRuntimeOptions {
  /** Local bind host for Coordinator, AssetServer, and Worlds. */
  readonly host: string;
  /** Public host advertised in {@code jav_config.ws} and service 23 world list. */
  readonly publicHost: string;
  /** HTTP static asset server port (0 for ephemeral). */
  readonly httpPort: number;
  /** Worlds to host inside this cluster. */
  readonly worlds: readonly MultiWorldEntryConfig[];
  /** RSA keypair shared across all world listeners. */
  readonly rsaKeyPair: RsaKeyPair;
  /** Optional {@code ClientFiles/} directory for HTTP/JAGGRAB. */
  readonly clientFilesDir?: string | undefined;
  /** Optional revision-592 cache directory shared read-only across worlds. */
  readonly cacheDir?: string | undefined;
  /** Optional XTEA map-square key file shared across worlds. */
  readonly xteaKeysPath?: string | undefined;
  /** Coordinator authentication mode ({@code "dev-auto-create"} or {@code "strict"}). */
  readonly authMode?: CoordinatorAuthMode;
  /** SQLite path or {@code ":memory:"} for the Coordinator database. */
  readonly sqlitePath?: string;
  /** RPC transport connecting Worlds to Coordinator ({@code "in-process"} or {@code "ws"}). */
  readonly transport?: "in-process" | "ws";
  /** Coordinator WebSocket RPC port when {@code transport} is {@code "ws"} (0 for ephemeral). */
  readonly rpcPort?: number;
  /** Optional shared bearer token when {@code transport} is {@code "ws"}. */
  readonly rpcAuthToken?: string;
  /** {@code modewhere} written into {@code jav_config.ws} (defaults to 2 = WTQA). */
  readonly modeWhere?: number;
  /** Optional default staff rights for auto-created dev accounts (defaults to 2 on LOCAL/WTQA, 0 otherwise). */
  readonly defaultAccountRights?: StaffRights;
  /** Periodic checkpoint interval in game ticks. */
  readonly checkpointIntervalTicks?: number;
  /** Coordinator world heartbeat interval in ms. */
  readonly heartbeatIntervalMs?: number;
  /** Coordinator lease TTL in ms. */
  readonly leaseTtlMs?: number;
  /** Coordinator crash-eviction hop-block duration in ms. */
  readonly evictionHopBlockMs?: number;
  /** Coordinator background eviction sweep interval in ms (0 disables timer). */
  readonly sweepIntervalMs?: number;
  /** Optional clock override for deterministic tests. */
  readonly now?: () => number;
}

/** Bound ports and metadata returned by {@link MultiWorldRuntime.start}. */
export interface StartedMultiWorldInfo {
  /** Bound HTTP asset server port, or {@code undefined} if disabled. */
  readonly httpPort: number | undefined;
  /** Bound Coordinator WebSocket RPC port, or {@code undefined} in pure in-process mode. */
  readonly rpcPort: number | undefined;
  /** Bound TCP ports for every hosted world in config order. */
  readonly worlds: readonly { readonly worldId: number; readonly gamePort: number }[];
  /** Number of XTEA keys loaded. */
  readonly xteaKeysLoaded: number;
  /** Number of JS5 archives indexed. */
  readonly archivesIndexed: number;
}
