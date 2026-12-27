import { randomUUID } from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import process from "node:process";

import { createWebSocketCoordinatorClient } from "@open592/coordinator-api";
import { createLogger, loadLogConfigFromEnv, ServiceLifecycle } from "@open592/logging";
import { DEV_RSA_KEYPAIR, GAME_TICK_MS, RsaDecryptor, WORLD_FLAGS } from "@open592/protocol";

import { CacheStore } from "./cache/cacheStore.ts";
import { loadXteaKeysFromFile } from "./cache/mapData.ts";
import { resolveMapPatchesDir } from "./cache/mapPatches.ts";
import { WorldRuntime } from "./runtime/worldRuntime.ts";

function parseIntOrDefault(raw: string | undefined, fallback: number): number {
  if (raw === undefined || raw.trim().length === 0) {
    return fallback;
  }
  const value = Number(raw.trim());
  return Number.isInteger(value) && value >= 0 ? value : fallback;
}

function existingPath(candidate: string | undefined): string | undefined {
  if (candidate === undefined || candidate.trim().length === 0) {
    return undefined;
  }
  const resolved = path.resolve(candidate.trim());
  return fs.existsSync(resolved) ? resolved : undefined;
}

/** Starts a standalone Open592 Game World connected to a remote Coordinator over WebSocket RPC. */
export async function runStandaloneWorld(
  env: Readonly<Record<string, string | undefined>> = process.env,
): Promise<{ readonly runtime: WorldRuntime; readonly stop: (reason?: string) => Promise<void> }> {
  const worldId = parseIntOrDefault(env["OPEN592_WORLD_ID"], 1);
  const host = env["OPEN592_HOST"]?.trim() ?? "127.0.0.1";
  const publicHost = env["OPEN592_PUBLIC_HOST"]?.trim() ?? host;
  const port = parseIntOrDefault(env["OPEN592_GAME_PORT"], 43_594);
  const coordinatorUrl = env["OPEN592_COORDINATOR_URL"]?.trim() ?? "ws://127.0.0.1:43600/rpc";
  const coordinatorToken = env["OPEN592_COORDINATOR_TOKEN"]?.trim();
  const isMembers = (env["OPEN592_WORLD_MEMBERS"]?.trim() ?? "true") !== "false";

  const logConfig = loadLogConfigFromEnv(`world-${worldId}`, env);
  const rootLogger = createLogger(logConfig, "lifecycle");
  const lifecycle = new ServiceLifecycle(rootLogger, {
    world_id: worldId,
    host,
    game_port: port,
    coordinator_url: coordinatorUrl,
  });

  const cacheDir = existingPath(env["OPEN592_CACHE_DIR"]);
  const mapPatchesDir = resolveMapPatchesDir(cacheDir, env);
  const cacheStore =
    cacheDir === undefined
      ? undefined
      : new CacheStore(cacheDir, mapPatchesDir === undefined ? undefined : { mapPatchesDir });
  const keysPath =
    existingPath(env["OPEN592_KEYS_PATH"]) ??
    (cacheDir === undefined ? undefined : existingPath(path.join(cacheDir, "keys.json")));
  const xteaKeys = keysPath === undefined ? new Map() : loadXteaKeysFromFile(keysPath);
  const clientFilesDir = existingPath(env["OPEN592_CLIENT_FILES_DIR"]);

  const runtimeRef: { current: WorldRuntime | undefined } = { current: undefined };
  const coordinator = createWebSocketCoordinatorClient(
    {
      url: coordinatorUrl,
      ...(coordinatorToken === undefined || coordinatorToken.length === 0
        ? {}
        : { authToken: coordinatorToken }),
    },
    {
      logger: rootLogger.child("rpc"),
      getActiveLeases: () => runtimeRef.current?.world.getActiveLeases() ?? [],
      onWorldEvicted: (reason) => {
        rootLogger.error("world.evicted_self_fence", "Evicted by Coordinator; self-fencing.", {
          reason,
        });
        void runtimeRef.current?.selfFence();
      },
    },
  );

  const runtime = new WorldRuntime({
    host,
    port,
    metadata: {
      worldId,
      instanceId: `world-${worldId}-${randomUUID().slice(0, 8)}`,
      publicHost,
      location: { flagId: 77, name: "United States" },
      flags: isMembers ? WORLD_FLAGS.MEMBERS : WORLD_FLAGS.NONE,
      activity: env["OPEN592_WORLD_ACTIVITY"]?.trim() ?? (isMembers ? "Members" : "Free"),
      maxPlayers: parseIntOrDefault(env["OPEN592_MAX_PLAYERS"], 2000),
    },
    coordinator,
    rsaDecryptor: new RsaDecryptor(DEV_RSA_KEYPAIR),
    xteaKeys,
    ...(cacheStore === undefined ? {} : { cacheStore }),
    ...(clientFilesDir === undefined ? {} : { clientFilesDir }),
    logger: rootLogger,
  });
  runtimeRef.current = runtime;

  try {
    const info = await runtime.start(GAME_TICK_MS);
    lifecycle.markStarted({
      game_port: info.gamePort,
      xtea_keys: info.xteaKeysLoaded,
      archives_indexed: info.archivesIndexed,
      map_patches: info.mapPatchesLoaded,
    });
  } catch (error) {
    await runtime.stop();
    await coordinator.close();
    cacheStore?.close();
    lifecycle.markFailed(error);
    throw error;
  }

  let stopped = false;
  const stop = async (reason = "shutdown"): Promise<void> => {
    if (stopped) {
      return;
    }
    stopped = true;
    await runtime.stop();
    await coordinator.close();
    cacheStore?.close();
    lifecycle.stop(reason);
  };

  return { runtime, stop };
}

if (import.meta.main) {
  const running = await runStandaloneWorld();
  const shutdown = (): void => {
    void running.stop("signal").finally(() => {
      process.exit(0);
    });
  };
  process.once("SIGINT", shutdown);
  process.once("SIGTERM", shutdown);
}
