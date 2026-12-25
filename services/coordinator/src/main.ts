import process from "node:process";

import { createLogger, loadLogConfigFromEnv, ServiceLifecycle } from "@open592/logging";
import { createPostgresStorage, createSqliteStorage } from "@open592/storage";

import { CoordinatorRuntime } from "./coordinatorRuntime.ts";
import type { CoordinatorAuthMode } from "./coordinatorService.ts";

/** Handle for a running standalone Coordinator process with clean lifecycle teardown. */
export interface RunningCoordinator {
  /** Active {@link CoordinatorRuntime} instance. */
  readonly runtime: CoordinatorRuntime;
  /** Stops listeners, sweeper, and SQL storage cleanly. */
  stop(reason?: string): Promise<void>;
}

function parsePort(raw: string | undefined, fallback: number): number {
  if (raw === undefined || raw.trim().length === 0) {
    return fallback;
  }
  const value = Number(raw.trim());
  return Number.isInteger(value) && value >= 0 && value <= 65_535 ? value : fallback;
}

function parseAuthMode(raw: string | undefined): CoordinatorAuthMode {
  return raw?.trim() === "strict" ? "strict" : "dev-auto-create";
}

/** Starts a standalone Open592 Coordinator service process configured from environment variables. */
export async function runStandaloneCoordinator(
  env: Readonly<Record<string, string | undefined>> = process.env,
): Promise<RunningCoordinator> {
  const logConfig = loadLogConfigFromEnv("coordinator", env);
  const rootLogger = createLogger(logConfig, "lifecycle");

  const pgUrl = env["OPEN592_DATABASE_URL"]?.trim();
  const sqlitePath = env["OPEN592_SQLITE_PATH"]?.trim() ?? ":memory:";
  const storage =
    pgUrl !== undefined && pgUrl.length > 0
      ? createPostgresStorage({ connectionString: pgUrl })
      : createSqliteStorage({ filename: sqlitePath });

  const host = env["OPEN592_COORDINATOR_HOST"]?.trim() ?? "127.0.0.1";
  const port = parsePort(env["OPEN592_COORDINATOR_PORT"], 43_600);
  const authToken = env["OPEN592_COORDINATOR_TOKEN"]?.trim();
  const authMode = parseAuthMode(env["OPEN592_AUTH_MODE"]);

  const lifecycle = new ServiceLifecycle(rootLogger, {
    dialect: storage.dialect,
    auth_mode: authMode,
    host,
    rpc_port: port,
  });

  const runtime = new CoordinatorRuntime({
    storage,
    logger: rootLogger,
    authMode,
    rpcServer: {
      host,
      port,
      path: "/rpc",
      ...(authToken === undefined || authToken.length === 0 ? {} : { authToken }),
    },
  });

  try {
    const info = await runtime.start();
    lifecycle.markStarted({
      rpc_port: info.rpcPort ?? -1,
      applied_migrations: info.appliedMigrations.length,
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

if (import.meta.main) {
  const running = await runStandaloneCoordinator();
  const shutdown = (): void => {
    void running.stop("signal").finally(() => {
      process.exit(0);
    });
  };
  process.once("SIGINT", shutdown);
  process.once("SIGTERM", shutdown);
}
