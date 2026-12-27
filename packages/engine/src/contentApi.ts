import type { PlayerAction } from "./actionQueue.ts";
import type { CommandHandler, CommandSpec, CommandTriggerValidator } from "./commandRegistry.ts";
import type { Coord } from "./coord.ts";
import type { Player } from "./player.ts";
import type { SymbolRef } from "./symbols.ts";
import type { World } from "./world.ts";

/** Event passed to {@code beforeTeleport} and {@code onTeleportLand} hooks. */
export interface TeleportHookEvent {
  /** Player initiating or completing the teleport. */
  readonly player: Player;
  /** Owning simulation world. */
  readonly world: World;
  /** Symbolic teleport style name (e.g. {@code "tablet"}, {@code "standard"}, {@code "instant"}). */
  readonly style: string;
  /** Target world coordinate. */
  readonly destination: Coord;
}

/** Event passed to scenery ({@code Loc}) interaction handlers. */
export interface LocOpEvent {
  /** Interacting player. */
  readonly player: Player;
  /** Owning simulation world. */
  readonly world: World;
  /** Archive 16 loc ID. */
  readonly locId: number;
  /** Click option index ({@code 1..5}). */
  readonly option: number;
  /** World tile of the clicked scenery object. */
  readonly coord: Coord;
}

/** Event passed to interface component button handlers. */
export interface ButtonEvent {
  /** Clicking player. */
  readonly player: Player;
  /** Owning simulation world. */
  readonly world: World;
  /** Archive 3 interface ID. */
  readonly interfaceId: number;
  /** Component child index inside {@link interfaceId}. */
  readonly componentId: number;
  /** Click option index ({@code 1..10}). */
  readonly option: number;
}

/** Event passed to inventory item interaction handlers. */
export interface ItemOpEvent {
  /** Interacting player. */
  readonly player: Player;
  /** Owning simulation world. */
  readonly world: World;
  /** Archive 19 item ID. */
  readonly itemId: number;
  /** Inventory slot index. */
  readonly slot: number;
  /** Click option index ({@code 1..5}). */
  readonly option: number;
}

/** Event passed to NPC interaction handlers. */
export interface NpcOpEvent {
  /** Interacting player. */
  readonly player: Player;
  /** Owning simulation world. */
  readonly world: World;
  /** Archive 18 NPC definition ID. */
  readonly npcId: number;
  /** Active NPC world slot index. */
  readonly npcIndex: number;
  /** Click option index ({@code 1..5}). */
  readonly option: number;
}

/** Unified content registration API handed to every {@link ContentModule}. */
export interface ContentRegistrar {
  /** Registers a server command (dev tool or player command) with single-path RBAC. */
  onCommand(spec: CommandSpec, handler: CommandHandler): void;
  /** Adds a trigger validator (e.g. client prefix-trap check) to the world's command registry. */
  addCommandTriggerValidator(validator: CommandTriggerValidator): void;
  /** Registers a lowercased command prefix to ignore silently (e.g. client {@code "fps "}). */
  addIgnoredCommandPrefix(prefix: string): void;
  /** Subscribes a predicate that can veto a teleport before costs or departure animations run. */
  beforeTeleport(predicate: (event: TeleportHookEvent) => boolean): void;
  /** Subscribes a listener invoked when any teleport lands at its destination. */
  onTeleportLand(handler: (event: TeleportHookEvent) => void): void;
  /** Subscribes a listener invoked when a player enters the simulation world. */
  onLogin(handler: (player: Player, world: World) => void): void;
  /** Subscribes a listener invoked when a player leaves the simulation world. */
  onLogout(handler: (player: Player, world: World) => void): void;
  /** Registers a scenery interaction handler for {@code (loc, option)}. */
  onLocOp(
    loc: SymbolRef,
    option: number,
    handler: (event: LocOpEvent) => void | PlayerAction,
  ): void;
  /** Registers an interface button handler for {@code (interfaceId, componentId)}. */
  onButton(
    interfaceId: SymbolRef,
    componentId: number,
    handler: (event: ButtonEvent) => void | PlayerAction,
  ): void;
  /** Registers an inventory item option handler for {@code (item, option)}. */
  onItemOp(
    item: SymbolRef,
    option: number,
    handler: (event: ItemOpEvent) => void | PlayerAction,
  ): void;
  /** Registers an NPC interaction handler for {@code (npc, option)}. */
  onNpcOp(
    npc: SymbolRef,
    option: number,
    handler: (event: NpcOpEvent) => void | PlayerAction,
  ): void;
}

/** Self-contained domain feature module mounted onto a {@link World}. */
export interface ContentModule {
  /** Unique dotted module identifier (e.g. {@code "magic.teleports"}, {@code "dev.navigation"}). */
  readonly id: string;
  /** Registers commands, interactions, and lifecycle hooks against {@code content}. */
  register(content: ContentRegistrar): void;
}

/** Internal world-scoped store backing {@link ContentRegistrar} hooks and dispatchers. */
export class ContentEventBus {
  readonly #beforeTeleport: Array<(event: TeleportHookEvent) => boolean> = [];
  readonly #onTeleportLand: Array<(event: TeleportHookEvent) => void> = [];
  readonly #onLogin: Array<(player: Player, world: World) => void> = [];
  readonly #onLogout: Array<(player: Player, world: World) => void> = [];
  readonly #locOps = new Map<string, (event: LocOpEvent) => void | PlayerAction>();
  readonly #buttons = new Map<string, (event: ButtonEvent) => void | PlayerAction>();
  readonly #itemOps = new Map<string, (event: ItemOpEvent) => void | PlayerAction>();
  readonly #npcOps = new Map<string, (event: NpcOpEvent) => void | PlayerAction>();

  /** Registers a {@code beforeTeleport} veto predicate. */
  addBeforeTeleport(predicate: (event: TeleportHookEvent) => boolean): void {
    this.#beforeTeleport.push(predicate);
  }

  /** Registers an {@code onTeleportLand} callback. */
  addOnTeleportLand(handler: (event: TeleportHookEvent) => void): void {
    this.#onTeleportLand.push(handler);
  }

  /** Registers an {@code onLogin} callback. */
  addOnLogin(handler: (player: Player, world: World) => void): void {
    this.#onLogin.push(handler);
  }

  /** Registers an {@code onLogout} callback. */
  addOnLogout(handler: (player: Player, world: World) => void): void {
    this.#onLogout.push(handler);
  }

  /** Registers a scenery interaction handler keyed by {@code locId:option}. */
  addLocOp(
    locId: number,
    option: number,
    handler: (event: LocOpEvent) => void | PlayerAction,
  ): void {
    this.#locOps.set(`${locId}:${option}`, handler);
  }

  /** Registers an interface button handler keyed by {@code interfaceId:componentId}. */
  addButton(
    interfaceId: number,
    componentId: number,
    handler: (event: ButtonEvent) => void | PlayerAction,
  ): void {
    this.#buttons.set(`${interfaceId}:${componentId}`, handler);
  }

  /** Registers an item interaction handler keyed by {@code itemId:option}. */
  addItemOp(
    itemId: number,
    option: number,
    handler: (event: ItemOpEvent) => void | PlayerAction,
  ): void {
    this.#itemOps.set(`${itemId}:${option}`, handler);
  }

  /** Registers an NPC interaction handler keyed by {@code npcId:option}. */
  addNpcOp(
    npcId: number,
    option: number,
    handler: (event: NpcOpEvent) => void | PlayerAction,
  ): void {
    this.#npcOps.set(`${npcId}:${option}`, handler);
  }

  /** Evaluates all registered {@code beforeTeleport} predicates, returning false on the first veto. */
  allowTeleport(event: TeleportHookEvent): boolean {
    for (const predicate of this.#beforeTeleport) {
      if (!predicate(event)) {
        return false;
      }
    }
    return true;
  }

  /** Invokes all registered {@code onTeleportLand} listeners. */
  emitTeleportLanded(event: TeleportHookEvent): void {
    for (const handler of this.#onTeleportLand) {
      handler(event);
    }
  }

  /** Invokes all registered {@code onLogin} listeners. */
  emitLogin(player: Player, world: World): void {
    for (const handler of this.#onLogin) {
      handler(player, world);
    }
  }

  /** Invokes all registered {@code onLogout} listeners. */
  emitLogout(player: Player, world: World): void {
    for (const handler of this.#onLogout) {
      handler(player, world);
    }
  }

  /** Looks up a registered scenery interaction handler. */
  findLocOp(
    locId: number,
    option: number,
  ): ((event: LocOpEvent) => void | PlayerAction) | undefined {
    return this.#locOps.get(`${locId}:${option}`);
  }

  /** Looks up a registered interface button handler. */
  findButton(
    interfaceId: number,
    componentId: number,
  ): ((event: ButtonEvent) => void | PlayerAction) | undefined {
    return this.#buttons.get(`${interfaceId}:${componentId}`);
  }

  /** Looks up a registered inventory item option handler. */
  findItemOp(
    itemId: number,
    option: number,
  ): ((event: ItemOpEvent) => void | PlayerAction) | undefined {
    return this.#itemOps.get(`${itemId}:${option}`);
  }

  /** Looks up a registered NPC interaction handler. */
  findNpcOp(
    npcId: number,
    option: number,
  ): ((event: NpcOpEvent) => void | PlayerAction) | undefined {
    return this.#npcOps.get(`${npcId}:${option}`);
  }
}
