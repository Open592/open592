import type { CoordinatorClient } from "@open592/coordinator-api";
import type { Logger } from "@open592/logging";
import type { RsaDecryptor, WorldMetadata, XteaKey } from "@open592/protocol";

import type { CacheStore } from "../cache/cacheStore.ts";

/** Configuration for a standalone or embedded {@link WorldRuntime}. */
export interface WorldRuntimeOptions {
  /** Local TCP bind address (e.g. {@code 127.0.0.1}). */
  readonly host: string;
  /** Local TCP listen port (0 selects an ephemeral port). */
  readonly port: number;
  /** Public identity metadata registered with the Coordinator. */
  readonly metadata: WorldMetadata;
  /** Transport-agnostic Coordinator client (in-process or WebSocket). */
  readonly coordinator: CoordinatorClient;
  /** RSA decryptor matching the client's login public key. */
  readonly rsaDecryptor: RsaDecryptor;
  /** Map-square XTEA keys loaded for scene rebuilds and collision. */
  readonly xteaKeys: ReadonlyMap<number, XteaKey>;
  /** Optional shared revision-592 cache store powering JS5 and collision. */
  readonly cacheStore?: CacheStore;
  /** Optional {@code ClientFiles/} directory powering JAGGRAB. */
  readonly clientFilesDir?: string;
  /** Periodic checkpoint interval in 600ms game ticks (defaults to 500 ticks = 5 minutes). */
  readonly checkpointIntervalTicks?: number;
  /** Structured logger for world runtime, TCP, and session telemetry. */
  readonly logger: Logger;
}

/** Bound port and cache metadata returned by {@link WorldRuntime.start}. */
export interface StartedWorldInfo {
  /** Bound TCP port for this world server. */
  readonly gamePort: number;
  /** Number of XTEA map-square keys loaded into {@link WorldState}. */
  readonly xteaKeysLoaded: number;
  /** Number of JS5 archives indexed, or 0 if no cache is configured. */
  readonly archivesIndexed: number;
  /** Number of Archive 5 map squares served from the verified map-patches overlay. */
  readonly mapPatchesLoaded: number;
}
