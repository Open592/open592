import fs from "node:fs";
import path from "node:path";
import process from "node:process";

import { DevAutoCreateAuthenticator, StrictAuthenticator } from "@open592/coordinator";
import type { AccountAuthenticator } from "@open592/coordinator";
import {
  DEV_RSA_KEYPAIR,
  MODE_WHERE,
  STAFF_RIGHTS,
  WORLD_FLAGS,
  normalizeStaffRights,
} from "@open592/protocol";
import type { ModeWhere, RsaKeyPair, StaffRights } from "@open592/protocol";

/** Built-in cluster topology presets accepted by {@code server/src/main.ts}. */
export type ClusterPreset = "wtqa-multi" | "single-live";

/** Per-world entry descriptor for {@link ClusterTopology}. */
export interface WorldTopologyEntry {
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

/** Declarative composition configuration for {@link ClusterRuntime} hosting 1 Coordinator and N worlds. */
export interface ClusterTopology {
  /** Human-readable topology name used for structured log service attribution. */
  readonly name?: string;
  /** Local bind host for Coordinator, AssetServer, and Worlds. */
  readonly host: string;
  /** Public host advertised in {@code jav_config.ws} and service 23 world list. */
  readonly publicHost: string;
  /** HTTP static asset server port (0 for ephemeral). */
  readonly httpPort: number;
  /** Worlds to host inside this cluster (one or more). */
  readonly worlds: readonly WorldTopologyEntry[];
  /** RSA keypair shared across all world listeners. */
  readonly rsaKeyPair: RsaKeyPair;
  /** Credential verification strategy injected into Coordinator (defaults to {@link StrictAuthenticator}). */
  readonly authenticator?: AccountAuthenticator;
  /** Whether accounts created via service 22 receive default dev membership (defaults to {@code false}). */
  readonly grantAccountCreationMembership?: boolean;
  /** Optional {@code ClientFiles/} directory for HTTP/JAGGRAB. */
  readonly clientFilesDir?: string | undefined;
  /** Optional revision-592 cache directory shared read-only across worlds. */
  readonly cacheDir?: string | undefined;
  /** Optional XTEA map-square key file shared across worlds. */
  readonly xteaKeysPath?: string | undefined;
  /** SQLite path or {@code ":memory:"} for the Coordinator database. */
  readonly sqlitePath?: string;
  /** RPC transport connecting Worlds to Coordinator ({@code "in-process"} or {@code "ws"}). */
  readonly transport?: "in-process" | "ws";
  /** Coordinator WebSocket RPC port when {@code transport} is {@code "ws"} (0 for ephemeral). */
  readonly rpcPort?: number;
  /** Optional shared bearer token when {@code transport} is {@code "ws"}. */
  readonly rpcAuthToken?: string;
  /** {@code modewhere} written into {@code jav_config.ws} (defaults to {@link MODE_WHERE.WTQA}). */
  readonly modeWhere?: ModeWhere;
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

/** Bound ports and metadata returned by {@link ClusterRuntime.start}. */
export interface StartedClusterInfo {
  /** Bound HTTP asset server port, or {@code undefined} if disabled. */
  readonly httpPort: number | undefined;
  /** Bound Coordinator WebSocket RPC port, or {@code undefined} in pure in-process mode. */
  readonly rpcPort: number | undefined;
  /** Bound TCP ports for every hosted world in topology order. */
  readonly worlds: readonly { readonly worldId: number; readonly gamePort: number }[];
  /** Number of XTEA keys loaded. */
  readonly xteaKeysLoaded: number;
  /** Number of JS5 archives indexed. */
  readonly archivesIndexed: number;
}

/** Default two-world WTQA topology (World 1 :40001 Members, World 2 :40002 Free). */
export const DEFAULT_WTQA_WORLDS: readonly WorldTopologyEntry[] = [
  { worldId: 1, port: 40_001, flags: WORLD_FLAGS.MEMBERS, activity: "Members" },
  { worldId: 2, port: 40_002, flags: WORLD_FLAGS.NONE, activity: "Free" },
];

const DEFAULT_HTTP_PORT = 8000;
const DEFAULT_LIVE_GAME_PORT = 43_594;
const DEFAULT_LIVE_WORLD_ID = 14;

/** Returns the default staff rights for auto-created dev accounts in the given {@link ModeWhere}. */
export function defaultDevRightsForModeWhere(modeWhere: ModeWhere): StaffRights {
  if (modeWhere === MODE_WHERE.WTQA || modeWhere === MODE_WHERE.LOCAL) {
    return STAFF_RIGHTS.JAGEX_MOD;
  }
  return STAFF_RIGHTS.PLAYER;
}

/** Parses {@code --preset <wtqa-multi|single-live>} CLI arguments or {@code OPEN592_PRESET}, defaulting to {@code wtqa-multi}. */
export function resolveClusterPreset(
  argv: readonly string[] = [],
  env: Readonly<Record<string, string | undefined>> = process.env,
): ClusterPreset {
  let raw: string | undefined;
  for (let i = 0; i < argv.length; i += 1) {
    const token = argv[i];
    if (token === "--preset") {
      raw = argv[i + 1];
      break;
    }
    if (token?.startsWith("--preset=") === true) {
      raw = token.slice("--preset=".length);
      break;
    }
  }
  const normalized = (raw ?? env["OPEN592_PRESET"] ?? "wtqa-multi").trim().toLowerCase();
  return normalized === "single-live" || normalized === "single" || normalized === "live"
    ? "single-live"
    : "wtqa-multi";
}

function parseBoundedInt(
  raw: string | undefined,
  min: number,
  max: number,
  fallback: number,
): number {
  const trimmed = raw?.trim();
  if (trimmed === undefined || trimmed.length === 0) {
    return fallback;
  }
  const value = Number(trimmed);
  return Number.isInteger(value) && value >= min && value <= max ? value : fallback;
}

function parseModeWhere(raw: string | undefined, fallback: ModeWhere): ModeWhere {
  const value = parseBoundedInt(raw, 0, 5, fallback);
  return value === 0 || value === 1 || value === 2 || value === 3 || value === 4 || value === 5
    ? value
    : fallback;
}

function parseOptionalRights(raw: string | undefined): StaffRights | undefined {
  const trimmed = raw?.trim();
  if (trimmed === undefined || trimmed.length === 0) {
    return undefined;
  }
  const value = Number(trimmed);
  return Number.isInteger(value) ? normalizeStaffRights(value) : undefined;
}

function firstExisting(candidates: readonly string[], kind: "dir" | "file"): string | undefined {
  for (const candidate of candidates) {
    const resolved = path.resolve(candidate);
    if (!fs.existsSync(resolved)) {
      continue;
    }
    const stat = fs.statSync(resolved);
    if (kind === "dir" ? stat.isDirectory() : stat.isFile()) {
      return resolved;
    }
  }
  return undefined;
}

function resolveClientFilesDir(raw: string | undefined, parentDir: string): string | undefined {
  const trimmed = raw?.trim();
  if (trimmed !== undefined && trimmed.length > 0) {
    const explicit = path.resolve(trimmed);
    const nested = path.join(explicit, "ClientFiles");
    return fs.existsSync(nested) && fs.statSync(nested).isDirectory() ? nested : explicit;
  }
  return firstExisting([path.join(parentDir, "open592-nonfree", "ClientFiles")], "dir");
}

function resolveCacheDir(raw: string | undefined, parentDir: string): string | undefined {
  const trimmed = raw?.trim();
  if (trimmed !== undefined && trimmed.length > 0) {
    return path.resolve(trimmed);
  }
  return firstExisting(
    [
      path.join(parentDir, "file-server", "etc", "cache"),
      path.join(parentDir, "rs2-file-server", "cache"),
    ],
    "dir",
  );
}

function resolveRsaKeyPair(env: Readonly<Record<string, string | undefined>>): RsaKeyPair {
  const modRaw = env["OPEN592_RSA_MODULUS"];
  const pubRaw = env["OPEN592_RSA_PUBLIC_EXPONENT"];
  const privRaw = env["OPEN592_RSA_PRIVATE_EXPONENT"];
  if (
    modRaw !== undefined &&
    pubRaw !== undefined &&
    privRaw !== undefined &&
    modRaw.trim().length > 0 &&
    pubRaw.trim().length > 0 &&
    privRaw.trim().length > 0
  ) {
    return {
      modulus: BigInt(modRaw.trim()),
      publicExponent: BigInt(pubRaw.trim()),
      privateExponent: BigInt(privRaw.trim()),
    };
  }
  return DEV_RSA_KEYPAIR;
}

function nonEmptyOrDefault(raw: string | undefined, fallback: string): string {
  const trimmed = raw?.trim();
  return trimmed !== undefined && trimmed.length > 0 ? trimmed : fallback;
}

/** Builds a {@link ClusterTopology} from {@code OPEN592_*} environment variables and the selected preset. */
export function loadClusterTopologyFromEnv(
  env: Readonly<Record<string, string | undefined>> = process.env,
  presetOverride?: ClusterPreset,
): ClusterTopology {
  const preset = presetOverride ?? resolveClusterPreset([], env);
  const repoRoot = path.resolve(import.meta.dirname, "..", "..");
  const parentDir = path.resolve(repoRoot, "..");

  const host = nonEmptyOrDefault(env["OPEN592_HOST"], "127.0.0.1");
  const publicHost = nonEmptyOrDefault(env["OPEN592_PUBLIC_HOST"], host);
  const httpPort = parseBoundedInt(env["OPEN592_HTTP_PORT"], 0, 65_535, DEFAULT_HTTP_PORT);

  const clientFilesDir = resolveClientFilesDir(env["OPEN592_NONFREE_DIR"], parentDir);
  const cacheDir = resolveCacheDir(env["OPEN592_CACHE_DIR"], parentDir);
  const explicitKeys = env["OPEN592_KEYS_PATH"]?.trim();
  const xteaKeysPath =
    explicitKeys !== undefined && explicitKeys.length > 0
      ? path.resolve(explicitKeys)
      : firstExisting(
          [path.join(parentDir, "open592-nonfree", "reference", "cache", "derived", "keys.json")],
          "file",
        );

  const sqlitePath = env["OPEN592_SQLITE_PATH"]?.trim();
  const defaultModeWhere = preset === "single-live" ? MODE_WHERE.LIVE : MODE_WHERE.WTQA;
  const modeWhere = parseModeWhere(env["OPEN592_MODEWHERE"], defaultModeWhere);

  const rawAuthMode = env["OPEN592_AUTH_MODE"]?.trim();
  const useStrictAuth = rawAuthMode === "strict";
  const defaultRights =
    parseOptionalRights(env["OPEN592_DEFAULT_RIGHTS"]) ?? defaultDevRightsForModeWhere(modeWhere);
  const authenticator: AccountAuthenticator = useStrictAuth
    ? new StrictAuthenticator()
    : new DevAutoCreateAuthenticator({ defaultRights, grantMembership: true });

  const worlds: readonly WorldTopologyEntry[] =
    preset === "single-live"
      ? [
          {
            worldId: parseBoundedInt(env["OPEN592_WORLD_ID"], 1, 65_535, DEFAULT_LIVE_WORLD_ID),
            port: parseBoundedInt(env["OPEN592_GAME_PORT"], 0, 65_535, DEFAULT_LIVE_GAME_PORT),
            flags: WORLD_FLAGS.MEMBERS,
            activity: "Open592",
          },
        ]
      : DEFAULT_WTQA_WORLDS;

  return {
    name: preset === "single-live" ? "server-live" : "server",
    host,
    publicHost,
    httpPort,
    modeWhere,
    worlds,
    rsaKeyPair: resolveRsaKeyPair(env),
    authenticator,
    grantAccountCreationMembership: !useStrictAuth,
    clientFilesDir,
    cacheDir,
    xteaKeysPath,
    ...(sqlitePath === undefined || sqlitePath.length === 0 ? {} : { sqlitePath }),
  };
}
