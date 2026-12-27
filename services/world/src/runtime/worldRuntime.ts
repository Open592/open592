import { performance } from "node:perf_hooks";

import type { SessionReleaseReason, WorldControlHandler } from "@open592/coordinator-api";
import type { Logger } from "@open592/logging";
import { GAME_TICK_MS } from "@open592/protocol";
import type { WorldLifecycleState, WorldMetadata } from "@open592/protocol";

import { assertSymbolsValidInCache } from "../cache/symbolValidator.ts";
import type { GameSession } from "../world/gameSession.ts";
import { WorldState } from "../world/worldState.ts";
import { SessionCheckpointManager } from "./checkpointManager.ts";
import { TcpGameServer } from "./tcpServer.ts";
import type { StartedWorldInfo, WorldRuntimeOptions } from "./worldRuntimeTypes.ts";

export type { StartedWorldInfo, WorldRuntimeOptions } from "./worldRuntimeTypes.ts";

const DEFAULT_CHECKPOINT_INTERVAL_TICKS = 500;

/** Authoritative game world runtime owning ticks, TCP routing, heartbeats, checkpoints, and drain. */
export class WorldRuntime {
  readonly #options: WorldRuntimeOptions;
  readonly #logger: Logger;
  readonly #world: WorldState;
  readonly #checkpoints: SessionCheckpointManager;
  readonly #tcpServer: TcpGameServer;
  readonly #checkpointIntervalTicks: number;
  #tickTimer: NodeJS.Timeout | undefined;
  #heartbeatTimer: NodeJS.Timeout | undefined;
  #state: WorldLifecycleState = "STARTING";
  #lastTickDurationMs = 0;
  #drainTicksRemaining: number | undefined;
  #started = false;
  #stopping = false;

  /** Constructs a world runtime without binding sockets or registering until {@link start}. */
  constructor(options: WorldRuntimeOptions) {
    this.#options = options;
    this.#logger = options.logger;
    this.#checkpointIntervalTicks =
      options.checkpointIntervalTicks ?? DEFAULT_CHECKPOINT_INTERVAL_TICKS;

    this.#world = new WorldState(
      options.cacheStore === undefined
        ? { xteaKeys: options.xteaKeys }
        : { xteaKeys: options.xteaKeys, cacheStore: options.cacheStore },
    );
    this.#checkpoints = new SessionCheckpointManager(
      options.metadata,
      options.coordinator,
      this.#world,
      options.logger.child("checkpoint"),
    );
    this.#tcpServer = new TcpGameServer({
      host: options.host,
      port: options.port,
      metadata: options.metadata,
      coordinator: options.coordinator,
      world: this.#world,
      rsaDecryptor: options.rsaDecryptor,
      releaseSession: (session, reason) => this.releaseSession(session, reason),
      logger: options.logger.child("tcp"),
      ...(options.cacheStore === undefined ? {} : { cacheStore: options.cacheStore }),
      ...(options.clientFilesDir === undefined ? {} : { clientFilesDir: options.clientFilesDir }),
    });
  }

  /** Public metadata identifying this game world. */
  get metadata(): WorldMetadata {
    return this.#options.metadata;
  }

  /** Shared deterministic {@link WorldState} owned by this runtime. */
  get world(): WorldState {
    return this.#world;
  }

  /** Current lifecycle state ({@code STARTING}, {@code ONLINE}, {@code DRAINING}, {@code OFFLINE}). */
  get state(): WorldLifecycleState {
    return this.#state;
  }

  /** Bound TCP port for this world server. */
  get gamePort(): number {
    return this.#tcpServer.port;
  }

  /** Warms cache metadata, binds TCP, registers with Coordinator, and starts tick/heartbeat loops. */
  async start(tickIntervalMs: number = GAME_TICK_MS): Promise<StartedWorldInfo> {
    if (this.#started) {
      return this.#startedInfo(
        this.#tcpServer.port,
        this.#options.cacheStore?.archives.length ?? 0,
      );
    }

    const archivesIndexed = this.#warmAndValidateCache();

    const gamePort = await this.#tcpServer.start();
    const control: WorldControlHandler = {
      kickPlayer: (accountId, reason) => this.kickPlayer(accountId, reason),
      initiateShutdown: (countdownTicks, reason) => this.initiateDrain(countdownTicks, reason),
    };

    const registered = await this.#options.coordinator.registerWorld(
      { metadata: this.#options.metadata, activeLeases: this.#world.getActiveLeases() },
      control,
    );
    if (!registered.accepted) {
      await this.#tcpServer.stop();
      throw new Error(
        `Coordinator rejected world ${this.#options.metadata.worldId} (${registered.reason}): ${registered.message}`,
      );
    }

    this.#state = "ONLINE";
    this.#started = true;
    this.#stopping = false;
    this.#tickTimer = setInterval(() => {
      this.#runTick();
    }, tickIntervalMs);
    if (registered.heartbeatIntervalMs > 0) {
      this.#heartbeatTimer = setInterval(() => {
        void this.sendHeartbeat();
      }, registered.heartbeatIntervalMs);
    }
    return this.#startedInfo(gamePort, archivesIndexed);
  }

  /** Sends one liveness heartbeat and lease renewal batch, self-fencing immediately if evicted. */
  async sendHeartbeat(): Promise<void> {
    if (!this.#started || this.#state === "OFFLINE") {
      return;
    }
    try {
      const result = await this.#options.coordinator.heartbeatWorld({
        worldId: this.#options.metadata.worldId,
        instanceId: this.#options.metadata.instanceId,
        state: this.#state,
        playerCount: this.#world.playerCount,
        tickDurationMs: this.#lastTickDurationMs,
        activeLeases: this.#world.getActiveLeases(),
      });
      if (!result.ok) {
        this.#logger.error(
          "world.self_fence",
          "Coordinator reported world evicted; dropping local sessions without saving.",
          { world_id: this.#options.metadata.worldId },
        );
        await this.selfFence();
        return;
      }
      for (const accountId of result.revokedAccountIds) {
        const session = this.#world.getSessionByAccountId(accountId);
        if (session !== undefined) {
          this.#logger.warn("world.lease_revoked", "Dropping local session with revoked lease.", {
            account_id: accountId,
          });
          session.forceDisconnect(false);
        }
      }
    } catch (error) {
      this.#logger.warn("world.heartbeat_error", "World heartbeat RPC failed.", {
        world_id: this.#options.metadata.worldId,
        reason: error instanceof Error ? error.message : String(error),
      });
    }
  }

  /** Flushes a player's final snapshot to the Coordinator and sends {@code LOGOUT (33)}. */
  async kickPlayer(accountId: string, reason: string): Promise<void> {
    const session = this.#world.getSessionByAccountId(accountId);
    if (session === undefined) {
      return;
    }
    this.#logger.info("world.kick_player", "Kicking player at Coordinator request.", {
      account_id: accountId,
      reason,
    });
    await this.releaseSession(session, "logout");
    session.forceDisconnect(true);
  }

  /** Transitions to {@code DRAINING}, broadcasts {@code UPDATE_REBOOT_TIMER (92)}, and drains at T=0. */
  async initiateDrain(countdownTicks: number, reason: string): Promise<void> {
    if (this.#state === "OFFLINE") {
      return;
    }
    this.#state = "DRAINING";
    this.#logger.info("world.draining", "Initiating graceful world drain.", {
      world_id: this.#options.metadata.worldId,
      countdown_ticks: countdownTicks,
      reason,
    });
    try {
      const { worldId, instanceId } = this.#options.metadata;
      await this.#options.coordinator.setWorldState(worldId, instanceId, "DRAINING");
    } catch {
      this.#logger.warn(
        "world.drain_state_notify_failed",
        "Failed to notify Coordinator of drain.",
      );
    }
    const clampedTicks = Math.max(0, Math.trunc(countdownTicks));
    this.#world.broadcastRebootTimer(clampedTicks);
    if (clampedTicks === 0) {
      await this.stop();
      return;
    }
    this.#drainTicksRemaining = clampedTicks;
  }

  /** Persists a final fenced snapshot and releases the Coordinator lease for {@code session}. */
  releaseSession(session: GameSession, reason: SessionReleaseReason): Promise<void> {
    return this.#checkpoints.releaseSession(session, reason);
  }

  /** Immediately drops all local sessions without writing to storage after a split-brain eviction. */
  async selfFence(): Promise<void> {
    this.#stopTimers();
    this.#state = "OFFLINE";
    this.#started = false;
    for (const session of this.#world.sessions()) {
      session.forceDisconnect(false);
    }
    this.#world.clearSessions();
    await this.#tcpServer.stop();
  }

  /** Freezes ticks, flushes every remaining player save to Coordinator, deregisters, and stops TCP. */
  async stop(): Promise<void> {
    if (this.#stopping) {
      return;
    }
    this.#stopping = true;
    this.#stopTimers();
    await this.#checkpoints.flushAllSessions();

    if (this.#started && this.#options.coordinator.isConnected()) {
      try {
        const { worldId, instanceId } = this.#options.metadata;
        await this.#options.coordinator.deregisterWorld(worldId, instanceId);
      } catch {
        this.#logger.warn("world.deregister_failed", "Failed to deregister world on shutdown.");
      }
    }

    this.#state = "OFFLINE";
    this.#started = false;
    await this.#tcpServer.stop();
  }

  #startedInfo(gamePort: number, archivesIndexed: number): StartedWorldInfo {
    return {
      gamePort,
      xteaKeysLoaded: this.#world.xteaKeyCount,
      archivesIndexed,
      mapPatchesLoaded: this.#options.cacheStore?.mapPatchCount ?? 0,
    };
  }

  #warmAndValidateCache(): number {
    const cacheStore = this.#options.cacheStore;
    if (cacheStore === undefined) {
      return 0;
    }
    cacheStore.getMasterIndex();
    const checked = assertSymbolsValidInCache(this.#world.engine.symbols, cacheStore, {
      skipMissingArchives: true,
    });
    this.#logger.info("world.symbols_validated", "Validated YAML symbols against rev-592 cache.", {
      world_id: this.#options.metadata.worldId,
      symbols_checked: checked,
      map_patches: cacheStore.mapPatchCount,
    });
    return cacheStore.archives.length;
  }

  #stopTimers(): void {
    clearInterval(this.#tickTimer);
    clearInterval(this.#heartbeatTimer);
    this.#tickTimer = undefined;
    this.#heartbeatTimer = undefined;
  }

  #runTick(): void {
    const start = performance.now();
    const tick = this.#world.tick();
    this.#lastTickDurationMs = performance.now() - start;
    if (this.#checkpointIntervalTicks > 0 && tick % this.#checkpointIntervalTicks === 0) {
      this.#checkpoints.schedulePeriodicCheckpoints();
    }
    if (this.#drainTicksRemaining !== undefined) {
      this.#drainTicksRemaining -= 1;
      if (this.#drainTicksRemaining <= 0) {
        this.#drainTicksRemaining = undefined;
        void this.stop();
      }
    }
  }
}
