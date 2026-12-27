import { createPlayerPrivileges } from "@open592/protocol";
import type { PlayerPrivileges, PlayerSnapshot, StaffRights } from "@open592/protocol";

import { ActionQueue } from "./actionQueue.ts";
import { createCoord } from "./coord.ts";
import type { Coord } from "./coord.ts";
import { MovementQueue } from "./movementQueue.ts";
import type { PendingAnim, PendingSpotAnim, PlayerAppearance } from "./playerAppearance.ts";
import { createEffectPlayerMessenger } from "./playerEvents.ts";
import type { PlayerEffect, PlayerMessenger } from "./playerEvents.ts";
import { PlayerInterfaces } from "./playerInterfaces.ts";
import { PlayerState } from "./playerState.ts";
import {
  ENGINE_VARP_RUN_MODE,
  applyPlayerSpotAnim,
  applyPlayerTelejump,
  applyPlayerTeleport,
  buildSoundEffect,
  buildStatEffect,
  captureDomainPlayerSnapshot,
  computePlayerExtendedMask,
  createDefaultInitialState,
  resetPlayerTickFlags,
} from "./playerSync.ts";
import type { PlayerOptions, SpotAnimOptions, SynthSoundOptions } from "./playerSync.ts";
import { SymbolRegistry } from "./symbols.ts";
import type { SymbolRef } from "./symbols.ts";
import type { World } from "./world.ts";

export type { PlayerOptions, SpotAnimOptions, SynthSoundOptions } from "./playerSync.ts";

/** Unified, transport-free domain player entity owning coordinates, state, action queue, movement, and GPI masks. */
export class Player {
  /** Player slot index in {@code 1..2047}. */
  readonly index: number;
  /** Display username. */
  readonly username: string;
  /** Optional persistent Coordinator account UUIDv7. */
  readonly accountId: string | undefined;
  /** Immutable staff rights and moderator level privilege facade. */
  readonly privileges: PlayerPrivileges;
  /** Mutable skills, varps, varbits, run energy, and weight store. */
  readonly state: PlayerState;
  /** Queued corner waypoints and walk/run stepper. */
  readonly movement: MovementQueue;
  /** Modal interface, CS2 script, and server-trigger controller. */
  readonly interfaces: PlayerInterfaces;
  /** Deterministic synchronous generator action queue ({@code weak/normal/strong/soft/long}). */
  readonly queue: ActionQueue;
  /** Transport-agnostic chatbox and developer console messenger. */
  readonly messages: PlayerMessenger;
  /** Absolute X coordinate. */
  x: number;
  /** Absolute Z coordinate. */
  z: number;
  /** Height plane index ({@code 0..3}). */
  plane: number;
  /** Last absolute X coordinate synchronized via GPI. */
  lastSyncedX: number;
  /** Last absolute Z coordinate synchronized via GPI. */
  lastSyncedZ: number;
  /** Last plane index synchronized via GPI. */
  lastSyncedPlane: number;
  /** Current visual appearance data. */
  appearance: PlayerAppearance;
  /** Pending movement delta taken during the current tick. */
  step: readonly [number, number] | undefined;
  /** Whether the pending {@link step} encodes as a 4-bit run direction. */
  running = false;
  /** Whether position jumped and must encode as GPI type 3 teleport. */
  teleported = false;
  /** Whether to emit the {@code 0x20} appearance block on the next GPI tick. */
  pendingAppearance = true;
  /** Optional 14-bit facing yaw for mask {@code 0x40}. */
  pendingFaceDirection: number | undefined;
  /** Optional overhead chat line for mask {@code 0x400}. */
  pendingSay: string | undefined;
  /** Optional animation sequence payload for mask {@code 0x8}. */
  pendingAnim: PendingAnim | undefined;
  /** Optional primary spot-animation payload for mask {@code 0x1000}. */
  pendingSpotAnim1: PendingSpotAnim | undefined;
  /** Optional secondary spot-animation payload for mask {@code 0x40000}. */
  pendingSpotAnim2: PendingSpotAnim | undefined;
  /** Persistent movement interpolation speed for mask {@code 0x1}. */
  pendingMoveType: number | undefined;
  /** Single-tick temporary movement speed override for mask {@code 0x200} ({@code 127} = instant teleport). */
  pendingTempMoveType: number | undefined;

  readonly #symbols: SymbolRegistry;
  readonly #effects: PlayerEffect[] = [];
  #world: World | undefined;

  /** Initializes a domain player entity without requiring sockets, ciphers, or network sessions. */
  constructor(options: PlayerOptions) {
    const start = createCoord(options.coord.x, options.coord.z, options.coord.plane);
    this.index = options.index;
    this.username = options.username;
    this.accountId = options.accountId;
    this.x = start.x;
    this.z = start.z;
    this.plane = start.plane;
    this.lastSyncedX = start.x;
    this.lastSyncedZ = start.z;
    this.lastSyncedPlane = start.plane;
    this.privileges = options.privileges ?? createPlayerPrivileges(0, 0);
    this.appearance = options.appearance;
    this.#symbols = options.symbols ?? new SymbolRegistry();
    const initial = options.initialState ?? createDefaultInitialState();
    this.state = new PlayerState(initial);
    this.movement = new MovementQueue((initial.varps.get(ENGINE_VARP_RUN_MODE) ?? 0) !== 0);
    const emit = (effect: PlayerEffect): void => {
      this.#effects.push(effect);
    };
    this.messages = createEffectPlayerMessenger(emit);
    this.interfaces = new PlayerInterfaces(this.#symbols, emit);
    this.queue = new ActionQueue(this.interfaces);
  }

  /** Owning simulation {@link World}, when registered. */
  get world(): World | undefined {
    return this.#world;
  }

  /** True while a blocking modal interface is open on this player. */
  get hasModalOpen(): boolean {
    return this.interfaces.hasModalOpen;
  }

  /** True when protected access is held by a strong queued action or open modal interface. */
  get isBusy(): boolean {
    return this.queue.isMovementLocked || this.interfaces.hasModalOpen;
  }

  /** Immutable snapshot of the player's current world coordinate. */
  get coord(): Coord {
    return { x: this.x, z: this.z, plane: this.plane };
  }

  /** Associates the owning simulation {@link World} (called by {@link World.addPlayer}). */
  attachWorld(world: World): void {
    this.#world = world;
  }

  /** Clears the owning simulation {@link World} reference (called on logout or clear). */
  detachWorld(): void {
    this.#world = undefined;
  }

  /** Returns true when this player holds at least {@code required} staff rights. */
  hasRights(required: StaffRights): boolean {
    return this.privileges.hasRights(required);
  }

  /** Returns true when this player holds Player Moderator status (or higher). */
  isPlayerMod(): boolean {
    return this.privileges.isPlayerMod();
  }

  /** Returns true when this player holds Jagex Moderator / administrator rights. */
  isJagexMod(): boolean {
    return this.privileges.isJagexMod();
  }

  /** Atomic engine placement ({@code p_telejump}): jumps to {@code dest}, stops movement, and flags GPI teleport. */
  telejump(dest: Coord): void {
    applyPlayerTelejump(this, dest);
  }

  /** Smooth 1-tile step on the same plane, or atomic {@link telejump} for longer jumps ({@code p_teleport}). */
  teleport(dest: Coord): void {
    applyPlayerTeleport(this, dest);
  }

  /** Cancels any active movement waypoints and clears the client minimap flag if set. */
  stopMovement(): void {
    const hadDest = this.movement.destination !== undefined;
    this.movement.clear();
    if (hadDest) {
      this.#effects.push({ kind: "minimap_flag", coord: undefined });
    }
  }

  /** Schedules an Archive 20 animation sequence by symbol name or numeric ID ({@code -1} cancels). */
  anim(seq: SymbolRef, delay = 0): void {
    this.pendingAnim = { id: this.#symbols.resolve("anim", seq), delay };
  }

  /** Cancels any active animation sequence on the player. */
  clearAnim(): void {
    this.pendingAnim = { id: -1, delay: 0 };
  }

  /** Schedules an Archive 21 spot-animation by symbol name or numeric ID on slot 1 or 2. */
  spotAnim(spot: SymbolRef, opts: SpotAnimOptions = {}): void {
    applyPlayerSpotAnim(this, this.#symbols, spot, opts);
  }

  /** Queues an Archive 4 synthesized sound effect by symbol name or numeric ID. */
  playSound(sound: SymbolRef, opts: SynthSoundOptions = {}): void {
    this.#effects.push(buildSoundEffect(this.#symbols, sound, opts));
  }

  /** Opens an Archive 3 interface in the primary modal slot (convenience wrapper over {@link interfaces}). */
  openInterface(id: SymbolRef, modal = true): void {
    this.interfaces.open(id, modal);
  }

  /** Closes the primary modal interface slot (convenience wrapper over {@link interfaces}). */
  closeInterfaces(forceEmit = false): void {
    this.interfaces.close(forceEmit);
  }

  /** Forces an immediate {@code REBUILD_NORMAL} scene refresh centered on the player. */
  forceRebuildScene(): void {
    this.#effects.push({ kind: "rebuild_scene" });
  }

  /** Updates a single skill, refreshes appearance combat level if changed, and queues a stat effect. */
  setSkill(skillId: number, rawLevel: number, rawXp?: number): void {
    const { stat, combatLevel } = this.state.setSkill(skillId, rawLevel, rawXp);
    this.#syncCombatLevel(combatLevel);
    this.#effects.push(buildStatEffect(stat));
  }

  /** Updates all 24 skills to {@code rawLevel} and queues stat effects for each skill. */
  setAllSkills(rawLevel: number): void {
    const { stats, combatLevel } = this.state.setAllSkills(rawLevel);
    this.#syncCombatLevel(combatLevel);
    for (const stat of stats) {
      this.#effects.push(buildStatEffect(stat));
    }
  }

  /** Updates a persistent player variable and queues a varp sync effect. */
  setVarp(varpId: number, value: number): void {
    this.state.setVarp(varpId, value);
    this.#effects.push({ kind: "varp", id: varpId, value });
  }

  /** Updates a persistent player varbit and queues a varbit sync effect. */
  setVarbit(varbitId: number, value: number): void {
    this.state.setVarbit(varbitId, value);
    this.#effects.push({ kind: "varbit", id: varbitId, value });
  }

  /** Queues a client-only variable ({@code varc}) update effect. */
  setVarc(varcId: number, value: number): void {
    this.#effects.push({ kind: "varc", id: varcId, value });
  }

  /** Updates run energy (clamped {@code 0..100}) and queues a run-energy sync effect. */
  setRunEnergy(energy: number): void {
    this.#effects.push({ kind: "run_energy", energy: this.state.setRunEnergy(energy) });
  }

  /** Drains and returns all queued {@link PlayerEffect}s accumulated since the last flush. */
  drainEffects(): readonly PlayerEffect[] {
    return this.#effects.length === 0 ? [] : this.#effects.splice(0);
  }

  /** Captures an immutable {@link PlayerSnapshot} of this player's live world state for checkpointing. */
  captureSnapshot(): PlayerSnapshot {
    return captureDomainPlayerSnapshot(
      this.coord,
      this.appearance,
      this.state,
      this.movement.runMode,
    );
  }

  /** Records the current position as synchronized with the client's GPI state. */
  markSynced(): void {
    this.lastSyncedX = this.x;
    this.lastSyncedZ = this.z;
    this.lastSyncedPlane = this.plane;
  }

  /** Computes the active GPI extended-update bitmask for the current tick. */
  extendedMask(): number {
    return computePlayerExtendedMask(this);
  }

  /** Returns true when no movement or extended update occurred on the current tick. */
  isIdle(): boolean {
    return this.step === undefined && !this.teleported && this.extendedMask() === 0;
  }

  /** Clears all single-tick movement and extended-update flags after GPI synchronization. */
  clearTick(): void {
    resetPlayerTickFlags(this);
  }

  #syncCombatLevel(combatLevel: number): void {
    if (combatLevel !== this.appearance.combatLevel) {
      this.appearance = { ...this.appearance, combatLevel };
      this.pendingAppearance = true;
    }
  }
}
