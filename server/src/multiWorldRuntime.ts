import { randomUUID } from "node:crypto";

import { AssetServer } from "@open592/assets";
import { CoordinatorRuntime } from "@open592/coordinator";
import { createWebSocketCoordinatorClient } from "@open592/coordinator-api";
import type {
  CoordinatorClient,
  InProcessCoordinatorConnection,
  InProcessTransportControls,
} from "@open592/coordinator-api";
import type { Logger } from "@open592/logging";
import {
  GAME_TICK_MS,
  MODE_WHERE,
  RsaDecryptor,
  WORLD_FLAGS,
  defaultRightsForEnvironment,
} from "@open592/protocol";
import type { XteaKey } from "@open592/protocol";
import { createSqliteStorage } from "@open592/storage";
import { CacheStore, loadXteaKeysFromFile, WorldRuntime } from "@open592/world";

import type {
  MultiWorldEntryConfig,
  MultiWorldRuntimeOptions,
  StartedMultiWorldInfo,
} from "./multiWorldTypes.ts";

export type {
  MultiWorldEntryConfig,
  MultiWorldRuntimeOptions,
  StartedMultiWorldInfo,
} from "./multiWorldTypes.ts";

interface HostedWorld {
  readonly runtime: WorldRuntime;
  readonly closeRpc: () => Promise<void>;
  readonly getControls?: () => InProcessTransportControls | undefined;
}

/** Default two-world WTQA topology for {@code just server-multi} (World 1 :40001 Members, World 2 :40002 Free). */
export const DEFAULT_MULTI_WORLDS: readonly MultiWorldEntryConfig[] = [
  { worldId: 1, port: 40_001, flags: WORLD_FLAGS.MEMBERS, activity: "Members" },
  { worldId: 2, port: 40_002, flags: WORLD_FLAGS.NONE, activity: "Free" },
];

/** Runs 1 Coordinator, 1 WTQA AssetServer, and N WorldRuntimes in one process over in-process or WS RPC. */
export class MultiWorldRuntime {
  readonly #options: MultiWorldRuntimeOptions;
  readonly #logger: Logger;
  readonly #cacheStore: CacheStore | undefined;
  readonly #xteaKeys: ReadonlyMap<number, XteaKey>;
  readonly #coordinator: CoordinatorRuntime;
  readonly #assetServer: AssetServer | undefined;
  readonly #hostedWorlds: HostedWorld[] = [];
  #started = false;

  /** Constructs the multi-world cluster without binding listeners until {@link start}. */
  constructor(options: MultiWorldRuntimeOptions, logger: Logger) {
    this.#options = options;
    this.#logger = logger;
    this.#xteaKeys =
      options.xteaKeysPath === undefined
        ? new Map<number, XteaKey>()
        : loadXteaKeysFromFile(options.xteaKeysPath);
    if (options.cacheDir !== undefined) {
      this.#cacheStore = new CacheStore(options.cacheDir);
    }

    const storage = createSqliteStorage({ filename: options.sqlitePath ?? ":memory:" });
    const effectiveAuthMode = options.authMode ?? "dev-auto-create";
    const effectiveModeWhere = options.modeWhere ?? MODE_WHERE.WTQA;
    const defaultAccountRights =
      options.defaultAccountRights ??
      defaultRightsForEnvironment(effectiveModeWhere, effectiveAuthMode);
    this.#coordinator = new CoordinatorRuntime({
      storage,
      logger: logger.child("coordinator"),
      authMode: effectiveAuthMode,
      defaultAccountRights,
      ...(options.heartbeatIntervalMs === undefined
        ? {}
        : { heartbeatIntervalMs: options.heartbeatIntervalMs }),
      ...(options.leaseTtlMs === undefined ? {} : { leaseTtlMs: options.leaseTtlMs }),
      ...(options.evictionHopBlockMs === undefined
        ? {}
        : { evictionHopBlockMs: options.evictionHopBlockMs }),
      ...(options.sweepIntervalMs === undefined
        ? {}
        : { sweepIntervalMs: options.sweepIntervalMs }),
      ...(options.now === undefined ? {} : { now: options.now }),
      ...(options.transport === "ws"
        ? {
            rpcServer: {
              host: options.host,
              port: options.rpcPort ?? 0,
              ...(options.rpcAuthToken === undefined ? {} : { authToken: options.rpcAuthToken }),
            },
          }
        : {}),
    });

    if (options.clientFilesDir !== undefined) {
      const primaryWorldId = options.worlds[0]?.worldId ?? 1;
      this.#assetServer = new AssetServer({
        clientFilesDir: options.clientFilesDir,
        host: options.host,
        port: options.httpPort,
        publicHost: options.publicHost,
        member: true,
        modeWhere: options.modeWhere ?? 2,
        worldId: primaryWorldId,
        logger: logger.child("http"),
      });
    }
  }

  /** Embedded authoritative Coordinator runtime. */
  get coordinator(): CoordinatorRuntime {
    return this.#coordinator;
  }

  /** All active {@link WorldRuntime} instances hosted by this cluster. */
  get worlds(): readonly WorldRuntime[] {
    return this.#hostedWorlds.map((entry) => entry.runtime);
  }

  /** Looks up a hosted {@link WorldRuntime} by numeric world ID. */
  getWorld(worldId: number): WorldRuntime | undefined {
    return this.#hostedWorlds.find((entry) => entry.runtime.metadata.worldId === worldId)?.runtime;
  }

  /** Returns fault-injection controls for an in-process world's Coordinator transport, if applicable. */
  getWorldControls(worldId: number): InProcessTransportControls | undefined {
    return this.#hostedWorlds
      .find((entry) => entry.runtime.metadata.worldId === worldId)
      ?.getControls?.();
  }

  /** Bound HTTP asset server port, or {@code undefined} if disabled. */
  get httpPort(): number | undefined {
    return this.#assetServer?.port;
  }

  /** Bound Coordinator WebSocket RPC port, or {@code undefined} in in-process mode. */
  get rpcPort(): number | undefined {
    return this.#coordinator.rpcPort;
  }

  /** Starts the Coordinator, HTTP asset server, and every configured game world. */
  async start(tickIntervalMs: number = GAME_TICK_MS): Promise<StartedMultiWorldInfo> {
    if (this.#started) {
      return {
        httpPort: this.#assetServer?.port,
        rpcPort: this.#coordinator.rpcPort,
        worlds: this.#hostedWorlds.map((entry) => ({
          worldId: entry.runtime.metadata.worldId,
          gamePort: entry.runtime.gamePort,
        })),
        xteaKeysLoaded: this.#xteaKeys.size,
        archivesIndexed: this.#cacheStore?.archives.length ?? 0,
      };
    }

    const coordInfo = await this.#coordinator.start();
    const httpPort = this.#assetServer === undefined ? undefined : await this.#assetServer.start();
    const rsaDecryptor = new RsaDecryptor(this.#options.rsaKeyPair);

    const startedWorlds = await Promise.all(
      this.#options.worlds.map(async (entry) => {
        const hosted = this.#createHostedWorld(entry, rsaDecryptor, coordInfo.rpcPort);
        this.#hostedWorlds.push(hosted);
        const info = await hosted.runtime.start(tickIntervalMs);
        return { worldId: entry.worldId, gamePort: info.gamePort };
      }),
    );

    this.#started = true;
    return {
      httpPort,
      rpcPort: coordInfo.rpcPort,
      worlds: startedWorlds,
      xteaKeysLoaded: this.#xteaKeys.size,
      archivesIndexed: this.#cacheStore?.archives.length ?? 0,
    };
  }

  /** Stops all hosted worlds, RPC links, HTTP asset server, Coordinator, and shared cache store. */
  async stop(): Promise<void> {
    await Promise.all(
      this.#hostedWorlds.map(async (entry) => {
        await entry.runtime.stop();
        await entry.closeRpc();
      }),
    );
    this.#hostedWorlds.length = 0;
    if (this.#assetServer !== undefined) {
      await this.#assetServer.stop();
    }
    await this.#coordinator.stop();
    this.#cacheStore?.close();
    this.#started = false;
  }

  #createHostedWorld(
    entry: MultiWorldEntryConfig,
    rsaDecryptor: RsaDecryptor,
    rpcPort: number | undefined,
  ): HostedWorld {
    const worldRef: { current: WorldRuntime | undefined } = { current: undefined };
    const worldLogger = this.#logger.child(`world-${entry.worldId}`);
    let client: CoordinatorClient;
    let closeRpc: () => Promise<void>;
    let getControls: (() => InProcessTransportControls | undefined) | undefined;

    if (this.#options.transport === "ws" && rpcPort !== undefined) {
      const wsClient = createWebSocketCoordinatorClient(
        {
          url: `ws://${this.#options.host}:${rpcPort}/rpc`,
          ...(this.#options.rpcAuthToken === undefined
            ? {}
            : { authToken: this.#options.rpcAuthToken }),
        },
        {
          logger: worldLogger.child("rpc"),
          getActiveLeases: () => worldRef.current?.world.getActiveLeases() ?? [],
          onWorldEvicted: () => {
            void worldRef.current?.selfFence();
          },
        },
      );
      client = wsClient;
      closeRpc = () => wsClient.close();
    } else {
      const conn: InProcessCoordinatorConnection = this.#coordinator.createInProcessClient({
        logger: worldLogger.child("rpc"),
        getActiveLeases: () => worldRef.current?.world.getActiveLeases() ?? [],
        onWorldEvicted: () => {
          void worldRef.current?.selfFence();
        },
      });
      client = conn.client;
      closeRpc = () => conn.client.close();
      getControls = () => conn.getCurrentControls();
    }

    const runtime = new WorldRuntime({
      host: this.#options.host,
      port: entry.port,
      metadata: {
        worldId: entry.worldId,
        instanceId: `world-${entry.worldId}-${randomUUID().slice(0, 8)}`,
        publicHost: this.#options.publicHost,
        location: { flagId: 77, name: "United States" },
        flags: entry.flags,
        activity: entry.activity,
        maxPlayers: entry.maxPlayers ?? 2000,
      },
      coordinator: client,
      rsaDecryptor,
      xteaKeys: this.#xteaKeys,
      logger: worldLogger,
      ...(this.#cacheStore === undefined ? {} : { cacheStore: this.#cacheStore }),
      ...(this.#options.clientFilesDir === undefined
        ? {}
        : { clientFilesDir: this.#options.clientFilesDir }),
      ...(this.#options.checkpointIntervalTicks === undefined
        ? {}
        : { checkpointIntervalTicks: this.#options.checkpointIntervalTicks }),
    });
    worldRef.current = runtime;
    return getControls === undefined ? { runtime, closeRpc } : { runtime, closeRpc, getControls };
  }
}
