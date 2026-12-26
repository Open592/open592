import { TickClock } from "@open592/protocol";

import type { ClipMap } from "./collisionMap.ts";
import type { Player } from "./player.ts";
import { SymbolRegistry } from "./symbols.ts";

/** Total player slots in the revision-592 GPI table (indices 1..2047 are valid players). */
export const MAX_WORLD_PLAYERS = 2048;

/** Per-player lifecycle hooks connecting an external transport adapter to {@link World.tick}. */
export interface PlayerTickHooks {
  /** Phase 2: advances player actions/queues before movement; return true to suppress walking this tick. */
  onActionTick?(player: Player): boolean;
  /** Phase 3: resolves the active {@link ClipMap} used to validate player movement steps. */
  getClip?(player: Player): ClipMap | undefined;
  /** Phase 4: synchronizes finalized tick positions, GPI updates, and queued effects to the client. */
  onSync?(player: Player, clearMinimapFlag: boolean): void;
}

interface RegisteredPlayer {
  readonly player: Player;
  readonly hooks: PlayerTickHooks;
}

/** Options configuring a pure deterministic simulation {@link World}. */
export interface WorldOptions {
  /** Optional pre-populated symbolic cache ID registry. */
  readonly symbols?: SymbolRegistry;
}

/** Deterministic, transport-free revision-592 simulation kernel driving canonical multi-phase 600ms ticks. */
export class World {
  readonly #clock = new TickClock();
  readonly #symbols: SymbolRegistry;
  readonly #players = new Map<number, RegisteredPlayer>();

  /** Creates an isolated simulation world with zero process-wide singletons. */
  constructor(options: WorldOptions = {}) {
    this.#symbols = options.symbols ?? new SymbolRegistry();
  }

  /** Deterministic 600ms game tick clock. */
  get clock(): TickClock {
    return this.#clock;
  }

  /** Shared symbolic cache ID registry for this world. */
  get symbols(): SymbolRegistry {
    return this.#symbols;
  }

  /** Number of active players registered in this world. */
  get playerCount(): number {
    return this.#players.size;
  }

  /** Allocates the lowest free player slot in {@code 1..2047}, or {@code undefined} when full. */
  allocatePlayerSlot(): number | undefined {
    for (let slot = 1; slot < MAX_WORLD_PLAYERS; slot += 1) {
      if (!this.#players.has(slot)) {
        return slot;
      }
    }
    return undefined;
  }

  /** Registers a {@link Player} with optional transport sync hooks for multi-phase ticking. */
  addPlayer(player: Player, hooks: PlayerTickHooks = {}): void {
    this.#players.set(player.index, { player, hooks });
  }

  /** Unregisters {@code playerIndex} if present (and matching {@code expected} when provided). */
  removePlayer(playerIndex: number, expected?: Player): boolean {
    const existing = this.#players.get(playerIndex);
    if (existing === undefined || (expected !== undefined && existing.player !== expected)) {
      return false;
    }
    this.#players.delete(playerIndex);
    return true;
  }

  /** Looks up an active {@link Player} by slot index ({@code 1..2047}). */
  getPlayer(playerIndex: number): Player | undefined {
    return this.#players.get(playerIndex)?.player;
  }

  /** Looks up an active {@link Player} by its Coordinator {@code accountId}. */
  getPlayerByAccountId(accountId: string): Player | undefined {
    for (const entry of this.#players.values()) {
      if (entry.player.accountId === accountId) {
        return entry.player;
      }
    }
    return undefined;
  }

  /** Returns a point-in-time array of active {@link Player}s in deterministic slot order. */
  players(): readonly Player[] {
    return [...this.#players.values()]
      .map((entry) => entry.player)
      .toSorted((a, b) => a.index - b.index);
  }

  /** Removes all players from the simulation world. */
  clearPlayers(): void {
    this.#players.clear();
  }

  /** Advances the world by one 600ms cycle across Clock -> Actions -> Movement -> Sync -> Cleanup phases. */
  tick(): number {
    const currentTick = this.#clock.advance();
    const ordered = [...this.#players.values()].toSorted((a, b) => a.player.index - b.player.index);
    const movementLocked = new Set<number>();

    for (const { player, hooks } of ordered) {
      if (hooks.onActionTick?.(player) === true) {
        movementLocked.add(player.index);
      }
    }

    const clearMinimap = new Set<number>();
    for (const { player, hooks } of ordered) {
      if (movementLocked.has(player.index)) {
        continue;
      }
      const outcome = player.movement.stepTick(player, hooks.getClip?.(player));
      if (outcome.clearMinimapFlag) {
        clearMinimap.add(player.index);
      }
    }

    for (const { player, hooks } of ordered) {
      hooks.onSync?.(player, clearMinimap.has(player.index));
    }

    for (const { player } of ordered) {
      player.markSynced();
      player.clearTick();
    }

    return currentTick;
  }
}
