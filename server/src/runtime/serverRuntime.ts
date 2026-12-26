import { randomUUID } from "node:crypto";

import { AssetServer } from "@open592/assets";
import { CoordinatorRuntime } from "@open592/coordinator";
import type { InProcessCoordinatorConnection } from "@open592/coordinator-api";
import type { Logger } from "@open592/logging";
import {
  GAME_TICK_MS,
  RsaDecryptor,
  WORLD_FLAGS,
  defaultRightsForEnvironment,
} from "@open592/protocol";
import { createSqliteStorage } from "@open592/storage";
import { CacheStore, loadXteaKeysFromFile, WorldRuntime } from "@open592/world";
import type { WorldState } from "@open592/world";

import type { ServerConfig } from "../config.ts";

/** Bound network ports and active subsystem handles returned by {@link ServerRuntime.start}. */
export interface StartedServerInfo {
  /** Bound TCP port for the static HTTP asset server, or {@code undefined} if disabled. */
  readonly httpPort: number | undefined;
  /** Bound TCP port for the multiplexed JS5/login/game server. */
  readonly gamePort: number;
  /** Number of XTEA map-square keys loaded into {@link WorldState}. */
  readonly xteaKeysLoaded: number;
  /** Number of JS5 archives indexed in the master index, or 0 if no cache is configured. */
  readonly archivesIndexed: number;
}

/** All-in-one dev composition root pairing embedded Coordinator, SQLite, AssetServer, and WorldRuntime. */
export class ServerRuntime {
  readonly #logger: Logger;
  readonly #cacheStore: CacheStore | undefined;
  readonly #coordinator: CoordinatorRuntime;
  readonly #coordinatorConnection: InProcessCoordinatorConnection;
  readonly #worldRuntime: WorldRuntime;
  readonly #assetServer: AssetServer | undefined;
  #started = false;

  /** Constructs the embedded Coordinator, WorldRuntime, and AssetServer without binding until {@link start}. */
  constructor(config: ServerConfig, logger: Logger) {
    this.#logger = logger;

    const xteaKeys =
      config.xteaKeysPath === undefined
        ? new Map<number, readonly [number, number, number, number]>()
        : loadXteaKeysFromFile(config.xteaKeysPath);

    if (config.cacheDir !== undefined) {
      this.#cacheStore = new CacheStore(config.cacheDir);
    }

    const storage = createSqliteStorage({ filename: config.sqlitePath ?? ":memory:" });
    const authMode = config.authMode ?? "dev-auto-create";
    const defaultAccountRights =
      config.defaultAccountRights ?? defaultRightsForEnvironment(config.modeWhere, authMode);
    this.#coordinator = new CoordinatorRuntime({
      storage,
      authMode,
      defaultAccountRights,
      logger: logger.child("coordinator"),
    });

    const worldRef: { current: WorldRuntime | undefined } = { current: undefined };
    this.#coordinatorConnection = this.#coordinator.createInProcessClient({
      logger: logger.child("rpc"),
      getActiveLeases: () => worldRef.current?.world.getActiveLeases() ?? [],
      onWorldEvicted: (reason) => {
        logger.error("server.world_evicted", "Embedded world evicted by Coordinator.", { reason });
        void worldRef.current?.selfFence();
      },
    });

    this.#worldRuntime = new WorldRuntime({
      host: config.host,
      port: config.gamePort,
      metadata: {
        worldId: config.worldId,
        instanceId: `world-${config.worldId}-${randomUUID().slice(0, 8)}`,
        publicHost: config.publicHost,
        location: { flagId: 77, name: "United States" },
        flags: WORLD_FLAGS.MEMBERS,
        activity: "Open592",
        maxPlayers: 2000,
      },
      coordinator: this.#coordinatorConnection.client,
      rsaDecryptor: new RsaDecryptor(config.rsaKeyPair),
      xteaKeys,
      logger: logger.child("world"),
      ...(this.#cacheStore === undefined ? {} : { cacheStore: this.#cacheStore }),
      ...(config.clientFilesDir === undefined ? {} : { clientFilesDir: config.clientFilesDir }),
      ...(config.checkpointIntervalTicks === undefined
        ? {}
        : { checkpointIntervalTicks: config.checkpointIntervalTicks }),
    });
    worldRef.current = this.#worldRuntime;

    if (config.clientFilesDir !== undefined) {
      this.#assetServer = new AssetServer({
        clientFilesDir: config.clientFilesDir,
        host: config.host,
        port: config.httpPort,
        publicHost: config.publicHost,
        member: true,
        worldId: config.worldId,
        ...(config.modeWhere === undefined ? {} : { modeWhere: config.modeWhere }),
        logger: logger.child("http"),
      });
    }
  }

  /** Authoritative embedded Coordinator runtime. */
  get coordinator(): CoordinatorRuntime {
    return this.#coordinator;
  }

  /** Embedded single-world runtime. */
  get worldRuntime(): WorldRuntime {
    return this.#worldRuntime;
  }

  /** Shared deterministic world state managed by the embedded world runtime. */
  get world(): WorldState {
    return this.#worldRuntime.world;
  }

  /** Bound HTTP asset server port, or {@code undefined} if HTTP serving is inactive. */
  get httpPort(): number | undefined {
    return this.#assetServer?.port;
  }

  /** Bound multiplexed TCP game server port. */
  get gamePort(): number {
    return this.#worldRuntime.gamePort;
  }

  /** Runs SQLite migrations, registers the embedded world, and starts HTTP/TCP listeners and ticks. */
  async start(tickIntervalMs: number = GAME_TICK_MS): Promise<StartedServerInfo> {
    if (this.#started) {
      return {
        httpPort: this.#assetServer?.port,
        gamePort: this.#worldRuntime.gamePort,
        xteaKeysLoaded: this.#worldRuntime.world.xteaKeyCount,
        archivesIndexed: this.#cacheStore?.archives.length ?? 0,
      };
    }

    if (this.#cacheStore === undefined) {
      this.#logger.warn(
        "cache.missing",
        "No cache directory found; JS5 and cache collision disabled.",
      );
    }

    await this.#coordinator.start();
    const httpPort = this.#assetServer === undefined ? undefined : await this.#assetServer.start();
    const worldInfo = await this.#worldRuntime.start(tickIntervalMs);
    this.#started = true;

    return {
      httpPort,
      gamePort: worldInfo.gamePort,
      xteaKeysLoaded: worldInfo.xteaKeysLoaded,
      archivesIndexed: worldInfo.archivesIndexed,
    };
  }

  /** Flushes active sessions, closes RPC and HTTP/TCP listeners, and shuts down storage cleanly. */
  async stop(): Promise<void> {
    await this.#worldRuntime.stop();
    await this.#coordinatorConnection.client.close();
    if (this.#assetServer !== undefined) {
      await this.#assetServer.stop();
    }
    await this.#coordinator.stop();
    this.#cacheStore?.close();
    this.#started = false;
  }
}
