import process from "node:process";

import { createLogger, loadLogConfigFromEnv, ServiceLifecycle } from "@open592/logging";
import { GAME_TICK_MS, MODE_WHERE } from "@open592/protocol";

import { ClusterRuntime } from "./clusterRuntime.ts";
import { loadClusterTopologyFromEnv, resolveClusterPreset } from "./topology.ts";
import type { ClusterTopology } from "./topology.ts";

/** Handle for a running Open592 cluster process with clean lifecycle teardown. */
export interface RunningCluster {
  /** Active {@link ClusterRuntime} instance. */
  readonly runtime: ClusterRuntime;
  /** Stops all worlds, Coordinator, AssetServer, and flushes structured log sinks. */
  stop(reason?: string): Promise<void>;
}

/** Boots an Open592 cluster (defaults to the two-world WTQA dev topology unless overridden). */
export async function startServer(topologyOverride?: ClusterTopology): Promise<RunningCluster> {
  const topology =
    topologyOverride ??
    loadClusterTopologyFromEnv(process.env, resolveClusterPreset(process.argv.slice(2)));
  const logConfig = loadLogConfigFromEnv(topology.name ?? "server");
  const rootLogger = createLogger(logConfig, "lifecycle");

  const lifecycle = new ServiceLifecycle(rootLogger, {
    tick_ms: GAME_TICK_MS,
    host: topology.host,
    http_port: topology.httpPort,
    mode_where: topology.modeWhere ?? MODE_WHERE.WTQA,
    world_count: topology.worlds.length,
  });

  const runtime = new ClusterRuntime(topology, rootLogger);
  try {
    const info = await runtime.start(GAME_TICK_MS);
    lifecycle.markStarted({
      http_port: info.httpPort ?? -1,
      worlds: info.worlds.map((w) => `${w.worldId}:${w.gamePort}`).join(","),
      xtea_keys: info.xteaKeysLoaded,
      archives_indexed: info.archivesIndexed,
      map_patches: info.mapPatchesLoaded,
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
