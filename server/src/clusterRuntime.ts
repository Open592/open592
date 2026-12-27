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
import { GAME_TICK_MS, MODE_WHERE, RsaDecryptor } from "@open592/protocol";
import type { XteaKey } from "@open592/protocol";
import { createSqliteStorage } from "@open592/storage";
import { CacheStore, loadXteaKeysFromFile, WorldRuntime } from "@open592/world";

import type { ClusterTopology, StartedClusterInfo, WorldTopologyEntry } from "./topology.ts";

export type { ClusterTopology, StartedClusterInfo, WorldTopologyEntry } from "./topology.ts";

interface HostedWorld {
  readonly runtime: WorldRuntime;
  readonly closeRpc: () => Promise<void>;
  readonly getControls?: () => InProcessTransportControls | undefined;
}

/** Unified composition root hosting 1 Coordinator, 1 optional AssetServer, and N WorldRuntimes. */
export class ClusterRuntime {
  readonly #topology: ClusterTopology;
  readonly #logger: Logger;
  readonly #cacheStore: CacheStore | undefined;
  readonly #xteaKeys: ReadonlyMap<number, XteaKey>;
  readonly #coordinator: CoordinatorRuntime;
  readonly #assetServer: AssetServer | undefined;
  readonly #hostedWorlds: HostedWorld[] = [];
  #started = false;

  /** Constructs the embedded cluster without binding network listeners until {@link start}. */
  constructor(topology: ClusterTopology, logger: Logger) {
    if (topology.worlds.length === 0) {
      throw new Error("ClusterTopology must define at least one world.");
    }
    this.#topology = topology;
    this.#logger = logger;
    this.#xteaKeys =
      topology.xteaKeysPath === undefined
        ? new Map<number, XteaKey>()
        : loadXteaKeysFromFile(topology.xteaKeysPath);
    if (topology.cacheDir !== undefined) {
      this.#cacheStore = new CacheStore(
        topology.cacheDir,
        topology.mapPatchesDir === undefined
          ? undefined
          : { mapPatchesDir: topology.mapPatchesDir },
      );
    }

    const storage = createSqliteStorage({ filename: topology.sqlitePath ?? ":memory:" });
    this.#coordinator = new CoordinatorRuntime({
      storage,
      logger: logger.child("coordinator"),
      ...(topology.authenticator === undefined ? {} : { authenticator: topology.authenticator }),
      ...(topology.grantAccountCreationMembership === undefined
        ? {}
        : { grantAccountCreationMembership: topology.grantAccountCreationMembership }),
      ...(topology.heartbeatIntervalMs === undefined
        ? {}
        : { heartbeatIntervalMs: topology.heartbeatIntervalMs }),
      ...(topology.leaseTtlMs === undefined ? {} : { leaseTtlMs: topology.leaseTtlMs }),
      ...(topology.evictionHopBlockMs === undefined
        ? {}
        : { evictionHopBlockMs: topology.evictionHopBlockMs }),
      ...(topology.sweepIntervalMs === undefined
        ? {}
        : { sweepIntervalMs: topology.sweepIntervalMs }),
      ...(topology.now === undefined ? {} : { now: topology.now }),
      ...(topology.transport === "ws"
        ? {
            rpcServer: {
              host: topology.host,
              port: topology.rpcPort ?? 0,
              ...(topology.rpcAuthToken === undefined ? {} : { authToken: topology.rpcAuthToken }),
            },
          }
        : {}),
    });

    if (topology.clientFilesDir !== undefined) {
      const primaryWorldId = topology.worlds[0]?.worldId ?? 1;
      this.#assetServer = new AssetServer({
        clientFilesDir: topology.clientFilesDir,
        host: topology.host,
        port: topology.httpPort,
        publicHost: topology.publicHost,
        member: true,
        modeWhere: topology.modeWhere ?? MODE_WHERE.WTQA,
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

  /** Primary (first) hosted {@link WorldRuntime}, once started. */
  get primaryWorld(): WorldRuntime {
    const first = this.#hostedWorlds[0]?.runtime;
    if (first === undefined) {
      throw new Error("ClusterRuntime has not been started.");
    }
    return first;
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

  /** Starts the Coordinator, optional HTTP asset server, and every configured game world. */
  async start(tickIntervalMs: number = GAME_TICK_MS): Promise<StartedClusterInfo> {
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
        mapPatchesLoaded: this.#cacheStore?.mapPatchCount ?? 0,
      };
    }

    if (this.#cacheStore === undefined) {
      this.#logger.warn(
        "cache.missing",
        "No cache directory found; JS5 and cache collision disabled.",
      );
    }

    const coordInfo = await this.#coordinator.start();
    const httpPort = this.#assetServer === undefined ? undefined : await this.#assetServer.start();
    const rsaDecryptor = new RsaDecryptor(this.#topology.rsaKeyPair);

    const startedWorlds = await Promise.all(
      this.#topology.worlds.map(async (entry) => {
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
      mapPatchesLoaded: this.#cacheStore?.mapPatchCount ?? 0,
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
    entry: WorldTopologyEntry,
    rsaDecryptor: RsaDecryptor,
    rpcPort: number | undefined,
  ): HostedWorld {
    const worldRef: { current: WorldRuntime | undefined } = { current: undefined };
    const worldLogger = this.#logger.child(`world-${entry.worldId}`);
    let client: CoordinatorClient;
    let closeRpc: () => Promise<void>;
    let getControls: (() => InProcessTransportControls | undefined) | undefined;

    if (this.#topology.transport === "ws" && rpcPort !== undefined) {
      const wsClient = createWebSocketCoordinatorClient(
        {
          url: `ws://${this.#topology.host}:${rpcPort}/rpc`,
          ...(this.#topology.rpcAuthToken === undefined
            ? {}
            : { authToken: this.#topology.rpcAuthToken }),
        },
        {
          logger: worldLogger.child("rpc"),
          getActiveLeases: () => worldRef.current?.world.getActiveLeases() ?? [],
          onWorldEvicted: (reason) => {
            worldLogger.error("server.world_evicted", "Hosted world evicted by Coordinator.", {
              reason,
            });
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
        onWorldEvicted: (reason) => {
          worldLogger.error("server.world_evicted", "Hosted world evicted by Coordinator.", {
            reason,
          });
          void worldRef.current?.selfFence();
        },
      });
      client = conn.client;
      closeRpc = () => conn.client.close();
      getControls = () => conn.getCurrentControls();
    }

    const runtime = new WorldRuntime({
      host: this.#topology.host,
      port: entry.port,
      metadata: {
        worldId: entry.worldId,
        instanceId: `world-${entry.worldId}-${randomUUID().slice(0, 8)}`,
        publicHost: this.#topology.publicHost,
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
      ...(this.#topology.clientFilesDir === undefined
        ? {}
        : { clientFilesDir: this.#topology.clientFilesDir }),
      ...(this.#topology.checkpointIntervalTicks === undefined
        ? {}
        : { checkpointIntervalTicks: this.#topology.checkpointIntervalTicks }),
    });
    worldRef.current = runtime;
    return getControls === undefined ? { runtime, closeRpc } : { runtime, closeRpc, getControls };
  }
}
