import type { Logger } from "@open592/logging";
import { TickClock } from "@open592/protocol";
import type { ClientCheatPacket } from "@open592/protocol";

import type { ClipMap } from "./collisionMap.ts";
import { CommandRegistry } from "./commandRegistry.ts";
import { ContentEventBus } from "./contentApi.ts";
import type { ContentModule, ContentRegistrar } from "./contentApi.ts";
import type { Player } from "./player.ts";
import { SymbolRegistry } from "./symbols.ts";

/** Total player slots in the revision-592 GPI table (indices 1..2047 are valid players). */
export const MAX_WORLD_PLAYERS = 2048;

/** Per-player lifecycle hooks connecting an external transport adapter to {@link World.tick}. */
export interface PlayerTickHooks {
  /** Optional Phase 2 extension run alongside {@link Player.queue}; return true to lock movement. */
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
  /** Optional initial {@link ContentModule}s mounted at world construction. */
  readonly modules?: readonly ContentModule[];
  /** Optional diagnostic count of loaded XTEA map-square keys for telemetry commands. */
  readonly xteaKeyCount?: number;
}

/** Deterministic, transport-free revision-592 simulation kernel driving canonical multi-phase 600ms ticks. */
export class World {
  readonly #clock = new TickClock();
  readonly #symbols: SymbolRegistry;
  readonly #commands = new CommandRegistry();
  readonly #events = new ContentEventBus();
  readonly #modules = new Set<string>();
  readonly #players = new Map<number, RegisteredPlayer>();
  readonly #xteaKeyCount: number;

  /** Creates an isolated simulation world with zero process-wide singletons. */
  constructor(options: WorldOptions = {}) {
    this.#symbols = options.symbols ?? new SymbolRegistry();
    this.#xteaKeyCount = options.xteaKeyCount ?? 0;
    for (const mod of options.modules ?? []) {
      this.registerModule(mod);
    }
  }

  /** Deterministic 600ms game tick clock. */
  get clock(): TickClock {
    return this.#clock;
  }

  /** Shared symbolic cache ID registry for this world. */
  get symbols(): SymbolRegistry {
    return this.#symbols;
  }

  /** World-scoped RBAC command registry populated by mounted {@link ContentModule}s. */
  get commands(): CommandRegistry {
    return this.#commands;
  }

  /** World-scoped lifecycle, teleport, and interaction event bus. */
  get events(): ContentEventBus {
    return this.#events;
  }

  /** Number of active players registered in this world. */
  get playerCount(): number {
    return this.#players.size;
  }

  /** Diagnostic count of loaded map-square XTEA keys (0 in pure headless test worlds). */
  get xteaKeyCount(): number {
    return this.#xteaKeyCount;
  }

  /** Mounts a {@link ContentModule} onto this world once (throws on duplicate module IDs). */
  registerModule(module: ContentModule): this {
    if (this.#modules.has(module.id)) {
      throw new Error(`Duplicate content module '${module.id}'.`);
    }
    this.#modules.add(module.id);
    const registrar: ContentRegistrar = {
      onCommand: (spec, handler) => {
        this.#commands.register(spec, handler);
      },
      addCommandTriggerValidator: (validator) => {
        this.#commands.addTriggerValidator(validator);
      },
      addIgnoredCommandPrefix: (prefix) => {
        this.#commands.addIgnoredPrefix(prefix);
      },
      beforeTeleport: (predicate) => {
        this.#events.addBeforeTeleport(predicate);
      },
      onTeleportLand: (handler) => {
        this.#events.addOnTeleportLand(handler);
      },
      onLogin: (handler) => {
        this.#events.addOnLogin(handler);
      },
      onLogout: (handler) => {
        this.#events.addOnLogout(handler);
      },
      onLocOp: (loc, option, handler) => {
        this.#events.addLocOp(this.#symbols.resolve("loc", loc), option, handler);
      },
      onButton: (interfaceId, componentId, handler) => {
        this.#events.addButton(
          this.#symbols.resolve("interface", interfaceId),
          componentId,
          handler,
        );
      },
      onItemOp: (item, option, handler) => {
        this.#events.addItemOp(this.#symbols.resolve("item", item), option, handler);
      },
      onNpcOp: (npc, option, handler) => {
        this.#events.addNpcOp(this.#symbols.resolve("npc", npc), option, handler);
      },
    };
    module.register(registrar);
    return this;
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

  /** Registers a {@link Player} with optional transport sync hooks and emits {@code onLogin}. */
  addPlayer(player: Player, hooks: PlayerTickHooks = {}): void {
    player.attachWorld(this);
    this.#players.set(player.index, { player, hooks });
    this.#events.emitLogin(player, this);
  }

  /** Fast-forwards {@code long} actions, emits {@code onLogout}, and removes {@code playerIndex}. */
  removePlayer(playerIndex: number, expected?: Player): boolean {
    const existing = this.#players.get(playerIndex);
    if (existing === undefined || (expected !== undefined && existing.player !== expected)) {
      return false;
    }
    existing.player.queue.fastForwardOnLogout();
    this.#events.emitLogout(existing.player, this);
    existing.player.detachWorld();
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

  /** Resolves the active collision {@link ClipMap} attached to {@code player}, if available. */
  getClipFor(player: Player): ClipMap | undefined {
    return this.#players.get(player.index)?.hooks.getClip?.(player);
  }

  /** Dispatches a decoded {@link ClientCheatPacket} against this world's {@link CommandRegistry}. */
  dispatchCommand(player: Player, packet: ClientCheatPacket, logger?: Logger): boolean {
    return this.#commands.dispatch(player, this, packet, logger);
  }

  /** Returns a point-in-time array of active {@link Player}s in deterministic slot order. */
  players(): readonly Player[] {
    return [...this.#players.values()]
      .map((entry) => entry.player)
      .toSorted((a, b) => a.index - b.index);
  }

  /** Removes all players from the simulation world. */
  clearPlayers(): void {
    for (const { player } of this.#players.values()) {
      player.queue.clearAll();
      player.detachWorld();
    }
    this.#players.clear();
  }

  /** Advances the world by one 600ms cycle across Clock -> Actions -> Movement -> Sync -> Cleanup phases. */
  tick(): number {
    const currentTick = this.#clock.advance();
    const ordered = [...this.#players.values()].toSorted((a, b) => a.player.index - b.player.index);
    const movementLocked = new Set<number>();

    for (const { player, hooks } of ordered) {
      const queueLocked = player.queue.tick();
      const hookLocked = hooks.onActionTick?.(player) === true;
      if (queueLocked || hookLocked) {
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
