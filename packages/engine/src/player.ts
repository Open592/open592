import { createPlayerPrivileges } from "@open592/protocol";
import type { PlayerPrivileges, PlayerSnapshot, StaffRights } from "@open592/protocol";

import { createCoord } from "./coord.ts";
import type { Coord } from "./coord.ts";
import { MovementQueue } from "./movementQueue.ts";
import { MOVE_TYPE } from "./playerAppearance.ts";
import type { PendingAnim, PendingSpotAnim, PlayerAppearance } from "./playerAppearance.ts";
import { createEffectPlayerMessenger } from "./playerEvents.ts";
import type { PlayerEffect, PlayerMessenger } from "./playerEvents.ts";
import { PlayerState } from "./playerState.ts";
import {
  ENGINE_VARP_RUN_MODE,
  captureDomainPlayerSnapshot,
  computePlayerExtendedMask,
  createDefaultInitialState,
} from "./playerSync.ts";
import type { PlayerOptions, SpotAnimOptions, SynthSoundOptions } from "./playerSync.ts";
import { SymbolRegistry } from "./symbols.ts";
import type { SymbolRef } from "./symbols.ts";

export type { PlayerOptions, SpotAnimOptions, SynthSoundOptions } from "./playerSync.ts";

/** Unified, transport-free domain player entity owning coordinates, state, movement, privileges, and GPI masks. */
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
    this.messages = createEffectPlayerMessenger((effect) => {
      this.#effects.push(effect);
    });
  }

  /** Immutable snapshot of the player's current world coordinate. */
  get coord(): Coord {
    return { x: this.x, z: this.z, plane: this.plane };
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

  /** Atomic engine placement: jumps to {@code dest}, clears queued movement, and flags GPI teleport. */
  telejump(dest: Coord): void {
    const hadDest = this.movement.destination !== undefined;
    this.movement.clear();
    this.teleportTo(dest.x, dest.z, dest.plane);
    if (hadDest) {
      this.#effects.push({ kind: "minimap_flag", coord: undefined });
    }
  }

  /** Snaps coordinates to {@code (x, z, plane)} and schedules an instant GPI type-3 teleport. */
  teleportTo(x: number, z: number, plane: number): void {
    const clamped = createCoord(x, z, plane);
    this.x = clamped.x;
    this.z = clamped.z;
    this.plane = clamped.plane;
    this.step = undefined;
    this.running = false;
    this.teleported = true;
    this.pendingTempMoveType = MOVE_TYPE.TELEPORT;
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
  playAnim(seq: SymbolRef, delay = 0): void {
    this.pendingAnim = { id: this.#symbols.resolve("anim", seq), delay };
  }

  /** Cancels any active animation sequence on the player. */
  clearAnim(): void {
    this.pendingAnim = { id: -1, delay: 0 };
  }

  /** Schedules an Archive 21 spot-animation by symbol name or numeric ID on slot 1 or 2. */
  playSpotAnim(spot: SymbolRef, height = 0, delay = 0, rotation = 0, slot: 1 | 2 = 1): void {
    const payload: PendingSpotAnim = {
      id: this.#symbols.resolve("spotanim", spot),
      height,
      delay,
      rotation,
    };
    if (slot === 2) {
      this.pendingSpotAnim2 = payload;
    } else {
      this.pendingSpotAnim1 = payload;
    }
  }

  /** Schedules a spot-animation using an options object for ergonomic content scripting. */
  spotAnim(spot: SymbolRef, opts: SpotAnimOptions = {}): void {
    this.playSpotAnim(spot, opts.height ?? 0, opts.delay ?? 0, opts.rotation ?? 0, opts.slot ?? 1);
  }

  /** Queues an Archive 4 synthesized sound effect by symbol name or numeric ID. */
  playSound(sound: SymbolRef, opts: SynthSoundOptions = {}): void {
    this.#effects.push({
      kind: "sound",
      id: this.#symbols.resolve("sound", sound),
      loops: opts.loops ?? 1,
      delayCycles: opts.delayCycles ?? 0,
      volume: opts.volume ?? 255,
    });
  }

  /** Updates a single skill, refreshes appearance combat level if changed, and queues a stat effect. */
  setSkill(skillId: number, rawLevel: number, rawXp?: number): void {
    const { stat, combatLevel } = this.state.setSkill(skillId, rawLevel, rawXp);
    if (combatLevel !== this.appearance.combatLevel) {
      this.appearance = { ...this.appearance, combatLevel };
      this.pendingAppearance = true;
    }
    this.#effects.push({
      kind: "stat",
      skillId: stat.id,
      level: stat.level,
      experience: stat.experience,
    });
  }

  /** Updates all 24 skills to {@code rawLevel} and queues stat effects for each skill. */
  setAllSkills(rawLevel: number): void {
    const { stats, combatLevel } = this.state.setAllSkills(rawLevel);
    if (combatLevel !== this.appearance.combatLevel) {
      this.appearance = { ...this.appearance, combatLevel };
      this.pendingAppearance = true;
    }
    for (const stat of stats) {
      this.#effects.push({
        kind: "stat",
        skillId: stat.id,
        level: stat.level,
        experience: stat.experience,
      });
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

  /** Queues an arbitrary outbound {@link PlayerEffect} for transport synchronization. */
  emitEffect(effect: PlayerEffect): void {
    this.#effects.push(effect);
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
    this.step = undefined;
    this.running = false;
    this.teleported = false;
    this.pendingAppearance = false;
    this.pendingFaceDirection = undefined;
    this.pendingSay = undefined;
    this.pendingAnim = undefined;
    this.pendingSpotAnim1 = undefined;
    this.pendingSpotAnim2 = undefined;
    this.pendingMoveType = undefined;
    this.pendingTempMoveType = undefined;
  }
}
