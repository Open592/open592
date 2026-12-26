import type { ActiveLeaseReport } from "@open592/coordinator-api";
import type { Logger } from "@open592/logging";
import { TickClock } from "@open592/protocol";
import type { ClientCheatPacket, XteaKey } from "@open592/protocol";

import type { CacheStore } from "../cache/cacheStore.ts";
import { ClipSource } from "./clipSource.ts";
import { createDefaultDevCommandRegistry } from "./devTools/index.ts";
import type { DevCommandRegistry } from "./devTools/index.ts";
import type { GameSession } from "./gameSession.ts";
import { MAX_PLAYERS } from "./gpi.ts";
import { Scene } from "./scene.ts";

/** Options configuring shared world data for {@link WorldState}. */
export interface WorldStateOptions {
  /** Map-square XTEA keys keyed by {@code (mapX << 8) | mapZ}. */
  readonly xteaKeys: ReadonlyMap<number, XteaKey>;
  /** Optional revision-592 cache store enabling live terrain and loc collision maps. */
  readonly cacheStore?: CacheStore;
  /** Optional custom developer command registry (defaults to {@link createDefaultDevCommandRegistry}). */
  readonly devCommands?: DevCommandRegistry;
}

/** Shared server world state coordinating XTEA keys, collision caches, player slots, and ticks. */
export class WorldState {
  readonly #keys: ReadonlyMap<number, XteaKey>;
  readonly #clipSource: ClipSource | undefined;
  readonly #clock = new TickClock();
  readonly #sessions = new Map<number, GameSession>();
  readonly #devCommands: DevCommandRegistry;

  /** Initializes shared world state and optional cache-backed collision source. */
  constructor(options: WorldStateOptions) {
    this.#keys = options.xteaKeys;
    this.#clipSource =
      options.cacheStore === undefined
        ? undefined
        : new ClipSource(options.cacheStore, options.xteaKeys);
    this.#devCommands = options.devCommands ?? createDefaultDevCommandRegistry();
  }

  /** Registered server-side developer command registry shared across sessions. */
  get devCommands(): DevCommandRegistry {
    return this.#devCommands;
  }

  /** Dispatches a decoded {@code CLIENT_CHEAT (78)} command against this world's command registry. */
  dispatchClientCheat(session: GameSession, packet: ClientCheatPacket, logger: Logger): boolean {
    return this.#devCommands.dispatch(
      {
        player: session.player,
        session,
        scene: session.scene,
        world: this,
        output: session.messages.console,
        registry: this.#devCommands,
        fromShortcut: packet.fromShortcut,
        raw: packet.raw,
      },
      packet,
      logger,
    );
  }

  /** Deterministic 600ms game tick clock. */
  get clock(): TickClock {
    return this.#clock;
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
    for (let slot = 1; slot < MAX_PLAYERS; slot += 1) {
      if (!this.#sessions.has(slot)) {
        return slot;
      }
    }
    return undefined;
  }

  /** Creates a fresh {@link Scene} backed by the world's XTEA keys and collision source. */
  createScene(): Scene {
    return new Scene(this.#keys, this.#clipSource);
  }

  /** Registers an active {@link GameSession} so it receives 600ms world ticks. */
  registerSession(session: GameSession): void {
    this.#sessions.set(session.playerIndex, session);
  }

  /** Removes a disconnected {@link GameSession} and frees its slot if it still owns {@code playerIndex}. */
  unregisterSession(playerIndex: number, expected?: GameSession): boolean {
    const existing = this.#sessions.get(playerIndex);
    if (existing === undefined || (expected !== undefined && existing !== expected)) {
      return false;
    }
    existing.markClosed();
    this.#sessions.delete(playerIndex);
    return true;
  }

  /** Broadcasts {@code UPDATE_REBOOT_TIMER} (opcode 92) to all connected players. */
  broadcastRebootTimer(ticks: number): void {
    for (const session of this.#sessions.values()) {
      session.sendRebootTimer(ticks);
    }
  }

  /** Advances the deterministic {@link TickClock} by one 600ms cycle and ticks every session. */
  tick(): number {
    const currentTick = this.#clock.advance();
    for (const session of this.#sessions.values()) {
      session.tick();
    }
    return currentTick;
  }

  /** Marks all active sessions closed during server shutdown. */
  clearSessions(): void {
    for (const session of this.#sessions.values()) {
      session.markClosed();
    }
    this.#sessions.clear();
  }
}
