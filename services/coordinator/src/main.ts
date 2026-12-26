import process from "node:process";

import { createLogger, loadLogConfigFromEnv, ServiceLifecycle } from "@open592/logging";
import { STAFF_RIGHTS, normalizeStaffRights } from "@open592/protocol";
import { createPostgresStorage, createSqliteStorage } from "@open592/storage";

import { DevAutoCreateAuthenticator, StrictAuthenticator } from "./authenticator.ts";
import type { AccountAuthenticator } from "./authenticator.ts";
import { CoordinatorRuntime } from "./coordinatorRuntime.ts";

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

function resolveStandaloneAuthenticator(env: Readonly<Record<string, string | undefined>>): {
  readonly mode: string;
  readonly authenticator: AccountAuthenticator;
} {
  if (env["OPEN592_AUTH_MODE"]?.trim() === "dev-auto-create") {
    const rawRights = env["OPEN592_DEFAULT_RIGHTS"]?.trim();
    const parsedRights =
      rawRights !== undefined && rawRights.length > 0 ? Number(rawRights) : Number.NaN;
    const defaultRights = Number.isInteger(parsedRights)
      ? normalizeStaffRights(parsedRights)
      : STAFF_RIGHTS.PLAYER;
    return {
      mode: "dev-auto-create",
      authenticator: new DevAutoCreateAuthenticator({ defaultRights, grantMembership: true }),
    };
  }
  return { mode: "strict", authenticator: new StrictAuthenticator() };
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
  const { mode, authenticator } = resolveStandaloneAuthenticator(env);

  const lifecycle = new ServiceLifecycle(rootLogger, {
    dialect: storage.dialect,
    auth_mode: mode,
    host,
    rpc_port: port,
  });

  const runtime = new CoordinatorRuntime({
    storage,
    logger: rootLogger,
    authenticator,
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
