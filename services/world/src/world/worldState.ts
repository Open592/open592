import type { ActiveLeaseReport } from "@open592/coordinator-api";
import { World } from "@open592/engine";
import type { Logger } from "@open592/logging";
import type { ClientCheatPacket, TickClock, XteaKey } from "@open592/protocol";

import type { CacheStore } from "../cache/cacheStore.ts";
import { ClipSource } from "./clipSource.ts";
import { createDefaultDevCommandRegistry } from "./devTools/index.ts";
import type { DevCommandRegistry } from "./devTools/index.ts";
import type { GameSession } from "./gameSession.ts";
import { Scene } from "./scene.ts";

/** Options configuring shared world data for {@link WorldState}. */
export interface WorldStateOptions {
  /** Map-square XTEA keys keyed by {@code (mapX << 8) | mapZ}. */
  readonly xteaKeys: ReadonlyMap<number, XteaKey>;
  /** Optional revision-592 cache store enabling live terrain and loc collision maps. */
  readonly cacheStore?: CacheStore;
  /** Optional custom developer command registry (defaults to {@link createDefaultDevCommandRegistry}). */
  readonly devCommands?: DevCommandRegistry;
  /** Optional pre-configured deterministic simulation {@link World}. */
  readonly engine?: World;
}

/** Shared server world state pairing the deterministic {@link World} engine with cache collision and network sessions. */
export class WorldState {
  readonly #engine: World;
  readonly #keys: ReadonlyMap<number, XteaKey>;
  readonly #clipSource: ClipSource | undefined;
  readonly #sessions = new Map<number, GameSession>();
  readonly #devCommands: DevCommandRegistry;

  /** Initializes shared world state, simulation engine, and optional cache-backed collision source. */
  constructor(options: WorldStateOptions) {
    this.#engine = options.engine ?? new World();
    this.#keys = options.xteaKeys;
    this.#clipSource =
      options.cacheStore === undefined
        ? undefined
        : new ClipSource(options.cacheStore, options.xteaKeys);
    this.#devCommands = options.devCommands ?? createDefaultDevCommandRegistry();
  }

  /** Underlying pure deterministic {@link World} simulation kernel. */
  get engine(): World {
    return this.#engine;
  }

  /** Registered server-side developer command registry shared across sessions. */
  get devCommands(): DevCommandRegistry {
    return this.#devCommands;
  }

  /** Dispatches a decoded {@code CLIENT_CHEAT (78)} command against this world's command registry. */
  dispatchClientCheat(session: GameSession, packet: ClientCheatPacket, logger: Logger): boolean {
    const handled = this.#devCommands.dispatch(
      {
        player: session.player,
        session,
        scene: session.scene,
        world: this,
        output: session.player.messages.console,
        registry: this.#devCommands,
        fromShortcut: packet.fromShortcut,
        raw: packet.raw,
      },
      packet,
      logger,
    );
    session.flushEffects();
    return handled;
  }

  /** Deterministic 600ms game tick clock owned by {@link engine}. */
  get clock(): TickClock {
    return this.#engine.clock;
  }

  /** Number of currently active player sessions in the world. */
  get playerCount(): number {
    return this.#sessions.size;
  }

  /** Total number of loaded map-square XTEA keys. */
  get xteaKeyCount(): number {
    return this.#keys.size;
  }

  /** Returns a point-in-time array of all active {@link GameSession} instances. */
  sessions(): readonly GameSession[] {
    return [...this.#sessions.values()];
  }

  /** Looks up an active session by its Coordinator {@code accountId}. */
  getSessionByAccountId(accountId: string): GameSession | undefined {
    for (const session of this.#sessions.values()) {
      if (session.accountId === accountId) {
        return session;
      }
    }
    return undefined;
  }

  /** Collects active Coordinator lease descriptors for world heartbeat renewal. */
  getActiveLeases(): readonly ActiveLeaseReport[] {
    const leases: ActiveLeaseReport[] = [];
    for (const session of this.#sessions.values()) {
      if (session.accountId !== undefined && session.leaseEpoch > 0) {
        leases.push({ accountId: session.accountId, leaseEpoch: session.leaseEpoch });
      }
    }
    return leases;
  }

  /** Allocates the lowest free player slot in {@code 1..2047}, or {@code undefined} if full. */
  allocatePlayerSlot(): number | undefined {
    return this.#engine.allocatePlayerSlot();
  }

  /** Creates a fresh {@link Scene} backed by the world's XTEA keys and collision source. */
  createScene(): Scene {
    return new Scene(this.#keys, this.#clipSource);
  }

  /** Registers an active {@link GameSession} and mounts its {@link Player} onto {@link engine}. */
  registerSession(session: GameSession): void {
    this.#sessions.set(session.playerIndex, session);
    this.#engine.addPlayer(session.player, {
      onActionTick: () => session.tickActions(),
      getClip: () => session.scene.clip,
      onSync: (_player, clearMinimapFlag) => {
        session.syncTick(clearMinimapFlag, false);
      },
    });
  }

  /** Removes a disconnected {@link GameSession} and frees its slot if it still owns {@code playerIndex}. */
  unregisterSession(playerIndex: number, expected?: GameSession): boolean {
    const existing = this.#sessions.get(playerIndex);
    if (existing === undefined || (expected !== undefined && existing !== expected)) {
      return false;
    }
    existing.markClosed();
    this.#sessions.delete(playerIndex);
    this.#engine.removePlayer(playerIndex, existing.player);
    return true;
  }

  /** Broadcasts {@code UPDATE_REBOOT_TIMER} (opcode 92) to all connected players. */
  broadcastRebootTimer(ticks: number): void {
    for (const session of this.#sessions.values()) {
      session.sendRebootTimer(ticks);
    }
  }

  /** Advances the canonical multi-phase 600ms tick across all registered players in lockstep. */
  tick(): number {
    return this.#engine.tick();
  }

  /** Marks all active sessions closed and clears engine player registrations on shutdown. */
  clearSessions(): void {
    for (const session of this.#sessions.values()) {
      session.markClosed();
    }
    this.#sessions.clear();
    this.#engine.clearPlayers();
  }
}
