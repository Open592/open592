import process from "node:process";

import { createLogger, loadLogConfigFromEnv, ServiceLifecycle } from "@open592/logging";

import { loadServerConfigFromEnv } from "./config.ts";
import type { ServerConfig } from "./config.ts";
import { GAME_TICK_MS } from "./engine/tickClock.ts";
import { ServerRuntime } from "./runtime/serverRuntime.ts";

/** Handle for a running Open592 server process with clean lifecycle teardown. */
export interface RunningServer {
  /** Active {@link ServerRuntime} instance. */
  readonly runtime: ServerRuntime;
  /** Stops all listeners, ticks, and flushes/closes structured log sinks. */
  stop(reason?: string): Promise<void>;
}

/** Boots the Open592 HTTP asset server and multiplexed TCP 592 game server with lifecycle logging. */
export async function startServer(configOverride?: ServerConfig): Promise<RunningServer> {
  const logConfig = loadLogConfigFromEnv("server");
  const rootLogger = createLogger(logConfig, "lifecycle");
  const config = configOverride ?? loadServerConfigFromEnv();
  const lifecycle = new ServiceLifecycle(rootLogger, {
    tick_ms: GAME_TICK_MS,
    host: config.host,
    http_port: config.httpPort,
    game_port: config.gamePort,
    world_id: config.worldId,
  });

  const runtime = new ServerRuntime(config, rootLogger);
  try {
    const info = await runtime.start(GAME_TICK_MS);
    lifecycle.markStarted({
      http_port: info.httpPort ?? -1,
      game_port: info.gamePort,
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
  const running = await startServer();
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
