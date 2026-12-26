import fs from "node:fs";
import path from "node:path";
import process from "node:process";

import type { CoordinatorAuthMode } from "@open592/coordinator";
import { DEV_RSA_KEYPAIR, normalizeStaffRights } from "@open592/protocol";
import type { RsaKeyPair, StaffRights } from "@open592/protocol";

/** Runtime configuration for the Open592 HTTP asset server and multiplexed game server. */
export interface ServerConfig {
  /** Local address to bind both HTTP and TCP listeners (default {@code 127.0.0.1}). */
  readonly host: string;
  /** Public address rewritten into {@code jav_config.ws} and world-list responses. */
  readonly publicHost: string;
  /** HTTP static asset server port (default {@code 8000}). */
  readonly httpPort: number;
  /** Multiplexed TCP JS5/login/game port (default {@code 43594}). */
  readonly gamePort: number;
  /** World identifier advertised on lobby login and world-list responses (default {@code 14}). */
  readonly worldId: number;
  /** Resolved {@code ClientFiles/} directory, or {@code undefined} if absent on disk. */
  readonly clientFilesDir: string | undefined;
  /** Resolved revision-592 cache directory, or {@code undefined} if absent on disk. */
  readonly cacheDir: string | undefined;
  /** Resolved XTEA {@code keys.json} path, or {@code undefined} if absent on disk. */
  readonly xteaKeysPath: string | undefined;
  /** RSA keypair used for service 14 and service 24 login decryption. */
  readonly rsaKeyPair: RsaKeyPair;
  /** Coordinator authentication mode ({@code "dev-auto-create"} or {@code "strict"}). */
  readonly authMode?: CoordinatorAuthMode;
  /** SQLite database file path or {@code ":memory:"} for the embedded Coordinator. */
  readonly sqlitePath?: string;
  /** Optional {@code modewhere} override rewritten into {@code jav_config.ws} (0=LIVE, 2=WTQA, 4=LOCAL). */
  readonly modeWhere?: number;
  /** Optional default staff rights for auto-created dev accounts (defaults to 2 on LOCAL/WTQA, 0 otherwise). */
  readonly defaultAccountRights?: StaffRights;
  /** Optional periodic checkpoint interval in 600ms ticks (defaults to 500 ticks). */
  readonly checkpointIntervalTicks?: number;
}

const DEFAULT_HTTP_PORT = 8000;
const DEFAULT_GAME_PORT = 43594;
const DEFAULT_WORLD_ID = 14;

function parsePort(raw: string | undefined, fallback: number): number {
  if (raw === undefined || raw.trim().length === 0) {
    return fallback;
  }
  const value = Number(raw.trim());
  if (Number.isInteger(value) && value >= 0 && value <= 65535) {
    return value;
  }
  return fallback;
}

function parsePositiveInt(raw: string | undefined, fallback: number): number {
  if (raw === undefined || raw.trim().length === 0) {
    return fallback;
  }
  const value = Number(raw.trim());
  if (Number.isInteger(value) && value > 0) {
    return value;
  }
  return fallback;
}

function parseOptionalInt(raw: string | undefined): number | undefined {
  if (raw === undefined || raw.trim().length === 0) {
    return undefined;
  }
  const value = Number(raw.trim());
  return Number.isInteger(value) && value >= 0 ? value : undefined;
}

function parseAuthMode(raw: string | undefined): CoordinatorAuthMode | undefined {
  const trimmed = raw?.trim();
  if (trimmed === "strict" || trimmed === "dev-auto-create") {
    return trimmed;
  }
  return undefined;
}

function firstExistingDirectory(candidates: readonly string[]): string | undefined {
  for (const candidate of candidates) {
    const resolved = path.resolve(candidate);
    if (fs.existsSync(resolved) && fs.statSync(resolved).isDirectory()) {
      return resolved;
    }
  }
  return undefined;
}

function firstExistingFile(candidates: readonly string[]): string | undefined {
  for (const candidate of candidates) {
    const resolved = path.resolve(candidate);
    if (fs.existsSync(resolved) && fs.statSync(resolved).isFile()) {
      return resolved;
    }
  }
  return undefined;
}

function resolveClientFilesDir(raw: string | undefined, parentDir: string): string | undefined {
  if (raw !== undefined && raw.trim().length > 0) {
    const explicit = path.resolve(raw.trim());
    const nested = path.join(explicit, "ClientFiles");
    if (fs.existsSync(nested) && fs.statSync(nested).isDirectory()) {
      return nested;
    }
    return explicit;
  }
  return firstExistingDirectory([path.join(parentDir, "open592-nonfree", "ClientFiles")]);
}

function resolveCacheDir(raw: string | undefined, parentDir: string): string | undefined {
  if (raw !== undefined && raw.trim().length > 0) {
    return path.resolve(raw.trim());
  }
  return firstExistingDirectory([
    path.join(parentDir, "file-server", "etc", "cache"),
    path.join(parentDir, "rs2-file-server", "cache"),
  ]);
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

/** Loads {@link ServerConfig} from {@code OPEN592_*} environment variables with workspace-relative defaults. */
export function loadServerConfigFromEnv(
  env: Readonly<Record<string, string | undefined>> = process.env,
): ServerConfig {
  const repoRoot = path.resolve(import.meta.dirname, "..", "..");
  const parentDir = path.resolve(repoRoot, "..");

  const host = nonEmptyOrDefault(env["OPEN592_HOST"], "127.0.0.1");
  const publicHost = nonEmptyOrDefault(env["OPEN592_PUBLIC_HOST"], host);
  const httpPort = parsePort(env["OPEN592_HTTP_PORT"], DEFAULT_HTTP_PORT);
  const gamePort = parsePort(env["OPEN592_GAME_PORT"], DEFAULT_GAME_PORT);
  const worldId = parsePositiveInt(env["OPEN592_WORLD_ID"], DEFAULT_WORLD_ID);

  const clientFilesDir = resolveClientFilesDir(env["OPEN592_NONFREE_DIR"], parentDir);
  const cacheDir = resolveCacheDir(env["OPEN592_CACHE_DIR"], parentDir);
  const explicitKeys = env["OPEN592_KEYS_PATH"]?.trim();
  const xteaKeysPath =
    explicitKeys !== undefined && explicitKeys.length > 0
      ? path.resolve(explicitKeys)
      : firstExistingFile([
          path.join(parentDir, "open592-nonfree", "reference", "cache", "derived", "keys.json"),
        ]);

  const authMode = parseAuthMode(env["OPEN592_AUTH_MODE"]);
  const sqlitePath = env["OPEN592_SQLITE_PATH"]?.trim();
  const modeWhere = parseOptionalInt(env["OPEN592_MODEWHERE"]);
  const rawDefaultRights = parseOptionalInt(env["OPEN592_DEFAULT_RIGHTS"]);
  const defaultAccountRights =
    rawDefaultRights === undefined ? undefined : normalizeStaffRights(rawDefaultRights);

  return {
    host,
    publicHost,
    httpPort,
    gamePort,
    worldId,
    clientFilesDir,
    cacheDir,
    xteaKeysPath,
    rsaKeyPair: resolveRsaKeyPair(env),
    ...(authMode === undefined ? {} : { authMode }),
    ...(sqlitePath === undefined || sqlitePath.length === 0 ? {} : { sqlitePath }),
    ...(modeWhere === undefined ? {} : { modeWhere }),
    ...(defaultAccountRights === undefined ? {} : { defaultAccountRights }),
  };
}
