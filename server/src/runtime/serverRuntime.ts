import type { Logger } from "@open592/logging";

import { CacheStore } from "../cache/cacheStore.ts";
import { loadXteaKeysFromFile } from "../cache/mapData.ts";
import type { ServerConfig } from "../config.ts";
import { RsaDecryptor } from "../engine/rsaDecryptor.ts";
import { GAME_TICK_MS } from "../engine/tickClock.ts";
import { AssetServer } from "../http/assetServer.ts";
import { WorldState } from "../world/worldState.ts";
import { TcpGameServer } from "./tcpServer.ts";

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

/** Coordinates the HTTP asset server, cache store, TCP game server, and 600ms tick loop driver. */
export class ServerRuntime {
  readonly #logger: Logger;
  readonly #cacheStore: CacheStore | undefined;
  readonly #world: WorldState;
  readonly #assetServer: AssetServer | undefined;
  readonly #tcpServer: TcpGameServer;
  #tickTimer: NodeJS.Timeout | undefined;
  #started = false;

  /** Constructs the server runtime from {@code config} without binding sockets until {@link start}. */
  constructor(config: ServerConfig, logger: Logger) {
    this.#logger = logger;

    const xteaKeys =
      config.xteaKeysPath === undefined
        ? new Map<number, readonly [number, number, number, number]>()
        : loadXteaKeysFromFile(config.xteaKeysPath);

    if (config.cacheDir !== undefined) {
      this.#cacheStore = new CacheStore(config.cacheDir);
    }

    this.#world = new WorldState(
      this.#cacheStore === undefined ? { xteaKeys } : { xteaKeys, cacheStore: this.#cacheStore },
    );

    if (config.clientFilesDir !== undefined) {
      this.#assetServer = new AssetServer({
        clientFilesDir: config.clientFilesDir,
        host: config.host,
        port: config.httpPort,
        publicHost: config.publicHost,
        member: true,
        logger: logger.child("http"),
      });
    }

    this.#tcpServer = new TcpGameServer({
      host: config.host,
      port: config.gamePort,
      worldId: config.worldId,
      publicHost: config.publicHost,
      world: this.#world,
      rsaDecryptor: new RsaDecryptor(config.rsaKeyPair),
      logger: logger.child("tcp"),
      ...(this.#cacheStore === undefined ? {} : { cacheStore: this.#cacheStore }),
      ...(config.clientFilesDir === undefined ? {} : { clientFilesDir: config.clientFilesDir }),
    });
  }

  /** Shared deterministic world state managed by this runtime. */
  get world(): WorldState {
    return this.#world;
  }

  /** Bound HTTP asset server port, or {@code undefined} if HTTP serving is inactive. */
  get httpPort(): number | undefined {
    return this.#assetServer?.port;
  }

  /** Bound multiplexed TCP game server port. */
  get gamePort(): number {
    return this.#tcpServer.port;
  }

  /** Warms the JS5 master index, binds HTTP/TCP servers, and starts the 600ms tick loop. */
  async start(tickIntervalMs: number = GAME_TICK_MS): Promise<StartedServerInfo> {
    if (this.#started) {
      return {
        httpPort: this.#assetServer?.port,
        gamePort: this.#tcpServer.port,
        xteaKeysLoaded: this.#world.xteaKeyCount,
        archivesIndexed: this.#cacheStore?.archives.length ?? 0,
      };
    }

    let archivesIndexed = 0;
    if (this.#cacheStore === undefined) {
      this.#logger.warn(
        "cache.missing",
        "No cache directory found; JS5 and cache collision disabled.",
      );
    } else {
      const master = this.#cacheStore.getMasterIndex();
      archivesIndexed = this.#cacheStore.archives.length;
      this.#logger.info(
        "cache.ready",
        "Verified revision-592 cache and synthesized master index.",
        {
          cache_dir: this.#cacheStore.cacheDir,
          archives: archivesIndexed,
          master_index_bytes: master.length,
        },
      );
    }

    const httpPort = this.#assetServer === undefined ? undefined : await this.#assetServer.start();
    const gamePort = await this.#tcpServer.start();

    this.#tickTimer = setInterval(() => {
      this.#world.tick();
    }, tickIntervalMs);
    this.#started = true;

    return {
      httpPort,
      gamePort,
      xteaKeysLoaded: this.#world.xteaKeyCount,
      archivesIndexed,
    };
  }

  /** Stops the 600ms tick loop, closes HTTP/TCP listeners, and releases the cache handle. */
  async stop(): Promise<void> {
    if (this.#tickTimer !== undefined) {
      clearInterval(this.#tickTimer);
      this.#tickTimer = undefined;
    }
    this.#world.clearSessions();
    await this.#tcpServer.stop();
    if (this.#assetServer !== undefined) {
      await this.#assetServer.stop();
    }
    this.#cacheStore?.close();
    this.#started = false;
  }
}
