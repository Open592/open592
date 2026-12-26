import process from "node:process";

import { createLogger, loadLogConfigFromEnv, ServiceLifecycle } from "@open592/logging";
import { GAME_TICK_MS } from "@open592/protocol";

import { loadServerConfigFromEnv } from "./config.ts";
import { DEFAULT_MULTI_WORLDS, MultiWorldRuntime } from "./multiWorldRuntime.ts";
import type { MultiWorldRuntimeOptions } from "./multiWorldRuntime.ts";

/** Handle for a running local multi-world dev cluster with graceful teardown. */
export interface RunningMultiWorldServer {
  /** Active {@link MultiWorldRuntime} cluster instance. */
  readonly runtime: MultiWorldRuntime;
  /** Stops all worlds, Coordinator, AssetServer, and flushes structured log sinks. */
  stop(reason?: string): Promise<void>;
}

/** Boots a local two-world WTQA cluster (World 1 :40001 Members, World 2 :40002 Free) on one host. */
export async function startMultiWorldServer(
  optionsOverride?: MultiWorldRuntimeOptions,
): Promise<RunningMultiWorldServer> {
  const logConfig = loadLogConfigFromEnv("server-multi");
  const rootLogger = createLogger(logConfig, "lifecycle");
  const envConfig = loadServerConfigFromEnv();
  const options: MultiWorldRuntimeOptions = optionsOverride ?? {
    host: envConfig.host,
    publicHost: envConfig.publicHost,
    httpPort: envConfig.httpPort,
    worlds: DEFAULT_MULTI_WORLDS,
    rsaKeyPair: envConfig.rsaKeyPair,
    clientFilesDir: envConfig.clientFilesDir,
    cacheDir: envConfig.cacheDir,
    xteaKeysPath: envConfig.xteaKeysPath,
    modeWhere: envConfig.modeWhere ?? 2,
    ...(envConfig.authMode === undefined ? {} : { authMode: envConfig.authMode }),
    ...(envConfig.sqlitePath === undefined ? {} : { sqlitePath: envConfig.sqlitePath }),
    ...(envConfig.defaultAccountRights === undefined
      ? {}
      : { defaultAccountRights: envConfig.defaultAccountRights }),
  };

  const lifecycle = new ServiceLifecycle(rootLogger, {
    tick_ms: GAME_TICK_MS,
    host: options.host,
    http_port: options.httpPort,
    mode_where: options.modeWhere ?? 2,
    world_count: options.worlds.length,
  });

  const runtime = new MultiWorldRuntime(options, rootLogger);
  try {
    const info = await runtime.start(GAME_TICK_MS);
    lifecycle.markStarted({
      http_port: info.httpPort ?? -1,
      worlds: info.worlds.map((w) => `${w.worldId}:${w.gamePort}`).join(","),
      xtea_keys: info.xteaKeysLoaded,
      archives_indexed: info.archivesIndexed,
    });
  } catch (error) {
    await runtime.stop();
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
    lifecycle.stop(reason);
  };

  return { runtime, stop };
}

async function runCli(): Promise<void> {
  const running = await startMultiWorldServer();
  const handleSignal = (signal: NodeJS.Signals): void => {
    void running.stop(signal.toLowerCase()).finally(() => {
      process.exit(0);
    });
  };
  process.once("SIGINT", handleSignal);
  process.once("SIGTERM", handleSignal);
}

if (import.meta.main) {
  try {
    await runCli();
  } catch {
    process.exit(1);
  }
}
